import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import ci_release
from ci_release import (
    CERT_SHA256, COMMIT_BUILD_TAG, PACKAGE_NAME, SCHEMA,
    metadata_asset_name, published_stable_tags, validate_manifest, verify_stable_baseline,
    apk_name, base_version_of, build_info, package_apk, prepare, publish,
    publish_commit, publish_stable, should_mark_latest, should_update_pointer,
    update_manifest, validate_manifest, verify_apk, verify_stable_baseline,
    version_code,
)

SHA = "a" * 40

def _guard_gh_calls(original):
    """只拦截 gh 的可执行调用；aapt2/apksigner/git 等仍交给原实现。"""

    def guarded(*args, **kwargs):
        if args and os.path.basename(str(args[0])) == "gh":
            raise AssertionError("测试未模拟 gh 调用，CI 无 gh 登录会失败：" + " ".join(str(part) for part in args))
        return original(*args, **kwargs)

    return guarded


_GUARDED_PATCHERS = []


def setUpModule():
    """整个模块都禁止真实 gh：本机已登录也不能掩盖没模拟的调用。"""
    for name in ("run", "run_quiet"):
        patcher = patch("ci_release." + name, side_effect=_guard_gh_calls(getattr(ci_release, name)))
        patcher.start()
        _GUARDED_PATCHERS.append(patcher)


def tearDownModule():
    while _GUARDED_PATCHERS:
        _GUARDED_PATCHERS.pop().stop()




def info_for(channel="commit", count=1200, base="0.1.0", sha=SHA):
    return build_info(base, count, channel, sha)


def completed(code=0, stdout="", stderr=""):
    return subprocess.CompletedProcess([], code, stdout, stderr)


class VersionAllocationTest(unittest.TestCase):
    def test_commit_build_is_even_and_stable_is_next_odd(self):
        self.assertEqual(2400, version_code(1200, "commit"))
        self.assertEqual(2401, version_code(1200, "stable"))

    def test_codes_never_go_backwards_along_main_history(self):
        history = [version_code(n, channel) for n in range(1, 400) for channel in ("commit", "stable")]
        self.assertEqual(sorted(set(history)), history)
        self.assertLess(version_code(1200, "stable"), version_code(1201, "commit"))

    def test_invalid_inputs_are_rejected(self):
        for channel in ("beta", "", None):
            with self.assertRaises(ValueError):
                version_code(10, channel)
        for count in (0, -1, True, 1.5, "12", None):
            with self.assertRaises(ValueError):
                version_code(count, "commit")
        with self.assertRaises(ValueError):
            version_code(2_100_000_000, "stable")

    def test_local_dev_version_name_is_reduced_to_a_release_base(self):
        self.assertEqual("0.1.0", base_version_of(" 0.1.0-dev "))
        self.assertEqual("0.1.0", base_version_of("0.1.0"))
        for declared in ("", "0.1", "v0.1.0", "0.1.0-beta", "0.1.0-dev-dev"):
            with self.assertRaises(ValueError):
                base_version_of(declared)

    def test_names_and_asset_names_differ_per_channel(self):
        commit = info_for("commit")
        stable = info_for("stable")
        self.assertEqual("0.1.0-commit.2400", commit["versionName"])
        self.assertEqual("0.1.0", stable["versionName"])
        self.assertEqual(2401, stable["versionCode"])
        self.assertEqual("Abu-commit-2400.apk", commit["apkName"])
        self.assertEqual("Abu-v0.1.0.apk", stable["apkName"])

    def test_build_info_rejects_bad_inputs(self):
        with self.assertRaises(ValueError):
            build_info("0.1.0", 10, "commit", "A" * 40)
        with self.assertRaises(ValueError):
            build_info("0.1.0", 10, "commit", "a" * 39)
        with self.assertRaises(ValueError):
            build_info("0.1", 10, "commit", SHA)
        with self.assertRaises(ValueError):
            build_info("0.1.0", 10, "nightly", SHA)


class ManifestContractTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)

    def apk(self, content=b"apk-bytes"):
        path = self.root / "app.apk"
        path.write_bytes(content)
        return path

    def test_manifest_has_exactly_the_shared_schema_fields(self):
        manifest = update_manifest(info_for(), self.apk())
        self.assertEqual(list(ci_release.MANIFEST_FIELDS), list(manifest))
        self.assertEqual(SCHEMA, manifest["schema"])
        self.assertEqual(PACKAGE_NAME, manifest["packageName"])
        self.assertEqual(9, manifest["size"])
        self.assertEqual(hashlib.sha256(b"apk-bytes").hexdigest(), manifest["sha256"])

    def test_manifest_rejects_extra_or_missing_fields(self):
        manifest = update_manifest(info_for(), self.apk())
        with self.assertRaises(ValueError):
            validate_manifest(dict(manifest, extra="x"))
        for field in ("schema", "channel", "versionCode", "versionName", "commitSha",
                      "packageName", "apkName", "size", "sha256"):
            broken = dict(manifest)
            broken.pop(field)
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate_manifest(broken)

    def test_manifest_rejects_mismatched_channel_version_and_asset(self):
        manifest = update_manifest(info_for("stable"), self.apk())
        for patch_value in (
            {"channel": "commit"},
            {"versionName": "0.1.1"},
            {"packageName": "local.abu.debug"},
            {"sha256": manifest["sha256"].upper()},
            {"size": 0},
            {"schema": 2},
            {"schema": True},
            {"commitSha": "a" * 39},
        ):
            with self.subTest(patch_value=patch_value), self.assertRaises(ValueError):
                validate_manifest(dict(manifest, **patch_value))

    def test_commit_manifest_pins_version_code_in_name(self):
        manifest = update_manifest(info_for("commit"), self.apk())
        self.assertEqual("Abu-commit-2400.apk", manifest["apkName"])
        with self.assertRaises(ValueError):
            validate_manifest(dict(manifest, versionName="0.1.0-commit.9999", apkName="Abu-commit-2400.apk"))
        with self.assertRaises(ValueError):
            validate_manifest(dict(manifest, versionCode=2402))
        with self.assertRaises(ValueError):
            validate_manifest(dict(manifest, versionName="0.1.0"))

    def test_package_writes_asset_metadata_and_notes(self):
        apk = self.apk()
        manifest = package_apk(info_for("stable"), apk, self.root / "dist", "SatoriTours/abu")
        self.assertEqual(manifest, json.loads((self.root / "dist" / "update.json").read_text()))
        self.assertEqual(b"apk-bytes", (self.root / "dist" / "Abu-v0.1.0.apk").read_bytes())
        self.assertIn("local.abu.debug", (self.root / "dist" / "notes.md").read_text())
        self.assertIn("Abu-v0.1.0.apk", (self.root / "dist" / "notes.md").read_text())

    def test_publish_refuses_asset_that_differs_from_metadata(self):
        apk = self.apk()
        info = info_for("stable")
        package_apk(info, apk, self.root / "dist")
        (self.root / "dist" / info["apkName"]).write_bytes(b"tampered")
        with self.assertRaises(RuntimeError):
            publish("SatoriTours/abu", self.root / "dist")


class PointerAndLatestTest(unittest.TestCase):
    def test_only_newer_commit_builds_replace_the_rolling_pointer(self):
        self.assertTrue(should_update_pointer(None, {"versionCode": 10}))
        self.assertTrue(should_update_pointer({"versionCode": 10}, {"versionCode": 12}))
        self.assertFalse(should_update_pointer({"versionCode": 12}, {"versionCode": 10}))
        self.assertFalse(should_update_pointer({"versionCode": 12}, {"versionCode": 12}))

    def test_latest_flag_follows_semantic_version(self):
        self.assertTrue(should_mark_latest(None, "0.1.0"))
        self.assertTrue(should_mark_latest("v0.1.0", "0.1.1"))
        self.assertFalse(should_mark_latest("v0.1.1", "0.1.0"))
        self.assertFalse(should_mark_latest("v0.2.0", "0.2.0"))
        self.assertFalse(should_mark_latest(COMMIT_BUILD_TAG, "0.1.0"))


class PublishingTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.dist = Path(self.folder.name) / "dist"
        self.dist.mkdir()
        self.info = info_for("stable")
        (self.dist / self.info["apkName"]).write_bytes(b"apk-bytes")
        (self.dist / "update.json").write_text(json.dumps(update_manifest(self.info, self.dist / self.info["apkName"])))
        self.manifest = json.loads((self.dist / "update.json").read_text())
        self.notes = self.dist / "notes.md"
        self.notes.write_text("notes")

    def test_new_stable_release_is_created_as_draft_then_published(self):
        calls = []
        with patch("ci_release.release_by_tag", return_value=None), \
             patch("ci_release.latest_release", return_value=None), \
             patch("ci_release.run", side_effect=lambda *a: calls.append(a) or ""):
            publish_stable("SatoriTours/abu", self.dist, self.manifest, self.notes)
        verbs = [call[2] for call in calls]
        self.assertEqual(["create", "upload", "edit"], verbs)
        self.assertIn("--draft", calls[0])
        self.assertIn("--verify-tag", calls[0])
        self.assertEqual(self.manifest["commitSha"], calls[0][calls[0].index("--target") + 1])
        self.assertIn(str(self.dist / self.manifest["apkName"]), calls[1])
        self.assertIn(str(self.dist / "update.json"), calls[1])
        self.assertIn("--draft=false", calls[2])
        self.assertIn("--latest=true", calls[2])

    def test_stable_release_never_moves_or_creates_a_tag(self):
        calls = []
        with patch("ci_release.release_by_tag", return_value=None), \
             patch("ci_release.latest_release", return_value=None), \
             patch("ci_release.run", side_effect=lambda *a: calls.append(a) or ""):
            publish_stable("SatoriTours/abu", self.dist, self.manifest, self.notes)
        for call in calls:
            self.assertNotIn("git/refs/tags", " ".join(str(part) for part in call))

    def test_republished_identical_stable_release_writes_nothing(self):
        with patch("ci_release.release_by_tag", return_value={"draft": False}), \
             patch("ci_release.download_manifest", return_value=self.manifest), \
             patch("ci_release.run") as command:
            self.assertEqual(self.manifest, publish_stable("SatoriTours/abu", self.dist, self.manifest, self.notes))
            command.assert_not_called()

    def test_stable_release_cannot_be_reassigned_to_other_content(self):
        other = dict(self.manifest, commitSha="b" * 40)
        with patch("ci_release.release_by_tag", return_value={"draft": False}), \
             patch("ci_release.download_manifest", return_value=other), patch("ci_release.run") as command:
            with self.assertRaises(ValueError):
                publish_stable("SatoriTours/abu", self.dist, self.manifest, self.notes)
            command.assert_not_called()

    def test_older_stable_release_is_not_marked_latest(self):
        calls = []
        with patch("ci_release.release_by_tag", return_value=None), \
             patch("ci_release.latest_release", return_value={"tag_name": "v0.9.0"}), \
             patch("ci_release.run", side_effect=lambda *a: calls.append(a) or ""):
            publish_stable("SatoriTours/abu", self.dist, self.manifest, self.notes)
        self.assertIn("--latest=false", calls[2])


def commit_asset(code):
    return {"id": 100 + code, "name": "Abu-commit-" + str(code) + ".apk", "size": 9}


def commit_meta(code):
    return {"id": 200 + code, "name": "update-" + str(code) + ".json", "size": 10}


