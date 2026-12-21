"""测试渠道：清晰命名 + 可读说明 + 两代命名清理，全部走无令牌假 gh。"""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile

SCRIPTS = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS))

import ci_test_apk  # noqa: E402

TICK = chr(96)
MAIN_SHA = "a" * 40
OTHER_SHA = "b" * 40
REPOSITORY = "SatoriTours/abu"
TAG = "android-test"
TITLE = "Abu 测试版"


def code(text):
    return TICK + str(text) + TICK


FAKE_GH = r'''#!/usr/bin/env python3
import hashlib
import json
import os
import pathlib
import sys

args = sys.argv[1:]
state = pathlib.Path(os.environ["GH_STATE"])
with (state / "calls.jsonl").open("a", encoding="utf-8") as stream:
    stream.write(json.dumps(args) + "\n")

hidden = os.environ.get("GH_HIDE_RELEASE") == "1"


def read(name, default=None):
    path = state / name
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else default


def write(name, value):
    (state / name).write_text(json.dumps(value), encoding="utf-8")


def fail(message="HTTP 404: Not Found"):
    sys.stderr.write(message + "\n")
    sys.exit(1)


def option(name, default=None):
    rest = args[args.index(name) + 1:]
    return rest[0] if rest else default


def stored(source):
    source = pathlib.Path(source)
    blob = state / "blobs" / source.name
    blob.write_bytes(source.read_bytes())
    return {"name": source.name, "size": source.stat().st_size, "state": "uploaded",
            "digest": "sha256:" + hashlib.sha256(source.read_bytes()).hexdigest()}


def list_hidden():
    if os.environ.get("GH_HIDE_FIRST_LIST") != "1":
        return False
    counter = state / "list-calls"
    times = int(counter.read_text()) if counter.exists() else 0
    counter.write_text(str(times + 1))
    return times == 0


if args[0] == "api":
    rest = [item for item in args[1:] if item not in ("--paginate", "--slurp")]
    if rest[:2] == ["-X", "DELETE"]:
        if os.environ.get("GH_DELETE_FAIL") == "1":
            fail("HTTP 500: Server Error")
        asset_id = rest[2].rsplit("/", 1)[1]
        keep = [a for a in read("assets.json", []) if str(a.get("id")) != str(asset_id)]
        write("assets.json", keep)
        sys.exit(0)
    route = rest[0]
    if route.endswith("/commits/main"):
        head = read("head.json")
        if head is None:
            fail()
        sys.stdout.write(json.dumps({"sha": head}))
        sys.exit(0)
    if "/compare/" in route:
        if os.environ.get("GH_COMPARE_FAIL") == "1":
            fail("HTTP 500: Server Error")
        payload = read("compare.json") or {"status": "ahead", "files": [], "commits": []}
        status = os.environ.get("GH_COMPARE_STATUS")
        if status:
            payload = dict(payload, status=status)
        sys.stdout.write(json.dumps(payload))
        sys.exit(0)
    if "/releases/tags/" in route:
        counter = state / "tag-calls"
        times = int(counter.read_text()) if counter.exists() else 0
        counter.write_text(str(times + 1))
        wrong_after = os.environ.get("GH_WRONG_TARGET_AFTER")
        if wrong_after is not None and times + 1 >= int(wrong_after):
            sys.stdout.write(json.dumps({"id": 999, "tag_name": TAG_NAME, "name": "other",
                                         "body": "other", "draft": False, "prerelease": True}))
            sys.exit(0)
        release = read("release.json")
        if hidden or release is None or release.get("draft"):
            fail()
        missing_after = os.environ.get("GH_MISSING_FLAGS_AFTER")
        if missing_after is not None and times + 1 >= int(missing_after):
            release = {key: value for key, value in release.items()
                       if key not in ("draft", "prerelease")}
        sys.stdout.write(json.dumps(release))
        sys.exit(0)
    if route.endswith("/releases?per_page=100"):
        release = read("release.json")
        if hidden or list_hidden() or release is None:
            sys.stdout.write(json.dumps([[]]))
        else:
            sys.stdout.write(json.dumps([[release]]))
        sys.exit(0)
    if route.endswith("/assets?per_page=100"):
        sys.stdout.write(json.dumps([read("assets.json", [])]))
        sys.exit(0)
    if "/git/ref/tags/" in route:
        ref = read("ref.json")
        if hidden or ref is None:
            fail()
        sys.stdout.write(json.dumps(ref))
        sys.exit(0)
    fail()

if args[0] == "release":
    action = args[1]
    tag = args[2]
    if action == "create":
        if os.environ.get("GH_CREATE_FAIL") == "1":
            fail("HTTP 422: Validation Failed")
        files = [item for item in args[3:] if not item.startswith("--")]
        assets = []
        for item in files:
            if item.endswith(".apk") or item.endswith(".tar.gz"):
                assets.append(dict(stored(item), id=1000 + len(assets)))
        write("assets.json", assets)
        notes = option("--notes-file")
        body = pathlib.Path(notes).read_text(encoding="utf-8") if notes else option("--notes", "")
        write("release.json", {
            "id": 900, "tag_name": tag, "name": option("--title"), "body": body,
            "draft": "--draft" in args, "prerelease": "--prerelease" in args,
            "target_commitish": option("--target"),
        })
        sys.exit(0)
    if action == "upload":
        match = os.environ.get("GH_UPLOAD_FAIL_MATCH")
        if os.environ.get("GH_UPLOAD_FAIL") == "1" or (match and args[-1].endswith(match)):
            fail("HTTP 422: Validation Failed")
        entry = dict(stored(args[-1]), id=1000 + len(read("assets.json", [])))
        if os.environ.get("GH_WRONG_DIGEST") == "1":
            entry["digest"] = "sha256:" + "0" * 64
        if os.environ.get("GH_NO_STATE") == "1":
            entry.pop("state", None)
        if os.environ.get("GH_WRONG_SIZE") == "1":
            entry["size"] = int(entry["size"]) + 1
        assets = read("assets.json", [])
        assets.append(entry)
        if os.environ.get("GH_DUPLICATE_ASSET") == "1":
            duplicate = dict(entry)
            duplicate["id"] = 9999
            assets.append(duplicate)
        write("assets.json", assets)
        release = read("release.json")
        if release is not None:
            release["assets"] = assets
            write("release.json", release)
        sys.exit(0)
    if action == "download":
        name = option("--pattern")
        target = pathlib.Path(option("--output"))
        blob = state / "blobs" / name
        if not blob.exists():
            fail()
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(blob.read_bytes())
        sys.exit(0)
    if action == "edit":
        if os.environ.get("GH_EDIT_FAIL") == "1":
            fail("HTTP 422: Validation Failed")
        release = read("release.json")
        if release is None:
            fail()
        if "--draft=false" in args:
            release["draft"] = False
        if "--prerelease" in args:
            release["prerelease"] = True
        if "--title" in args:
            release["name"] = option("--title")
        notes = option("--notes-file")
        if notes and os.environ.get("GH_STALE_NOTES") != "1":
            release["body"] = pathlib.Path(notes).read_text(encoding="utf-8")
        if os.environ.get("GH_LEADING_SPACE") == "1" and "body" in release:
            release["body"] = " " + release["body"]
        write("release.json", release)
        sys.exit(0)
    fail("unsupported release action")

fail("unsupported gh invocation")
'''.replace("TAG_NAME", "'" + TAG + "'")


class TestApkChannelTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.state = self.root / "state"
        (self.state / "blobs").mkdir(parents=True)
        self.bin_dir = self.root / "bin"
        self.bin_dir.mkdir()
        gh = self.bin_dir / "gh"
        gh.write_text(FAKE_GH, encoding="utf-8")
        gh.chmod(0o755)
        self.folder = self.root / "dist"
        self.folder.mkdir()
        self.backend = self.root / "dist-backend"
        self.backend.mkdir()
        self.write_apk(self.folder / "app-debug.apk")
        self.write_backend()
        self.head(MAIN_SHA)

    def tearDown(self):
        self._tmp.cleanup()

    def write_apk(self, path, package="local.abu.debug", size=2 << 20):
        with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as archive:
            archive.writestr("AndroidManifest.xml", b"\x03\x00\x08\x00" + package.encode("utf-16-le"))
            archive.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * size)

    def write_backend(self, sums=None):
        path = self.backend / "abu-linux-amd64"
        path.write_bytes(b"\x7fELF\x02\x01\x01\x00" + MAIN_SHA.encode() + b"\x00" * 64)
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        if sums is None:
            sums = digest + "  abu-linux-amd64\n"
        (self.backend / "SHA256SUMS").write_text(sums, encoding="utf-8")
        self.backend_digest = digest
        return path

    def head(self, sha):
        self.write_state("head.json", sha)

    def write_state(self, name, value):
        (self.state / name).write_text(json.dumps(value), encoding="utf-8")

    def read_state(self, name, default=None):
        path = self.state / name
        return json.loads(path.read_text(encoding="utf-8")) if path.exists() else default

    def calls(self):
        path = self.state / "calls.jsonl"
        if not path.exists():
            return []
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

    def release_actions(self):
        return [call[1] for call in self.calls() if call[:1] == ["release"]]

    def seed_published_release(self, previous_sha=OTHER_SHA):
        body = "旧说明\n\n## 构建记录\n- 源码提交：" + code(previous_sha) + "（main）\n"
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": body,
            "draft": False, "prerelease": True,
        })

    def seed_asset(self, name, asset_id, size=10, state="uploaded", digest="sha256:" + "1" * 64):
        assets = self.read_state("assets.json", [])
        entry = {"id": asset_id, "name": name, "size": size}
        if state is not None:
            entry["state"] = state
        if digest is not None:
            entry["digest"] = digest
        assets.append(entry)
        self.write_state("assets.json", assets)

    def apk_name(self, build=501, attempt=2):
        return "Abu-Android-Test-b" + str(build) + "-r" + str(attempt) + ".apk"

    def server_name(self, build=501, attempt=2):
        return "Abu-Server-Linux-x86_64-Test-b" + str(build) + "-r" + str(attempt) + ".tar.gz"

    def run_publish(self, sha=MAIN_SHA, run_id=777, attempt=2, build=501, env=None,
                    backend_folder=None):
        environment = {
            key: value
            for key, value in os.environ.items()
            if key not in ("GH_TOKEN", "GITHUB_TOKEN", "GH_CONFIG_DIR", "GH_HOST")
        }
        environment.update(
            GH_STATE=str(self.state),
            PATH=str(self.bin_dir) + os.pathsep + environment.get("PATH", ""),
        )
        if env:
            environment.update(env)
        return subprocess.run(
            [
                sys.executable, str(SCRIPTS / "ci_test_apk.py"), "publish",
                "--folder", str(self.folder),
                "--backend-folder", str(backend_folder or self.backend),
                "--repository", REPOSITORY,
                "--run-id", str(run_id),
                "--attempt", str(attempt),
                "--build-number", str(build),
                "--sha", sha,
            ],
            cwd=SCRIPTS, text=True, capture_output=True, timeout=120, env=environment,
        )

    def test_first_publish_uses_short_names_and_readable_notes(self):
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        release = self.read_state("release.json")
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(sorted([self.apk_name(), self.server_name()]), sorted(names))
        lines = release["body"].splitlines()
        self.assertIn("/" + TAG + "/" + self.apk_name(), lines[0])
        self.assertIn("Android 测试包（手机/平板 · Debug 签名）", lines[0])
        self.assertIn("/" + TAG + "/" + self.server_name(), lines[1])
        self.assertIn("Go 服务端（Linux x86-64 · mini 用）", lines[1])
        body = release["body"]
        for section in ("## 本次更新", "## 文件说明", "## 构建记录"):
            self.assertIn(section, body)
        self.assertIn("首次发布", body)
        self.assertIn("Source code", body)
        self.assertIn("不等于本页最新构建", body)
        self.assertIn("b501", body)
        self.assertIn("/actions/runs/777", body)
        self.assertIn(MAIN_SHA, body)

    def test_old_pair_online_is_replaced_and_summary_covers_android_and_go(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        old_server = "Abu-test-backend-linux-amd64-run1-a1-" + OTHER_SHA[:12] + ".tar.gz"
        self.seed_asset(old_apk, 1)
        self.seed_asset(old_server, 2)
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [{"filename": "android/app/src/main/kotlin/local/abu/MainActivity.kt"},
                      {"filename": "backend/internal/httpapi/handler.go"}],
            "commits": [{"commit": {"message": "支持聊天提醒\n\n详情"}}],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        release = self.read_state("release.json")
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(sorted([self.apk_name(), self.server_name()]), sorted(names))
        self.assertIn("Android 应用", release["body"])
        self.assertIn("Go 服务端", release["body"])
        self.assertIn("支持聊天提醒", release["body"])
        self.assertIn("/compare/" + OTHER_SHA + "..." + MAIN_SHA, release["body"])
        self.assertEqual(2, len([call for call in self.calls() if "DELETE" in call]))

    def test_only_build_and_docs_change_is_stated(self):
        self.seed_published_release()
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [{"filename": ".github/workflows/ci.yml"}, {"filename": "docs/backend-build.md"}],
            "commits": [],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("本次未改 Android 应用与 Go 服务端", body)
        self.assertIn("构建与测试", body)
        self.assertIn("文档", body)

    def test_compare_failure_still_publishes_with_link(self):
        self.seed_published_release()
        self.seed_asset("Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk", 1)
        result = self.run_publish(env={"GH_COMPARE_FAIL": "1"})
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("无法自动对比上一个成功版本", body)
        self.assertIn("/compare/" + OTHER_SHA + "..." + MAIN_SHA, body)
        self.assertIn(self.apk_name(), [asset["name"] for asset in self.read_state("assets.json", [])])

    def test_same_sha_says_rebuild(self):
        self.seed_published_release(previous_sha=MAIN_SHA)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("同一个提交（重跑构建）", self.read_state("release.json")["body"])

    def test_diverged_compare_falls_back(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_COMPARE_STATUS": "diverged"})
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("不在当前历史里（diverged）", body)

    def test_commit_titles_are_single_line_and_escaped(self):
        self.seed_published_release()
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [{"filename": "backend/cmd/abu/main.go"}],
            "commits": [{"commit": {"message": "feat: *bold* @someone " + TICK + "tick" + TICK + "\n\nbody"}}],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        expected = "- 提交：" + code("feat: *bold* @someone tick")
        self.assertIn(expected, body)

    def test_legacy_apk_only_group_is_replaced(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(sorted([self.apk_name(), self.server_name()]), sorted(names))

    def test_unknown_newer_and_other_format_assets_are_preserved(self):
        self.seed_published_release()
        short_sha = "Abu-test-debug-run1-a1-1234567.apk"
        unknown = "notes-2026.txt"
        legacy_newer = "Abu-test-debug-run900-a1-" + OTHER_SHA[:12] + ".apk"
        new_newer = "Abu-Android-Test-b900-r1.apk"
        server_newer = "Abu-Server-Linux-x86_64-Test-b900-r1.tar.gz"
        for index, name in enumerate((short_sha, unknown, legacy_newer, new_newer, server_newer), 1):
            self.seed_asset(name, index)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        for kept in (short_sha, unknown, legacy_newer, new_newer, server_newer):
            self.assertIn(kept, names)
        self.assertIn(self.apk_name(), names)
        self.assertIn(self.server_name(), names)

    def test_six_real_paths_are_docs_and_build_only(self):
        self.seed_published_release()
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [
                {"filename": ".github/workflows/ci.yml"},
                {"filename": "android/README.md"},
                {"filename": "docs/backend-build.md"},
                {"filename": "scripts/ci_test_apk.py"},
                {"filename": "scripts/test_ci_test_apk.py"},
                {"filename": "scripts/test_workflows.py"},
            ],
            "commits": [],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("本次未改 Android 应用与 Go 服务端的功能代码", body)
        self.assertIn("构建与测试", body)
        self.assertIn("文档", body)
        self.assertNotIn("改动范围：Android 应用", body)
        self.assertNotIn("改动范围：" + "Go 服务端", body)
        self.assertNotIn("其他文件", body)

    def test_real_app_and_backend_sources_are_listed(self):
        self.seed_published_release()
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [
                {"filename": "android/app/src/main/kotlin/local/abu/MainActivity.kt"},
                {"filename": "backend/internal/httpapi/handler.go"},
            ],
            "commits": [],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("Android 应用", body)
        self.assertIn("Go 服务端", body)
        self.assertNotIn("本次未改 Android 应用与 Go 服务端的功能代码", body)

    def test_android_config_and_tests_are_build_not_app(self):
        self.seed_published_release()
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [
                {"filename": "android/app/build.gradle.kts"},
                {"filename": "android/app/src/test/java/local/abu/AppNavigationTest.kt"},
                {"filename": "android/shared/src/commonTest/kotlin/XTest.kt"},
                {"filename": "backend/internal/httpapi/handler_test.go"},
                {"filename": "miniapps/README.md"},
            ],
            "commits": [],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("本次未改 Android 应用与 Go 服务端的功能代码", body)
        self.assertIn("构建与测试", body)
        self.assertNotIn("改动范围：Android 应用", body)

    def test_renamed_previous_path_is_counted(self):
        self.seed_published_release()
        self.write_state("compare.json", {
            "status": "ahead",
            "files": [{"filename": "backend/internal/httpapi/new_handler.go",
                       "previous_filename": "android/app/src/main/kotlin/local/abu/Old.kt"}],
            "commits": [],
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("Go 服务端", body)
        self.assertIn("Android 应用", body)

    def test_existing_release_without_baseline_is_not_called_first_publish(self):
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": "旧说明没有源提交行",
            "draft": False, "prerelease": True,
        })
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        body = self.read_state("release.json")["body"]
        self.assertIn("没找到上一成功版本的源提交", body)
        self.assertNotIn("首次发布", body)
    def test_second_upload_failure_keeps_previous_group(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_UPLOAD_FAIL_MATCH": ".tar.gz"})
        self.assertNotEqual(0, result.returncode)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertIn(old_apk, names)
        self.assertNotIn("edit", self.release_actions())
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_digest_mismatch_keeps_previous_group(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_WRONG_DIGEST": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("摘要与本地不一致", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_missing_flags_keep_previous_group(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_MISSING_FLAGS_AFTER": "2"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("draft/prerelease 字段缺失或不符", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_stale_notes_keep_previous_group(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_STALE_NOTES": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("说明顶部不是本次两件资产的下载链接", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_wrong_release_id_keeps_previous_group(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_WRONG_TARGET_AFTER": "2"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("发行 id 不是本次上传的", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_missing_backend_folder_fails_before_github(self):
        result = self.run_publish(backend_folder=self.root / "missing")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("找不到后端产物", result.stderr)
        self.assertEqual([], self.calls())

    def test_backend_sums_mismatch_fails_before_github(self):
        self.write_backend(sums="0" * 64 + "  abu-linux-amd64\n")
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SHA256SUMS 与二进制哈希不一致", result.stderr)
        self.assertEqual([], self.calls())

    def test_backend_sums_must_be_single_line(self):
        self.write_backend(sums=self.backend_digest + "  abu-linux-amd64\n" + "1" * 64 + "  other\n")
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SHA256SUMS 必须恰好一行", result.stderr)
        self.assertEqual([], self.calls())

    def test_build_number_must_be_positive(self):
        result = self.run_publish(build=0)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("build number 必须是正整数", result.stderr)
        self.assertEqual([], self.calls())

    def test_skips_when_main_has_moved_on(self):
        self.head(OTHER_SHA)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("不更新测试入口", result.stdout)
        self.assertEqual([], [call for call in self.calls() if call[:1] == ["release"]])

    def test_non_prerelease_release_is_refused(self):
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": "x",
            "draft": False, "prerelease": False,
        })
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("不是预发行", result.stderr)

    def test_archive_is_deterministic_and_named_by_build(self):
        first, first_digest = ci_test_apk.build_backend_archive(self.backend, self.root / "a", 501, 2)
        second, second_digest = ci_test_apk.build_backend_archive(self.backend, self.root / "b", 501, 2)
        self.assertEqual(self.server_name(), first.name)
        self.assertEqual(first.read_bytes(), second.read_bytes())
        self.assertEqual(first_digest, second_digest)
        with tarfile.open(first, "r:gz") as archive:
            members = archive.getmembers()
            self.assertEqual(["abu-linux-amd64", "SHA256SUMS"], [m.name for m in members])
            self.assertEqual(0o755, members[0].mode)
            self.assertEqual(0o644, members[1].mode)

    def test_older_run_or_attempt_cannot_roll_back_same_commit(self):
        first = self.run_publish(build=502, attempt=2)
        self.assertEqual(0, first.returncode, first.stderr)
        original = self.read_state("release.json")
        assets = self.read_state("assets.json")
        for build, attempt in ((501, 9), (502, 1)):
            with self.subTest(build=build, attempt=attempt):
                result = self.run_publish(build=build, attempt=attempt)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(original, self.read_state("release.json"))
                self.assertEqual(assets, self.read_state("assets.json"))

    def test_retry_same_build_does_not_duplicate_assets(self):
        first = self.run_publish()
        self.assertEqual(0, first.returncode, first.stderr)
        second = self.run_publish()
        self.assertEqual(0, second.returncode, second.stderr)
        self.assertEqual(2, len(self.read_state("assets.json", [])))
        self.assertEqual(0, len([call for call in self.calls() if call[:2] == ["release", "upload"]]))

    def test_names_and_patterns(self):
        apk = ci_test_apk.apk_asset_name(501, 2)
        server = ci_test_apk.server_asset_name(501, 2)
        self.assertEqual("Abu-Android-Test-b501-r2.apk", apk)
        self.assertEqual("Abu-Server-Linux-x86_64-Test-b501-r2.tar.gz", server)
        self.assertEqual(("apk", (501, 2)), ci_test_apk.run_key(apk))
        self.assertEqual(("server", (501, 2)), ci_test_apk.run_key(server))
        self.assertEqual(("legacy-apk", (7, 3)),
                         ci_test_apk.run_key("Abu-test-debug-run7-a3-0123456789ab.apk"))
        self.assertIsNone(ci_test_apk.run_key("Abu-test-debug-run7-a3-0123456.apk"))
        self.assertIsNone(ci_test_apk.run_key("Abu-Android-Test-b501.apk"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
