"""main push 的测试 APK 渠道：把 CI 已验证的 Debug 包投到固定公共预发行。

只做三件事：确认产物是本次 main 提交的 Debug 测试包、按 run 版本化资产名上传、
上传成功后更新说明里的最新下载链接。不签名、不建签名渠道、不移动已有 Tag、
不删除既有资产，也不碰正式发行（vX.Y.Z）和 commit-build 渠道。

首发用一次 gh release create <tag> <apk> ... --prerelease 完成创建、上传与发布，
不再依赖“创建后重新发现草稿”：Actions token 按 tag/列表立即读取草稿可能看不到。
"""

import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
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
ASSET_NAME = re.compile(r"^Abu-test-debug-run[1-9][0-9]*-a[1-9][0-9]*-[0-9a-f]{7,40}\.apk$")


def asset_name(commit_sha, run_id, attempt):
    return f"Abu-test-debug-run{run_id}-a{attempt}-{commit_sha[:12]}.apk"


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


def render_notes(repository, name, commit_sha, run_id, attempt):
    link = "https://github.com/" + repository + "/releases/download/" + TEST_RELEASE_TAG + "/" + name
    return "\n".join(
        [
            "[下载最新测试 APK](" + link + ")",
            "",
            "- 源码提交：`" + commit_sha + "`（main）",
            "- 构建：CI run " + str(run_id) + " 第 " + str(attempt) + " 次尝试",
            "- 包名 `" + DEBUG_PACKAGE + "`，桌面名称“Abu 测试版”，调试签名",
            "",
            "这是测试渠道，与正式发布（v*.*.*）和同签名的 commit-build 更新渠道分开；",
            "不提供应用内更新，也不代表正式发行。",
            "",
        ]
    )


def write_notes(folder, repository, name, commit_sha, run_id, attempt):
    path = Path(folder) / "notes-test-apk.md"
    path.write_text(render_notes(repository, name, commit_sha, run_id, attempt), encoding="utf-8")
    return path


def publish(repository, folder, run_id, attempt, commit_sha):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    validate_arguments(run_id, attempt, commit_sha)
    apk = folder / DEBUG_APK
    validate_apk(apk)

    head = main_head(repository)
    if head != commit_sha:
        print("main 已前进到 " + head + "，本次 " + commit_sha + " 不更新测试入口。")
        return None

    name = asset_name(commit_sha, run_id, attempt)
    release = find_release(repository)
    if release is not None and not release.get("prerelease"):
        raise ValueError("同名 " + TEST_RELEASE_TAG + " 不是预发行（可能是正式发行），拒绝覆盖。")

    if release is None:
        existing = tag_ref_commit(repository)
        if existing is not None and existing != commit_sha:
            raise ValueError(
                "已存在 " + TEST_RELEASE_TAG + " Tag 但指向其它提交，不移动已有 ref。"
            )
        payload = folder / name
        shutil.copyfile(apk, payload)
        notes_path = write_notes(folder, repository, name, commit_sha, run_id, attempt)
        try:
            ci_release.run(
                "gh", "release", "create", TEST_RELEASE_TAG, str(payload),
                "--repo", repository,
                "--target", commit_sha,
                "--prerelease",
                "--latest=false",
                "--title", TEST_RELEASE_TITLE,
                "--notes-file", str(notes_path),
            )
        except subprocess.CalledProcessError as error:
            # 创建失败时只补一次查询：能看到的草稿仍可恢复，看不到就明确失败，不假装成功。
            release = find_release(repository)
            if release is None or not release.get("prerelease"):
                raise ValueError(
                    "创建测试预发行失败，且本 token 看不到可恢复的同名预发行，拒绝继续：" + str(error)
                )
            print("创建返回错误，但发现可恢复的预发行草稿，改为补传资产。")
        else:
            print("已用一次调用创建测试预发行并附带资产：" + name)
            return {"asset": name, "commitSha": commit_sha, "runId": run_id, "attempt": attempt}

    uploaded = ci_release.upload_immutable(repository, release, folder, name, apk)
    notes_path = write_notes(folder, repository, name, commit_sha, run_id, attempt)
    ci_release.run(
        "gh", "release", "edit", TEST_RELEASE_TAG,
        "--repo", repository,
        "--draft=false",
        "--prerelease",
        "--latest=false",
        "--title", TEST_RELEASE_TITLE,
        "--notes-file", str(notes_path),
    )
    print(("已上传 " if uploaded else "资产已存在且一致，未重复上传：") + name)
    return {"asset": name, "commitSha": commit_sha, "runId": run_id, "attempt": attempt}


def main(argv=None):
    parser = argparse.ArgumentParser(description="把 main push 的测试 APK 投到固定预发行")
    commands = parser.add_subparsers(dest="command", required=True)
    publish_parser = commands.add_parser("publish", help="投递本次 CI 的 Debug 测试包")
    publish_parser.add_argument("--folder", required=True)
    publish_parser.add_argument("--repository", default=DEFAULT_REPOSITORY)
    publish_parser.add_argument("--run-id", required=True, type=int)
    publish_parser.add_argument("--attempt", required=True, type=int)
    publish_parser.add_argument("--sha", required=True)
    args = parser.parse_args(argv)
    try:
        publish(args.repository, args.folder, args.run_id, args.attempt, args.sha)
    except (ValueError, RuntimeError, KeyError, json.JSONDecodeError, subprocess.CalledProcessError) as error:
        print("测试 APK 投递失败：" + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