class CommitChannelTest(unittest.TestCase):
    """滚动测试渠道：每版资产不可变，绝不用 --clobber 覆盖已被引用的文件。"""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.dist = Path(self.folder.name) / "dist"
        self.dist.mkdir()
        self.info = info_for("commit", count=1200)
        (self.dist / self.info["apkName"]).write_bytes(b"apk-bytes")
        (self.dist / "update.json").write_text("{}")
        self.notes = self.dist / "notes.md"
        self.notes.write_text("notes")

    def manifest(self):
        return update_manifest(self.info, self.dist / self.info["apkName"])

    def publish(self, assets=(), existing=True, calls=None, verify=None):
        calls = calls if calls is not None else []
        release = {"id": 42, "tag_name": COMMIT_BUILD_TAG, "draft": False}

        def quiet(*args):
            calls.append(args)
            return subprocess.CompletedProcess([], 0, "", "")

        with patch("ci_release.release_by_tag", return_value=release if existing else None), \
             patch("ci_release.release_assets", return_value=list(assets)), \
             patch("ci_release.ref_exists", return_value=True), \
             patch("ci_release.verify_asset_identical", side_effect=verify) as verify_mock, \
             patch("ci_release.run", side_effect=lambda *a: calls.append(a) or ""), \
             patch("ci_release.run_quiet", side_effect=quiet):
            result = publish_commit("SatoriTours/abu", self.dist, self.manifest(), self.notes)
        return result, calls, verify_mock

    def upload_names(self, calls):
        return [Path(call[-1]).name for call in calls if call[1:3] == ("release", "upload")]

    def test_metadata_asset_name_is_version_unique(self):
        self.assertEqual("update-2400.json", metadata_asset_name("commit", 2400))
        self.assertEqual("update.json", metadata_asset_name("stable", 2401))

    def test_apk_is_uploaded_before_versioned_metadata_without_clobber(self):
        _, calls, _ = self.publish()
        uploads = [call for call in calls if call[1:3] == ("release", "upload")]
        self.assertEqual(2, len(uploads))
        self.assertEqual(["Abu-commit-2400.apk", "update-2400.json"], self.upload_names(calls))
        for call in calls:
            self.assertNotIn("--clobber", call)
        self.assertTrue((self.dist / "update-2400.json").is_file())

    def test_higher_existing_pair_skips_the_publish(self):
        result, calls, verify = self.publish(assets=[commit_asset(2402), commit_meta(2402)])
        self.assertIsNone(result)
        self.assertEqual([], calls)
        verify.assert_not_called()

    def test_metadata_only_or_apk_only_assets_are_not_treated_as_a_pair(self):
        calls = []
        self.publish(assets=[commit_asset(2402), commit_meta(2399)], calls=calls)
        self.assertEqual(["Abu-commit-2400.apk", "update-2400.json"], self.upload_names(calls))

    def test_retry_with_the_same_version_verifies_instead_of_reuploading(self):
        calls = []
        self.publish(assets=[commit_asset(2400), commit_meta(2400)], calls=calls)
        self.assertEqual([], self.upload_names(calls))
        self.assertTrue(any(call[2] == "edit" for call in calls))

    def test_existing_asset_with_different_content_is_refused(self):
        with self.assertRaises(ValueError):
            self.publish(assets=[commit_asset(2400), commit_meta(2400)], verify=ValueError("内容不同"))

    def test_legacy_pointer_asset_does_not_block_a_new_publish(self):
        calls = []
        self.publish(assets=[commit_asset(2398), {"id": 300, "name": "update.json", "size": 10}], calls=calls)
        self.assertEqual(["Abu-commit-2400.apk", "update-2400.json"], self.upload_names(calls))

    def test_prune_keeps_current_and_previous_pairs_only(self):
        calls = []
        def quiet(*args):
            calls.append(args)
            return completed(0)

        with patch("ci_release.release_assets", return_value=[
            commit_asset(2394), commit_meta(2394),
            commit_asset(2396), commit_meta(2396),
            commit_asset(2398), commit_meta(2398),
            commit_asset(2400), commit_meta(2400),
            {"id": 999, "name": "update.json", "size": 10},
        ]), patch("ci_release.run_quiet", side_effect=quiet):
            ci_release.prune_commit_assets("SatoriTours/abu", 42, 2400, 2398)
        deleted = [call[-1] for call in calls if call[1:3] == ("api", "-X") and "DELETE" in call]
        self.assertEqual(
            ["repos/SatoriTours/abu/releases/assets/" + str(asset_id) for asset_id in (100 + 2394, 200 + 2394, 100 + 2396, 200 + 2396)],
            deleted,
        )

    def test_two_pages_of_assets_are_flattened(self):
        first = [{"id": 1, "name": "Abu-commit-2394.apk"}, {"id": 2, "name": "update-2394.json"}]
        second = [{"id": 3, "name": "Abu-commit-2396.apk"}, {"id": 4, "name": "update-2396.json"}]
        with patch("ci_release.run_quiet", return_value=completed(0, json.dumps([first, second]))) as command:
            assets = ci_release.release_assets("SatoriTours/abu", 42)
        self.assertEqual([1, 2, 3, 4], [asset["id"] for asset in assets])
        self.assertIn("--slurp", command.call_args.args)


class BaselineTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.candidate = info_for("stable", count=1200)

    def apk(self):
        path = self.root / "baseline.apk"
        path.write_bytes(b"apk-bytes")
        return path

    def release_for(self, manifest, tag="v0.1.1"):
        return {
            "tag_name": tag,
            "draft": False,
            "prerelease": False,
            "assets": [{
                "name": manifest["apkName"],
                "size": manifest["size"],
                "digest": "sha256:" + manifest["sha256"],
            }],
        }

    def test_first_stable_release_has_no_baseline(self):
        with patch("ci_release.published_stable_releases", return_value=[]), \
             patch("ci_release.download_manifest") as download:
            verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)
            download.assert_not_called()

    def test_lower_version_code_than_published_release_is_refused(self):
        previous = update_manifest(info_for("stable", count=1400), self.apk())
        with patch("ci_release.published_stable_releases", return_value=[self.release_for(previous)]), \
             patch("ci_release.download_manifest", return_value=previous):
            with self.assertRaises(ValueError):
                verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)

    def test_published_release_without_metadata_blocks_publication(self):
        previous = update_manifest(info_for("stable", count=1400), self.apk())
        with patch("ci_release.published_stable_releases", return_value=[self.release_for(previous)]), \
             patch("ci_release.download_manifest", return_value=None):
            with self.assertRaises(RuntimeError):
                verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)

    def test_published_release_with_commit_channel_blocks_publication(self):
        previous = update_manifest(info_for("commit", count=10), self.apk())
        with patch("ci_release.published_stable_releases", return_value=[self.release_for(previous)]), \
             patch("ci_release.download_manifest", return_value=previous):
            with self.assertRaises(RuntimeError):
                verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)

    def test_prereleases_are_not_part_of_the_stable_baseline(self):
        page = [{"tag_name": "commit-build", "draft": False, "prerelease": True},
                {"tag_name": "v9.9.9", "draft": True, "prerelease": False},
                {"tag_name": "v0.1.1", "draft": False, "prerelease": False},
                {"tag_name": "nonsense", "draft": False, "prerelease": False}]
        with patch("ci_release.run_quiet", return_value=completed(0, json.dumps([page]))):
            self.assertEqual(["v0.1.1"], published_stable_tags("SatoriTours/abu"))
        with patch("ci_release.run_quiet", return_value=completed(1, "", "boom")):
            with self.assertRaises(RuntimeError):
                published_stable_tags("SatoriTours/abu")

    def test_two_pages_of_releases_are_flattened(self):
        first = [{"tag_name": "v0.1.0", "draft": False, "prerelease": False}]
        second = [{"tag_name": "v0.1.1", "draft": False, "prerelease": False}]
        with patch("ci_release.run_quiet", return_value=completed(0, json.dumps([first, second]))) as command:
            self.assertEqual(["v0.1.0", "v0.1.1"], published_stable_tags("SatoriTours/abu"))
        self.assertIn("--slurp", command.call_args.args)


