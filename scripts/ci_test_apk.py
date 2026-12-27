"""将同一 main push CI run 的三端测试包发布为独立预发行。"""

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
LEGACY_TEST_TAG = "android-test"
DEBUG_PACKAGE = "local.abu.debug"
DEBUG_APK = "app-debug.apk"
MIN_APK_BYTES = 1 << 20
MAX_APK_BYTES = 256 * 1024 * 1024
MAX_BACKEND_BYTES = 512 * 1024 * 1024
BACKEND_BINARY = "abu-linux-amd64"
BACKEND_SUMS = "SHA256SUMS"
TICK = chr(96)
COMMIT_SHA = re.compile(r"^[0-9a-f]{40}$")
TEST_TAG = re.compile(r"test-b([1-9][0-9]*)-r([1-9][0-9]*)")
SOURCE_LINE = re.compile(r"^-?[ ]*源码提交：" + TICK + r"([0-9a-f]{40})" + TICK)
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
        r"Abu-Desktop-v[0-9]+\.[0-9]+\.[0-9]+-Windows-x64-" + commit_sha[:12] + r"\.zip"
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


def tag_ref(repository, tag):
    result = ci_release.run_quiet("gh", "api", f"repos/{repository}/git/ref/tags/{tag}")
    if result.returncode == 0:
        return json.loads(result.stdout)["object"]
    if "HTTP 404" in result.stderr or "Not Found" in result.stderr:
        return None
    raise RuntimeError("读取 Tag ref 失败：" + result.stderr.strip())


def verify_tag(repository, tag, commit_sha):
    ref = tag_ref(repository, tag)
    if ref is None or ref.get("type") != "commit" or ref.get("sha") != commit_sha:
        raise ValueError(f"{tag} 必须是指向 {commit_sha} 的轻量 Tag，拒绝修改已有 ref")


def releases(repository):
    return ci_release.gh_api_pages(f"repos/{repository}/releases?per_page=100", "读取 Release 列表失败")


def release_from_list(candidates, tag):
    matches = [release for release in candidates if release.get("tag_name") == tag]
    if len(matches) > 1:
        raise ValueError(f"发现多个 {tag} 发行，拒绝继续")
    return matches[0] if matches else None


def previous_release(history, build, attempt):
    candidates = []
    legacy = None
    for release in history:
        if release.get("draft") is not False or release.get("prerelease") is not True:
            continue
        tag = release.get("tag_name", "")
        if tag == LEGACY_TEST_TAG:
            legacy = release
        match = TEST_TAG.fullmatch(tag)
        if match:
            key = tuple(map(int, match.groups()))
            if key < (build, attempt):
                candidates.append((key, release))
    return max(candidates, key=lambda item: item[0])[1] if candidates else legacy


def release_links(repository, tag, names):
    labels = ("Windows 桌面安装包（x64）", "Android 测试包（手机/平板 · Debug 签名）",
              "Go 服务端（Linux x86-64 · mini 用）")
    return [
        f"[{label}](https://github.com/{repository}/releases/download/{tag}/{name})"
        for label, name in zip(labels, names)
    ]


def previous_source_sha(body):
    """从公开说明里读上一次成功发布的源提交；读不到返回 None。"""
    for line in (body or "").splitlines():
        match = SOURCE_LINE.match(line.strip())
        if match is not None:
            return match.group(1)
    return None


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


def verify_release(release, tag, title, links, record, windows_note):
    body = (release.get("body") or "").splitlines()
    if (release.get("tag_name") != tag or release.get("name") != title
            or release.get("prerelease") is not True or type(release.get("draft")) is not bool
            or type(release.get("id")) is not int or release["id"] < 1
            or body[:len(links)] != links or body[-len(record):] != record
            or windows_note not in body):
        raise ValueError(f"{tag} 的发行状态或构建身份不符，拒绝修改")


def missing_assets(repository, release, expected):
    """验证整个资产列表，返回待上传名称及可清理的草稿占位 ID。"""
    missing = set(expected)
    starters = {}
    ids = set()
    for asset in ci_release.release_assets(repository, release["id"]):
        name = asset.get("name")
        if name not in missing:
            raise ValueError(f"发现额外或重复的发行资产 {name}")
        asset_id = asset.get("id")
        if type(asset_id) is not int or asset_id < 1 or asset_id in ids:
            raise ValueError(f"资产 {name} 的 ID 无效或重复")
        ids.add(asset_id)
        missing.remove(name)
        state, size, actual_digest = asset.get("state"), asset.get("size"), asset.get("digest")
        if (release["draft"] is True and state == "starter" and type(size) is int and size == 0
                and actual_digest is None):
            starters[name] = asset_id
            continue
        path, digest = expected[name]
        if state != "uploaded" or size != path.stat().st_size or actual_digest != "sha256:" + digest:
            raise ValueError(f"资产 {name} 的状态、大小或 SHA-256 与本地不一致")
    return missing | starters.keys(), starters


