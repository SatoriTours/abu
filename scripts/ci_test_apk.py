"""main push 的测试 APK 渠道：把 CI 已验证的 Debug 包投到固定公共预发行。

只做三件事：确认产物是本次 main 提交的 Debug 测试包、按 run 版本化资产名上传、
上传成功后更新说明里的最新下载链接。不签名、不建签名渠道、不移动已有 Tag、
不删除既有资产，也不碰正式发行（vX.Y.Z）和 commit-build 渠道。

首发用一次 gh release create <tag> <apk> ... --prerelease 完成创建、上传与发布，
不再依赖“创建后重新发现草稿”：Actions token 按 tag/列表立即读取草稿可能看不到。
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
COMMIT_SHA = re.compile(r"^[0-9a-f]{40}$")
ASSET_NAME = re.compile(
    r"^Abu-test-debug-run([1-9][0-9]*)-a([1-9][0-9]*)-[0-9a-f]{12}\.apk$"
)
BACKEND_ASSET_NAME = re.compile(
    r"^Abu-test-backend-linux-amd64-run([1-9][0-9]*)-a([1-9][0-9]*)-[0-9a-f]{12}\.tar\.gz$"
)
BACKEND_BINARY = "abu-linux-amd64"
BACKEND_SUMS = "SHA256SUMS"
MAX_BACKEND_BYTES = 512 * 1024 * 1024


def asset_name(commit_sha, run_id, attempt):
    return f"Abu-test-debug-run{run_id}-a{attempt}-{commit_sha[:12]}.apk"


def backend_asset_name(commit_sha, run_id, attempt):
    return f"Abu-test-backend-linux-amd64-run{run_id}-a{attempt}-{commit_sha[:12]}.tar.gz"


def validate_backend(folder):
    """严格校验后端产物：ELF 二进制 + 仅一行的 SHA256SUMS，且哈希一致。"""
    folder = Path(folder)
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


def build_backend_archive(folder, output_dir, commit_sha, run_id, attempt):
    """只打包 abu-linux-amd64 + SHA256SUMS；固定元数据，重试同构件字节一致。"""
    binary, sums, digest = validate_backend(folder)
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    target = output_dir / backend_asset_name(commit_sha, run_id, attempt)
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


def validate_arguments(run_id, attempt, commit_sha):
    if not COMMIT_SHA.fullmatch(commit_sha or ""):
        raise ValueError("提交 SHA 不合法：" + str(commit_sha))
    for value, label in ((run_id, "run id"), (attempt, "run attempt")):
        if not isinstance(value, int) or isinstance(value, bool) or value < 1:
            raise ValueError(label + " 必须是正整数")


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


def render_notes(repository, apk_name, backend_name, commit_sha, run_id, attempt):
    return "\n".join(
        [
            download_link(repository, apk_name, "下载最新测试 APK"),
            download_link(repository, backend_name, "下载最新测试后端（linux-amd64）"),
            "",
            "- 源码提交：`" + commit_sha + "`（main）",
            "- 构建：CI run " + str(run_id) + " 第 " + str(attempt) + " 次尝试（APK 与后端同一 run）",
            "- APK 包名 `" + DEBUG_PACKAGE + "`，桌面名称“Abu 测试版”，调试签名",
            "- 后端归档只含 `" + BACKEND_BINARY + "` 与 `" + BACKEND_SUMS + "`",
            "",
            "这是测试渠道，与正式发布（v*.*.*）和同签名的 commit-build 更新渠道分开；",
            "不提供应用内更新，也不代表正式发行。",
            "",
        ]
    )


def write_notes(folder, repository, apk_name, backend_name, commit_sha, run_id, attempt):
    path = Path(folder) / "notes-test-apk.md"
    path.write_text(
        render_notes(repository, apk_name, backend_name, commit_sha, run_id, attempt),
        encoding="utf-8",
    )
    return path


def run_key(name):
    """解出资产名里的 (run id, attempt)；APK 与后端归档共用，其他命名返回 None。"""
    for pattern in (ASSET_NAME, BACKEND_ASSET_NAME):
        match = pattern.fullmatch(name or "")
        if match is not None:
            return (int(match.group(1)), int(match.group(2)))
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
    if lines[:len(expected_links)] != expected_links:
        raise RuntimeError("说明首行不是本次资产的下载链接，暂不清理旧包")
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


def prune_older_assets(repository, assets, run_id, attempt):
    """只删本渠道命名（APK 或后端归档）、且 run/attempt 严格早于当前的旧资产。"""
    current = (run_id, attempt)
    stale = []
    for asset in assets:
        key = run_key(asset.get("name"))
        if key is None or key >= current:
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


def publish(repository, folder, backend_folder, run_id, attempt, commit_sha):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    validate_arguments(run_id, attempt, commit_sha)
    apk = folder / DEBUG_APK
    validate_apk(apk)
    if backend_folder is None:
        raise ValueError("找不到后端产物目录，拒绝投递")
    archive, backend_digest = build_backend_archive(backend_folder, folder, commit_sha, run_id, attempt)

    apk_name = asset_name(commit_sha, run_id, attempt)
    backend_name = archive.name
    apk_digest = ci_release.sha256_file(apk)

    head = main_head(repository)
    if head != commit_sha:
        print("main 已前进到 " + head + "，本次 " + commit_sha + " 不更新测试入口。")
        return None

    release = find_release(repository)
    if release is not None and not release.get("prerelease"):
        raise ValueError("同名 " + TEST_RELEASE_TAG + " 不是预发行（可能是正式发行），拒绝覆盖。")

    if release is None:
        existing = tag_ref_commit(repository)
        if existing is not None and existing != commit_sha:
            raise ValueError(
                "已存在 " + TEST_RELEASE_TAG + " Tag 但指向其它提交，不移动已有 ref。"
            )
        payload = folder / apk_name
        shutil.copyfile(apk, payload)
        notes_path = write_notes(
            folder, repository, apk_name, backend_name, commit_sha, run_id, attempt
        )
        try:
            ci_release.run(
                "gh", "release", "create", TEST_RELEASE_TAG, str(payload), str(archive),
                "--repo", repository,
                "--target", commit_sha,
                "--prerelease",
                "--latest=false",
                "--title", TEST_RELEASE_TITLE,
                "--notes-file", str(notes_path),
            )
        except subprocess.CalledProcessError as error:
            # 创建失败时只补一次查询：能看到的草稿仍可恢复，看不到就明确失败。
            release = find_release(repository)
            if release is None or not release.get("prerelease"):
                raise ValueError(
                    "创建测试预发行失败，且本 token 看不到可恢复的同名预发行，拒绝继续："
                    + str(error)
                )
            print("创建返回错误，但发现可恢复的预发行草稿，改为补传资产。")
        else:
            print("已用一次调用创建测试预发行并附带两件资产：" + apk_name + " / " + backend_name)
            return {"assets": [apk_name, backend_name], "commitSha": commit_sha,
                    "runId": run_id, "attempt": attempt}

    uploaded_apk = ci_release.upload_immutable(repository, release, folder, apk_name, apk)
    print(("已上传 " if uploaded_apk else "资产已存在且一致，未重复上传：") + apk_name)
    uploaded_backend = ci_release.upload_immutable(repository, release, folder, backend_name, archive)
    print(("已上传 " if uploaded_backend else "资产已存在且一致，未重复上传：") + backend_name)

    notes_path = write_notes(
        folder, repository, apk_name, backend_name, commit_sha, run_id, attempt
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

    # 两件资产都上传成功、说明已更新后，才复核公开入口并清理更早的同类资产。
    expected_links = [
        download_link(repository, apk_name, "下载最新测试 APK"),
        download_link(repository, backend_name, "下载最新测试后端（linux-amd64）"),
    ]
    expected_assets = [
        (apk_name, apk.stat().st_size, apk_digest),
        (backend_name, archive.stat().st_size, backend_digest),
    ]
    release, assets = verify_public_entry(
        repository, release.get("id"), expected_links, expected_assets
    )
    if main_head(repository) != commit_sha:
        print("main 已前进，保留旧测试资产，不做清理。")
    else:
        prune_older_assets(repository, assets, run_id, attempt)
    return {"assets": [apk_name, backend_name], "commitSha": commit_sha,
            "runId": run_id, "attempt": attempt}

def main(argv=None):
    parser = argparse.ArgumentParser(description="把 main push 的测试 APK 投到固定预发行")
    commands = parser.add_subparsers(dest="command", required=True)
    publish_parser = commands.add_parser("publish", help="投递本次 CI 的 Debug 测试包")
    publish_parser.add_argument("--folder", required=True)
    publish_parser.add_argument("--backend-folder", required=True)
    publish_parser.add_argument("--repository", default=DEFAULT_REPOSITORY)
    publish_parser.add_argument("--run-id", required=True, type=int)
    publish_parser.add_argument("--attempt", required=True, type=int)
    publish_parser.add_argument("--sha", required=True)
    args = parser.parse_args(argv)
    try:
        publish(args.repository, args.folder, args.backend_folder, args.run_id, args.attempt, args.sha)
    except (ValueError, RuntimeError, KeyError, json.JSONDecodeError, subprocess.CalledProcessError) as error:
        print("测试 APK 投递失败：" + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