class ApkVerificationTest(unittest.TestCase):
    """用假 aapt2/apksigner 覆盖 APK 契约判定；真实 APK 由集成自测单独验证。"""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.sdk = self.root / "sdk"
        tools = self.sdk / "build-tools" / "37.0.0"
        tools.mkdir(parents=True)
        self.apk = self.root / "app.apk"
        self.apk.write_bytes(b"apk-bytes")
        self.info = info_for("stable")
        self.badging = (
            f"package: name='{PACKAGE_NAME}' versionCode='{self.info['versionCode']}' "
            f"versionName='{self.info['versionName']}' platformBuildVersionCode='36'"
        )
        self.permissions = (
            "uses-permission: name='android.permission.INTERNET'"
            "\nuses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'"
        )
        self.signers = (
            "Verifies\nNumber of signers: 1\n"
            f"Signer #1 certificate SHA-256 digest: {CERT_SHA256}"
        )
        self.write_tool("aapt2", 'case "$2" in badging) echo "' + self.badging + '";; '
                                 'permissions) printf "' + self.permissions + '\\n";; esac')
        self.write_tool("apksigner", 'echo "' + self.signers + '"')
        self.env = patch.dict(os.environ, {"ANDROID_HOME": str(self.sdk)})
        self.env.start()
        self.addCleanup(self.env.stop)

    def write_tool(self, name, body):
        path = self.sdk / "build-tools" / "37.0.0" / name
        path.write_text("#!/bin/sh\n" + body + "\n")
        path.chmod(0o755)

    def verify(self, info=None):
        return verify_apk(self.apk, info or self.info, CERT_SHA256, self.root / "dist")

    def test_matching_apk_passes(self):
        result = self.verify()
        self.assertEqual(b"apk-bytes", self.apk.read_bytes())
        self.assertEqual(len(b"apk-bytes"), result["size"])
        self.assertRegex(result["sha256"], "^[0-9a-f]{64}$")

    def test_missing_apk_fails(self):
        self.apk.unlink()
        with self.assertRaises(RuntimeError):
            self.verify()

    def test_debuggable_or_wrong_version_apk_fails(self):
        self.write_tool("aapt2", 'case "$2" in badging) printf "' + self.badging
                        + '\\napplication-debuggable\\n";; permissions) printf "' + self.permissions + '\\n";; esac')
        with self.assertRaises(RuntimeError):
            self.verify()
        wrong = dict(self.info, versionCode=self.info["versionCode"] + 2)
        with self.assertRaises(RuntimeError):
            self.verify(wrong)

    def test_missing_install_permission_fails(self):
        self.write_tool("aapt2", 'case "$2" in badging) echo "' + self.badging + '";; '
                                 'permissions) echo "uses-permission: name=\'android.permission.INTERNET\'";; esac')
        with self.assertRaises(RuntimeError):
            self.verify()

    def test_unsigned_multiple_signers_or_wrong_certificate_fail(self):
        for body in ("Number of signers: 0",
                     "Number of signers: 2\ncertificate SHA-256 digest: " + CERT_SHA256,
                     "Number of signers: 1\ncertificate SHA-256 digest: " + "b" * 64):
            with self.subTest(body=body):
                self.write_tool("apksigner", 'echo "' + body + '"')
                with self.assertRaises(RuntimeError):
                    self.verify()

    def test_expected_certificate_must_match_the_pinned_one(self):
        with self.assertRaises(RuntimeError):
            verify_apk(self.apk, self.info, "c" * 64, self.root / "dist")
        with self.assertRaises(RuntimeError):
            verify_apk(self.apk, self.info, "", self.root / "dist")


class PackageSizeLimitTest(unittest.TestCase):
    """Python 发布端与 Android 更新包上限必须一致，且两端都拒绝超出一字节的声明。"""

    LIMIT = 256 * 1024 * 1024

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.apk = Path(self.folder.name) / "app.apk"
        self.apk.write_bytes(b"apk-bytes")
        self.manifest = update_manifest(info_for(), self.apk)

    def test_limit_is_shared_with_the_android_updater(self):
        self.assertEqual(self.LIMIT, ci_release.MAX_APK_BYTES)
        kotlin = Path(__file__).resolve().parent.parent / (
            "android/app/src/main/kotlin/local/abu/update/UpdateProtocol.kt"
        )
        self.assertIn("MAX_APK_BYTES = 256L * 1024 * 1024", kotlin.read_text(encoding="utf-8"))

    def test_declared_size_boundary_accepts_the_limit_and_rejects_one_byte_more(self):
        validate_manifest(dict(self.manifest, size=self.LIMIT))
        with self.assertRaises(ValueError):
            validate_manifest(dict(self.manifest, size=self.LIMIT + 1))


_MISSING = object()


