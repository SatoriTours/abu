"""独立测试预发行的端到端脚本测试，使用无令牌的本地 gh 替身。"""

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

import ci_test_apk

MAIN_SHA = "a" * 40
OTHER_SHA = "b" * 40
REPOSITORY = "SatoriTours/abu"
TAG = "test"
APK_NAME = "Abu-Android-Test-b501-r2.apk"
NEXT_BUILD = {"build": 502, "attempt": 1, "run_id": 778, "sha": OTHER_SHA}
SCRIPT = Path(__file__).with_name("ci_test_apk.py")

FAKE_GH = r'''#!/usr/bin/env python3
import hashlib
import json
import os
from pathlib import Path
import sys

args = sys.argv[1:]
root = Path(os.environ["ABU_TEST_GH_ROOT"])
store = root / "state.json"
data = json.loads(store.read_text())
refs, releases, assets = (data[key] for key in ("refs", "releases", "assets"))
with (root / "calls.jsonl").open("a") as out:
    print(json.dumps(args), file=out)

def save():
    store.write_text(json.dumps(data))

def fail(message="HTTP 404: Not Found"):
    sys.exit(message)

def output(value):
    print(json.dumps(value))
    sys.exit(0)

assert args.pop(0) == "api", args
method = "GET"
if args[0] == "-X":
    method = args[1]
    del args[:2]
paginate = args[:2] == ["--paginate", "--slurp"]
if paginate:
    del args[:2]
route = args.pop(0)
fields = {}
if "--input" not in args:
    for flag, pair in zip(args[::2], args[1::2]):
        key, value = pair.split("=", 1)
        fields[key] = json.loads(value) if flag == "-F" else value

if "/compare/" in route:
    if os.getenv("GH_COMPARE_FAIL"):
        fail("HTTP 500: Server Error")
    output(data["compare"])
if route.endswith("/git/ref/heads/main"):
    output({"object": {"type": "commit", "sha": data["head"]}})
if "/git/ref/tags/" in route:
    tag = route.rsplit("/", 1)[1]
    if tag not in refs:
        fail()
    output({"object": refs[tag]})
if route.endswith("/git/refs") and method == "POST":
    tag = fields["ref"].removeprefix("refs/tags/")
    assert tag == "test" and releases[tag]["draft"]
    if tag in refs:
        fail("HTTP 422: Tag exists")
    refs[tag] = {"sha": fields["sha"], "type": "commit"}
    save()
    if os.getenv("GH_LOST_TAG_RESPONSE"):
        fail("connection reset")
    output({"object": refs[tag]})
if route.endswith("/git/refs/tags/test") and method == "PATCH":
    assert releases["test"]["draft"]
    assert fields["force"] is False and refs["test"]["type"] == "commit"
    if data["compare"]["status"] != "ahead" or os.getenv("GH_REJECT_REF_UPDATE"):
        fail("HTTP 422: not a fast-forward")
    assert fields["sha"] == data["head"]
    refs["test"]["sha"] = fields["sha"]
    save()
    if os.getenv("GH_LOST_TAG_RESPONSE"):
        fail("connection reset")
    output({"object": refs["test"]})
if "/releases/tags/" in route:
    if os.getenv("GH_PUBLIC_TAG_NOT_FOUND"):
        fail()
    tag = route.rsplit("/", 1)[1]
    release = releases.get(tag)
    if release and release["tag_name"] != tag:
        fail()
    if release and release["draft"] and release.get("published_at") and os.getenv("GH_DRAFT_PUBLICLY_VISIBLE"):
        output(dict(release, draft=False))
    if not release or release["draft"]:
        fail()
    output(release)
if route.endswith("/releases?per_page=100") and paginate:
    visible = [rel for rel in releases.values()
               if not (rel["draft"] and os.getenv("GH_HIDE_DRAFT"))]
    output([visible[:1], visible[1:]])
if route.endswith("/releases") and method == "POST":
    tag = fields["tag_name"]
    if tag in releases:
        fail("HTTP 422: Release conflict")
    assert tag == "test" and fields["target_commitish"] == data["head"]
    assert fields["draft"] is True and fields["prerelease"] is True
    assert fields["make_latest"] == "false"
    release = dict(fields, id=len(releases) + 100)
    releases[tag] = release
    assets[str(release["id"])] = []
    save()
    if os.getenv("GH_LOST_CREATE_RESPONSE"):
        fail("connection reset")
    output(release)
if route.endswith("/assets?per_page=100") and paginate:
    output([assets[route.split("/")[-2]]])
if "/releases/assets/" in route and method == "DELETE":
    asset_id = int(route.rsplit("/", 1)[1])
    release, asset = next((rel, item) for rel in releases.values()
                          for item in assets[str(rel["id"])] if item.get("id") == asset_id)
    assert release["tag_name"] == "test" and release["draft"]
    if os.getenv("GH_DELETE_FAIL"):
        fail("HTTP 500: delete failed")
    assets[str(release["id"])].remove(asset)
    save()
    sys.exit(0)
if "/releases/" in route and method == "GET":
    release_id = int(route.rsplit("/", 1)[1])
    release = next(rel for rel in releases.values() if rel["id"] == release_id)
    if os.getenv("GH_REFRESH_CHANGED"):
        release = dict(release, body=release["body"] + "changed")
    output(release)
if route.startswith("https://uploads.github.com/repos/SatoriTours/abu/releases/") and method == "POST":
    release_id, tail = route.split("/")[-2:]
    assert releases["test"]["id"] == int(release_id) and releases["test"]["draft"]
    name = tail.split("?name=", 1)[1]
    if os.getenv("GH_UPLOAD_FAIL") and name.endswith(os.environ["GH_UPLOAD_FAIL"]):
        fail("HTTP 502: Upload failed")
    if any(asset["name"] == name for asset in assets[release_id]):
        fail("HTTP 422: Asset exists")
    asset_id = data.get("last_asset_id", 0) + 1
    data["last_asset_id"] = asset_id
    if os.getenv("GH_APK_STARTER") and name.endswith(".apk"):
        assets[release_id].append({"id": asset_id, "name": name, "size": 0, "state": "starter"})
        save()
        fail("HTTP 502: Upload left a starter asset")
    payload = Path(args[args.index("--input") + 1]).read_bytes()
    assert f"Content-Length: {len(payload)}" in args
    digest = hashlib.sha256(payload).hexdigest()
    if os.getenv("GH_BAD_DIGEST"):
        digest = "0" * 64
    asset = {"id": asset_id, "name": name, "size": len(payload), "state": "uploaded",
             "digest": f"sha256:{digest}"}
    assets[release_id].append(asset)
    if name.endswith(".tar.gz") and os.getenv("GH_NEW_HEAD"):
        data["head"] = os.environ["GH_NEW_HEAD"]
    save()
    if os.getenv("GH_LOST_UPLOAD_RESPONSE"):
        fail("connection reset")
    output(asset)
if "/releases/" in route and method == "PATCH":
    release_id = int(route.rsplit("/", 1)[1])
    release = next(rel for rel in releases.values() if rel["id"] == release_id)
    assert release["tag_name"] == "test" and "body" in fields
    publish = fields["draft"] is False
    marker = fields["body"].rsplit("\n", 1)[-1]
    planned = json.loads(marker.removeprefix("<!-- abu-ci-test-v1 ")[:-4])
    # GitHub can detach a draft from its tag when PATCH omits tag_name.
    if not publish and "tag_name" not in fields:
        release.update(fields, tag_name="untagged-8d31ddf053c3d7a4f0cb")
        save()
        output(release)
    assert fields["tag_name"] == "test" and fields["prerelease"] is True and fields["make_latest"] == "false"
    if "test" in refs:
        assert fields.pop("target_commitish") == refs["test"]["sha"]
    else:
        assert fields["target_commitish"] == planned["pending"]["sha"]
    if publish:
        assert release["draft"] and fields["make_latest"] == "false"
        active = planned["active"]
        assert planned["pending"] is None and not planned["retired"]
        assert refs["test"]["sha"] == active["sha"]
        assert set(active["assets"]) <= {asset["name"] for asset in assets[str(release_id)]}
        prior_marker = release["body"].rsplit("\n", 1)[-1]
        prior = json.loads(prior_marker.removeprefix("<!-- abu-ci-test-v1 ")[:-4])
        assert not prior["retired"].keys() & {asset["name"] for asset in assets[str(release_id)]}
        if os.getenv("GH_PUBLISH_FAIL"):
            fail("HTTP 500: release switch failed")
        if os.getenv("GH_PUBLISH_FAIL_ONCE") and not data.get("publish_failed_once"):
            data["publish_failed_once"] = True
            save()
            fail("HTTP 500: release switch failed once")
        release.setdefault("published_at", "2026-12-27T00:00:00Z")
    elif not release["draft"] and os.getenv("GH_REJECT_HIDE"):
        fail("HTTP 422: Cannot convert release to draft")
    elif planned["pending"] is None and os.getenv("GH_PREPARE_FAIL"):
        fail("HTTP 500: draft preparation failed")
    release.update(fields)
    save()
    if publish and os.getenv("GH_LOST_PUBLISH_RESPONSE"):
        fail("connection reset")
    output(release)
fail(f"Unexpected gh invocation: {method} {route} {args}")
'''


class TestReleaseTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.gh = self.root / "gh"
        self.gh.write_text(FAKE_GH, encoding="utf-8")
        self.gh.chmod(0o755)
        self.folder, self.backend, self.windows = (
            self.root / folder for folder in ("dist", "backend", "windows")
        )
        for folder in (self.folder, self.backend, self.windows):
            folder.mkdir()
        self.apk = self.folder / "app-debug.apk"
        self.write_apk()
        binary = self.backend / "abu-linux-amd64"
        binary.write_bytes(b"\x7fELF\x02\x01" + b"test backend")
        self.sums = self.backend / "SHA256SUMS"
        self.sums.write_text(f"{self.digest(binary)}  {binary.name}\n", encoding="ascii")
        self.archive = self.windows / f"Abu-Desktop-v0.1.2-Windows-x64-{MAIN_SHA[:12]}.zip"
        self.windows_sums = self.archive.with_suffix(".zip.sha256")
        self.write_windows()
        self.write_state({
            "head": MAIN_SHA, "refs": {}, "releases": {}, "assets": {},
            "compare": {
                "status": "ahead",
                "files": [
                    {"filename": "desktop/src/main.nim"},
                    {"filename": "backend/internal/httpapi/new.go",
                     "previous_filename": "android/app/src/main/kotlin/local/abu/Old.kt"},
                ],
                "commits": [{"commit": {"message": "跨端聊天 *bold* @somebody `safe`\n\n详情"}}],
            },
        })

    @staticmethod
    def digest(path):
        return hashlib.sha256(path.read_bytes()).hexdigest()

    def write_apk(self, package="local.abu.debug"):
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", package.encode("utf-16-le"))
            archive.writestr("classes.dex", bytes(1 << 20))

    def write_windows(self, platform="windows-amd64"):
        with zipfile.ZipFile(self.archive, "w") as archive:
            archive.writestr("abu.exe", b"desktop")
            archive.writestr("abu-setup.exe", b"setup")
            archive.writestr("platform", platform + "\n")
        self.windows_sums.write_text(f"{self.digest(self.archive)}  {self.archive.name}\n", encoding="ascii")

    def state(self):
        return json.loads((self.root / "state.json").read_text())

    def write_state(self, state):
        (self.root / "state.json").write_text(json.dumps(state))

    def calls(self):
        log = self.root / "calls.jsonl"
        return [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []

    def mutations(self):
        return [call for call in self.calls() if call[1:2] == ["-X"]]

    def seed_release(self, tag, sha=OTHER_SHA, draft=False, prerelease=True):
        state = self.state()
        release_id = len(state["releases"]) + 10
        state["releases"][tag] = dict(id=release_id, tag_name=tag, draft=draft, prerelease=prerelease,
                                      body=f"- 源码提交：`{sha}`（main）")
        state["refs"][tag] = {"type": "commit", "sha": sha}
        state["assets"][str(release_id)] = [{"id": release_id, "name": f"{tag}-old.apk", "state": "uploaded"}]
        self.write_state(state)

    def set_head(self, sha):
        state = self.state()
        state["head"] = sha
        self.write_state(state)

    def checkout_windows(self, sha):
        self.archive.unlink()
        self.windows_sums.unlink()
        self.archive = self.windows / f"Abu-Desktop-v0.1.2-Windows-x64-{sha[:12]}.zip"
        self.windows_sums = self.archive.with_suffix(".zip.sha256")
        self.write_windows()

    def run_publish(self, *, build=501, attempt=2, run_id=777, sha=MAIN_SHA, **flags):
        env = {key: value for key, value in os.environ.items()
               if key not in ("GH_TOKEN", "GITHUB_TOKEN", "GH_CONFIG_DIR", "GH_HOST")}
        env.update(ABU_TEST_GH_ROOT=str(self.root), PATH=str(self.root) + os.pathsep + env["PATH"])
        env.update(flags)
        return subprocess.run([
            sys.executable, "-B", str(SCRIPT), "publish", "--repository", REPOSITORY,
            "--folder", str(self.folder), "--backend-folder", str(self.backend),
            "--windows-folder", str(self.windows), "--run-id", str(run_id), "--attempt",
            str(attempt), "--build-number", str(build), "--sha", sha,
        ], capture_output=True, text=True, timeout=35, env=env)

    def publish(self, **kwargs):
        result = self.run_publish(**kwargs)
        self.assertEqual(0, result.returncode, result.stderr)
        return self.state()

    def assert_refused(self, message, **kwargs):
        result = self.run_publish(**kwargs)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(message, result.stderr)

    def interrupt_with_apk_starter(self):
        self.assert_refused("HTTP 502: Upload left a starter asset", GH_APK_STARTER="1")
        state = self.state()
        return state, str(state["releases"][TAG]["id"])

    @staticmethod
    def release_state(release):
        marker = release["body"].rsplit("\n", 1)[-1]
        return json.loads(marker.removeprefix(ci_test_apk.STATE_PREFIX)[:-4])

    def prepare_next(self):
        self.set_head(OTHER_SHA)
        self.checkout_windows(OTHER_SHA)

    def test_first_release_uses_three_exact_assets_and_a_non_latest_tag(self):
        state = self.publish(GH_HIDE_DRAFT="1")
        release = state["releases"][TAG]
        active = self.release_state(release)["active"]
        self.assertEqual({"type": "commit", "sha": MAIN_SHA}, state["refs"][TAG])
        self.assertEqual(MAIN_SHA, active["sha"])
        self.assertFalse(release["draft"])
        self.assertTrue(release["prerelease"])
        self.assertEqual("false", release["make_latest"])
        self.assertEqual([
            (self.archive.stem + "-b501-r2.zip", "sha256:" + self.digest(self.archive)),
            (APK_NAME, "sha256:" + self.digest(self.apk)),
            ("Abu-Server-Linux-x86_64-Test-b501-r2.tar.gz",
             "sha256:" + self.digest(self.folder / ci_test_apk.server_asset_name(501, 2))),
        ], [(asset["name"], asset["digest"]) for asset in state["assets"][str(release["id"])]])
        for line in release["body"].splitlines()[:3]:
            self.assertIn("/releases/download/test/", line)
        for expected in (self.digest(self.archive), "/actions/runs/777/attempts/2", MAIN_SHA, "首次发布"):
            self.assertIn(expected, release["body"])

    def test_next_main_switches_same_release_after_upload_then_prunes_only_owned_old_assets(self):
        for tag in ("android-test", "test-b19-r1", "v1.0.0", "commit-build"):
            self.seed_release(tag, prerelease=tag != "v1.0.0")
        history = self.state()
        first = self.publish()
        release_id = str(first["releases"][TAG]["id"])
        unknown = {"id": 999, "name": "Abu-Android-Test-b1-r1.apk", "state": "uploaded", "size": 120}
        first["assets"][release_id].append(unknown)
        self.write_state(first)
        self.prepare_next()
        before = len(self.mutations())
        updated = self.publish(**NEXT_BUILD)
        release = updated["releases"][TAG]
        self.assertEqual(release_id, str(release["id"]))
        self.assertEqual(set(first["releases"]), set(updated["releases"]))
        self.assertEqual(OTHER_SHA, updated["refs"][TAG]["sha"])
        self.assertEqual(OTHER_SHA, self.release_state(release)["active"]["sha"])
        self.assertEqual(4, len(updated["assets"][release_id]))
        self.assertIn(unknown, updated["assets"][release_id])
        self.assertIn(f"/compare/{MAIN_SHA}...{OTHER_SHA}", release["body"])
        for expected in ("桌面应用", "Android 应用", "Go 服务端", "`跨端聊天 *bold* @somebody safe`"):
            self.assertIn(expected, release["body"])
        writes = self.mutations()[before:]
        self.assertEqual(["PATCH", "POST", "POST", "POST", "PATCH", "PATCH", "DELETE", "DELETE", "DELETE", "PATCH"],
                         [call[2] for call in writes])
        self.assertIn("draft=true", writes[0])
        self.assertIn("force=false", writes[4])
        self.assertIn("draft=true", writes[5])
        self.assertIn("draft=false", writes[-1])
        for table in ("refs", "releases", "assets"):
            self.assertEqual(history[table], {key: updated[table][key] for key in history[table]})

    def test_old_head_old_attempt_and_duplicate_cannot_roll_back_or_write(self):
        recent = self.publish(attempt=3)
        before = len(self.mutations())
        self.assertEqual(recent, self.publish())  # same SHA, lower attempt
        self.assertEqual(recent, self.publish(attempt=3))  # exact duplicate
        self.assertEqual(before, len(self.mutations()))
        self.set_head(OTHER_SHA)
        stale = self.state()
        self.assertEqual(stale, self.publish(attempt=4))  # SHA no longer at main HEAD
        self.assertEqual(before, len(self.mutations()))

    def test_duplicate_build_with_public_tag_404_fails_without_writes(self):
        published = self.publish()
        before = len(self.mutations())
        result = self.run_publish(GH_PUBLIC_TAG_NOT_FOUND="1")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("无法核实重新公开的 test 发行与 Tag", result.stderr)
        self.assertNotIn("test 已是本次构建", result.stdout)
        self.assertEqual(published, self.state())
        self.assertEqual(before, len(self.mutations()))

    def test_same_sha_rerun_uses_new_windows_name_without_moving_tag(self):
        prior = self.publish()
        before = len(self.mutations())
        current = self.publish(attempt=3)
        release_id = str(current["releases"][TAG]["id"])
        old_windows = prior["assets"][release_id][0]
        new_windows = current["assets"][release_id][0]
        self.assertNotEqual(old_windows["name"], new_windows["name"])
        self.assertEqual(old_windows["digest"], new_windows["digest"])
        self.assertIn("同一个提交（重跑构建）", current["releases"][TAG]["body"])
        self.assertFalse(any("/git/refs" in call[3] for call in self.mutations()[before:]))

    def test_head_change_during_upload_keeps_old_tag_links_and_assets(self):
        first = self.publish()
        release_id = str(first["releases"][TAG]["id"])
        unknown = {"id": 999, "name": "untouched.txt", "state": "uploaded", "size": 100}
        first["assets"][release_id].append(unknown)
        self.write_state(first)
        self.prepare_next()
        newer = self.publish(**NEXT_BUILD, GH_NEW_HEAD="d" * 40)
        release = newer["releases"][TAG]
        self.assertEqual(first["releases"][TAG]["body"].splitlines()[:3], release["body"].splitlines()[:3])
        self.assertEqual(MAIN_SHA, newer["refs"][TAG]["sha"])
        self.assertFalse(release["draft"])
        self.assertIsNone(self.release_state(release)["pending"])
        self.assertEqual(first["assets"][str(release["id"])], newer["assets"][str(release["id"])])
        self.assertEqual(release_id, str(release["id"]))

    def test_upload_502_removes_registered_starter_and_restores_old_release(self):
        first = self.publish()
        self.prepare_next()
        self.assert_refused("HTTP 502: Upload left a starter asset", **NEXT_BUILD, GH_APK_STARTER="1")
        interrupted = self.state()
        release_id = str(first["releases"][TAG]["id"])
        self.assertFalse(interrupted["releases"][TAG]["draft"])
        self.assertEqual(first["releases"][TAG], interrupted["releases"][TAG])
        self.assertEqual(first["refs"], interrupted["refs"])
        self.assertEqual(first["assets"][release_id], interrupted["assets"][release_id])
        published = self.publish(**NEXT_BUILD)
        self.assertEqual(3, len(published["assets"][release_id]))
        self.assertEqual(OTHER_SHA, published["refs"][TAG]["sha"])

    def test_restart_finishes_switch_after_tag_moved_without_reupload_or_rollback(self):
        first = self.publish()
        self.prepare_next()
        before = len(self.mutations())
        self.assert_refused("HTTP 500: release switch failed", **NEXT_BUILD, GH_PUBLISH_FAIL="1")
        interrupted = self.state()
        release = interrupted["releases"][TAG]
        self.assertTrue(release["draft"])
        self.assertEqual(first["releases"][TAG]["id"], release["id"])
        self.assertEqual(first["releases"][TAG]["published_at"], release["published_at"])
        self.assertEqual(OTHER_SHA, interrupted["refs"][TAG]["sha"])
        self.assertEqual(3, len(interrupted["assets"][str(release["id"])]))
        self.assertEqual(2, sum("draft=false" in call for call in self.mutations()[before:]))
        self.assertEqual(OTHER_SHA, self.release_state(release)["active"]["sha"])
        before = len(self.mutations())
        result = self.publish(**NEXT_BUILD)
        self.assertEqual(OTHER_SHA, self.release_state(result["releases"][TAG])["active"]["sha"])
        self.assertEqual(["PATCH"], [call[2] for call in self.mutations()[before:]])

    def test_rebound_b20_draft_can_reopen_then_advance_the_same_release(self):
        b20 = {"build": 20, "attempt": 1, "run_id": 52119981922}
        self.assert_refused("HTTP 500: release switch failed", **b20, GH_PUBLISH_FAIL="1")
        checkpoint = self.state()
        draft = checkpoint["releases"][TAG]
        release_id = str(draft["id"])
        journal = self.release_state(draft)
        self.assertTrue(draft["draft"])
        self.assertEqual(TAG, draft["tag_name"])
        self.assertEqual(20, journal["active"]["build"])
        self.assertIsNone(journal["pending"])
        self.assertEqual(3, len(checkpoint["assets"][release_id]))

        before = len(self.mutations())
        reopened = self.publish(**b20)
        self.assertFalse(reopened["releases"][TAG]["draft"])
        self.assertEqual(checkpoint["assets"], reopened["assets"])
        self.assertEqual(checkpoint["refs"], reopened["refs"])
        self.assertEqual(["PATCH"], [call[2] for call in self.mutations()[before:]])

        self.prepare_next()
        updated = self.publish(**dict(NEXT_BUILD, build=21))
        release = updated["releases"][TAG]
        self.assertEqual(draft["id"], release["id"])
        self.assertEqual(TAG, release["tag_name"])
        self.assertTrue(release["prerelease"])
        self.assertEqual("false", release["make_latest"])
        self.assertEqual(MAIN_SHA, release["target_commitish"])  # GitHub may retain the original value.
        self.assertEqual(OTHER_SHA, updated["refs"][TAG]["sha"])
        self.assertEqual(OTHER_SHA, self.release_state(release)["active"]["sha"])
        self.assertEqual(3, len(updated["assets"][release_id]))

    def test_single_publish_500_after_tag_move_retries_once_and_opens_same_release(self):
        first = self.publish()
        self.prepare_next()
        before = len(self.mutations())
        current = self.publish(**NEXT_BUILD, GH_PUBLISH_FAIL_ONCE="1")
        release = current["releases"][TAG]
        self.assertEqual(first["releases"][TAG]["id"], release["id"])
        self.assertFalse(release["draft"])
        self.assertEqual(OTHER_SHA, self.release_state(release)["active"]["sha"])
        self.assertEqual(2, sum("draft=false" in call for call in self.mutations()[before:]))

    def test_prepare_patch_500_after_tag_move_keeps_both_sets_hidden_until_retry(self):
        first = self.publish()
        self.prepare_next()
        before = len(self.mutations())
        self.assert_refused("HTTP 500: draft preparation failed", **NEXT_BUILD, GH_PREPARE_FAIL="1")
        interrupted = self.state()
        draft = interrupted["releases"][TAG]
        self.assertTrue(draft["draft"])
        self.assertEqual(first["releases"][TAG]["body"].splitlines()[:3], draft["body"].splitlines()[:3])
        self.assertEqual(OTHER_SHA, interrupted["refs"][TAG]["sha"])
        self.assertEqual(6, len(interrupted["assets"][str(draft["id"])]))
        writes = self.mutations()[before:]
        self.assertFalse(any("draft=false" in call for call in writes))
        self.assertEqual(3, sum("draft=true" in call for call in writes))  # hide + two attempts
        result = self.publish(**NEXT_BUILD)
        self.assertFalse(result["releases"][TAG]["draft"])
        self.assertEqual(3, len(result["assets"][str(draft["id"])]))

    def test_stale_first_build_removes_its_packages_without_creating_tag(self):
        result = self.publish(GH_NEW_HEAD=OTHER_SHA)
        draft = result["releases"][TAG]
        self.assertTrue(draft["draft"])
        self.assertNotIn(TAG, result["refs"])
        self.assertEqual([], result["assets"][str(draft["id"])])
        self.checkout_windows(OTHER_SHA)
        current = self.publish(**NEXT_BUILD)
        self.assertEqual(draft["id"], current["releases"][TAG]["id"])
        self.assertEqual(OTHER_SHA, current["refs"][TAG]["sha"])

    def test_api_rejection_of_draft_transition_prevents_asset_and_tag_changes(self):
        self.publish()
        self.prepare_next()
        snapshot = self.state()
        before = len(self.mutations())
        self.assert_refused("HTTP 422: Cannot convert release to draft", **NEXT_BUILD, GH_REJECT_HIDE="1")
        self.assertEqual(snapshot, self.state())
        writes = self.mutations()[before:]
        self.assertEqual(1, len(writes))
        self.assertIn("draft=true", writes[0])

    def test_draft_must_disappear_from_public_lookup_before_any_other_write(self):
        old = self.publish()
        self.prepare_next()
        before = len(self.mutations())
        self.assert_refused("尚可公开读取", **NEXT_BUILD, GH_DRAFT_PUBLICLY_VISIBLE="1")
        blocked = self.state()
        self.assertEqual(old["refs"], blocked["refs"])
        self.assertEqual(old["assets"], blocked["assets"])
        self.assertTrue(blocked["releases"][TAG]["draft"])
        self.assertEqual(old["releases"][TAG]["published_at"], blocked["releases"][TAG]["published_at"])
        self.assertEqual(1, len(self.mutations()[before:]))
        current = self.publish(**NEXT_BUILD)
        self.assertFalse(current["releases"][TAG]["draft"])
        self.assertEqual(OTHER_SHA, self.release_state(current["releases"][TAG])["active"]["sha"])

    def test_cleanup_failure_is_retried_without_switching_or_reuploading(self):
        self.publish()
        self.prepare_next()
        self.assert_refused("HTTP 500: delete failed", **NEXT_BUILD, GH_DELETE_FAIL="1")
        current = self.state()
        self.assertTrue(current["releases"][TAG]["draft"])
        self.assertEqual(OTHER_SHA, self.release_state(current["releases"][TAG])["active"]["sha"])
        before = len(self.mutations())
        self.publish(**NEXT_BUILD)
        self.assertEqual(["DELETE", "DELETE", "DELETE", "PATCH"], [call[2] for call in self.mutations()[before:]])

    def test_changed_retirement_asset_is_preserved_and_release_stays_hidden(self):
        self.publish()
        self.prepare_next()
        self.assert_refused("HTTP 500: delete failed", **NEXT_BUILD, GH_DELETE_FAIL="1")
        current = self.state()
        release = current["releases"][TAG]
        self.assertTrue(release["draft"])
        current["assets"][str(release["id"])][0]["id"] = 999
        self.write_state(current)
        before = len(self.mutations())
        self.assert_refused("ID 或内容已变更", **NEXT_BUILD)
        self.assertEqual(current, self.state())
        self.assertEqual(before, len(self.mutations()))

    def test_newer_main_finishes_interrupted_switch_then_publishes_its_own_build(self):
        self.publish()
        self.prepare_next()
        self.assert_refused("HTTP 500: release switch failed", **NEXT_BUILD, GH_PUBLISH_FAIL="1")
        sha = "c" * 40
        self.set_head(sha)
        self.checkout_windows(sha)
        current = self.publish(build=503, attempt=1, run_id=779, sha=sha)
        self.assertEqual(sha, current["refs"][TAG]["sha"])
        self.assertIn(f"/compare/{OTHER_SHA}...{sha}", current["releases"][TAG]["body"])
        self.assertEqual(3, len(current["assets"][str(current["releases"][TAG]["id"])]))

    def test_newer_main_supersedes_unfinished_upload_and_prunes_its_known_assets_after_switch(self):
        self.publish()
        self.prepare_next()
        self.assert_refused("恢复未确认", **NEXT_BUILD, GH_APK_STARTER="1", GH_DELETE_FAIL="1")
        self.assertTrue(self.state()["releases"][TAG]["draft"])
        sha = "c" * 40
        self.set_head(sha)
        self.checkout_windows(sha)
        current = self.publish(build=503, attempt=1, run_id=779, sha=sha)
        self.assertEqual(sha, current["refs"][TAG]["sha"])
        self.assertEqual(3, len(current["assets"][str(current["releases"][TAG]["id"])]))

    def test_non_fast_forward_is_rejected_even_when_candidate_is_main_head(self):
        first = self.publish()
        self.prepare_next()
        state = self.state()
        state["compare"]["status"] = "diverged"
        self.write_state(state)
        before = len(self.mutations())
        self.assert_refused("只能快进", **NEXT_BUILD)
        staged = self.state()
        self.assertEqual(first["refs"], staged["refs"])
        self.assertEqual(first["assets"], staged["assets"])
        writes = self.mutations()[before:]
        staged_body = next(arg.removeprefix("body=") for arg in writes[0] if arg.startswith("body="))
        pending = self.release_state({"body": staged_body})["pending"]
        self.assertIn("不在当前历史里（diverged）", pending["summary"][0])
        self.assertFalse(any("/git/refs" in call[3] for call in writes))

    def test_remote_non_fast_forward_rejection_keeps_previous_links(self):
        first = self.publish()
        self.prepare_next()
        self.assert_refused("non-zero exit status", **NEXT_BUILD, GH_REJECT_REF_UPDATE="1")
        current = self.state()
        self.assertEqual(first["refs"], current["refs"])
        self.assertEqual(first["releases"][TAG]["body"].splitlines()[:3],
                         current["releases"][TAG]["body"].splitlines()[:3])

    def test_ref_or_release_without_channel_ownership_cannot_be_adopted(self):
        self.seed_release(TAG, sha=MAIN_SHA)
        self.assert_refused("拒绝接管")
        state = self.state()
        state["releases"].clear()
        self.write_state(state)
        self.assert_refused("已有 test Tag")
        self.assertEqual([], self.mutations())

    def test_unexpected_tag_and_same_build_collision_are_read_only(self):
        first = self.publish()
        before = len(self.mutations())
        self.assert_refused("构建号与已有 run 或提交冲突", run_id=778)
        self.write_apk()
        with zipfile.ZipFile(self.apk, "a") as archive:
            archive.writestr("extra.txt", "different build bytes")
        self.assert_refused("资产内容与已有记录冲突")
        first["refs"][TAG]["sha"] = OTHER_SHA
        self.write_state(first)
        self.assert_refused("指向本渠道发行记录之外")
        self.assertEqual(before, len(self.mutations()))

    def test_existing_unknown_candidate_name_is_never_overwritten(self):
        first = self.publish()
        release_id = str(first["releases"][TAG]["id"])
        first["assets"][release_id].append(
            {"id": 999, "name": "Abu-Android-Test-b502-r1.apk", "size": 0, "state": "starter"})
        self.write_state(first)
        self.prepare_next()
        before = len(self.mutations())
        self.assert_refused("未登记的同名资产", **NEXT_BUILD)
        self.assertEqual(before, len(self.mutations()))

    def test_anomalous_starter_metadata_and_changed_release_prevent_deletion(self):
        interrupted, release_id = self.interrupt_with_apk_starter()
        windows, starter = interrupted["assets"][release_id]
        self.assert_refused("拒绝接管", GH_REFRESH_CHANGED="1")
        before = len(self.mutations())
        for changes, error in (
            ({"size": 1}, "与本次发行记录不一致"),
            ({"size": False}, "与本次发行记录不一致"),
            ({"state": "uploaded"}, "与本次发行记录不一致"),
            ({"digest": "sha256:" + "0" * 64}, "与本次发行记录不一致"),
            ({"id": 0}, "ID 无效或重复"),
            ({"id": str(starter["id"])}, "ID 无效或重复"),
            ({"id": windows["id"]}, "ID 无效或重复"),
        ):
            with self.subTest(changes=changes):
                interrupted["assets"][release_id] = [windows, dict(starter, **changes)]
                self.write_state(interrupted)
                self.assert_refused(error)
                self.assertEqual(before, len(self.mutations()))
        interrupted["assets"][release_id] = [windows, starter, dict(starter, id=999)]
        self.write_state(interrupted)
        self.assert_refused("ID 无效或重复")
        self.assertEqual(before, len(self.mutations()))

    def test_second_502_does_not_retry_in_a_loop(self):
        self.interrupt_with_apk_starter()
        before = len(self.mutations())
        self.assert_refused("HTTP 502: Upload left a starter asset", GH_APK_STARTER="1")
        self.assertEqual(["DELETE", "POST"], [call[2] for call in self.mutations()[before:]])

    def test_first_draft_and_ref_recover_after_lost_responses(self):
        self.assert_refused("non-zero exit status", GH_LOST_CREATE_RESPONSE="1")
        draft = self.state()["releases"][TAG]
        self.assertTrue(draft["draft"])
        current = self.publish(GH_LOST_UPLOAD_RESPONSE="1", GH_LOST_TAG_RESPONSE="1", GH_LOST_PUBLISH_RESPONSE="1")
        before = len(self.mutations())
        self.assertEqual(current, self.publish())
        self.assertEqual(draft["id"], current["releases"][TAG]["id"])
        self.assertEqual([], self.mutations()[before:])

    def test_bad_remote_digest_and_public_corruption_refuse_switch_without_pruning(self):
        self.assert_refused("与本次发行记录不一致", GH_BAD_DIGEST="1")
        self.assertTrue(self.state()["releases"][TAG]["draft"])
        self.assertFalse(any(call[2] == "DELETE" for call in self.mutations()))

    def test_public_assets_are_never_repaired_as_starters(self):
        current = self.publish()
        release_id = str(current["releases"][TAG]["id"])
        current["assets"][release_id][1].update(size=0, state="starter", digest=None)
        self.write_state(current)
        before = len(self.mutations())
        self.assert_refused("与本次发行记录不一致")
        self.assertEqual(before, len(self.mutations()))
        self.assertEqual(current, self.state())

    def test_summary_classifies_build_docs_and_test_files_without_app_changes(self):
        self.publish()
        self.prepare_next()
        state = self.state()
        state["compare"]["files"] = [{"filename": path} for path in (
            ".github/workflows/ci.yml", "android/README.md", "docs/backend-build.md",
            "scripts/ci_test_apk.py", "android/app/build.gradle.kts",
            "android/app/src/test/java/local/abu/AppNavigationTest.kt",
            "android/shared/src/commonTest/kotlin/XTest.kt", "backend/internal/httpapi/handler_test.go",
        )]
        self.write_state(state)
        body = self.publish(**NEXT_BUILD)["releases"][TAG]["body"]
        self.assertIn("本次改动范围：构建与测试（`.github/`、`scripts/`、Gradle 与测试）、文档。", body)
        self.assertIn("未改桌面应用、Android 应用与 Go 服务端的功能代码", body)

    def test_summary_distinguishes_missing_baseline_from_first_release(self):
        summary = ci_test_apk.build_summary(REPOSITORY, None, MAIN_SHA, False)
        self.assertIn("没找到上一成功版本的源提交", summary[0])
        self.assertNotIn("首次发布", summary[0])

    def test_missing_tampered_or_wrong_windows_package_fails_before_gh(self):
        self.windows_sums.unlink()
        self.assert_refused("内层 ZIP")
        self.windows_sums.write_text(f"{'0' * 64}  {self.archive.name}\n")
        self.assert_refused("Windows ZIP 的 SHA-256")
        self.write_windows(platform="linux-amd64")
        self.assert_refused("缺少 Windows x64 安装包内容")
        self.assertEqual([], self.calls())

    def test_wrong_windows_sha_suffix_fails_before_gh(self):
        self.archive.rename(self.archive.with_name(self.archive.name.replace(MAIN_SHA[:12], OTHER_SHA[:12])))
        self.assert_refused("本提交的内层 ZIP")
        self.assertEqual([], self.calls())

    def test_apk_and_server_checks_are_still_required(self):
        self.write_apk(package="local.abu")
        self.assert_refused("没有测试包名")
        self.write_apk()
        self.sums.write_text("0" * 64 + "  abu-linux-amd64\n")
        self.assert_refused("SHA256SUMS 与二进制哈希不一致")
        self.assertEqual([], self.calls())

    def test_backend_manifest_anomalies_fail_before_gh(self):
        original = self.sums.read_text()
        for contents, error in (
            (original + original, "SHA256SUMS 必须恰好一行"),
            ("", "SHA256SUMS 必须恰好一行"),
            (original.replace("abu-linux-amd64", "another-binary"), "SHA256SUMS 行必须是"),
            (original.upper().replace("ABU-LINUX-AMD64", "abu-linux-amd64"), "不是 64 位小写十六进制"),
        ):
            with self.subTest(contents=contents):
                self.sums.write_text(contents)
                self.assert_refused(error)
        self.sums.unlink()
        self.assert_refused("找不到 SHA256SUMS")
        (self.backend / "abu-linux-amd64").unlink()
        self.assert_refused("找不到后端产物")
        self.assertEqual([], self.calls())

    def test_invalid_build_cannot_create_release(self):
        self.assert_refused("build number 必须是正整数", build=0)
        self.assertEqual([], self.calls())

    def test_server_archive_preserves_mode_and_is_deterministic(self):
        first, digest = ci_test_apk.build_backend_archive(self.backend, self.root / "first", 501, 2)
        second, other_digest = ci_test_apk.build_backend_archive(self.backend, self.root / "second", 501, 2)
        self.assertEqual(digest, other_digest)
        self.assertEqual(first.read_bytes(), second.read_bytes())
        with tarfile.open(first) as archive:
            self.assertEqual([("abu-linux-amd64", 0o755), ("SHA256SUMS", 0o644)],
                             [(item.name, item.mode) for item in archive.getmembers()])


if __name__ == "__main__":
    unittest.main()
