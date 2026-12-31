"""Local, network-free release driver. Run from a trusted checkout and toolchain."""
import argparse
from pathlib import Path
import gzip
import hashlib
import io
import os
import platform
import re
import shutil
import win_resources
import subprocess
import sys
import tarfile
import tempfile
import zipfile

src = Path(__file__).resolve().parent
commit = (src / "LEAF_COMMIT").read_bytes()
if not re.fullmatch(rb"[a-f0-9]{40}\n", commit):
    raise SystemExit("invalid LEAF_COMMIT")
leaf_commit = commit.decode("ascii").strip()
version = (src / "VERSION").read_text().strip()
if not re.fullmatch(r"(0|[1-9]\d{0,5})(\.(0|[1-9]\d{0,5})){2}", version):
    raise SystemExit("invalid VERSION")
host = platform.system().lower()
parser = argparse.ArgumentParser()
parser.add_argument("action", choices=["build", "test", "pack", "windows-check"])
parser.add_argument("--out", type=Path, required=True)
parser.add_argument("--target", choices=["windows", "linux"], default=host)
parser.add_argument("--leaf", type=Path, required=True, help="Leaf root with src and LICENSE")
parser.add_argument("--nim", type=Path, default=shutil.which("nim"))
parser.add_argument("--go-license", type=Path)
parser.add_argument("--backend", type=Path,
                    help="Linux only: backend module for the real Go household integration tests")
args = parser.parse_args()
dest = args.out.resolve()
leaf = args.leaf.resolve()
win = args.target == "windows"
suffix = ".exe" if win else ""
app = "abu" + suffix
setup = "abu-setup" + suffix
release = dest / args.target / "release"
local = dest / args.target / "tests"
icon = (src / "art/face0.png").read_bytes()
if args.action == "windows-check" and not win:
    parser.error("specify --target windows")
if args.backend and win:
    parser.error("--backend is only supported for --target linux")
if args.action in ("test","build") and host != args.target:
    parser.error("build and test require the native platform")


def verify_leaf():
    # Also works for an offline git archive without a .git directory.
    tree = hashlib.sha256()
    paths = [leaf/"LICENSE", *(leaf/"src").rglob("*")]
    for path in sorted(paths, key=lambda p: p.relative_to(leaf).as_posix()):
        if path.is_symlink():
            raise SystemExit("unexpected symlink in Leaf inputs")
        if not path.is_dir():
            tree.update(path.relative_to(leaf).as_posix().encode() + b"\0")
            tree.update(hashlib.sha256(path.read_bytes()).digest())
    if tree.hexdigest() != "9ff941323cec9a419b28c30274a8796dfed928ba7042d8738261bb64f85fd649":
        raise SystemExit("Leaf src/LICENSE mismatch; use an unmodified archive of " + leaf_commit)
    print("Leaf", leaf_commit, tree.hexdigest(), flush=True)


def run(*cmd, timeout=120, **kwargs):
    return subprocess.run(cmd, cwd=src, timeout=timeout, check=True, **kwargs)


