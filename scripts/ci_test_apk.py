"""维护固定 test 预发行及其同一次 CI run 的三件测试包。"""

import argparse
import gzip
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import zipfile

import ci_release

DEFAULT_REPOSITORY = ci_release.DEFAULT_REPOSITORY
TEST_TAG = "test"
TEST_TITLE = "Abu 测试版"
STATE_PREFIX = "<!-- abu-ci-test-v1 "
DEBUG_PACKAGE = "local.abu.debug"
DEBUG_APK = "app-debug.apk"
MIN_APK_BYTES = 1 << 20
MAX_APK_BYTES = 256 * 1024 * 1024
MAX_BACKEND_BYTES = 512 * 1024 * 1024
BACKEND_BINARY = "abu-linux-amd64"
BACKEND_SUMS = "SHA256SUMS"
TICK = chr(96)
COMMIT_SHA = re.compile(r"^[0-9a-f]{40}$")
BUILD_SUFFIX = r"-b[1-9][0-9]*-r[1-9][0-9]*"
WINDOWS_STEM = r"Abu-Desktop-v[0-9]+\.[0-9]+\.[0-9]+-Windows-x64-"
MANAGED_NAME = re.compile(
    rf"(?:{WINDOWS_STEM}[0-9a-f]{{12}}{BUILD_SUFFIX}\.zip|"
    rf"Abu-Android-Test{BUILD_SUFFIX}\.apk|Abu-Server-Linux-x86_64-Test{BUILD_SUFFIX}\.tar\.gz)"
)
ASSET_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
SUMMARY_COMMIT_LIMIT = 5
SUMMARY_TITLE_LIMIT = 120


def code(text):
    return TICK + str(text) + TICK


def apk_asset_name(build, attempt):
    return f"Abu-Android-Test-b{build}-r{attempt}.apk"


def server_asset_name(build, attempt):
    return f"Abu-Server-Linux-x86_64-Test-b{build}-r{attempt}.tar.gz"


def validate_apk(path):
    """只接受非空、结构完整、包名为测试包名的 APK，避免把空包或正式包推上去。"""
    path = Path(path)
    if not path.is_file():
        raise ValueError("找不到测试 APK：" + str(path))
    size = path.stat().st_size
    if size < MIN_APK_BYTES or size > MAX_APK_BYTES:
        raise ValueError("APK 大小 " + str(size) + " 不在允许范围")
    try:
        with zipfile.ZipFile(path) as archive:
            names = archive.namelist()
            if "AndroidManifest.xml" not in names:
                raise ValueError("APK 缺少 AndroidManifest.xml")
            if not any(name.startswith("classes") and name.endswith(".dex") for name in names):
                raise ValueError("APK 缺少 classes*.dex")
            manifest = archive.read("AndroidManifest.xml")
    except zipfile.BadZipFile as error:
        raise ValueError("APK 不是合法 zip：" + str(error))
    matched = DEBUG_PACKAGE.encode() in manifest or DEBUG_PACKAGE.encode("utf-16-le") in manifest
    if not matched:
        raise ValueError("APK 清单里没有测试包名 " + DEBUG_PACKAGE)


def validate_arguments(run_id, attempt, build, commit_sha):
    if not COMMIT_SHA.fullmatch(commit_sha or ""):
        raise ValueError("提交 SHA 不合法：" + str(commit_sha))
    for value, label in ((run_id, "run id"), (attempt, "run attempt"), (build, "build number")):
        if not isinstance(value, int) or isinstance(value, bool) or value < 1:
            raise ValueError(label + " 必须是正整数")


