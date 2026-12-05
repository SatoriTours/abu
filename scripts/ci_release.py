"""Abu 安卓更新渠道：版本分配、APK 契约校验与 Release 发布。

正式发布（vX.Y.Z Tag）与提交构建（main push）共用这一份实现，签名和发布步骤不复制。
APK 与元数据只从固定仓库指定 Release 的预期资产名获取，不接受任意 URL。
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

SCHEMA = 1
PACKAGE_NAME = "local.abu"
DEFAULT_REPOSITORY = "SatoriTours/abu"
# 固定发布证书指纹（小写、无冒号）。应用内更新器内嵌同一值，测试会核对两处一致。
CERT_SHA256 = "b659514d7810a3473c909e815d11db769a0a2068c6e408538c9222432af93fe6"
COMMIT_BUILD_TAG = "commit-build"
CHANNELS = ("stable", "commit")
MAX_VERSION_CODE = 2_100_000_000
MAX_APK_BYTES = 256 * 1024 * 1024
GRADLE_FILE = Path("android/app/build.gradle.kts")

BASE_VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")
COMMIT_VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+-commit\.[0-9]+$")
COMMIT_SHA = re.compile(r"^[0-9a-f]{40}$")
SHA256 = re.compile(r"^[0-9a-f]{64}$")
TAG = re.compile(r"^v[0-9]+\.[0-9]+\.[0-9]+$")
COMMIT_METADATA_ASSET = re.compile(r"^update-([0-9]+)\.json$")
COMMIT_APK_ASSET = re.compile(r"^Abu-commit-([0-9]+)\.apk$")
MANIFEST_FIELDS = (
    "schema", "channel", "versionCode", "versionName", "commitSha",
    "packageName", "apkName", "size", "sha256",
)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def version_code(commit_count, channel):
    """main first-parent 提交序号 ×2；同一提交的正式版再加 1。

    测试版（×2）总是小于下一提交的测试版（+2），正式版（+1）高于同提交测试版，
    因此同一条 main 历史里 versionCode 严格递增，不会出现降级。
    """
    if channel not in CHANNELS:
        raise ValueError("channel 只能是 stable 或 commit")
    if not isinstance(commit_count, int) or isinstance(commit_count, bool) or commit_count < 1:
        raise ValueError("main first-parent 提交序号必须是正整数")
    code = commit_count * 2 + (1 if channel == "stable" else 0)
    if code > MAX_VERSION_CODE:
        raise ValueError(f"versionCode {code} 超出 Android 上限 {MAX_VERSION_CODE}")
    return code


def base_version_of(declared):
    """Gradle 的 versionName 允许保留本地开发用的 -dev 后缀，取其中的发布基线。"""
    value = (declared or "").strip()
    if value.endswith("-dev"):
        value = value[: -len("-dev")]
    if not BASE_VERSION.fullmatch(value):
        raise ValueError(f"Gradle versionName {declared!r} 不是可发布的 MAJOR.MINOR.PATCH")
    return value


def version_name(base_version, channel, code):
    if channel == "stable":
        return base_version
    return f"{base_version}-commit.{code}"


def metadata_asset_name(channel, version_code):
    """发布用的元数据资产名：正式版固定 update.json，测试版每版唯一，绝不覆盖已被引用的文件。"""
    if channel == "stable":
        return "update.json"
    if channel == "commit":
        return "update-" + str(int(version_code)) + ".json"
    raise ValueError("未知渠道 " + str(channel))


def apk_name(channel, name, code):
    if channel == "stable":
        return f"Abu-v{name}.apk"
    return f"Abu-commit-{code}.apk"


def release_tag(channel, name):
    return f"v{name}" if channel == "stable" else COMMIT_BUILD_TAG


def build_info(base_version, commit_count, channel, commit_sha):
    if channel not in CHANNELS:
        raise ValueError("channel 只能是 stable 或 commit")
    if not BASE_VERSION.fullmatch(base_version or ""):
        raise ValueError(f"发布基线 {base_version!r} 不是 MAJOR.MINOR.PATCH")
    if not COMMIT_SHA.fullmatch(commit_sha or ""):
        raise ValueError("commitSha 必须是 40 位小写十六进制")
    code = version_code(commit_count, channel)
    name = version_name(base_version, channel, code)
    return {
        "channel": channel,
        "versionCode": code,
        "versionName": name,
        "commitSha": commit_sha,
        "packageName": PACKAGE_NAME,
        "apkName": apk_name(channel, name, code),
    }


def update_manifest(info, apk):
    """生成应用内更新器读取的 update.json；字段固定，客户端按同一份 schema 校验。"""
    validate_info(info)
    path = Path(apk)
    size = path.stat().st_size
    if not 0 < size <= MAX_APK_BYTES:
        raise ValueError(f"APK 大小 {size} 不合理")
    manifest = {"schema": SCHEMA}
    for field in ("channel", "versionCode", "versionName", "commitSha", "packageName", "apkName"):
        manifest[field] = info[field]
    manifest["size"] = size
    manifest["sha256"] = sha256_file(path)
    validate_manifest(manifest)
    return manifest


def validate_info(info):
    if not isinstance(info, dict):
        raise ValueError("构建信息必须是对象")
    missing = [field for field in MANIFEST_FIELDS if field not in info and field not in ("schema", "size", "sha256")]
    if missing:
        raise ValueError(f"构建信息缺少字段：{', '.join(missing)}")
    channel = info["channel"]
    if channel not in CHANNELS:
        raise ValueError(f"未知渠道 {channel!r}")
    code = info["versionCode"]
    if not isinstance(code, int) or isinstance(code, bool) or not 1 <= code <= MAX_VERSION_CODE:
        raise ValueError(f"versionCode {code!r} 非法")
    name = info["versionName"]
    expected = COMMIT_VERSION if channel == "commit" else BASE_VERSION
    if not isinstance(name, str) or not expected.fullmatch(name):
        raise ValueError(f"versionName {name!r} 与渠道 {channel} 不符")
    if channel == "commit" and not name.endswith(f".{code}"):
        raise ValueError("测试版 versionName 必须带上 versionCode")
    if info["packageName"] != PACKAGE_NAME:
        raise ValueError("packageName 必须是 " + PACKAGE_NAME)
    if info["apkName"] != apk_name(channel, name, code):
        raise ValueError(f"apkName {info['apkName']!r} 与渠道/版本不符")
    if not COMMIT_SHA.fullmatch(info["commitSha"] or ""):
        raise ValueError("commitSha 必须是 40 位小写十六进制")


def validate_manifest(manifest):
    if not isinstance(manifest, dict):
        raise ValueError("update.json 必须是对象")
    if set(manifest) != set(MANIFEST_FIELDS):
        extra = sorted(set(manifest) - set(MANIFEST_FIELDS))
        missing = sorted(set(MANIFEST_FIELDS) - set(manifest))
        raise ValueError(f"update.json 字段不一致：多出 {extra}，缺少 {missing}")
    if manifest["schema"] != SCHEMA or isinstance(manifest["schema"], bool):
        raise ValueError(f"update.json schema 必须是 {SCHEMA}")
    validate_info(manifest)
    size = manifest["size"]
    if not isinstance(size, int) or isinstance(size, bool) or not 0 < size <= MAX_APK_BYTES:
        raise ValueError(f"update.json size {size!r} 不合理")
    if not isinstance(manifest["sha256"], str) or not SHA256.fullmatch(manifest["sha256"]):
        raise ValueError("update.json sha256 必须是 64 位小写十六进制")


def stable_notes(info, repository):
    return "\n".join([
        f"Abu {info['versionName']} 安卓正式签名包（包名 {PACKAGE_NAME}）。",
        "",
        f"- APK：{info['apkName']}",
        f"- 版本号：versionCode {info['versionCode']}",
        f"- 签名证书 SHA-256：{CERT_SHA256}",
        f"- 提交：{info['commitSha']}",
        "",
        "测试包包名为 local.abu.debug、名称为“Abu 测试版”，可与正式包同时安装。",
    ]) + "\n"


def commit_notes(info, repository):
    tag = release_tag(info["channel"], info["versionName"])
    return "\n".join([
        f"[下载最新 APK](https://github.com/{repository}/releases/download/{tag}/{info['apkName']})",
        "",
        f"- 版本：{info['versionName']}（versionCode {info['versionCode']}）",
        f"- 提交：{info['commitSha']}",
        f"- 签名证书 SHA-256：{CERT_SHA256}",
        "",
        "本页面持续替换为最新提交构建，不保留历史版本；正式版请使用 vX.Y.Z 发行。",
    ]) + "\n"


def package_apk(info, apk, folder, repository=DEFAULT_REPOSITORY):
    """把已校验的 APK 与 update.json 放入发布目录。"""
    validate_info(info)
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    target = folder / info["apkName"]
    target.write_bytes(Path(apk).read_bytes())
    manifest = update_manifest(info, target)
    (folder / "update.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
    text = stable_notes(info, repository) if info["channel"] == "stable" else commit_notes(info, repository)
    (folder / "notes.md").write_text(text)
    emit_outputs({**info, "sha256": manifest["sha256"], "size": manifest["size"]})
    return manifest


def emit_outputs(values):
    path = os.environ.get("GITHUB_OUTPUT")
    if not path:
        return
    with open(path, "a", encoding="utf-8") as stream:
        for key, value in values.items():
            stream.write(f"{key}={value}\n")


def run(*args):
    return subprocess.check_output(list(args), text=True).strip()


def run_quiet(*args):
    return subprocess.run(list(args), capture_output=True, text=True)


def private_apk_name(name):
    """资产名必须是本脚本生成的形态，且不能带路径分隔符。"""
    if not isinstance(name, str) or "/" in name or "\\" in name or name in ("", ".", ".."):
        raise ValueError(f"APK 资产名 {name!r} 不安全")
    if not re.fullmatch(r"Abu-(v[0-9]+\.[0-9]+\.[0-9]+|commit-[0-9]+)\.apk", name):
        raise ValueError(f"APK 资产名 {name!r} 不是本渠道生成的名称")
    return name


def gh_api_pages(route, error_message="读取 GitHub API 失败"):
    """统一用 --paginate --slurp：多页时 gh 会输出一个页数组，再显式摊平，避免逐页拼接造成 Extra data。"""
    result = run_quiet("gh", "api", "--paginate", "--slurp", route)
    if result.returncode != 0:
        raise RuntimeError(error_message + "：" + result.stderr.strip())
    try:
        pages = json.loads(result.stdout or "[]")
    except json.JSONDecodeError as error:
        raise RuntimeError(error_message + "：返回不是合法 JSON（" + str(error) + "）")
    items = []
    for page in pages if isinstance(pages, list) else [pages]:
        if isinstance(page, list):
            items.extend(page)
        else:
            items.append(page)
    return items


def release_assets(repository, release_id):
    return gh_api_pages("repos/" + repository + "/releases/" + str(release_id) + "/assets?per_page=100",
                        "读取 Release 资产失败")


def find_asset(assets, name):
    for asset in assets:
        if asset.get("name") == name:
            return asset
    return None


def commit_pairs(assets):
    """只有同名 code 的 APK 与 update-<code>.json 同时存在，才算一个可用版本。"""
    metadata, apk = set(), set()
    for asset in assets:
        name = asset.get("name") or ""
        meta_match = COMMIT_METADATA_ASSET.fullmatch(name)
        if meta_match:
            metadata.add(int(meta_match.group(1)))
            continue
        apk_match = COMMIT_APK_ASSET.fullmatch(name)
        if apk_match:
            apk.add(int(apk_match.group(1)))
    return sorted(metadata & apk)


def download_asset(repository, tag, name, folder):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    target = folder / ("downloaded-" + name)
    target.unlink(missing_ok=True)
    result = run_quiet("gh", "release", "download", tag, "--repo", repository,
                       "--pattern", name, "--output", str(target), "--clobber")
    if result.returncode != 0 or not target.is_file():
        raise RuntimeError("无法下载已有资产 " + name + "：" + result.stderr.strip())
    return target


def verify_asset_identical(repository, tag, name, expected, folder):
    """重试时核对既有资产与本次构建是否完全一致；不同就拒绝，绝不覆盖。"""
    actual = download_asset(repository, tag, name, folder)
    if actual.stat().st_size != Path(expected).stat().st_size or sha256_file(actual) != sha256_file(expected):
        raise ValueError("已有资产 " + name + " 与本次构建内容不同，拒绝覆盖")


def upload_immutable(repository, release, folder, asset_name, source):
    """上传不可变资产：同名已存在只核对内容，不用 --clobber 覆盖。"""
    source = Path(source)
    target = Path(folder) / asset_name
    if target != source:
        target.write_bytes(source.read_bytes())
    existing = find_asset(release_assets(repository, release["id"]), asset_name)
    if existing is not None:
        verify_asset_identical(repository, release["tag_name"], asset_name, target, Path(folder) / "_verify")
        print("资产 " + asset_name + " 已存在且内容一致，跳过上传。")
        return False
    run("gh", "release", "upload", release["tag_name"], "--repo", repository, str(target))
    return True


def release_by_tag(repository, tag):
    result = run_quiet("gh", "api", f"repos/{repository}/releases/tags/{tag}")
    if result.returncode == 0:
        return json.loads(result.stdout)
    if "HTTP 404" in result.stderr or "Not Found" in result.stderr:
        return None
    raise RuntimeError(f"读取 Release {tag} 失败：{result.stderr.strip()}")


def find_rolling_release(repository):
    """滚动渠道的发行可能还是草稿：Tag 路由只返回已发布发行，草稿只能从发行列表里找。

    GitHub 文档：Get a release by tag name 返回的是 published release；List releases 对有
    push 权限的调用方会包含草稿。首发中断留下的草稿必须走列表，不能重复创建。
    """
    release = release_by_tag(repository, COMMIT_BUILD_TAG)
    if release is not None:
        return release
    for candidate in gh_api_pages("repos/" + repository + "/releases?per_page=100",
                                  "读取 Release 列表失败，无法定位滚动测试发行"):
        if candidate.get("tag_name") == COMMIT_BUILD_TAG:
            return candidate
    return None


def ref_exists(repository, tag):
    """滚动 Tag 是否存在；草稿发布前可能还没有这个 ref，此时不能 PATCH。"""
    result = run_quiet("gh", "api", "repos/" + repository + "/git/ref/tags/" + tag)
    if result.returncode == 0:
        return True
    if "HTTP 404" in result.stderr or "Not Found" in result.stderr:
        return False
    raise RuntimeError("读取 Tag ref 失败：" + result.stderr.strip())


def latest_release(repository):
    """GitHub 的 latest 入口只返回非 draft、非 prerelease 的最新正式发行。"""
    result = run_quiet("gh", "api", f"repos/{repository}/releases/latest")
    if result.returncode == 0:
        return json.loads(result.stdout)
    if "HTTP 404" in result.stderr or "Not Found" in result.stderr:
        return None
    raise RuntimeError(f"读取 latest Release 失败：{result.stderr.strip()}")


def published_stable_releases(repository):
    releases = gh_api_pages(f"repos/{repository}/releases?per_page=100",
                            "读取 Release 列表失败，无法确认 versionCode 基线")
    published = []
    for release in releases:
        if release.get("draft") or release.get("prerelease"):
            continue
        if TAG.fullmatch(release.get("tag_name", "")):
            published.append(release)
    return published


def published_stable_tags(repository):
    return [release["tag_name"] for release in published_stable_releases(repository)]


def verify_release_assets(release, manifest):
    """只用列表里带的资产元数据对账，不下载历史 APK：APK 必须唯一、名/大小/摘要一致。"""
    tag = release.get("tag_name")
    assets = release.get("assets")
    if not isinstance(assets, list) or not assets:
        raise RuntimeError(f"已发布正式版 {tag} 没有资产列表，拒绝在未核对 APK 的情况下发布")
    apk_assets = [asset for asset in assets if str(asset.get("name", "")).endswith(".apk")]
    if len(apk_assets) != 1:
        raise RuntimeError(f"已发布正式版 {tag} 的 APK 资产必须恰好 1 个，实际 {len(apk_assets)} 个")
    asset = apk_assets[0]
    if asset.get("name") != manifest["apkName"]:
        raise RuntimeError(f"已发布正式版 {tag} 的 APK 资产名与 update.json 不一致：{asset.get('name')}")
    if asset.get("size") != manifest["size"]:
        raise RuntimeError(f"已发布正式版 {tag} 的 APK 资产大小与 update.json 不一致")
    digest = asset.get("digest")
    if not isinstance(digest, str) or not digest.lower().startswith("sha256:"):
        raise RuntimeError(f"已发布正式版 {tag} 的 APK 资产缺少 sha256 digest，拒绝发布")
    if digest.split(":", 1)[1].lower() != manifest["sha256"]:
        raise RuntimeError(f"已发布正式版 {tag} 的 APK 资产 digest 与 update.json 不一致")


def download_manifest(repository, tag, folder):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    target = folder / "published-update.json"
    if target.exists():
        target.unlink()
    result = run_quiet("gh", "release", "download", tag, "--repo", repository,
                       "--pattern", "update.json", "--output", str(target), "--clobber")
    if result.returncode != 0:
        return None
    try:
        manifest = json.loads(target.read_text(encoding="utf-8"))
        validate_manifest(manifest)
    except (ValueError, json.JSONDecodeError) as error:
        raise RuntimeError(f"已发布 Release {tag} 的 update.json 无法解析：{error}")
    return manifest


def verify_stable_baseline(repository, candidate, folder):
    """已在 REPO 上发布的正式版必须能读到更低的 versionCode，否则拒绝发布。"""
    validate_info(candidate)
    if candidate["channel"] != "stable":
        raise ValueError("只有正式版需要核对已发布基线")
    tag_self = release_tag("stable", candidate["versionName"])
    for release in published_stable_releases(repository):
        tag = release["tag_name"]
        if tag == tag_self:
            continue
        previous = download_manifest(repository, tag, Path(folder) / "baseline")
        if previous is None:
            raise RuntimeError(f"已发布正式版 {tag} 缺少 update.json，无法确认 versionCode 基线，拒绝发布")
        if previous["channel"] != "stable":
            raise RuntimeError(f"已发布正式版 {tag} 的渠道标记是 {previous['channel']}，拒绝发布")
        verify_release_assets(release, previous)
        if previous["versionCode"] >= candidate["versionCode"]:
            raise ValueError(
                f"versionCode 必须严格大于已发布基线：当前 {candidate['versionCode']}，{tag} 已发布 {previous['versionCode']}"
            )


def should_mark_latest(latest_tag, candidate_version):
    if latest_tag is None:
        return True
    latest = latest_tag[1:] if latest_tag.startswith("v") else latest_tag
    if not BASE_VERSION.fullmatch(latest):
        return False
    return tuple(int(part) for part in candidate_version.split(".")) > tuple(int(part) for part in latest.split("."))


def should_update_pointer(previous, candidate):
    """滚动测试渠道只能用更高 versionCode 替换指针，迟到或重复的构建不得覆盖。"""
    if previous is None:
        return True
    return candidate["versionCode"] > previous["versionCode"]


def publish_stable(repository, folder, manifest, notes_path):
    tag = release_tag("stable", manifest["versionName"])
    existing = release_by_tag(repository, tag)
    if existing and not existing.get("draft"):
        previous = download_manifest(repository, tag, Path(folder) / "existing")
        if previous != manifest:
            raise ValueError(f"正式 Release {tag} 已发布且产物不同，拒绝覆盖")
        print(f"正式 Release {tag} 已是同一构建，无需重复发布。")
        return previous
    if not existing:
        run("gh", "release", "create", tag,
            "--repo", repository,
            "--target", manifest["commitSha"],
            "--verify-tag",
            "--draft",
            "--title", f"Abu v{manifest['versionName']}",
            "--notes-file", str(notes_path))
    run("gh", "release", "upload", tag,
        "--repo", repository,
        str(Path(folder) / manifest["apkName"]),
        str(Path(folder) / "update.json"),
        "--clobber")
    latest = latest_release(repository)
    mark_latest = should_mark_latest(latest.get("tag_name") if latest else None, manifest["versionName"])
    run("gh", "release", "edit", tag,
        "--repo", repository,
        "--draft=false",
        "--latest=" + ("true" if mark_latest else "false"),
        "--title", f"Abu v{manifest['versionName']}",
        "--prerelease=false")
    return manifest


def publish_commit(repository, folder, manifest, notes_path):
    folder = Path(folder)
    tag = COMMIT_BUILD_TAG
    code = manifest["versionCode"]
    release = find_rolling_release(repository)
    pairs = commit_pairs(release_assets(repository, release["id"])) if release else []
    highest = pairs[-1] if pairs else None

    if highest is not None and not should_update_pointer({"versionCode": highest}, manifest):
        if highest != code:
            print("已有更高的测试版本 " + str(highest) + "，本次 " + str(code) + " 不发布。")
            return None
        # 同版本重试：内容必须一致，之后继续收尾（可能上次停在草稿或未清理）。
        print("已有相同测试版本 " + str(code) + "，核对资产后收尾。")

    if release:
        if highest != code:
            if ref_exists(repository, tag):
                # Tag 已存在（正常来自上一次已发布）：移动滚动 Tag 指向最新构建。
                run("gh", "api", "-X", "PATCH",
                    "repos/" + repository + "/git/refs/tags/" + tag,
                    "-f", "sha=" + manifest["commitSha"],
                    "-F", "force=true")
            else:
                # 草稿还没有 Tag：不碰 ref，改为更新草稿的记录提交，发布时由 GitHub 建 Tag。
                run("gh", "api", "-X", "PATCH",
                    "repos/" + repository + "/releases/" + str(release["id"]),
                    "-f", "target_commitish=" + manifest["commitSha"])
    else:
        run("gh", "release", "create", tag,
            "--repo", repository,
            "--target", manifest["commitSha"],
            "--draft",
            "--prerelease",
            "--title", manifest["versionName"],
            "--notes", "提交构建版更新渠道")
        release = find_rolling_release(repository)
        if release is None:
            raise RuntimeError("创建滚动预发行后读不到该 Release，拒绝继续上传")

    # 先 APK 再 per-version 元数据：任何一步中断，上一对成对资产仍是更新器可用的最高版本。
    upload_immutable(repository, release, folder, manifest["apkName"], folder / manifest["apkName"])
    upload_immutable(repository, release, folder, metadata_asset_name("commit", code), folder / "update.json")

    run("gh", "release", "edit", tag,
        "--repo", repository,
        "--draft=false",
        "--prerelease",
        "--latest=false",
        "--title", manifest["versionName"],
        "--notes-file", str(notes_path))

    if highest is None or highest != code:
        previous = highest
    else:
        previous = pairs[-2] if len(pairs) > 1 else None
    if release.get("id") is not None:
        prune_commit_assets(repository, release["id"], code, previous)
    return manifest


def prune_commit_assets(repository, release_id, current, previous):
    """只保留当前与上一版这一对资产；只动本应用命名为 update-<code>.json / Abu-commit-<code>.apk 的文件。"""
    assets = release_assets(repository, release_id)
    if not assets:
        return
    keep = {int(current)}
    if previous is not None:
        keep.add(int(previous))
    for asset in assets:
        name = asset.get("name") or ""
        match = COMMIT_METADATA_ASSET.fullmatch(name) or COMMIT_APK_ASSET.fullmatch(name)
        if not match:
            continue
        code = int(match.group(1))
        if code in keep or code > int(current):
            continue
        deleted = run_quiet("gh", "api", "-X", "DELETE",
                            "repos/" + repository + "/releases/assets/" + str(asset["id"]))
        if deleted.returncode != 0:
            print("删除旧资产 " + name + " 失败：" + deleted.stderr.strip(), file=sys.stderr)


def publish(repository, folder):
    folder = Path(folder)
    try:
        manifest = json.loads((folder / "update.json").read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise RuntimeError(f"读不到待发布的 update.json：{error}")
    validate_manifest(manifest)
    apk = folder / manifest["apkName"]
    if not apk.is_file():
        raise RuntimeError(f"待发布目录缺少 {manifest['apkName']}")
    if apk.stat().st_size != manifest["size"] or sha256_file(apk) != manifest["sha256"]:
        raise RuntimeError("待发布 APK 与 update.json 的大小或摘要不一致")
    notes_path = folder / "notes.md"
    if not notes_path.is_file():
        notes_path.write_text("", encoding="utf-8")
    if manifest["channel"] == "stable":
        verify_stable_baseline(repository, manifest, folder)
        return publish_stable(repository, folder, manifest, notes_path)
    return publish_commit(repository, folder, manifest, notes_path)


def sdk_tool(name):
    root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not root:
        raise RuntimeError("需要 ANDROID_HOME 或 ANDROID_SDK_ROOT 才能校验 APK")
    candidates = sorted((Path(root) / "build-tools").glob(f"*/{name}"))
    candidates = [candidate for candidate in candidates if os.access(candidate, os.X_OK)]
    if not candidates:
        raise RuntimeError(f"在 {root}/build-tools 下找不到可执行的 {name}")
    return candidates[-1]


def parse_badging(text):
    package = re.search(r"^package: name='([^']+)'", text, re.M)
    version_name = re.search(r"\bversionName='([^']+)'", text)
    version_code = re.search(r"\bversionCode='([0-9]+)'", text)
    if not package or not version_name or not version_code:
        raise RuntimeError("aapt2 dump badging 输出缺少包名或版本")
    return {
        "packageName": package.group(1),
        "versionName": version_name.group(1),
        "versionCode": int(version_code.group(1)),
        "debuggable": bool(re.search(r"^application-debuggable", text, re.M)),
    }


def parse_permissions(text):
    return {match for match in re.findall(r'uses-permission: name=\'([^\']+)\'', text)}


def verify_apk(apk, info, cert_sha256, folder=None):
    """核对实际 APK 的包名、版本、签名和安装权限，错误即失败，不使用签名兜底。"""
    validate_info(info)
    apk = Path(apk)
    if not apk.is_file():
        raise RuntimeError(f"未找到 APK {apk}：签名构建未产出预期文件")
    expected_cert = (cert_sha256 or "").strip().lower().replace(":", "")
    if not SHA256.fullmatch(expected_cert):
        raise RuntimeError("缺少有效的期望证书指纹 ABU_RELEASE_CERT_SHA256")
    if expected_cert != CERT_SHA256:
        raise RuntimeError("期望证书指纹与仓库内固定的发布证书不一致")

    badging = parse_badging(run(str(sdk_tool("aapt2")), "dump", "badging", str(apk)))
    if badging["packageName"] != PACKAGE_NAME:
        raise RuntimeError(f"包名必须是 {PACKAGE_NAME}，实际 {badging['packageName']}")
    if badging["versionName"] != info["versionName"]:
        raise RuntimeError(f"APK versionName {badging['versionName']} 与构建信息 {info['versionName']} 不符")
    if badging["versionCode"] != info["versionCode"]:
        raise RuntimeError(f"APK versionCode {badging['versionCode']} 与构建信息 {info['versionCode']} 不符")
    if badging["debuggable"]:
        raise RuntimeError("发布包不允许 debuggable")
    permissions = parse_permissions(run(str(sdk_tool("aapt2")), "dump", "permissions", str(apk)))
    if "android.permission.REQUEST_INSTALL_PACKAGES" not in permissions:
        raise RuntimeError("发布包缺少 REQUEST_INSTALL_PACKAGES：应用内更新无法安装")

    signer_text = run(str(sdk_tool("apksigner")), "verify", "--verbose", "--print-certs", str(apk))
    signers = re.search(r"^Number of signers: ([0-9]+)", signer_text, re.M)
    if not signers or signers.group(1) != "1":
        raise RuntimeError(f"签名者必须恰好 1 个，实际 {signers.group(1) if signers else '未知'}")
    digests = {d.replace(":", "").lower()
               for d in re.findall(r"certificate SHA-256 digest: ([0-9a-fA-F:]+)", signer_text)}
    if len(digests) != 1:
        raise RuntimeError(f"签名证书摘要必须恰好一个，实际 {sorted(digests)}")
    actual_cert = digests.pop()
    if actual_cert != expected_cert:
        raise RuntimeError(f"签名证书不匹配：实际 {actual_cert}，期望 {expected_cert}")
    print(f"APK 校验通过：{PACKAGE_NAME} {info['versionName']} ({info['versionCode']}) 证书 {actual_cert}")
    if folder:
        Path(folder).mkdir(parents=True, exist_ok=True)
    return {"sha256": sha256_file(apk), "size": apk.stat().st_size}


def git_first_parent_main():
    if run("git", "rev-parse", "--is-shallow-repository") != "false":
        raise RuntimeError("需要完整历史（fetch-depth: 0）才能分配版本号")
    return run("git", "rev-list", "--first-parent", "origin/main").splitlines()


def prepare(channel, folder, tag=None):
    """按 main first-parent 序号分配 versionCode/versionName，并写入构建信息。"""
    first_parent = git_first_parent_main()
    sha = run("git", "rev-parse", "HEAD")
    if sha not in first_parent:
        raise RuntimeError("构建提交必须属于 main first-parent 历史")
    declared = re.search(r'^\s*versionName\s*=\s*"([^"]+)"', GRADLE_FILE.read_text(encoding="utf-8"), re.M)
    if not declared:
        raise RuntimeError(f"{GRADLE_FILE} 中找不到唯一 versionName")
    if channel == "stable":
        # 正式版不做 -dev 归一化：versionName 必须已经是正式版本号且与 Tag 一致。
        declared_value = declared.group(1).strip()
        if not BASE_VERSION.fullmatch(declared_value):
            raise RuntimeError(f"正式版 versionName {declared_value!r} 必须是 MAJOR.MINOR.PATCH")
        if not tag or tag != f"v{declared_value}":
            raise RuntimeError(f"Tag {tag!r} 与 versionName {declared_value} 不一致")
        base = declared_value
    else:
        if tag is not None:
            raise RuntimeError("提交构建不接受 Tag")
        base = base_version_of(declared.group(1))
    # rev-list 从最新提交开始输出：序号要从末尾数，才是该提交在 main first-parent 上的位置。
    info = build_info(base, len(first_parent) - first_parent.index(sha), channel, sha)
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "build-info.json").write_text(json.dumps(info, indent=2, ensure_ascii=False) + "\n")
    emit_outputs(info)
    print(json.dumps(info, ensure_ascii=False))
    return info


def main(argv=None):
    parser = argparse.ArgumentParser(description="Abu 安卓更新渠道发布工具")
    sub = parser.add_subparsers(dest="command", required=True)

    p_prepare = sub.add_parser("prepare", help="分配版本号并写出构建信息")
    p_prepare.add_argument("--channel", choices=CHANNELS, required=True)
    p_prepare.add_argument("--folder", type=Path, default=Path("dist"))
    p_prepare.add_argument("--tag", default=None)

    p_verify = sub.add_parser("verify-apk", help="校验实际 APK 契约")
    p_verify.add_argument("--apk", type=Path, required=True)
    p_verify.add_argument("--folder", type=Path, default=Path("dist"))

    p_package = sub.add_parser("package", help="生成 update.json 与发布资产")
    p_package.add_argument("--apk", type=Path, required=True)
    p_package.add_argument("--folder", type=Path, default=Path("dist"))
    p_package.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", DEFAULT_REPOSITORY))

    p_baseline = sub.add_parser("verify-baseline", help="核对已发布正式版的 versionCode 基线")
    p_baseline.add_argument("--folder", type=Path, default=Path("dist"))
    p_baseline.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", DEFAULT_REPOSITORY))

    p_publish = sub.add_parser("publish", help="发布到 GitHub Release")
    p_publish.add_argument("--folder", type=Path, default=Path("dist"))
    p_publish.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", DEFAULT_REPOSITORY))

    args = parser.parse_args(argv)
    if args.command == "prepare":
        prepare(args.channel, args.folder, args.tag)
        return 0
    info_path = args.folder / "build-info.json"
    if args.command == "verify-apk":
        info = json.loads(info_path.read_text(encoding="utf-8"))
        verify_apk(args.apk, info, os.environ.get("ABU_RELEASE_CERT_SHA256", ""), args.folder)
        return 0
    if args.command == "package":
        info = json.loads(info_path.read_text(encoding="utf-8"))
        package_apk(info, args.apk, args.folder, args.repository)
        return 0
    if args.command == "verify-baseline":
        info = json.loads(info_path.read_text(encoding="utf-8"))
        verify_stable_baseline(args.repository, info, args.folder)
        return 0
    publish(args.repository, args.folder)
    return 0


if __name__ == "__main__":
    sys.exit(main())