def nim(output, name, source, *flags, compile_only=False):
    output.mkdir(parents=True, exist_ok=True)
    if not args.nim or b"Version 2.2.6 " not in run(args.nim, "--version", capture_output=True).stdout:
        raise SystemExit("Nim 2.2.6 required")
    mode = ["--app:gui"] if win else ["-d:ssl", "-d:leafGtk4", "-d:sslVersion=3"]
    gui=win and source=="abu.nim" and not compile_only
    if gui:
        win_resources.prepare(leaf,output)
        subprocess.run(["windres","icon.rc","icon.o"],cwd=output,timeout=30,check=True)
        mode.extend(["--passL:"+str(output/"icon.o"),"--passL:-Wl,--no-insert-timestamp"])
    if source != "abu.nim" and win:
        mode.remove("--app:gui")
    remap = win and source=="abu.nim" and not compile_only and "-d:abuDistribution" in flags
    if compile_only or remap:
        mode.append("--compileOnly")
    if remap:
        mode.append("--forceBuild:on")
    run(args.nim, "c", "--skipUserCfg", "--skipParentCfg", "--skipProjCfg", "--hints:off",
        "--mm:orc", "--threads:on", "--parallelBuild:4", "--cpu:amd64", "--os:"+args.target,
        "--path:"+str(leaf / "src"), "--nimcache:"+str(output / ("cache-"+name)),
        *mode, *flags, "-o:"+str(output / (name+suffix)), source, timeout=720)
    if remap:
        # Leaf's type key contains instantiationInfo(fullPaths=true). Normalize
        # the two build prefixes in generated C only, before compiling objects.
        # Preserve decoded length so Nim string descriptors remain valid.
        cache=output / ("cache-"+name)
        for unit in cache.glob("*.nim.c"):
            raw=unit.read_bytes()
            clean=raw
            for root,tag in [(src,b"app"),(leaf,b"lib")]:
                path=str(root).encode("ascii")
                prefix=path.replace(b"\\",b"\\\\")+b"\\\\"
                alias=(b"X:\\"+tag).ljust(len(path),b"_")
                if len(alias)!=len(path):
                    raise SystemExit("use a longer build path")
                clean=clean.replace(prefix,alias.replace(b"\\",b"\\\\")+b"\\\\")
            if raw!=clean:
                unit.write_bytes(clean)
        run(args.nim,"jsonscript","--skipUserCfg","--skipParentCfg","--skipProjCfg",
            "--parallelBuild:4","--nimcache:"+str(cache),"-o:"+str(output/(name+suffix)),
            source,timeout=720)
    binary=output/(name+suffix)
    if gui:
        run(sys.executable,"-B","tests/pe_test.py",leaf/"src/leaf/resources/windows/leaf_app.manifest",binary)
    return binary


def build():
    check = args.action == "windows-check"
    output = local / "static" if check else release
    output.mkdir(parents=True, exist_ok=True)
    flags = ["-d:release", "-d:abuDistribution", "--stackTrace:off", "--lineTrace:off",
             "--passL:-s", "--passC:-ffile-prefix-map="+str(src)+"=desktop"]
    binary = nim(output, "abu", "abu.nim", *flags, compile_only=check)
    if not check:
        verify_binary(binary.read_bytes(), True)
        if not win:
            line=run(binary,"--version",capture_output=True,timeout=10).stdout.strip()
            if line!=("AbuDesktop.Release:"+version).encode():
                raise SystemExit("version marker mismatch")
        print("release", digest(binary.read_bytes()))


def sync_integration(gui, probe):
    """Linux only: real Go household on loopback with Nim dual login and a GTK window.

    The backend module is referenced read-only from a temporary module; every
    case starts its own synthetic household, so no account or data persists.
    """
    backend = args.backend.resolve()
    for relative in ("go.mod", "go.sum", "internal/httpapi", "cmd/abu"):
        if not (backend / relative).exists():
            raise SystemExit("backend tree incomplete: missing " + relative)
    offline = dict(os.environ, CGO_ENABLED="0", GOPROXY="off", GOSUMDB="off",
                   GOTOOLCHAIN="local", GOFLAGS="", GOWORK="off")
    child = dict(os.environ, GSK_RENDERER="cairo", GTK_A11Y="none", ABU_GTK_PROBE=str(probe))
    with tempfile.TemporaryDirectory(prefix="abu-household-") as temporary:
        work = Path(temporary)
        child["ABU_TEST_RECEIPTS"] = str(work / "receipts")
        module = work / "module"
        module.mkdir()
        mod = (backend / "go.mod").read_text(encoding="utf-8")
        head, newline, rest = mod.partition("\n")
        if not head.startswith("module ") or not newline:
            raise SystemExit("unexpected backend go.mod")
        (module / "go.mod").write_text(
            "module abu.local/backend/desktoptest" + newline + rest +
            '\nrequire abu.local/backend v0.0.0\nreplace abu.local/backend => "' +
            str(backend) + '"\n', encoding="utf-8")
        shutil.copyfile(backend / "go.sum", module / "go.sum")
        shutil.copyfile(src / "tests/household.go", module / "main.go")
        subprocess.run(["go", "build", "-mod=readonly", "-trimpath", "-buildvcs=false",
                        "-o", str(work / "server"), "main.go"],
                       cwd=module, env=offline, timeout=180, check=True)
        server = str(work / "server")
        outputs = work / "bin"
        features = nim(outputs, "features", "tests/features_test.nim", "-d:abuLoopback")
        sync = nim(outputs, "sync", "tests/chat_sync_test.nim", "-d:abuLoopback")
        docs = nim(outputs, "documents-wire", "tests/documents_go_test.nim", "-d:abuLoopback")
        print("household features", flush=True)
        subprocess.run([server, str(features)], cwd=src, env=child, timeout=75, check=True)
        print("household chat_sync", flush=True)
        subprocess.run([server, str(sync)], cwd=src, env=child, timeout=45, check=True)
        print("household document wire", flush=True)
        subprocess.run([server, str(docs)], cwd=src, env=child, timeout=75, check=True)
        print("household gtk_chat_sync", flush=True)
        subprocess.run([server, "xvfb-run", "-a", sys.executable, "-B",
                        "tests/gtk_chat_sync.py", str(gui)],
                       cwd=src, env=child, timeout=60, check=True)