def validate_backend(folder):
    """严格校验后端产物：ELF 二进制 + 仅一行的 SHA256SUMS，且哈希一致。"""
    folder = Path(folder) if folder is not None else Path("")
    binary = folder / BACKEND_BINARY
    sums = folder / BACKEND_SUMS
    if not binary.is_file():
        raise ValueError("找不到后端产物：" + str(binary))
    size = binary.stat().st_size
    if size <= 0 or size > MAX_BACKEND_BYTES:
        raise ValueError("后端产物大小 " + str(size) + " 不在允许范围")
    with binary.open("rb") as stream:
        magic = stream.read(4)
    if magic != b"\x7fELF":
        raise ValueError("后端产物不是 ELF 可执行文件")
    if not sums.is_file():
        raise ValueError("找不到 SHA256SUMS：" + str(sums))
    lines = [line for line in sums.read_text(encoding="utf-8").splitlines() if line.strip()]
    if len(lines) != 1:
        raise ValueError("SHA256SUMS 必须恰好一行（只记录 " + BACKEND_BINARY + "）")
    parts = lines[0].split("  ")
    if len(parts) != 2 or parts[1] != BACKEND_BINARY:
        raise ValueError("SHA256SUMS 行必须是 <sha256>  " + BACKEND_BINARY)
    digest = parts[0]
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("SHA256SUMS 的哈希不是 64 位小写十六进制")
    if digest != ci_release.sha256_file(binary):
        raise ValueError("SHA256SUMS 与二进制哈希不一致")
    return binary, sums, digest


def build_backend_archive(folder, output_dir, build, attempt):
    """只打包 abu-linux-amd64 + SHA256SUMS；固定元数据，重试同构件字节一致。"""
    binary, sums, _ = validate_backend(folder)
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    target = output_dir / server_asset_name(build, attempt)
    with target.open("wb") as raw:
        with gzip.GzipFile(fileobj=raw, mode="wb", mtime=0) as gz:
            with tarfile.open(fileobj=gz, mode="w", format=tarfile.GNU_FORMAT) as archive:
                for path, mode in ((binary, 0o755), (sums, 0o644)):
                    data = path.read_bytes()
                    info = tarfile.TarInfo(path.name)
                    info.size = len(data)
                    info.mtime = 0
                    info.mode = mode
                    info.uid = 0
                    info.gid = 0
                    info.uname = ""
                    info.gname = ""
                    archive.addfile(info, io.BytesIO(data))
    return target, ci_release.sha256_file(target)


def validate_windows(folder, commit_sha):
    folder = Path(folder)
    candidates = list(folder.iterdir()) if folder.is_dir() else []
    windows_name = re.compile(
        WINDOWS_STEM + commit_sha[:12] + r"\.zip"
    )
    matches = [path for path in candidates if windows_name.fullmatch(path.name) and path.is_file()]
    if len(matches) != 1 or len(candidates) != 2:
        raise ValueError("Windows 工件必须恰好包含本提交的内层 ZIP 与 .sha256")
    archive, = matches
    sums = folder / (archive.name + ".sha256")
    digest = ci_release.sha256_file(archive)
    if not sums.is_file() or sums.read_bytes() != f"{digest}  {archive.name}\n".encode("ascii"):
        raise ValueError("Windows ZIP 的 SHA-256 与同名校验文件不一致")
    with zipfile.ZipFile(archive) as package:
        names = package.namelist()
        if any(names.count(name) != 1 for name in ("abu.exe", "abu-setup.exe", "platform")):
            raise ValueError("Windows ZIP 缺少 Windows x64 安装包内容")
        platform = b"windows-amd64\n"
        with package.open("platform") as marker:
            if marker.read(len(platform) + 1) != platform:
                raise ValueError("Windows ZIP 缺少 Windows x64 安装包内容")
    return archive, digest


def test_ref(repository):
    result = ci_release.run_quiet("gh", "api", f"repos/{repository}/git/ref/tags/{TEST_TAG}")
    if result.returncode == 0:
        ref = json.loads(result.stdout)["object"]
        if ref.get("type") != "commit" or not COMMIT_SHA.fullmatch(ref.get("sha") or ""):
            raise ValueError("test Tag 必须是有效的轻量 Tag")
        return ref["sha"]
    if "HTTP 404" in result.stderr:
        return None
    raise RuntimeError("读取 test Tag 失败：" + result.stderr.strip())


def main_head(repository):
    ref = json.loads(ci_release.run("gh", "api", f"repos/{repository}/git/ref/heads/main"))["object"]
    if ref.get("type") != "commit" or not COMMIT_SHA.fullmatch(ref.get("sha") or ""):
        raise ValueError("无法核实 main HEAD")
    return ref["sha"]


