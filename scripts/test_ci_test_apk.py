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
TAG = "test-b501-r2"
APK_NAME = "Abu-Android-Test-b501-r2.apk"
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
if "/git/ref/tags/" in route:
    tag = route.rsplit("/", 1)[1]
    if tag not in refs:
        fail()
    output({"object": refs[tag]})
if route.endswith("/git/refs") and method == "POST":
    tag = fields["ref"].removeprefix("refs/tags/")
    if tag in refs:
        fail("HTTP 422: Tag exists")
    refs[tag] = {"sha": fields["sha"], "type": "commit"}
    save()
    if os.getenv("GH_LOST_TAG_RESPONSE"):
        fail("connection reset")
    output({"object": refs[tag]})
if "/releases/tags/" in route:
    release = releases.get(route.rsplit("/", 1)[1])
    if not release or release["draft"]:
        fail()
    output(release)
if route.endswith("/releases?per_page=100") and paginate:
    visible = [rel for rel in releases.values()
               if not (rel["draft"] and os.getenv("GH_HIDE_DRAFT"))]
    output([visible[:1], visible[1:]])
if route.endswith("/releases") and method == "POST":
    tag = fields["tag_name"]
    if tag in releases or refs[tag]["sha"] != fields["target_commitish"]:
        fail("HTTP 422: Release conflict")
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
    assert release["draft"] and release.get("published_at") is None
    assert asset["state"] == "starter" and asset["size"] == 0
    assets[str(release["id"])].remove(asset)
    save()
    sys.exit(0)
if "/releases/" in route and method == "GET":
    release_id = int(route.rsplit("/", 1)[1])
    release = next(rel for rel in releases.values() if rel["id"] == release_id)
    if os.getenv("GH_REFRESH_PUBLIC"):
        release = dict(release, draft=False)
    output(release)
if route.startswith("https://uploads.github.com/repos/SatoriTours/abu/releases/") and method == "POST":
    release_id, tail = route.split("/")[-2:]
    assert next(rel for rel in releases.values() if rel["id"] == int(release_id))["draft"]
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
    save()
    if os.getenv("GH_LOST_UPLOAD_RESPONSE"):
        fail("connection reset")
    output(asset)