class StableBaselineAssetsTest(unittest.TestCase):
    """正式历史版本只读元数据，并用同一 Release 的 APK 资产名/大小/摘要对账。"""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.candidate = info_for("stable", count=1200)
        self.previous = update_manifest(info_for("stable", count=1100), self.apk())

    def apk(self):
        path = self.root / "previous.apk"
        path.write_bytes(b"previous-apk")
        return path

    def release(self, tag="v0.0.9", **overrides):
        asset = {
            "name": self.previous["apkName"],
            "size": self.previous["size"],
            "digest": "sha256:" + self.previous["sha256"],
        }
        asset.update(overrides.pop("asset", {}))
        body = {"tag_name": tag, "draft": False, "prerelease": False, "assets": [asset]}
        body.update(overrides)
        return body

    def verify(self, releases, manifest=_MISSING):
        previous = self.previous if manifest is _MISSING else manifest
        with patch("ci_release.published_stable_releases", return_value=releases), \
             patch("ci_release.download_manifest", return_value=previous):
            verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)

    def test_matching_previous_release_passes(self):
        self.verify([self.release()])

    def test_missing_apk_asset_or_second_apk_is_refused(self):
        for assets in (
            [],
            [{"name": "update.json", "size": 10, "digest": "sha256:" + "a" * 64}],
            [self.release()["assets"][0], {"name": "Abu-v0.0.9.apk", "size": 9, "digest": "sha256:" + "a" * 64}],
        ):
            with self.subTest(assets=assets), self.assertRaises(RuntimeError):
                self.verify([self.release(assets=assets)])

    def test_apk_name_size_and_digest_must_match_the_manifest(self):
        cases = (
            {"name": "Abu-v0.0.9.apk"},
            {"size": self.previous["size"] + 1},
            {"digest": None},
            {"digest": "sha256:" + "b" * 64},
            {"digest": "md5:abc"},
        )
        for override in cases:
            with self.subTest(override=override), self.assertRaises(RuntimeError):
                self.verify([self.release(asset=dict(override))])

    def test_missing_metadata_or_higher_version_code_still_blocks(self):
        with self.assertRaises(RuntimeError):
            self.verify([self.release()], manifest=None)

        newer = update_manifest(info_for("stable", count=1300), self.apk())
        with patch("ci_release.published_stable_releases", return_value=[self.release()]), \
             patch("ci_release.download_manifest", return_value=newer):
            with self.assertRaises(ValueError):
                verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)

    def test_baseline_never_downloads_apk_assets(self):
        calls = []

        def quiet(*args):
            calls.append(args)
            if args[:3] == ("gh", "api", "--paginate"):
                return completed(0, json.dumps([[self.release()]]))
            if args[:3] == ("gh", "release", "download"):
                target = Path(args[args.index("--output") + 1])
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(json.dumps(self.previous))
                return completed(0)
            return completed(0)

        with patch("ci_release.run_quiet", side_effect=quiet):
            ci_release.verify_stable_baseline("SatoriTours/abu", self.candidate, self.root)
        patterns = [args[args.index("--pattern") + 1] for args in calls if "--pattern" in args]
        self.assertTrue(patterns)
        self.assertTrue(all(pattern == "update.json" for pattern in patterns), patterns)


class DraftRollingReleaseTest(unittest.TestCase):
    """滚动首发中断会留下草稿：Tag 路由查不到、Tag 尚未存在时不能 PATCH ref。"""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.dist = Path(self.folder.name) / "dist"
        self.dist.mkdir()
        self.info = info_for("commit", count=1200)
        (self.dist / self.info["apkName"]).write_bytes(b"apk-bytes")
        (self.dist / "update.json").write_text("{}")
        self.notes = self.dist / "notes.md"
        self.notes.write_text("notes")

    def test_draft_is_found_through_the_release_list(self):
        draft = {"id": 77, "tag_name": COMMIT_BUILD_TAG, "draft": True,
                 "target_commitish": self.info["commitSha"]}
        with patch("ci_release.release_by_tag", return_value=None), \
             patch("ci_release.gh_api_pages", return_value=[draft]) as pages, \
             patch("ci_release.release_assets", return_value=[]), \
             patch("ci_release.ref_exists", return_value=False), \
             patch("ci_release.run") as command:
            found = ci_release.find_rolling_release("SatoriTours/abu")
        self.assertEqual(draft, found)
        self.assertIn("releases?per_page=100", pages.call_args.args[0])

    def test_tag_ref_is_not_patched_while_the_draft_has_no_tag(self):
        draft = {"id": 77, "tag_name": COMMIT_BUILD_TAG, "draft": True,
                 "target_commitish": "b" * 40}
        calls = []
        with patch("ci_release.release_by_tag", return_value=None), \
             patch("ci_release.gh_api_pages", return_value=[draft]), \
             patch("ci_release.release_assets", return_value=[]), \
             patch("ci_release.ref_exists", return_value=False), \
             patch("ci_release.verify_asset_identical"), \
             patch("ci_release.run", side_effect=lambda *a: calls.append(a) or ""):
            ci_release.publish_commit("SatoriTours/abu", self.dist, self.info, self.notes)
        flat = [" ".join(str(part) for part in call) for call in calls]
        self.assertFalse(any("git/refs/tags" in line for line in flat), flat)
        self.assertTrue(any("releases/77" in line and "target_commitish" in line for line in flat), flat)
        self.assertFalse(any(call[1:3] == ("release", "create") for call in calls), flat)

    def test_published_rolling_release_still_moves_its_tag(self):
        published = {"id": 42, "tag_name": COMMIT_BUILD_TAG, "draft": False}
        calls = []
        with patch("ci_release.release_by_tag", return_value=published), \
             patch("ci_release.release_assets", return_value=[]), \
             patch("ci_release.ref_exists", return_value=True), \
             patch("ci_release.run", side_effect=lambda *a: calls.append(a) or ""):
            ci_release.publish_commit("SatoriTours/abu", self.dist, self.info, self.notes)
        flat = [" ".join(str(part) for part in call) for call in calls]
        self.assertTrue(any("git/refs/tags/" in line and "force=true" in line for line in flat), flat)


class PrepareTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.gradle = self.root / "build.gradle.kts"
        self.gradle.write_text('android {\n    defaultConfig {\n        versionName = "0.1.0-dev"\n    }\n}\n')
        self.patcher = patch("ci_release.GRADLE_FILE", self.gradle)
        self.patcher.start()
        self.addCleanup(self.patcher.stop)
        self.main_history = ["a" * 40, "b" * 40, "c" * 40]

    def git(self, expected):
        def fake(*args):
            if args[:2] == ("git", "rev-parse") and args[2] == "--is-shallow-repository":
                return "false"
            if args[:2] == ("git", "rev-parse") and args[2] == "HEAD":
                return expected
            if args[:3] == ("git", "rev-list", "--first-parent"):
                return "\n".join(self.main_history)
            raise AssertionError(args)
        return fake

    def test_commit_build_uses_first_parent_index(self):
        info = None
        with patch("ci_release.run", side_effect=self.git("a" * 40)):
            info = prepare("commit", self.root / "dist")
        self.assertEqual(6, info["versionCode"])
        self.assertEqual("0.1.0-commit.6", info["versionName"])
        written = json.loads((self.root / "dist" / "build-info.json").read_text())
        self.assertEqual(info, written)

    def test_stable_build_requires_matching_tag(self):
        with patch("ci_release.run", side_effect=self.git("a" * 40)):
            with self.assertRaises(RuntimeError):
                prepare("stable", self.root / "dist", tag="v0.1.1")
        self.gradle.write_text('versionName = "0.1.0"\n')
        with patch("ci_release.run", side_effect=self.git("a" * 40)):
            info = prepare("stable", self.root / "dist", tag="v0.1.0")
        self.assertEqual(7, info["versionCode"])
        self.assertEqual("0.1.0", info["versionName"])

    def test_commit_outside_main_history_is_refused(self):
        with patch("ci_release.run", side_effect=self.git("f" * 40)):
            with self.assertRaises(RuntimeError):
                prepare("commit", self.root / "dist")

    def test_shallow_checkout_is_refused(self):
        def fake(*args):
            if args[2] == "--is-shallow-repository":
                return "true"
            raise AssertionError(args)
        with patch("ci_release.run", side_effect=fake):
            with self.assertRaises(RuntimeError):
                prepare("commit", self.root / "dist")

    def test_commit_channel_rejects_tag(self):
        with patch("ci_release.run", side_effect=self.git("a" * 40)):
            with self.assertRaises(RuntimeError):
                prepare("commit", self.root / "dist", tag="v0.1.0")


class CertificatePinTest(unittest.TestCase):
    def test_app_and_release_script_share_one_certificate_pin(self):
        source = Path(__file__).resolve().parent.parent / (
            "android/app/src/main/kotlin/local/abu/update/UpdateProtocol.kt"
        )
        self.assertIn(f'CERT_SHA256 = "{CERT_SHA256}"', source.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