def find_test_release(repository):
    release = ci_release.release_by_tag(repository, TEST_TAG)
    if release is not None:
        return release
    matches = [item for item in ci_release.gh_api_pages(f"repos/{repository}/releases?per_page=100")
               if item.get("tag_name") == TEST_TAG]
    if len(matches) > 1:
        raise ValueError("存在多个 test 发行")
    return matches[0] if matches else None


def build_names(record):
    build, attempt = record["build"], record["attempt"]
    return (f'{record["windows"]}-b{build}-r{attempt}.zip', apk_asset_name(build, attempt),
            server_asset_name(build, attempt))


def build_key(record):
    return record["build"], record["attempt"]


def release_links(repository, names):
    labels = ("Windows 桌面安装包（x64）", "Android 测试包（手机/平板 · Debug 签名）",
              "Go 服务端（Linux x86-64 · mini 用）")
    return [
        f"[{label}](https://github.com/{repository}/releases/download/{TEST_TAG}/{name})"
        for label, name in zip(labels, names)
    ]


def safe_title(text):
    """单行、去控制字符、去反引号，最长 120 字符；放进代码区展示，避免 Markdown/提及注入。"""
    line = " ".join((text or "").split())
    line = line.replace(TICK, "")
    if len(line) > SUMMARY_TITLE_LIMIT:
        line = line[: SUMMARY_TITLE_LIMIT - 1] + "…"
    return code(line) if line else ""


DOC_EXTENSIONS = (".md", ".mdx")


def classify_path(name):
    """单个路径归类：文档优先；Android 构建/测试与 Go 测试归构建/测试；其余按目录。"""
    name = name or ""
    if name.startswith("./"):
        name = name[2:]
    if not name:
        return "other"
    if name.startswith("docs/") or name.lower().endswith(DOC_EXTENSIONS):
        return "docs"
    if name.startswith(".github/") or name.startswith("scripts/"):
        return "build"
    if name.startswith("desktop/"):
        return "desktop"
    if name.startswith("backend/"):
        return "tests" if name.endswith("_test.go") else "backend"
    if name.startswith("android/"):
        build_config = (
            name.endswith(".gradle.kts")
            or name.endswith(".gradle")
            or name.startswith("android/gradle/")
            or name == "android/gradle.properties"
            or "/src/test/" in name
            or "/src/androidTest/" in name
            or "/commonTest/" in name
            or "/androidTest/" in name
            or name.endswith("Test.kt")
        )
        return "build" if build_config else "android"
    if (name.endswith(".gradle.kts") or name.endswith(".gradle")
            or name in ("gradle.properties", "settings.gradle")
            or name.startswith("gradle/")):
        return "build"
    return "other"


def changed_groups(files):
    """按实际路径归类改动；改名同时看 previous_filename；files 为 None 表示清单不可用。"""
    if files is None:
        return None
    groups = dict.fromkeys(("desktop", "android", "backend", "build", "docs", "other"), False)
    for item in files:
        if not isinstance(item, dict):
            continue
        for path in (item.get("filename"), item.get("previous_filename")):
            if not path:
                continue
            kind = classify_path(path)
            if kind == "tests":
                groups["build"] = True
            elif kind in groups:
                groups[kind] = True
    return groups


