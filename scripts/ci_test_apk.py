"""main push 的测试渠道：把同一 CI 的 Debug APK 与 Go 服务端归档一起投到固定公共预发行。

文件名只带构建号与尝试次数：Abu-Android-Test-b<run>-r<attempt>.apk 与
Abu-Server-Linux-x86_64-Test-b<run>-r<attempt>.tar.gz；长 SHA、run id 与更新摘要写在说明里。
不签名、不建渠道、不移动已有 Tag、不碰正式发行和 commit-build。
"""

import argparse
import gzip
import io
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import zipfile

import ci_release

DEFAULT_REPOSITORY = ci_release.DEFAULT_REPOSITORY
TEST_RELEASE_TAG = "android-test"
TEST_RELEASE_TITLE = "Abu 测试版"
DEBUG_PACKAGE = "local.abu.debug"
DEBUG_APK = "app-debug.apk"
MIN_APK_BYTES = 1 << 20
MAX_APK_BYTES = 256 * 1024 * 1024
MAX_BACKEND_BYTES = 512 * 1024 * 1024
BACKEND_BINARY = "abu-linux-amd64"
BACKEND_SUMS = "SHA256SUMS"
TICK = chr(96)
COMMIT_SHA = re.compile(r"^[0-9a-f]{40}$")
APK_ASSET = re.compile(r"^Abu-Android-Test-b([1-9][0-9]*)-r([1-9][0-9]*)\.apk$")
SERVER_ASSET = re.compile(
    r"^Abu-Server-Linux-x86_64-Test-b([1-9][0-9]*)-r([1-9][0-9]*)\.tar\.gz$"
)
LEGACY_APK_ASSET = re.compile(
    r"^Abu-test-debug-run([1-9][0-9]*)-a([1-9][0-9]*)-[0-9a-f]{12}\.apk$"
)
LEGACY_SERVER_ASSET = re.compile(
    r"^Abu-test-backend-linux-amd64-run([1-9][0-9]*)-a([1-9][0-9]*)-[0-9a-f]{12}\.tar\.gz$"
)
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


def main_head(repository):
    result = ci_release.run_quiet("gh", "api", "repos/" + repository + "/commits/main")
    if result.returncode != 0:
        raise RuntimeError("读取 main HEAD 失败：" + result.stderr.strip())
    return json.loads(result.stdout)["sha"]


def find_release(repository, tag=TEST_RELEASE_TAG):
    """先走 Tag 路由（只返回已发布发行），再翻列表，兼容可见的草稿。"""
    release = ci_release.release_by_tag(repository, tag)
    if release is not None:
        return release
    for candidate in ci_release.gh_api_pages(
        "repos/" + repository + "/releases?per_page=100", "读取 Release 列表失败"
    ):
        if candidate.get("tag_name") == tag:
            return candidate
    return None


def tag_ref_commit(repository, tag=TEST_RELEASE_TAG):
    """返回 Tag 指向的提交；没有 Tag 返回 None。只读，绝不动 ref。"""
    result = ci_release.run_quiet("gh", "api", "repos/" + repository + "/git/ref/tags/" + tag)
    if result.returncode != 0:
        if "HTTP 404" in result.stderr or "Not Found" in result.stderr:
            return None
        raise RuntimeError("读取 Tag ref 失败：" + result.stderr.strip())
    target = json.loads(result.stdout).get("object") or {}
    if target.get("type") != "tag":
        return target.get("sha")
    nested = ci_release.run_quiet("gh", "api", "repos/" + repository + "/git/tags/" + str(target.get("sha")))
    if nested.returncode != 0:
        raise RuntimeError("解析 annotated Tag 失败：" + nested.stderr.strip())
    return (json.loads(nested.stdout).get("object") or {}).get("sha")


def download_link(repository, name, label):
    url = "https://github.com/" + repository + "/releases/download/" + TEST_RELEASE_TAG + "/" + name
    return "[" + label + "](" + url + ")"


