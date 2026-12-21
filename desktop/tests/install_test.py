"""Test a real release archive, using only a throwaway home under Linux."""
import hashlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile

binary, package = [Path(s).resolve() for s in sys.argv[1:]]
def digest(data):
    return hashlib.sha256(data).hexdigest()

def test(root):
    home=root/"user home"
    home.mkdir()
    profile=home/".config"/"AbuDesktop"
    profile.mkdir(parents=True)
    (profile/"mine").write_bytes(b"keep")
    dest=home/".local"/"share"/"abu-desktop"
    current=dest/"current"
    desktop=dest.parent/"applications"/"local.abu.Desktop.desktop"
    env={"HOME":str(home),"PATH":"/usr/bin:/bin"}
    def call(*args,fail=False):
        p=subprocess.run([binary,*args],env=env,capture_output=True,timeout=12)
        assert (p.returncode!=0)==fail,(args,p.returncode,p.stderr)
        return p.stdout
    sha=digest(package.read_bytes())
    with tarfile.open(package) as f:
        files={m.name:f.extractfile(m).read() for m in f}
    version=files["VERSION"].decode().strip()
    def alter(name, data):
        entries=dict(files)
        entries[name]=data
        entries["SHA256SUMS"]="".join(digest(b)+"  "+n+"\n" for n,b in sorted(entries.items()) if n!="SHA256SUMS").encode()
        output=root/"other.tar.gz"
        with tarfile.open(output,"w:gz") as f:
            for k,v in entries.items():
                entry=tarfile.TarInfo(k)
                entry.size=len(v)
                f.addfile(entry,io.BytesIO(v))
        return output,digest(output.read_bytes())
    assert version.encode() in call("check",package,sha)
    call("install",package,"0"*64,fail=True)
    call("install",*alter("../injected",b"x"),fail=True)
    assert not dest.exists()
    dest.mkdir(parents=True)
    (dest/"mine").write_bytes(b"mine")
    call("install",package,sha,fail=True)
    (dest/"mine").unlink()
    dest.rmdir()
    dest.symlink_to(profile)
    call("install",package,sha,fail=True)
    dest.unlink()
    desktop.parent.mkdir(exist_ok=True)
    desktop.write_text("mine")
    call("install",package,sha,fail=True)
    assert desktop.read_text()=="mine"
    desktop.unlink()
    call("install",package,sha)
    assert (current/"abu").read_bytes()==files["abu"] and os.access(current/"abu",os.X_OK)
    assert str(current/"abu") in desktop.read_text()
    assert b"Abu" in call("status")
    call("upgrade",package,sha,fail=True)
    nextpkg=alter("VERSION",b"999.99.99\n")
    call("upgrade",*nextpkg)
    assert b"999.99.99" in call("status")
    call("rollback")
    assert (current/"VERSION").read_text().strip()==version
    (current/"unexpected").write_text("mine")
    call("uninstall",fail=True)
    (current/"unexpected").unlink()
    (current/"abu").write_bytes(b"modified")
    call("uninstall",fail=True)
    (current/"abu").write_bytes(files["abu"])
    call("uninstall")
    assert not desktop.exists() and not dest.exists() and (profile/"mine").read_bytes()==b"keep"
    print("real archive: digest + traversal + symlink + unknown files + install + version upgrade + rollback + uninstall + data retention OK")

with tempfile.TemporaryDirectory() as tmp:
    test(Path(tmp))