def build_summary(repository, previous_sha, commit_sha, first_publish):
    """本次更新摘要；任何查询失败都回退到可查链接，绝不影响发布。"""
    if first_publish:
        return ["- 首次发布：没有可对比的上一个成功版本。"]
    if previous_sha is None:
        return [
            "- 没找到上一成功版本的源提交（说明可能来自旧格式），无法自动对比；"
            + "本次提交见下方“构建记录”。"
        ]
    if previous_sha == commit_sha:
        return ["- 与上一个成功版本是同一个提交（重跑构建），源码没有变化。"]
    compare_url = (
        "https://github.com/" + repository + "/compare/" + previous_sha + "..." + commit_sha
    )
    result = ci_release.run_quiet(
        "gh", "api", "repos/" + repository + "/compare/" + previous_sha + "..." + commit_sha
    )
    if result.returncode != 0:
        return ["- 无法自动对比上一个成功版本，请打开[完整比较](" + compare_url + ")。"]
    try:
        payload = json.loads(result.stdout)
    except json.JSONDecodeError:
        return ["- 无法解析比较结果，请打开[完整比较](" + compare_url + ")。"]
    if payload.get("status") not in ("ahead", "identical"):
        return [
            "- 上一个成功版本不在当前历史里（" + str(payload.get("status"))
            + "），请看[完整比较](" + compare_url + ")。"
        ]

    lines = []
    files = payload.get("files")
    truncated = isinstance(files, list) and len(files) >= 300
    groups = changed_groups(files)
    if groups is None:
        lines.append("- 改动清单不可用，请打开[完整比较](" + compare_url + ")。")
    else:
        if truncated:
            lines.append("- 改动文件较多，这里只做概览；完整差异见[完整比较](" + compare_url + ")。")
        areas = []
        if groups["desktop"]:
            areas.append("桌面应用（" + code("desktop/") + "）")
        if groups["android"]:
            areas.append("Android 应用（" + code("android/") + "）")
        if groups["backend"]:
            areas.append("Go 服务端（" + code("backend/") + "）")
        if groups["build"]:
            areas.append("构建与测试（" + code(".github/") + "、" + code("scripts/") + "、Gradle 与测试）")
        if groups["docs"]:
            areas.append("文档")
        if groups["other"]:
            areas.append("其他文件")
        if areas:
            lines.append("- 本次改动范围：" + "、".join(areas) + "。")
        app_changes = any(groups[area] for area in ("desktop", "android", "backend"))
        if not app_changes and not truncated:
            detail = []
            if groups["build"]:
                detail.append("构建/测试")
            if groups["docs"]:
                detail.append("文档")
            if groups["other"]:
                detail.append("其他文件")
            suffix = "（" + "、".join(detail) + "）" if detail else ""
            lines.append("- 本次未改桌面应用、Android 应用与 Go 服务端的功能代码" + suffix + "。")
        elif not app_changes and truncated:
            lines.append("- 已知改动里没有桌面应用、Android 应用或 Go 服务端，但清单被截断，请以完整比较为准。")

    commits = payload.get("commits")
    if isinstance(commits, list):
        titles = []
        for item in commits:
            if not isinstance(item, dict):
                continue
            message = ((item.get("commit") or {}).get("message") or "")
            title = safe_title(message.splitlines()[0] if message else "")
            if title:
                titles.append(title)
        for title in titles[:SUMMARY_COMMIT_LIMIT]:
            lines.append("- 提交：" + title)
        if len(titles) > SUMMARY_COMMIT_LIMIT:
            lines.append(
                "- 还有 " + str(len(titles) - SUMMARY_COMMIT_LIMIT) + " 条提交，见[完整比较](" + compare_url + ")。"
            )
    lines.append("- 完整改动列表：[完整比较](" + compare_url + ")。")
    return lines


def notes_with_state(repository, state):
    active = state["active"]
    lines = []
    if active:
        windows, apk, server = build_names(active)
        key = f'b{active["build"]}-r{active["attempt"]}'
        sha = active["sha"]
        run = active["run"]
        attempt = active["attempt"]
        run_url = f"https://github.com/{repository}/actions/runs/{run}/attempts/{attempt}"
        lines = [
            *release_links(repository, (windows, apk, server)), "",
            "## 本次更新", *active["summary"], "", "## 文件说明",
            f'- {code(windows)}：Windows x64 内层安装 ZIP。SHA-256：{code(active["assets"][windows][1][7:])}。',
            f"- {code(apk)}：Android 测试包（{code(DEBUG_PACKAGE)}），使用 Debug 签名。",
            f"- {code(server)}：解包后运行 {code('sha256sum -c ' + BACKEND_SUMS)} 核对。",
            "", "## 构建记录",
            f"- 构建号：{code(key)} · [GitHub Actions run {run}]({run_url})",
            f"- 源码提交：{code(sha)} · [查看提交](https://github.com/{repository}/commit/{sha})",
            "",
        ]
    # 草稿记录保存在同一发行，用于接续中断的切换或清理。
    marker = json.dumps(state, sort_keys=True, separators=(",", ":"))
    marker = marker.replace("<", r"\u003c").replace(">", r"\u003e")
    return "\n".join([*lines, STATE_PREFIX + marker + " -->"])