def test():
    for name in ["layout","protocol","local","reading","services","system","client","model_config","bot_share","daily","search","chat_workflow","documents","document_limits","integrations"]:
        if win and name=="integrations":
            continue  # The isolated JPEG fixture uses the Linux GdkPixbuf ABI.
        binary=nim(local,name,"tests/"+name+"_test.nim","-d:abuLoopback")
        def fixture(script,*argv):
            run(sys.executable,"-B","tests/"+script+".py",*argv,binary)
        if name=="client":
            fixture("fixture")
            fixture("tls_fixture")
        elif name=="model_config":
            fixture("model_config_fixture")
        elif name=="chat_workflow":
            fixture("chat_workflow_fixture")
        elif name=="documents":
            fixture("documents_fixture")
        elif name=="document_limits":
            fixture("document_limits_fixture")
        elif name=="search":
            fixture("fixture","--global")
        elif name=="daily":
            fixture("fixture","--daily")
        elif name=="integrations":
            fixture("service_fixture","--tls")
        else:
            run(binary)
    pdf=nim(local,"pdf","tests/pdf_test.nim")
    with tempfile.TemporaryDirectory() as tmp:
        # Runner TEMP can contain an 8.3 alias (RUNNER~1). Use the same long
        # path the PDF reader requires when checking the opened file handle.
        sample = Path(tmp).resolve(strict=True)
        run(sys.executable,"-B","tests/pdf_sample.py",sample)
        subprocess.run([pdf],cwd=sample,check=True,timeout=45)
    gui=nim(local,"abu-local","abu.nim","-d:release","-d:abuLoopback")
    if win:
        regression=local/"win-ime.exe"
        run("gcc","-D_WIN32_WINNT=0x0A00","-O2","tests/win_ime.c","-lcomdlg32",
            "-lshell32","-lcomctl32","-lgdiplus","-lgdi32","-lole32","-limm32","-o",regression)
        run(regression,timeout=15)
    else:
        gtk=run("pkg-config","--cflags","--libs","gtk4",capture_output=True,text=True).stdout.split()
        probe=local/"doc-viewport.so"
        run("gcc","-shared","-fPIC","tests/gtk_document_viewport.c",*gtk,"-o",probe)
        env=dict(os.environ,GSK_RENDERER="cairo",GTK_A11Y="none",ABU_GTK_PROBE=str(probe))
        for case in ["gtk_regression","gtk_security","gtk_registration","gtk_model_config","gtk_bot_share","gtk_documents","gtk_workspace","gtk_chat_layout","gtk_chat_recovery"]:
            run("xvfb-run","-a",sys.executable,"-B","tests/"+case+".py",gui,env=env,timeout=55)
        run("xvfb-run","-a",sys.executable,"-B","tests/gtk_document_layout.py",gui,probe,"1120",env=env,timeout=55)
        run("xvfb-run","-a",sys.executable,"-B","tests/gtk_rows.py",gui,probe,env=env,timeout=65)
        run("gcc","tests/gtk_tooltip_ref.c",*gtk,"-o",local/"tooltip-ref")
        run("xvfb-run","-a",sys.executable,"-B","tests/gtk_tooltip.py",gui,local/"tooltip-ref",env=env,timeout=70)
        run("gcc","tests/gtk_drag.c",*gtk,"-o",local/"drag")
        run("xvfb-run","-a",sys.executable,"-B","tests/gtk_image_tail.py",gui,local/"drag",env=env,timeout=45)
        flags=run("pkg-config","--cflags","--libs","gio-2.0",capture_output=True,text=True).stdout.split()
        run("gcc","tests/desktop_bus.c",*flags,"-o",local/"bus")
        run("dbus-run-session","--","xvfb-run","-a",sys.executable,"-B","tests/gtk_system.py",
            gui,local/"bus",env=env,timeout=65)
        if args.backend:
            sync_integration(gui,probe)


