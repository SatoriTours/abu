"""测试 APK 渠道的隔离桩测试：不联网、不需要 gh 登录。

用假 gh 覆盖首建、已有预发行、同签名正式发行拒绝、main 已前进、Tag 指向别处、
上传失败保留上次说明、非法产物和重试幂等这些边界。
"""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

SCRIPTS = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS))

import ci_test_apk  # noqa: E402

MAIN_SHA = "a" * 40
OTHER_SHA = "b" * 40
REPOSITORY = "SatoriTours/abu"
TAG = "android-test"
TITLE = "Abu 测试版"

FAKE_GH = r'''#!/usr/bin/env python3
import json
import os
import pathlib
import sys

args = sys.argv[1:]
state = pathlib.Path(os.environ["GH_STATE"])
with (state / "calls.jsonl").open("a", encoding="utf-8") as stream:
    stream.write(json.dumps(args) + "\n")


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


if args[0] == "api":
    rest = [item for item in args[1:] if item not in ("--paginate", "--slurp")]
    route = rest[0]
    if route.endswith("/commits/main"):
        head = read("head.json")
        if head is None:
            fail()
        sys.stdout.write(json.dumps({"sha": head}))
        sys.exit(0)
    if "/releases/tags/" in route:
        release = read("release.json")
        if release is None or release.get("draft"):
            fail()
        sys.stdout.write(json.dumps(release))
        sys.exit(0)
    if route.endswith("/releases?per_page=100"):
        release = read("release.json")
        sys.stdout.write(json.dumps([[release] if release else []]))
        sys.exit(0)
    if route.endswith("/assets?per_page=100"):
        sys.stdout.write(json.dumps([read("assets.json", [])]))
        sys.exit(0)
    if "/git/ref/tags/" in route:
        ref = read("ref.json")
        if ref is None:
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
        release = {
            "id": 900,
            "tag_name": tag,
            "name": option("--title"),
            "body": option("--notes", ""),
            "draft": "--draft" in args,
            "prerelease": "--prerelease" in args,
            "target_commitish": option("--target"),
        }
        write("release.json", release)
        sys.exit(0)
    if action == "upload":
        if os.environ.get("GH_UPLOAD_FAIL") == "1":
            fail("HTTP 422: Validation Failed")
        source = pathlib.Path(args[-1])
        blob = state / "blobs" / source.name
        blob.write_bytes(source.read_bytes())
        assets = read("assets.json", [])
        assets.append({"id": 1000 + len(assets), "name": source.name, "size": source.stat().st_size})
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
        if notes:
            release["body"] = pathlib.Path(notes).read_text(encoding="utf-8")
        write("release.json", release)
        sys.exit(0)
    fail("unsupported release action")

fail("unsupported gh invocation")
'''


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
        self.write_apk(self.folder / "app-debug.apk")
        self.head(MAIN_SHA)

    def tearDown(self):
        self._tmp.cleanup()

    def write_apk(self, path, package="local.abu.debug", size=2 << 20):
        with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as archive:
            archive.writestr("AndroidManifest.xml", b"\x03\x00\x08\x00" + package.encode("utf-16-le"))
            archive.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * size)

    def head(self, sha):
        self.write_state("head.json", sha)

    def write_state(self, name, value):
        (self.state / name).write_text(json.dumps(value), encoding="utf-8")

    def read_state(self, name, default=None):
        path = self.state / name
        if not path.exists():
            return default
        return json.loads(path.read_text(encoding="utf-8"))

    def calls(self):
        path = self.state / "calls.jsonl"
        if not path.exists():
            return []
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

    def release_actions(self):
        return [call[1] for call in self.calls() if call[:1] == ["release"]]

    def run_publish(self, sha=MAIN_SHA, run_id=501, attempt=2, env=None, folder=None):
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
                "--folder", str(folder or self.folder),
                "--repository", REPOSITORY,
                "--run-id", str(run_id),
                "--attempt", str(attempt),
                "--sha", sha,
            ],
            cwd=SCRIPTS,
            text=True,
            capture_output=True,
            timeout=120,
            env=environment,
        )

    def test_first_publish_creates_prerelease_then_updates_notes(self):
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        release = self.read_state("release.json")
        self.assertEqual(TAG, release["tag_name"])
        self.assertEqual(TITLE, release["name"])
        self.assertTrue(release["prerelease"])
        self.assertFalse(release["draft"])
        self.assertEqual(MAIN_SHA, release["target_commitish"])
        expected = "Abu-test-debug-run501-a2-" + MAIN_SHA[:12] + ".apk"
        assets = self.read_state("assets.json", [])
        self.assertEqual([expected], [asset["name"] for asset in assets])
        self.assertIn("/releases/download/" + TAG + "/" + expected, release["body"])
        self.assertIn(MAIN_SHA, release["body"])
        self.assertIn("不提供应用内更新", release["body"])
        create = next(call for call in self.calls() if call[:2] == ["release", "create"])
        self.assertIn("--prerelease", create)
        self.assertIn("--draft", create)
        self.assertNotIn("--latest", create)
        edit = next(call for call in self.calls() if call[:2] == ["release", "edit"])
        self.assertIn("--latest=false", edit)
        self.assertIn("--prerelease", edit)
        self.assertIn("--draft=false", edit)
        actions = self.release_actions()
        self.assertLess(actions.index("upload"), actions.index("edit"))

    def test_existing_prerelease_keeps_assets_and_points_notes_to_latest(self):
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": "旧链接",
            "draft": False, "prerelease": True,
        })
        old = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.write_state("assets.json", [{"id": 1, "name": old, "size": 10}])
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(2, len(names))
        self.assertIn(old, names)
        latest = "Abu-test-debug-run501-a2-" + MAIN_SHA[:12] + ".apk"
        self.assertIn(latest, names)
        self.assertIn(latest, self.read_state("release.json")["body"])
        self.assertNotIn("create", self.release_actions())
        self.assertFalse(any(call[:1] == ["api"] and "DELETE" in call for call in self.calls()))

    def test_refuses_to_overwrite_non_prerelease_release(self):
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": "正式说明",
            "draft": False, "prerelease": False,
        })
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("不是预发行", result.stderr)
        self.assertEqual([], self.release_actions())
        self.assertEqual("正式说明", self.read_state("release.json")["body"])

    def test_skips_when_main_has_moved_on(self):
        self.head(OTHER_SHA)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("不更新测试入口", result.stdout)
        self.assertEqual([], [call for call in self.calls() if call[:1] == ["release"]])
        self.assertIsNone(self.read_state("release.json"))

    def test_refuses_to_move_existing_tag_without_release(self):
        self.write_state("ref.json", {"ref": "refs/tags/" + TAG,
                                      "object": {"type": "commit", "sha": OTHER_SHA}})
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("不移动已有 ref", result.stderr)
        self.assertNotIn("create", self.release_actions())

    def test_upload_failure_keeps_previous_notes(self):
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": "旧链接",
            "draft": False, "prerelease": True,
        })
        result = self.run_publish(env={"GH_UPLOAD_FAIL": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("edit", self.release_actions())
        self.assertEqual("旧链接", self.read_state("release.json")["body"])

    def test_rejects_apk_that_is_not_the_debug_test_package(self):
        self.write_apk(self.folder / "app-debug.apk", package="local.abu")
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("测试包名", result.stderr)
        self.assertEqual([], self.calls())

    def test_rejects_empty_artifact_before_touching_github(self):
        (self.folder / "app-debug.apk").write_bytes(b"")
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("不在允许范围", result.stderr)
        self.assertEqual([], self.calls())

    def test_retry_with_same_attempt_does_not_duplicate_the_asset(self):
        first = self.run_publish()
        self.assertEqual(0, first.returncode, first.stderr)
        second = self.run_publish()
        self.assertEqual(0, second.returncode, second.stderr)
        self.assertEqual(1, len(self.read_state("assets.json", [])))
        self.assertEqual(1, self.release_actions().count("upload"))
        self.assertEqual(2, self.release_actions().count("edit"))

    def test_asset_name_carries_run_attempt_and_commit(self):
        name = ci_test_apk.asset_name(MAIN_SHA, 77, 3)
        self.assertTrue(ci_test_apk.ASSET_NAME.fullmatch(name), name)
        self.assertIn("run77", name)
        self.assertIn("a3", name)
        self.assertIn(MAIN_SHA[:12], name)


if __name__ == "__main__":
    unittest.main(verbosity=2)