def read_state(repository, release):
    if (release.get("tag_name") != TEST_TAG or release.get("name") != TEST_TITLE
            or release.get("prerelease") is not True or release.get("immutable") is True
            or type(release.get("draft")) is not bool
            or type(release.get("id")) is not int or release["id"] < 1):
        raise ValueError("test 发行状态不符，拒绝接管")
    body = (release.get("body") or "").rstrip("\n")
    marker = body.rsplit("\n", 1)[-1]
    if not marker.startswith(STATE_PREFIX) or not marker.endswith(" -->"):
        raise ValueError("缺少本渠道发布记录，拒绝接管 test 发行")
    state = json.loads(marker[len(STATE_PREFIX):-4])
    active, pending, retired = state["active"], state["pending"], state["retired"]
    if ((active is None and pending is None)
            or (not release["draft"] and (active is None or pending is not None))
            or (active and pending and build_key(active) >= build_key(pending))):
        raise ValueError("test 发行记录的阶段或构建顺序不符")
    for record in (active, pending):
        if record is None:
            continue
        validate_arguments(record["run"], record["attempt"], record["build"], record["sha"])
        if (not re.fullmatch(WINDOWS_STEM + record["sha"][:12], record["windows"])
                or set(record["assets"]) != set(build_names(record))):
            raise ValueError("test 发行记录的资产名称不符")
        for size, digest in record["assets"].values():
            if type(size) is not int or size < 1 or not ASSET_DIGEST.fullmatch(digest):
                raise ValueError("test 发行记录的大小或摘要不符")
    for name, (asset_id, size, digest) in retired.items():
        if (not MANAGED_NAME.fullmatch(name) or type(asset_id) is not int or asset_id < 1
                or type(size) is not int or not ((size == 0 and digest is None)
                                                 or (size > 0 and ASSET_DIGEST.fullmatch(digest or "")))):
            raise ValueError("test 旧资产记录不符")
    if notes_with_state(repository, state) != body:
        raise ValueError("test 说明与发布记录不一致")
    return state


def asset_list(repository, release_id):
    assets, ids = {}, set()
    for asset in ci_release.release_assets(repository, release_id):
        name, asset_id = asset.get("name"), asset.get("id")
        if not name or name in assets or type(asset_id) is not int or asset_id < 1 or asset_id in ids:
            raise ValueError("test 资产清单的名称或 ID 无效或重复")
        assets[name] = asset
        ids.add(asset_id)
    return assets


def asset_matches(asset, size, digest):
    return (asset.get("state") == ("starter" if digest is None else "uploaded")
            and type(asset.get("size")) is int and asset["size"] == size and asset.get("digest") == digest)


def check_assets(assets, record, allow_incomplete=False):
    missing, starters = set(), {}
    for name, (size, digest) in record["assets"].items():
        asset = assets.get(name)
        if asset is None:
            missing.add(name)
        elif allow_incomplete and asset_matches(asset, 0, None):
            starters[name] = asset["id"]
            missing.add(name)
        elif not asset_matches(asset, size, digest):
            raise ValueError(f"资产 {name} 的上传状态、大小或 SHA-256 与本次发行记录不一致")
    if missing and not allow_incomplete:
        raise ValueError("test 缺少已验证的资产：" + "、".join(sorted(missing)))
    return missing, starters


def release_by_id(repository, release_id):
    release = json.loads(ci_release.run("gh", "api", f"repos/{repository}/releases/{release_id}"))
    if release.get("id") != release_id:
        raise ValueError("test 发行 ID 已发生变化")
    return release


def draft_assets(repository, release_id, state):
    release = release_by_id(repository, release_id)
    if not release["draft"] or read_state(repository, release) != state:
        raise ValueError("test 草稿状态已发生变化")
    if ci_release.release_by_tag(repository, TEST_TAG) is not None:
        raise RuntimeError("test 尚可公开读取，停止修改资产或 Tag")
    return asset_list(repository, release_id)