if "/releases/" in route and method == "PATCH":
    release_id = int(route.rsplit("/", 1)[1])
    release = next(rel for rel in releases.values() if rel["id"] == release_id)
    assert len(assets[str(release_id)]) == 3 and release["draft"]
    assert fields == {"draft": False, "make_latest": "false"}
    release.update(fields)
    save()
    if os.getenv("GH_LOST_PUBLISH_RESPONSE"):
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
            "refs": {}, "releases": {}, "assets": {},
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
        state["assets"][str(release_id)] = [{"name": f"{tag}-old.apk", "state": "uploaded"}]
        self.write_state(state)

    def run_publish(self, *, build=501, attempt=2, run_id=777, **flags):
        env = {key: value for key, value in os.environ.items()
               if key not in ("GH_TOKEN", "GITHUB_TOKEN", "GH_CONFIG_DIR", "GH_HOST")}
        env.update(ABU_TEST_GH_ROOT=str(self.root), PATH=str(self.root) + os.pathsep + env["PATH"])
        env.update(flags)
        return subprocess.run([
            sys.executable, "-B", str(SCRIPT), "publish", "--repository", REPOSITORY,
            "--folder", str(self.folder), "--backend-folder", str(self.backend),
            "--windows-folder", str(self.windows), "--run-id", str(run_id), "--attempt",
            str(attempt), "--build-number", str(build), "--sha", MAIN_SHA,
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

    def test_first_release_uses_three_exact_assets_and_a_pinned_non_latest_tag(self):
        state = self.publish(GH_HIDE_DRAFT="1")
        release = state["releases"][TAG]
        self.assertEqual({"type": "commit", "sha": MAIN_SHA}, state["refs"][TAG])
        self.assertEqual(MAIN_SHA, release["target_commitish"])
        self.assertFalse(release["draft"])
        self.assertTrue(release["prerelease"])
        self.assertEqual("false", release["make_latest"])
        self.assertEqual([
            (self.archive.name, "sha256:" + self.digest(self.archive)),
            (APK_NAME, "sha256:" + self.digest(self.apk)),
            ("Abu-Server-Linux-x86_64-Test-b501-r2.tar.gz",
             "sha256:" + self.digest(self.folder / ci_test_apk.server_asset_name(501, 2))),
        ], [(asset["name"], asset["digest"]) for asset in state["assets"][str(release["id"])]])
        for line in release["body"].splitlines()[:3]:
            self.assertIn(f"/releases/download/{TAG}/", line)
        for expected in (self.digest(self.archive), "/actions/runs/777/attempts/2", MAIN_SHA, "首次发布"):
            self.assertIn(expected, release["body"])

    def test_delayed_build_and_rerun_do_not_change_any_previous_release(self):
        self.seed_release("android-test")
        self.seed_release("v1.0.0", prerelease=False)
        newer = self.publish(build=503, attempt=1, run_id=900)
        older = self.publish(build=501, attempt=1)
        rerun = self.publish()
        self.assertEqual({"android-test", "v1.0.0", "test-b503-r1", "test-b501-r1", TAG},
                         set(rerun["releases"]))
        for original in (newer, older):
            for table in ("refs", "releases", "assets"):
                self.assertEqual(original[table], {key: rerun[table][key] for key in original[table]})
        self.assertIn("同一个提交（重跑构建）", rerun["releases"][TAG]["body"])
        self.assertFalse(any("/commits/main" in arg or arg == "DELETE" for call in self.calls() for arg in call))

    def test_summary_uses_closest_earlier_public_build_and_keeps_title_safe(self):
        self.seed_release("android-test", sha="c" * 40)
        self.seed_release("test-b499-r12")
        self.seed_release("test-b500-r1", sha="d" * 40, draft=True)
        self.seed_release("test-b503-r1", sha="e" * 40)
        body = self.publish()["releases"][TAG]["body"]
        for expected in ("桌面应用", "Android 应用", "Go 服务端", "`跨端聊天 *bold* @somebody safe`",
                         f"/compare/{OTHER_SHA}...{MAIN_SHA}"):
            self.assertIn(expected, body)

    def test_legacy_summary_falls_back_to_compare_link(self):
        self.seed_release("android-test")
        body = self.publish(GH_COMPARE_FAIL="1")["releases"][TAG]["body"]
        self.assertIn("无法自动对比", body)
        self.assertIn(f"/compare/{OTHER_SHA}...{MAIN_SHA}", body)

    def test_summary_classifies_build_and_documentation_without_app_changes(self):
        self.seed_release("android-test")
        state = self.state()
        state["compare"]["files"] = [{"filename": path} for path in (
            ".github/workflows/ci.yml", "android/README.md", "docs/backend-build.md",
            "scripts/ci_test_apk.py", "scripts/test_ci_test_apk.py", "scripts/test_workflows.py",
        )]
        self.write_state(state)
        body = self.publish()["releases"][TAG]["body"]
        self.assertIn("本次改动范围：构建与测试（`.github/`、`scripts/`、Gradle 与测试）、文档。", body)
        self.assertIn("未改桌面应用、Android 应用与 Go 服务端的功能代码", body)

    def test_summary_classifies_android_config_and_tests_as_build(self):
        self.seed_release("android-test")
        state = self.state()
        state["compare"]["files"] = [{"filename": path} for path in (
            "android/app/build.gradle.kts", "android/app/src/test/java/local/abu/AppNavigationTest.kt",
            "android/shared/src/commonTest/kotlin/XTest.kt", "backend/internal/httpapi/handler_test.go",
        )]
        self.write_state(state)
        body = self.publish()["releases"][TAG]["body"]
        self.assertIn("本次改动范围：构建与测试（`.github/`、`scripts/`、Gradle 与测试）。", body)
        self.assertIn("未改桌面应用、Android 应用与 Go 服务端的功能代码", body)

    def test_summary_for_diverged_history_links_complete_comparison(self):
        self.seed_release("android-test")
        state = self.state()
        state["compare"]["status"] = "diverged"
        self.write_state(state)
        body = self.publish()["releases"][TAG]["body"]
        self.assertIn("不在当前历史里（diverged）", body)
        self.assertIn(f"/compare/{OTHER_SHA}...{MAIN_SHA}", body)
        self.assertNotIn("本次改动范围", body)

    def test_summary_with_old_release_without_baseline_is_not_first_release(self):
        self.seed_release("android-test")
        state = self.state()
        state["releases"]["android-test"]["body"] = "旧版发布说明"
        self.write_state(state)
        body = self.publish()["releases"][TAG]["body"]
        self.assertIn("没找到上一成功版本的源提交", body)
        self.assertNotIn("首次发布", body)
        self.assertFalse(any("/compare/" in arg for call in self.calls() for arg in call))

    def test_retry_resumes_incomplete_draft_and_then_is_read_only(self):
        self.assert_refused("上传 Abu-Server", GH_UPLOAD_FAIL=".tar.gz")
        state = self.state()
        release = state["releases"][TAG]
        self.assertTrue(release["draft"])
        self.assertEqual(2, len(state["assets"][str(release["id"])]))
        before = len(self.mutations())
        published = self.publish()
        self.assertEqual(2, len(self.mutations()) - before)
        self.assertFalse(published["releases"][TAG]["draft"])
        before = len(self.mutations())
        self.assertEqual(published, self.publish())
        self.assertEqual(before, len(self.mutations()))

    def test_retry_replaces_only_the_apk_starter_then_publishes(self):
        self.seed_release("android-test")
        history = self.state()
        interrupted, release_id = self.interrupt_with_apk_starter()
        release = interrupted["releases"][TAG]
        self.assertTrue(release["draft"])
        windows, starter = interrupted["assets"][release_id]
        self.assertEqual((APK_NAME, 0, "starter"), (starter["name"], starter["size"], starter["state"]))

        before = len(self.mutations())
        published = self.publish()
        self.assertEqual(release["id"], published["releases"][TAG]["id"])
        self.assertFalse(published["releases"][TAG]["draft"])
        self.assertEqual(windows, published["assets"][release_id][0])
        self.assertEqual(3, len(published["assets"][release_id]))
        writes = self.mutations()[before:]
        self.assertEqual(["DELETE", "POST", "POST", "PATCH"], [call[2] for call in writes])
        self.assertEqual(f"repos/{REPOSITORY}/releases/assets/{starter['id']}", writes[0][3])
        for table in ("refs", "releases", "assets"):
            original = history[table]
            self.assertEqual(original, {key: published[table][key] for key in original})

    def test_a_second_502_stops_after_one_reupload(self):
        interrupted, release_id = self.interrupt_with_apk_starter()
        before = len(self.mutations())
        self.assert_refused("HTTP 502: Upload left a starter asset", GH_APK_STARTER="1")
        self.assertEqual(["DELETE", "POST"], [call[2] for call in self.mutations()[before:]])
        still_draft = self.state()
        self.assertTrue(still_draft["releases"][TAG]["draft"])
        self.assertEqual(interrupted["assets"][release_id][0], still_draft["assets"][release_id][0])
        self.assertEqual("starter", still_draft["assets"][release_id][1]["state"])

    def test_anomalous_starter_or_asset_list_prevents_any_deletion(self):
        interrupted, release_id = self.interrupt_with_apk_starter()
        windows, starter = interrupted["assets"][release_id]
        before = len(self.mutations())
        for changes, error in (
            ({"size": 1}, "与本地不一致"),
            ({"size": False}, "与本地不一致"),
            ({"state": "uploaded"}, "与本地不一致"),
            ({"digest": "sha256:" + "0" * 64}, "与本地不一致"),
            ({"id": 0}, "ID 无效或重复"),
            ({"id": str(starter["id"])}, "ID 无效或重复"),
            ({"id": windows["id"]}, "ID 无效或重复"),
            ({"name": "unknown.apk"}, "额外或重复"),
        ):
            with self.subTest(changes=changes):
                interrupted["assets"][release_id] = [windows, dict(starter, **changes)]
                self.write_state(interrupted)
                self.assert_refused(error)
                self.assertEqual(before, len(self.mutations()))
                self.assertEqual(interrupted, self.state())

        # 清单后面的异常也必须拦住前面的有效占位。
        for asset, error in ((dict(starter, id=999, name="unknown.apk"), "额外或重复"),
                             (dict(starter, id=999), "额外或重复"),
                             (dict(windows, id=999, name=ci_test_apk.server_asset_name(501, 2)),
                              "与本地不一致")):
            with self.subTest(asset=asset):
                interrupted["assets"][release_id] = [windows, starter, asset]
                self.write_state(interrupted)
                self.assert_refused(error)
                self.assertEqual(before, len(self.mutations()))
                self.assertEqual(interrupted, self.state())

    def test_starter_cleanup_requires_current_unpublished_draft_and_exact_tag(self):
        interrupted, _ = self.interrupt_with_apk_starter()
        before = len(self.mutations())
        self.assert_refused("构建身份不符", run_id=778)
        self.assert_refused("拒绝清理占位", GH_REFRESH_PUBLIC="1")
        self.assertEqual(interrupted, self.state())

        release = interrupted["releases"][TAG]
        release["draft"] = False
        self.write_state(interrupted)
        self.assert_refused("与本地不一致")
        self.assertEqual(interrupted, self.state())

        release["draft"] = True
        release["published_at"] = "2026-12-27T11:00:00Z"
        self.write_state(interrupted)
        self.assert_refused("拒绝清理占位")
        self.assertEqual(interrupted, self.state())

        release.pop("published_at")
        interrupted["refs"][TAG]["sha"] = OTHER_SHA
        self.write_state(interrupted)
        self.assert_refused("轻量 Tag")
        self.assertEqual(interrupted, self.state())
        self.assertEqual(before, len(self.mutations()))

    def test_lost_write_responses_recover_by_reading_observed_state(self):
        self.publish(GH_LOST_TAG_RESPONSE="1", GH_LOST_CREATE_RESPONSE="1",
                     GH_LOST_UPLOAD_RESPONSE="1", GH_LOST_PUBLISH_RESPONSE="1")

    def test_wrong_tag_ref_or_foreign_release_is_refused_without_writes(self):
        self.seed_release(TAG)
        self.assert_refused("发行状态或构建身份不符")
        state = self.state()
        state["releases"].clear()
        self.write_state(state)
        self.assert_refused("轻量 Tag")
        self.assertEqual([], self.mutations())

    def test_same_sha_and_tag_with_a_different_run_id_is_a_collision(self):
        original = self.publish()
        before = len(self.mutations())
        self.assert_refused("发行状态或构建身份不符", run_id=778)
        self.assertEqual(original, self.state())
        self.assertEqual(before, len(self.mutations()))

    def test_bad_remote_digest_stays_draft(self):
        self.assert_refused("状态、大小或 SHA-256 与本地不一致", GH_BAD_DIGEST="1")
        self.assertTrue(self.state()["releases"][TAG]["draft"])
        self.assertFalse(any("PATCH" in call for call in self.calls()))

    def test_existing_public_release_with_missing_or_changed_asset_is_not_repaired(self):
        published = self.publish()
        release_id = str(published["releases"][TAG]["id"])
        missing = published["assets"][release_id].pop()
        self.write_state(published)
        before = len(self.mutations())
        self.assert_refused("未包含全部三件资产")
        self.assertEqual(before, len(self.mutations()))
        self.assertEqual(published, self.state())
        published["assets"][release_id].append(dict(missing, digest="sha256:" + "0" * 64))
        self.write_state(published)
        self.assert_refused("与本地不一致")
        self.assertEqual(before, len(self.mutations()))
        self.assertEqual(published, self.state())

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