def verify_binary(raw, main):
    if win:
        pe=int.from_bytes(raw[60:64],"little")
        ok=raw[:2]==b"MZ" and raw[pe:pe+6]==b"PE\0\0\x64\x86"
    else:
        ok=raw[:6]==b"\x7fELF\x02\x01" and raw[18:20]==b"\x3e\x00"
    if not ok:
        raise SystemExit("wrong architecture")
    if win and main:
        win_resources.check_resources(raw,win_resources.manifest(leaf))
        pe_bytes = raw.lower()
        if b"winhttp.dll\0" not in pe_bytes or any(
                name in pe_bytes for name in (b"libssl", b"libcrypto", b"vcruntime140.dll")):
            raise SystemExit("Windows release must use system WinHTTP without OpenSSL or VC runtime")
    if main and ("AbuDesktop.Release:"+version).encode() not in raw:
        raise SystemExit("not a matching production build")
    for marker in ("/home/","/Users/","\\Users\\", "测试版仅允许", "fixture-family", "test-only",
                   "BEGIN PRIVATE KEY", "BEGIN RSA PRIVATE KEY"):
        for encoding in ["utf-8","utf-16-le"]:
            if marker.encode(encoding).lower() in raw.lower():
                raise SystemExit("private path, test data or key material detected: "+marker)


def digest(b):
    return hashlib.sha256(b).hexdigest()


def pack():
    env=dict(os.environ,GOOS=args.target,GOARCH="amd64",CGO_ENABLED="0",GOPROXY="off",
             GOSUMDB="off",GOTOOLCHAIN="local",GOFLAGS="")
    release.mkdir(parents=True,exist_ok=True)
    run("go","build","-trimpath","-buildvcs=false","-ldflags=-s -w -buildid=",
        "-o",release/setup,"installer/main.go",env=env)
    go=Path(run("go","env","GOROOT",capture_output=True,text=True,env=env).stdout.strip())
    licenses=[("Nim 2.2.6",args.nim.resolve().parents[1]/"copying.txt"),
              ("Leaf "+leaf_commit,leaf/"LICENSE"),
              ("Go",args.go_license or go/"LICENSE")]
    notices="\n\n".join(title+"\n"+path.read_text(encoding="utf-8") for title,path in licenses)
    files={app:(release/app).read_bytes(),setup:(release/setup).read_bytes(),
           "platform":(args.target+"-amd64\n").encode(),"VERSION":(version+"\n").encode(),
           "README.txt":(src/"DISTRIBUTION.txt").read_bytes(),"icon.png":icon,
           "LICENSES.txt":notices.encode()}
    verify_binary(files[app],True)
    verify_binary(files[setup],False)
    files["SHA256SUMS"]="".join(f"{digest(files[n])}  {n}\n" for n in sorted(files)).encode()
    path=dest/("Abu-"+version+("-windows-x64.zip" if win else "-linux-x86_64.tar.gz"))
    if path.exists() or Path(str(path)+".sha256").exists():
        raise SystemExit("use a clean output path; refusing to replace an existing package")
    with path.open("xb") as out:
        if win:
            with zipfile.ZipFile(out,"w") as z:
                for n,b in sorted(files.items()):
                    z.writestr(zipfile.ZipInfo(n), b, zipfile.ZIP_DEFLATED)
        else:
            with gzip.GzipFile(filename="",mode="wb",fileobj=out,mtime=0) as gz, tarfile.open(fileobj=gz,mode="w") as t:
                for n,b in sorted(files.items()):
                    h=tarfile.TarInfo(n)
                    h.size=len(b)
                    h.mode=0o755 if n in (app,setup) else 0o644
                    t.addfile(h,io.BytesIO(b))
    line=digest(path.read_bytes())+"  "+path.name+"\n"
    with Path(str(path)+".sha256").open("x",encoding="ascii",newline="\n") as out:
        out.write(line)
    print(line,end="")


verify_leaf()
if args.action=="pack":
    pack()
elif args.action=="test":
    test()
else:
    build()