def write_release(repository, release_id, state, draft):
    route = f"repos/{repository}/releases"
    active = state["active"]
    active_sha = active["sha"] if active else None
    if release_id is not None and test_ref(repository) != active_sha:
        raise ValueError("test Tag 与待写入的发行记录不一致")
    target_sha = active_sha or state["pending"]["sha"]
    # GitHub may detach a draft when an edit omits the tag name.
    args = ["-f", "body=" + notes_with_state(repository, state),
            "-f", f"tag_name={TEST_TAG}", "-f", f"target_commitish={target_sha}",
            "-F", f"draft={str(draft).lower()}", "-F", "prerelease=true", "-f", "make_latest=false"]
    if release_id is None:
        args += ["-f", f"name={TEST_TITLE}"]
        return json.loads(ci_release.run("gh", "api", "-X", "POST", route, *args))
    return json.loads(ci_release.run("gh", "api", "-X", "PATCH", f"{route}/{release_id}", *args))


def retirement_record(state, record, assets):
    retired = dict(state["retired"])
    if record:
        check_assets(assets, record, allow_incomplete=True)
        for name in record["assets"]:
            if name in assets:
                asset = assets[name]
                retired[name] = [asset["id"], asset["size"], asset.get("digest")]
    return retired


def remove_retired(repository, retired, assets):
    present = []
    for name, (asset_id, size, digest) in retired.items():
        asset = assets.get(name)
        if asset is None:
            continue
        if asset["id"] != asset_id or not asset_matches(asset, size, digest):
            raise ValueError(f"旧资产 {name} 的 ID 或内容已变更，保留文件和草稿")
        present.append(asset_id)
    for asset_id in present:
        ci_release.run("gh", "api", "-X", "DELETE", f"repos/{repository}/releases/assets/{asset_id}")


def verify_public(repository, release_id, state):
    public = ci_release.release_by_tag(repository, TEST_TAG)
    if (not public or public["id"] != release_id or public["draft"]
            or read_state(repository, public) != state
            or test_ref(repository) != state["active"]["sha"]):
        raise RuntimeError("无法核实重新公开的 test 发行与 Tag")
    check_assets(asset_list(repository, release_id), state["active"])
    return public


def settle_draft(repository, release_id, state, promote):
    active, pending = state["active"], state["pending"]
    target, discarded = (pending, active) if promote else (active, pending)
    sha = target["sha"] if target else None
    prepared = final = None
    for attempt in range(2):
        try:
            release = release_by_id(repository, release_id)
            observed = read_state(repository, release)
            if not release["draft"]:
                if final is None or observed != final:
                    raise ValueError("test 已公开且不符合本次切换记录")
                return verify_public(repository, release_id, final)
            if observed not in (state, prepared):
                raise ValueError("test 草稿切换记录已变化")
            assets = draft_assets(repository, release_id, observed)
            if test_ref(repository) != sha:
                raise ValueError("test Tag 与待公开记录不一致")
            if prepared is None:
                retired = retirement_record(state, discarded, assets)
                if target is None:
                    # 首发被取消时没有旧版可公开，清空已登记的包并保留草稿。
                    remove_retired(repository, retired, assets)
                    if retired.keys() & draft_assets(repository, release_id, state).keys():
                        raise RuntimeError("无法确认首发占位已清理")
                    return release
                check_assets(assets, target)
                prepared = {"active": target, "pending": None, "retired": retired}
            if prepared["retired"].keys() & target["assets"].keys():
                raise ValueError("test 旧资产记录与有效版本重叠")
            if observed != prepared:
                write_release(repository, release_id, prepared, draft=True)
                assets = draft_assets(repository, release_id, prepared)
            # 先记下待公开版本，清理遭中断时可按已记录的 ID 和摘要续接。
            check_assets(assets, target)
            remove_retired(repository, prepared["retired"], assets)
            assets = draft_assets(repository, release_id, prepared)
            if prepared["retired"].keys() & assets.keys():
                raise RuntimeError("test 仍有待清理资产")
            check_assets(assets, target)
            if test_ref(repository) != sha:
                raise ValueError("test Tag 已发生变化")
            final = {**prepared, "retired": {}}
            write_release(repository, release_id, final, draft=False)
            return verify_public(repository, release_id, final)
        except (RuntimeError, subprocess.CalledProcessError):
            if attempt:
                raise
            print("test 切换未确认，重新读取发行后再试一次")