def publish(repository, folder, backend_folder, windows_folder, run_id, attempt, build, commit_sha):
    validate_arguments(run_id, attempt, build, commit_sha)
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("无效的 GitHub 仓库名")
    folder = Path(folder)
    apk = folder / DEBUG_APK
    validate_apk(apk)
    windows, windows_digest = validate_windows(windows_folder, commit_sha)
    server, server_digest = build_backend_archive(backend_folder, folder, build, attempt)
    apk_name = apk_asset_name(build, attempt)
    expected = {
        windows.name: (windows, windows_digest),
        apk_name: (apk, ci_release.sha256_file(apk)),
        server.name: (server, server_digest),
    }
    build_label = f"b{build}-r{attempt}"
    tag = f"test-{build_label}"
    title = f"Abu 测试版 {build_label}"
    repo_route = f"repos/{repository}"
    run_url = f"https://github.com/{repository}/actions/runs/{run_id}/attempts/{attempt}"
    commit_url = f"https://github.com/{repository}/commit/{commit_sha}"
    links = release_links(repository, tag, expected)
    record = [
        "## 构建记录",
        f"- 构建号：{code(build_label)} · [GitHub Actions run {run_id}]({run_url})",
        f"- 源码提交：{code(commit_sha)}（main） · [查看提交]({commit_url})",
    ]
    windows_note = f"- {code(windows.name)}：Windows x64 内层安装 ZIP。SHA-256：{code(windows_digest)}。"

    release = ci_release.release_by_tag(repository, tag)
    if release is None:
        history = releases(repository)
        release = release_from_list(history, tag)
    if release is None:
        if tag_ref(repository, tag) is None:
            # POST 只创建新 ref。并发创建或响应丢失时，以随后核对的 ref 为准。
            created = ci_release.run_quiet(
                "gh", "api", "-X", "POST", f"{repo_route}/git/refs",
                "-f", f"ref=refs/tags/{tag}", "-f", f"sha={commit_sha}",
            )
            if created.returncode and tag_ref(repository, tag) is None:
                raise RuntimeError("创建 Tag 失败：" + created.stderr.strip())
        verify_tag(repository, tag, commit_sha)

        previous = previous_release(history, build, attempt)
        summary = build_summary(repository, previous_source_sha((previous or {}).get("body")),
                                commit_sha, previous is None)
        notes = "\n".join([
            *links, "", "## 本次更新", *summary, "", "## 文件说明", windows_note,
            f"- {code(apk_name)}：Android 测试包（{code(DEBUG_PACKAGE)}），使用 Debug 签名，独立于正式版安装。",
            f"- {code(server.name)}：包含 {code(BACKEND_BINARY)} 与 {code(BACKEND_SUMS)}。"
            f"解包后运行 {code('sha256sum -c ' + BACKEND_SUMS)} 核对。归档不含配置和数据。",
            "- 页面上的 Source code 由 GitHub 从本次 Tag 生成。三件测试包见上方下载链接。",
            "", *record, "",
        ])
        created = ci_release.run_quiet(
            "gh", "api", "-X", "POST", f"{repo_route}/releases",
            "-f", f"tag_name={tag}", "-f", f"target_commitish={commit_sha}",
            "-f", f"name={title}", "-f", f"body={notes}",
            "-F", "draft=true", "-F", "prerelease=true", "-f", "make_latest=false",
        )
        # 使用创建回执里的 ID，避免依赖刚创建的草稿能被 Tag 或列表立即查询到。
        if created.returncode:
            release = ci_release.release_by_tag(repository, tag)
            if release is None:
                release = release_from_list(releases(repository), tag)
        else:
            release = json.loads(created.stdout)
        if release is None:
            raise RuntimeError("创建发行草稿失败：" + created.stderr.strip())

    verify_release(release, tag, title, links, record, windows_note)
    verify_tag(repository, tag, commit_sha)
    missing, starters = missing_assets(repository, release, expected)
    if release["draft"]:
        release_id = release["id"]
        if starters:
            # 502 可留下空占位。续传前按 ID 重读草稿，并在任何删除前核对完整清单。
            current = json.loads(ci_release.run("gh", "api", f"{repo_route}/releases/{release_id}"))
            verify_release(current, tag, title, links, record, windows_note)
            if current["id"] != release_id or not current["draft"] or current.get("published_at") is not None:
                raise ValueError(f"{tag} 已非本次未发布的草稿，拒绝清理占位")
            verify_tag(repository, tag, commit_sha)
            _, starters = missing_assets(repository, current, expected)
            for asset_id in starters.values():
                ci_release.run("gh", "api", "-X", "DELETE", f"{repo_route}/releases/assets/{asset_id}")
            missing, starters = missing_assets(repository, current, expected)
            if starters:
                raise ValueError(f"{tag} 仍有上传占位，停止本次续传")
        for name, (path, _) in expected.items():
            if name not in missing:
                continue
            uploaded = ci_release.run_quiet(
                "gh", "api", "-X", "POST",
                f"https://uploads.github.com/{repo_route}/releases/{release_id}/assets?name={name}",
                "-H", "Content-Type: application/octet-stream", "-H", f"Content-Length: {path.stat().st_size}",
                "--input", str(path),
            )
            if uploaded.returncode:
                pending, _ = missing_assets(repository, release, expected)
                if name in pending:
                    raise RuntimeError(f"上传 {name} 失败：" + uploaded.stderr.strip())
        pending, _ = missing_assets(repository, release, expected)
        if pending:
            raise ValueError(f"{tag} 缺少发行资产，保留草稿")
        verify_tag(repository, tag, commit_sha)
        published = ci_release.run_quiet(
            "gh", "api", "-X", "PATCH", f"{repo_route}/releases/{release_id}",
            "-F", "draft=false", "-f", "make_latest=false",
        )
        public = ci_release.release_by_tag(repository, tag)
        if public is None or public.get("id") != release_id:
            raise RuntimeError(f"未核实 {tag} 的公开发行：" + published.stderr.strip())
        release = public
        verify_release(release, tag, title, links, record, windows_note)
        verify_tag(repository, tag, commit_sha)
        missing, _ = missing_assets(repository, release, expected)

    if release["draft"] or missing:
        raise ValueError(f"{tag} 的公开发行未包含全部三件资产")
    print(f"已核实 {tag} → {commit_sha}：" + " / ".join(expected))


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
