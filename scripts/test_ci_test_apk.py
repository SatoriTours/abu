"""测试预发行的双资产投递测试：APK + 后端 linux-amd64 归档，无令牌假 gh。

覆盖：同 run 两包一起投递、缺一/坏包不上传、第二个上传失败保留上一组、
严格校验后才更新说明、随后只保留最新一对（未知/更高并行保留）、旧 APK-only 切换。
"""

import hashlib
import io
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

MAIN_SHA = "a" * 40
OTHER_SHA = "b" * 40
REPOSITORY = "SatoriTours/abu"
TAG = "android-test"
TITLE = "Abu 测试版"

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
    return {"name": source.name, "size": source.stat().st_size,
            "state": "uploaded",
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
            "id": 900,
            "tag_name": tag,
            "name": option("--title"),
            "body": body,
            "draft": "--draft" in args,
            "prerelease": "--prerelease" in args,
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

    def write_backend(self, binary=MAIN_SHA.encode() + b"\x00" * 64, sums=None):
        path = self.backend / "abu-linux-amd64"
        path.write_bytes(b"\x7fELF\x02\x01\x01\x00" + binary)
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
        if path.exists():
            return json.loads(path.read_text(encoding="utf-8"))
        return default

    def calls(self):
        path = self.state / "calls.jsonl"
        if not path.exists():
            return []
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

    def release_actions(self):
        return [call[1] for call in self.calls() if call[:1] == ["release"]]

    def seed_published_release(self, body="旧链接"):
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

    def expected_apk(self, run_id=501, attempt=2):
        return "Abu-test-debug-run" + str(run_id) + "-a" + str(attempt) + "-" + MAIN_SHA[:12] + ".apk"

    def expected_backend(self, run_id=501, attempt=2):
        return ("Abu-test-backend-linux-amd64-run" + str(run_id) + "-a" + str(attempt)
                + "-" + MAIN_SHA[:12] + ".tar.gz")

    def run_publish(self, sha=MAIN_SHA, run_id=501, attempt=2, env=None, backend_folder=None):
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
                "--sha", sha,
            ],
            cwd=SCRIPTS,
            text=True,
            capture_output=True,
            timeout=120,
            env=environment,
        )

    def test_first_publish_creates_with_both_assets(self):
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        release = self.read_state("release.json")
        self.assertTrue(release["prerelease"])
        self.assertFalse(release["draft"])
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(2, len(names))
        self.assertIn(self.expected_apk(), names)
        self.assertIn(self.expected_backend(), names)
        lines = release["body"].splitlines()
        self.assertIn("/" + TAG + "/" + self.expected_apk(), lines[0])
        self.assertIn("/" + TAG + "/" + self.expected_backend(), lines[1])
        create = next(call for call in self.calls() if call[:2] == ["release", "create"])
        self.assertTrue(any(str(item).endswith(self.expected_apk()) for item in create))
        self.assertTrue(any(str(item).endswith(self.expected_backend()) for item in create))
        self.assertEqual(["create"], self.release_actions())

    def test_existing_prerelease_uploads_both_then_replaces_pair(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        old_backend = "Abu-test-backend-linux-amd64-run1-a1-" + OTHER_SHA[:12] + ".tar.gz"
        self.seed_asset(old_apk, 1)
        self.seed_asset(old_backend, 2)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(sorted([self.expected_apk(), self.expected_backend()]), sorted(names))
        actions = [call[1] for call in self.calls() if call[:1] == ["release"]]
        upload_indexes = [i for i, call in enumerate(self.calls())
                          if call[:2] == ["release", "upload"]]
        edit_index = next(i for i, call in enumerate(self.calls())
                          if call[:2] == ["release", "edit"])
        self.assertEqual(2, len(upload_indexes))
        self.assertLess(max(upload_indexes), edit_index)
        self.assertEqual(["upload", "upload", "edit"], actions)
        deletes = [call for call in self.calls() if "DELETE" in call]
        self.assertEqual(2, len(deletes))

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
        self.write_backend(sums=self.backend_digest + "  abu-linux-amd64\n"
                           + "1" * 64 + "  other\n")
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SHA256SUMS 必须恰好一行", result.stderr)
        self.assertEqual([], self.calls())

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

    def test_unknown_and_newer_assets_are_preserved(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        old_backend = "Abu-test-backend-linux-amd64-run1-a1-" + OTHER_SHA[:12] + ".tar.gz"
        short_sha = "Abu-test-debug-run1-a1-1234567.apk"
        unknown = "notes-2026.txt"
        newer = "Abu-test-backend-linux-amd64-run900-a1-" + OTHER_SHA[:12] + ".tar.gz"
        for index, name in enumerate((old_apk, old_backend, short_sha, unknown, newer), start=1):
            self.seed_asset(name, index)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertIn(self.expected_apk(), names)
        self.assertIn(self.expected_backend(), names)
        self.assertNotIn(old_apk, names)
        self.assertNotIn(old_backend, names)
        self.assertIn(short_sha, names)
        self.assertIn(unknown, names)
        self.assertIn(newer, names)

    def test_old_apk_only_group_is_replaced_by_pair(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertEqual(sorted([self.expected_apk(), self.expected_backend()]), sorted(names))

    def test_digest_mismatch_keeps_previous_group(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_WRONG_DIGEST": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("摘要与本地不一致", result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertIn(old_apk, names)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_missing_flags_keep_previous_group(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_MISSING_FLAGS_AFTER": "2"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("draft/prerelease 字段缺失或不符", result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertIn(old_apk, names)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_malformed_first_line_keeps_previous_group(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_LEADING_SPACE": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("说明首行不是本次资产的下载链接", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_wrong_release_id_keeps_previous_group(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_WRONG_TARGET_AFTER": "2"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("发行 id 不是本次上传的", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_missing_state_keeps_previous_group(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_NO_STATE": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("状态是 None", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_size_mismatch_keeps_previous_group(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_WRONG_SIZE": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("大小与本地不一致", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_duplicate_same_name_keeps_previous_group(self):
        self.seed_published_release()
        result = self.run_publish(env={"GH_DUPLICATE_ASSET": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("出现 2 次", result.stderr)
        self.assertFalse([call for call in self.calls() if "DELETE" in call])

    def test_cleanup_failure_is_reported(self):
        self.seed_published_release()
        old_apk = "Abu-test-debug-run1-a1-" + OTHER_SHA[:12] + ".apk"
        self.seed_asset(old_apk, 1)
        result = self.run_publish(env={"GH_DELETE_FAIL": "1"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("清理旧测试包失败", result.stderr)
        names = [asset["name"] for asset in self.read_state("assets.json", [])]
        self.assertIn(old_apk, names)

    def test_skips_when_main_has_moved_on(self):
        self.head(OTHER_SHA)
        result = self.run_publish()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("不更新测试入口", result.stdout)
        self.assertEqual([], [call for call in self.calls() if call[:1] == ["release"]])

    def test_non_prerelease_release_is_refused(self):
        self.write_state("release.json", {
            "id": 900, "tag_name": TAG, "name": TITLE, "body": "正式说明",
            "draft": False, "prerelease": False,
        })
        result = self.run_publish()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("不是预发行", result.stderr)
        self.assertEqual([], self.release_actions())

    def test_archive_is_deterministic_and_extractable(self):
        first, first_digest = ci_test_apk.build_backend_archive(
            self.backend, self.root / "a", MAIN_SHA, 501, 2
        )
        second, second_digest = ci_test_apk.build_backend_archive(
            self.backend, self.root / "b", MAIN_SHA, 501, 2
        )
        self.assertEqual(first.name, self.expected_backend())
        self.assertEqual(first.read_bytes(), second.read_bytes())
        self.assertEqual(first_digest, second_digest)
        with tarfile.open(first, "r:gz") as archive:
            members = archive.getmembers()
            self.assertEqual(["abu-linux-amd64", "SHA256SUMS"], [member.name for member in members])
            binary = archive.extractfile("abu-linux-amd64").read()
            sums = archive.extractfile("SHA256SUMS").read()
        self.assertTrue(binary.startswith(b"\x7fELF"))
        self.assertEqual(binary, (self.backend / "abu-linux-amd64").read_bytes())
        self.assertEqual(sums, (self.backend / "SHA256SUMS").read_bytes())
        self.assertEqual(0o755, members[0].mode)
        self.assertEqual(0o644, members[1].mode)

    def test_retry_same_attempt_does_not_duplicate_assets(self):
        first = self.run_publish()
        self.assertEqual(0, first.returncode, first.stderr)
        second = self.run_publish()
        self.assertEqual(0, second.returncode, second.stderr)
        self.assertEqual(2, len(self.read_state("assets.json", [])))
        uploads = [call for call in self.calls() if call[:2] == ["release", "upload"]]
        self.assertEqual(0, len(uploads))
        self.assertEqual(1, len([call for call in self.calls() if call[:2] == ["release", "create"]]))

    def test_asset_names_carry_run_attempt_and_commit(self):
        apk = ci_test_apk.asset_name(MAIN_SHA, 77, 3)
        backend = ci_test_apk.backend_asset_name(MAIN_SHA, 77, 3)
        self.assertTrue(ci_test_apk.ASSET_NAME.fullmatch(apk), apk)
        self.assertTrue(ci_test_apk.BACKEND_ASSET_NAME.fullmatch(backend), backend)
        for name in (apk, backend):
            self.assertIn("run77", name)
            self.assertIn("a3", name)
            self.assertIn(MAIN_SHA[:12], name)


if __name__ == "__main__":
    unittest.main(verbosity=2)