def upload_assets(repository, release, state, assets, files, ref):
    pending = state["pending"]
    missing, starters = check_assets(assets, pending, allow_incomplete=True)
    if starters:
        # 只恢复本次已登记、未被说明引用的空占位。每件资产每次至多重传一次。
        assets = draft_assets(repository, release["id"], state)
        if test_ref(repository) != ref:
            raise ValueError("test Tag 已发生变化")
        if state["active"]:
            check_assets(assets, state["active"])
        missing, starters = check_assets(assets, pending, allow_incomplete=True)
        for asset_id in starters.values():
            ci_release.run("gh", "api", "-X", "DELETE", f"repos/{repository}/releases/assets/{asset_id}")
    for name, path in files.items():
        if name not in missing:
            continue
        result = ci_release.run_quiet(
            "gh", "api", "-X", "POST",
            f'https://uploads.github.com/repos/{repository}/releases/{release["id"]}/assets?name={name}',
            "-H", "Content-Type: application/octet-stream", "-H", f"Content-Length: {path.stat().st_size}",
            "--input", str(path),
        )
        if result.returncode:
            observed = asset_list(repository, release["id"])
            remaining, _ = check_assets(observed, pending, allow_incomplete=True)
            if name in remaining:
                raise RuntimeError(f"上传 {name} 失败：" + result.stderr.strip())


def advance_test_ref(repository, previous, commit_sha):
    route = f"repos/{repository}/git/refs"
    if previous is not None and previous != commit_sha:
        comparison = json.loads(ci_release.run("gh", "api", f"repos/{repository}/compare/{previous}...{commit_sha}"))
        if comparison.get("status") != "ahead":
            raise ValueError("test Tag 只能快进到后代提交")
    if main_head(repository) != commit_sha:
        print("main 已前进，恢复先前的测试发行")
        return False
    if test_ref(repository) != previous:
        raise ValueError("test Tag 已发生变化")
    if previous is None:
        ci_release.run("gh", "api", "-X", "POST", route, "-f", f"ref=refs/tags/{TEST_TAG}",
                       "-f", f"sha={commit_sha}")
    elif previous != commit_sha:
        ci_release.run("gh", "api", "-X", "PATCH", f"{route}/tags/{TEST_TAG}",
                       "-f", f"sha={commit_sha}", "-F", "force=false")
    return True