def release_links(repository, apk_name, server_name):
    return [
        download_link(repository, apk_name, "Android 测试包（手机/平板 · Debug 签名）"),
        download_link(repository, server_name, "Go 服务端（Linux x86-64 · mini 用）"),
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
    groups = {"android": False, "backend": False, "build": False, "docs": False, "other": False}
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
        if not groups["android"] and not groups["backend"] and not truncated:
            detail = []
            if groups["build"]:
                detail.append("构建/测试")
            if groups["docs"]:
                detail.append("文档")
            if groups["other"]:
                detail.append("其他文件")
            suffix = "（" + "、".join(detail) + "）" if detail else ""
            lines.append("- 本次未改 Android 应用与 Go 服务端的功能代码" + suffix + "。")
        elif not groups["android"] and not groups["backend"] and truncated:
            lines.append("- 已知改动里没有 Android 应用或 Go 服务端，但清单被截断，请以完整比较为准。")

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


def render_notes(repository, run_id, attempt, build, commit_sha, apk_name, server_name, summary):
    run_url = "https://github.com/" + repository + "/actions/runs/" + str(run_id)
    commit_url = "https://github.com/" + repository + "/commit/" + commit_sha
    lines = release_links(repository, apk_name, server_name)
    lines += [
        "",
        "## 本次更新",
    ]
    lines += summary or ["- 没有可展示的变更摘要。"]
    lines += [
        "",
        "## 文件说明",
        "- " + code(apk_name) + "：安装到 Android 手机/平板。这是 Debug 签名的测试包（包名 "
        + code(DEBUG_PACKAGE) + "），与正式版签名不同，不能直接覆盖正式版安装，也不提供应用内更新。",
        "- " + code(server_name) + "：Go 服务端归档，内含 "
        + code(BACKEND_BINARY) + " 与 " + code(BACKEND_SUMS) + "；解包后先 "
        + code("sha256sum -c " + BACKEND_SUMS) + "，再 " + code("chmod +x " + BACKEND_BINARY) + " 运行。",
        "- 归档只有二进制与校验清单，不含配置、数据或凭据，也不会自动部署到 linux / mini。",
        "- 页面上的“Source code (zip/tar.gz)”由 GitHub 自动生成，是源码快照，不是安装包；"
        "固定 Tag " + code(TEST_RELEASE_TAG) + " 指向首次创建时的提交，不等于本页最新构建，"
        "最新构建以下方“构建记录”为准。",
        "",
        "## 构建记录",
        "- 构建号：" + code("b" + str(build)) + "（第 " + str(attempt) + " 次尝试），GitHub Actions run ["
        + str(run_id) + "](" + run_url + ")",
        "- 源码提交：" + code(commit_sha) + "（main） · [查看提交](" + commit_url + ")",
    ]
    return "\n".join(lines) + "\n"


def write_notes(folder, repository, run_id, attempt, build, commit_sha, apk_name, server_name, summary):
    path = Path(folder) / "notes-test-apk.md"
    path.write_text(
        render_notes(repository, run_id, attempt, build, commit_sha, apk_name, server_name, summary),
        encoding="utf-8",
    )
    return path


def run_key(name):
    """返回 (kind, key)；两类新旧命名共用，其他命名返回 None。"""
    for pattern, kind in (
        (APK_ASSET, "apk"),
        (SERVER_ASSET, "server"),
        (LEGACY_APK_ASSET, "legacy-apk"),
        (LEGACY_SERVER_ASSET, "legacy-server"),
    ):
        match = pattern.fullmatch(name or "")
        if match is not None:
            return kind, (int(match.group(1)), int(match.group(2)))
    return None


def verify_public_entry(repository, expected_release_id, expected_links, expected_assets):
    """删旧资产前按线上契约复核公开入口，并返回这次已核对的资产列表。

    expected_links 是说明顶部按顺序的链接行；expected_assets 是 (name, size, digest)。
    """
    release = ci_release.release_by_tag(repository, TEST_RELEASE_TAG)
    if release is None:
        raise RuntimeError("公开的 " + TEST_RELEASE_TAG + " 预发行读不到，暂不清理旧包")
    if str(release.get("id")) != str(expected_release_id):
        raise RuntimeError("公开入口的发行 id 不是本次上传的 " + str(expected_release_id) + "，暂不清理旧包")
    if release.get("draft") is not False or release.get("prerelease") is not True:
        raise RuntimeError("公开入口的 draft/prerelease 字段缺失或不符，暂不清理旧包")
    lines = (release.get("body") or "").splitlines()
    if lines[: len(expected_links)] != expected_links:
        raise RuntimeError("说明顶部不是本次两件资产的下载链接，暂不清理旧包")
    assets = ci_release.release_assets(repository, release["id"])
    for name, size, digest in expected_assets:
        matches = [asset for asset in assets if asset.get("name") == name]
        if len(matches) != 1:
            raise RuntimeError("同名资产 " + name + " 出现 " + str(len(matches)) + " 次，暂不清理旧包")
        asset = matches[0]
        if asset.get("state") != "uploaded":
            raise RuntimeError("资产 " + name + " 状态是 " + str(asset.get("state")) + "，暂不清理旧包")
        if asset.get("size") is None or int(asset["size"]) != int(size):
            raise RuntimeError("资产 " + name + " 大小与本地不一致，暂不清理旧包")
        if asset.get("digest") != "sha256:" + digest:
            raise RuntimeError("资产 " + name + " 的 GitHub 摘要与本地不一致，暂不清理旧包")
    return release, assets


def prune_older_assets(repository, assets, run_id, attempt, build):
    """只删严格更早、命名可识别的同类旧资产；未知与其他格式不误删。"""
    current = {
        "apk": (build, attempt),
        "server": (build, attempt),
        "legacy-apk": (run_id, attempt),
        "legacy-server": (run_id, attempt),
    }
    stale = []
    for asset in assets:
        parsed = run_key(asset.get("name"))
        if parsed is None:
            continue
        kind, key = parsed
        if key >= current[kind]:
            continue
        stale.append(asset)
    failures = []
    for asset in stale:
        deleted = ci_release.run_quiet(
            "gh", "api", "-X", "DELETE",
            "repos/" + repository + "/releases/assets/" + str(asset["id"]),
        )
        if deleted.returncode != 0:
            failures.append((str(asset.get("name")), deleted.stderr.strip()))
            continue
        print("已删除旧测试资产 " + str(asset.get("name")))
    if failures:
        raise RuntimeError(
            "清理旧测试包失败，其余旧资产保留待重试："
            + "; ".join(name + " -> " + error for name, error in failures)
        )


def publish(repository, folder, backend_folder, run_id, attempt, build, commit_sha):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    validate_arguments(run_id, attempt, build, commit_sha)
    apk = folder / DEBUG_APK
    validate_apk(apk)
    if backend_folder is None:
        raise ValueError("找不到后端产物目录，拒绝投递")
    server_archive, server_digest = build_backend_archive(backend_folder, folder, build, attempt)

    apk_name = apk_asset_name(build, attempt)
    server_name = server_archive.name
    apk_digest = ci_release.sha256_file(apk)

    head = main_head(repository)
    if head != commit_sha:
        print("main 已前进到 " + head + "，本次 " + commit_sha + " 不更新测试入口。")
        return None

    release = find_release(repository)
    if release is not None and not release.get("prerelease"):
        raise ValueError("同名 " + TEST_RELEASE_TAG + " 不是预发行（可能是正式发行），拒绝覆盖。")

    # Job 排队按就绪时间而非提交顺序；同一 SHA 的旧 run 重试也会通过 main_head。
    # 只比较已公开的首行链接，不能用可能仅上传一半的资产列表判断。
    body = (release or {}).get("body") or ""
    first_asset = body.partition("\n")[0].strip().rsplit("/", 1)[-1].removesuffix(")")
    published = run_key(first_asset)
    if published and published[0] == "apk" and published[1] > (build, attempt):
        print("测试入口已指向较新构建，跳过本次投递。")
        return None

    previous_sha = previous_source_sha(body)
    summary = build_summary(repository, previous_sha, commit_sha, release is None)

    if release is None:
        existing = tag_ref_commit(repository)
        if existing is not None and existing != commit_sha:
            raise ValueError("已存在 " + TEST_RELEASE_TAG + " Tag 但指向其它提交，不移动已有 ref。")
        payload = folder / apk_name
        shutil.copyfile(apk, payload)
        notes_path = write_notes(
            folder, repository, run_id, attempt, build, commit_sha, apk_name, server_name, summary
        )
        try:
            ci_release.run(
                "gh", "release", "create", TEST_RELEASE_TAG, str(payload), str(server_archive),
                "--repo", repository,
                "--target", commit_sha,
                "--prerelease",
                "--latest=false",
                "--title", TEST_RELEASE_TITLE,
                "--notes-file", str(notes_path),
            )
        except subprocess.CalledProcessError as error:
            release = find_release(repository)
            if release is None or not release.get("prerelease"):
                raise ValueError(
                    "创建测试预发行失败，且本 token 看不到可恢复的同名预发行，拒绝继续：" + str(error)
                )
            print("创建返回错误，但发现可恢复的预发行草稿，改为补传资产。")
        else:
            print("已用一次调用创建测试预发行并附带两件资产：" + apk_name + " / " + server_name)
            return {"assets": [apk_name, server_name], "commitSha": commit_sha,
                    "runId": run_id, "attempt": attempt, "build": build}

    uploaded_apk = ci_release.upload_immutable(repository, release, folder, apk_name, apk)
    print(("已上传 " if uploaded_apk else "资产已存在且一致，未重复上传：") + apk_name)
    uploaded_server = ci_release.upload_immutable(repository, release, folder, server_name, server_archive)
    print(("已上传 " if uploaded_server else "资产已存在且一致，未重复上传：") + server_name)

    notes_path = write_notes(
        folder, repository, run_id, attempt, build, commit_sha, apk_name, server_name, summary
    )
    ci_release.run(
        "gh", "release", "edit", TEST_RELEASE_TAG,
        "--repo", repository,
        "--draft=false",
        "--prerelease",
        "--latest=false",
        "--title", TEST_RELEASE_TITLE,
        "--notes-file", str(notes_path),
    )

    expected_links = release_links(repository, apk_name, server_name)
    expected_assets = [
        (apk_name, apk.stat().st_size, apk_digest),
        (server_name, server_archive.stat().st_size, server_digest),
    ]
    release, assets = verify_public_entry(
        repository, release.get("id"), expected_links, expected_assets
    )
    if main_head(repository) != commit_sha:
        print("main 已前进，保留旧测试资产，不做清理。")
    else:
        prune_older_assets(repository, assets, run_id, attempt, build)
    return {"assets": [apk_name, server_name], "commitSha": commit_sha,
            "runId": run_id, "attempt": attempt, "build": build}


def main(argv=None):
    parser = argparse.ArgumentParser(description="把 main push 的测试 APK 与 Go 服务端投到固定预发行")
    commands = parser.add_subparsers(dest="command", required=True)
    publish_parser = commands.add_parser("publish", help="投递本次 CI 的 APK 与后端归档")
    publish_parser.add_argument("--folder", required=True)
    publish_parser.add_argument("--backend-folder", required=True)
    publish_parser.add_argument("--repository", default=DEFAULT_REPOSITORY)
    publish_parser.add_argument("--run-id", required=True, type=int)
    publish_parser.add_argument("--attempt", required=True, type=int)
    publish_parser.add_argument("--build-number", required=True, type=int)
    publish_parser.add_argument("--sha", required=True)
    args = parser.parse_args(argv)
    try:
        publish(
            args.repository, args.folder, args.backend_folder,
            args.run_id, args.attempt, args.build_number, args.sha,
        )
    except (ValueError, RuntimeError, KeyError, json.JSONDecodeError, subprocess.CalledProcessError) as error:
        print("测试包投递失败：" + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