def publish(repository, folder, backend_folder, windows_folder, run_id, attempt, build, commit_sha):
    validate_arguments(run_id, attempt, build, commit_sha)
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("无效的 GitHub 仓库名")
    folder = Path(folder)
    apk = folder / DEBUG_APK
    validate_apk(apk)
    windows, windows_digest = validate_windows(windows_folder, commit_sha)
    server, server_digest = build_backend_archive(backend_folder, folder, build, attempt)
    candidate = {"run": run_id, "build": build, "attempt": attempt, "sha": commit_sha, "windows": windows.stem}
    files = dict(zip(build_names(candidate), (windows, apk, server)))
    digests = windows_digest, ci_release.sha256_file(apk), server_digest
    candidate["assets"] = {name: [path.stat().st_size, "sha256:" + digest]
                           for (name, path), digest in zip(files.items(), digests)}

    head = main_head(repository)
    release = find_test_release(repository)
    ref = test_ref(repository)
    if release is None:
        if head != commit_sha:
            print("本次提交已非 main HEAD，跳过投递")
            return
        if ref is not None:
            raise ValueError("已有 test Tag，缺少本渠道发行记录")
        candidate["summary"] = build_summary(repository, None, commit_sha, True)
        state = {"active": None, "pending": candidate, "retired": {}}
        release = write_release(repository, None, state, draft=True)
        if read_state(repository, release) != state:
            raise ValueError("返回的 test 发行记录不符")
    state = read_state(repository, release)
    release_id = release["id"]
    active, pending = state["active"], state["pending"]
    active_sha = active["sha"] if active else None
    if ref != active_sha and (pending is None or ref != pending["sha"]):
        raise ValueError("test Tag 指向本渠道发行记录之外的提交")
    for record in (active, pending):
        if record and record["build"] == build and (record["run"] != run_id or record["sha"] != commit_sha):
            raise ValueError("test 构建号与已有 run 或提交冲突")
        if record and build_key(candidate) == build_key(record):
            candidate["summary"] = record["summary"]
            if candidate != record:
                raise ValueError("test 同一构建的资产内容与已有记录冲突")

    if release["draft"]:
        if pending is None or ref != active_sha:
            release = settle_draft(repository, release_id, state, promote=pending is not None)
        elif pending["sha"] != head or (commit_sha == head and build_key(candidate) > build_key(pending)):
            release = settle_draft(repository, release_id, state, promote=False)
        state = read_state(repository, release)
        active, pending = state["active"], state["pending"]
        ref = test_ref(repository)

    if head != commit_sha:
        print("本次提交已非 main HEAD，跳过投递")
        return
    latest = pending or active
    if build_key(candidate) < build_key(latest):
        print("已有较新的 test 构建，跳过投递")
        return
    if build_key(candidate) == build_key(latest) and pending is None:
        verify_public(repository, release_id, state)
        print("test 已是本次构建")
        return
    assets = asset_list(repository, release_id)
    if active:
        check_assets(assets, active)
    if pending != candidate:
        if any(name in assets for name in files):
            raise ValueError("test 中已有未登记的同名资产")
        candidate["summary"] = build_summary(repository, active["sha"] if active else None,
                                             commit_sha, active is None)
        state = {**state, "pending": candidate}
        try:
            write_release(repository, release_id, state, draft=True)
        except subprocess.CalledProcessError:
            observed = release_by_id(repository, release_id)
            if not observed["draft"] or read_state(repository, observed) != state:
                raise

    try:
        assets = draft_assets(repository, release_id, state)
        if test_ref(repository) != ref:
            raise ValueError("test Tag 已发生变化")
        upload_assets(repository, release, state, assets, files, ref)
        assets = draft_assets(repository, release_id, state)
        check_assets(assets, candidate)
        if active:
            check_assets(assets, active)
        moved = advance_test_ref(repository, ref, commit_sha)
    except (ValueError, RuntimeError, OSError, subprocess.CalledProcessError) as error:
        observed_ref = test_ref(repository)
        if observed_ref == commit_sha and observed_ref != ref:
            settle_draft(repository, release_id, state, promote=True)
            return
        if observed_ref == ref and active:
            try:
                settle_draft(repository, release_id, state, promote=False)
            except (ValueError, RuntimeError, subprocess.CalledProcessError) as recovery:
                raise RuntimeError(f"test 投递失败（{error}），恢复未确认：{recovery}") from error
        raise
    settle_draft(repository, release_id, state, promote=moved)


def main(argv=None):
    parser = argparse.ArgumentParser(description="发布 main push 的 Windows、Android 与 Go 测试包")
    commands = parser.add_subparsers(dest="command", required=True)
    publish_parser = commands.add_parser("publish", help="投递本次 CI 的三件测试包")
    publish_parser.add_argument("--folder", required=True)
    publish_parser.add_argument("--backend-folder", required=True)
    publish_parser.add_argument("--windows-folder", required=True)
    publish_parser.add_argument("--repository", default=DEFAULT_REPOSITORY)
    publish_parser.add_argument("--run-id", required=True, type=int)
    publish_parser.add_argument("--attempt", required=True, type=int)
    publish_parser.add_argument("--build-number", required=True, type=int)
    publish_parser.add_argument("--sha", required=True)
    args = parser.parse_args(argv)
    try:
        publish(
            args.repository, args.folder, args.backend_folder, args.windows_folder,
            args.run_id, args.attempt, args.build_number, args.sha,
        )
    except (ValueError, RuntimeError, KeyError, OSError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print("测试包投递失败：" + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
