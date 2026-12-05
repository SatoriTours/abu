
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent

FAKE_GH = r'''#!/usr/bin/env python3
import hashlib
import json
import os
import pathlib
import sys

args = sys.argv[1:]
state = pathlib.Path(os.environ["GH_STATE"])
log = pathlib.Path(os.environ["GH_LOG"])
with log.open("a", encoding="utf-8") as stream:
    stream.write(json.dumps(args) + "\n")


def fail(message):
    sys.stderr.write(message + "\n")
    sys.exit(1)


def read(name, default=None):
    path = state / name
    return path.read_text(encoding="utf-8") if path.exists() else default


def write(name, value):
    (state / name).write_text(value, encoding="utf-8")


def assets():
    return json.loads(read("assets.json", "[]"))


def save_assets(items):
    write("assets.json", json.dumps(items))


def release_files():
    for path in sorted(state.glob("release-*.json")):
        yield json.loads(path.read_text(encoding="utf-8"))


def release_by_id(release_id):
    for body in release_files():
        if str(body.get("id")) == str(release_id):
            return body
    return None


def asset_view(tag):
    items = []
    for asset in assets():
        if asset.get("tag") != tag:
            continue
        stored = state / "assets" / tag / asset["name"]
        digest = None
        if stored.is_file():
            digest = "sha256:" + hashlib.sha256(stored.read_bytes()).hexdigest()
        items.append({"id": asset["id"], "name": asset["name"], "size": asset["size"], "digest": digest})
    return items


def tag_exists(tag):
    return (state / ("tag-" + tag + ".json")).exists()


def emit(items):
    if "--slurp" in args:
        print(json.dumps([items]))
    else:
        sys.stdout.write(json.dumps(items))
    sys.exit(0)


if args[0] == "api":
    rest = [a for a in args[1:] if a not in ("--paginate", "--slurp")]
    if rest and rest[0] == "-X":
        method, route = rest[1], rest[2]
        if method == "DELETE" and "/releases/assets/" in route:
            asset_id = route.rsplit("/", 1)[1]
            save_assets([a for a in assets() if str(a["id"]) != asset_id])
            sys.exit(0)
        if method == "PATCH" and "/git/refs/tags/" in route:
            tag = route.rsplit("/", 1)[1]
            if not tag_exists(tag):
                fail("Reference does not exist")
            sys.exit(0)
        if method == "PATCH" and "/releases/" in route:
            release_id = route.rsplit("/", 1)[1]
            body = release_by_id(release_id)
            target = next((a.split("=", 1)[1] for a in rest if a.startswith("target_commitish=")), None)
            if body is not None and target:
                body = dict(body)
                body["target_commitish"] = target
                write("release-" + body["tag_name"] + ".json", json.dumps(body))
            sys.exit(0)
        sys.exit(0)
    route = rest[0]
    if route.endswith("/releases/latest"):
        body = read("latest.json")
        if body is None:
            fail("HTTP 404: Not Found")
        print(body)
        sys.exit(0)
    if "/releases/tags/" in route:
        tag = route.rsplit("/", 1)[1]
        body = read("release-" + tag + ".json")
        if body is None:
            fail("HTTP 404: Not Found")
        body = json.loads(body)
        # 官方语义：Get a release by tag name 只返回已发布发行，草稿不可见。
        if body.get("draft"):
            fail("HTTP 404: Not Found")
        print(json.dumps(body))
        sys.exit(0)
    if "/git/ref/tags/" in route:
        tag = route.rsplit("/", 1)[1]
        if not tag_exists(tag):
            fail("HTTP 404: Not Found")
        print(json.dumps({"ref": "refs/tags/" + tag}))
        sys.exit(0)
    if route.endswith("/releases?per_page=100"):
        override = read("releases-pages.json")
        if override is not None:
            pages = json.loads(override)
            if "--slurp" in args:
                print(json.dumps(pages))
            else:
                sys.stdout.write("".join(json.dumps(page) for page in pages))
            sys.exit(0)
        items = []
        for body in release_files():
            item = dict(body)
            item["assets"] = asset_view(body["tag_name"])
            items.append(item)
        emit(items)
    if "/releases/" in route and route.endswith("/assets?per_page=100"):
        release_id = route.split("/releases/")[1].split("/")[0]
        body = release_by_id(release_id)
        if body is None:
            fail("HTTP 404: Not Found")
        emit(asset_view(body["tag_name"]))
    print("{}")
    sys.exit(0)

if args[0] == "release":
    action = args[1]
    rest = list(args[2:])
    if "--repo" in rest:
        index = rest.index("--repo")
        del rest[index:index + 2]
    flags = [a for a in rest if a.startswith("--")]
    values = [a for a in rest if not a.startswith("--")]
    if action == "create":
        tag = values[0]
        if "--verify-tag" in flags and not tag_exists(tag):
            fail("tag " + tag + " does not exist")
        existing = read("release-" + tag + ".json")
        if existing is not None and json.loads(existing).get("draft") is False:
            fail("release already published")
        target = values[values.index("--target") + 1] if "--target" in values else None
        write("release-" + tag + ".json",
              json.dumps({"id": 1001, "tag_name": tag, "draft": True, "target_commitish": target}))
        sys.exit(0)
    if action == "upload":
        tag = values[0]
        for source in values[1:]:
            path = pathlib.Path(source)
            if not path.is_file():
                fail("missing file " + source)
            name = path.name
            exists = any(a["name"] == name and a["tag"] == tag for a in assets())
            if exists and "--clobber" not in args:
                fail("asset " + name + " already exists")
            if os.environ.get("GH_FAIL_UPLOAD") == name:
                fail("simulated upload interruption for " + name)
            target = state / "assets" / tag / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(path.read_bytes())
            items = [a for a in assets() if not (a["name"] == name and a["tag"] == tag)]
            items.append({"id": 2000 + len(items), "name": name, "tag": tag, "size": path.stat().st_size})
            save_assets(items)
        sys.exit(0)
    if action == "download":
        tag = values[0]
        pattern = args[args.index("--pattern") + 1] if "--pattern" in args else values[1]
        target = pathlib.Path(args[args.index("--output") + 1])
        stored = state / "assets" / tag / pattern
        if not stored.is_file():
            legacy = state / ("download-" + tag + ".json")
            if pattern == "update.json" and legacy.is_file():
                stored = legacy
            else:
                fail("release asset not found: " + pattern)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(stored.read_bytes())
        sys.exit(0)
    if action == "edit":
        tag = values[0]
        body = json.loads(read("release-" + tag + ".json", "{}"))
        body.pop("assets", None)
        if "--draft=false" in args:
            body["draft"] = False
            # 发布草稿时 GitHub 才会创建 Tag；这里模拟这一行为。
            (state / ("tag-" + tag + ".json")).write_text("{}", encoding="utf-8")
        write("release-" + tag + ".json", json.dumps(body))
        sys.exit(0)
    sys.exit(0)

fail("unsupported gh invocation: " + " ".join(args))
'''


class PipelineFixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.state = self.repo / "gh-state"
        self.state.mkdir()
        self.log = self.repo / "gh-log.jsonl"
        bindir = self.repo / "bin"
        bindir.mkdir()
        fake = bindir / "gh"
        fake.write_text(FAKE_GH, encoding="utf-8")
        fake.chmod(0o755)
        self.env = dict(
            os.environ,
            PATH=str(bindir) + os.pathsep + os.environ.get("PATH", ""),
            GH_STATE=str(self.state),
            GH_LOG=str(self.log),
            GH_TOKEN="synthetic-token",
            GITHUB_REPOSITORY="SatoriTours/abu",
        )
        self.env.pop("GITHUB_OUTPUT", None)
        self.env.pop("GH_FAIL_UPLOAD", None)
        (self.repo / "scripts").mkdir()
        shutil.copy(SCRIPTS / "ci_release.py", self.repo / "scripts" / "ci_release.py")
        gradle = self.repo / "android/app/build.gradle.kts"
        gradle.parent.mkdir(parents=True)
        gradle.write_text('android {\n defaultConfig {\n versionName = "0.1.0-dev"\n }\n}\n', encoding="utf-8")
        self.git("init", "-q", "-b", "main")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "user.name", "CI")
        for index in range(3):
            self.git("commit", "-q", "--allow-empty", "-m", "commit " + str(index))
        self.git("update-ref", "refs/remotes/origin/main", self.git("rev-parse", "HEAD").strip())

    # --- helpers ---------------------------------------------------------
    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, text=True, capture_output=True,
                              timeout=60, check=True).stdout

    def commit(self, message):
        self.git("commit", "-q", "--allow-empty", "-m", message)
        self.git("update-ref", "refs/remotes/origin/main", self.git("rev-parse", "HEAD").strip())
        return self.git("rev-parse", "HEAD").strip()

    def script(self, *args, expect=0, env=None):
        merged = dict(self.env, **(env or {}))
        result = subprocess.run([sys.executable, "scripts/ci_release.py", *args], cwd=self.repo,
                                text=True, capture_output=True, timeout=120, env=merged)
        if expect == 0 and result.returncode != 0:
            raise AssertionError("脚本失败：" + result.stdout + result.stderr)
        if expect != 0 and result.returncode == 0:
            raise AssertionError("脚本本应失败：" + result.stdout)
        return result

    def calls(self):
        if not self.log.exists():
            return []
        return [json.loads(line) for line in self.log.read_text(encoding="utf-8").splitlines() if line.strip()]

    def flat(self):
        return [" ".join(str(part) for part in call) for call in self.calls()]

    def prepare(self, channel="commit", tag=None):
        args = ["prepare", "--channel", channel, "--folder", "dist"]
        if tag:
            args += ["--tag", tag]
        self.script(*args)
        return json.loads((self.repo / "dist/build-info.json").read_text(encoding="utf-8"))

    def package(self, info, payload=b"synthetic-apk"):
        apk = self.repo / "app-release.apk"
        apk.write_bytes(payload)
        self.script("package", "--apk", "app-release.apk", "--folder", "dist")
        return json.loads((self.repo / "dist/update.json").read_text(encoding="utf-8"))

    def publish(self, expect=0, env=None):
        return self.script("publish", "--folder", "dist", expect=expect, env=env)

    def publish_commit(self, body=b"synthetic-apk"):
        info = self.prepare()
        self.package(info, body)
        return info

    def release_manifest(self, code, channel="commit", body=b"synthetic-apk"):
        version_name = "0.1.0" if channel == "stable" else "0.1.0-commit." + str(code)
        apk = "Abu-v0.1.0.apk" if channel == "stable" else "Abu-commit-" + str(code) + ".apk"
        return {
            "schema": 1,
            "channel": channel,
            "versionCode": code,
            "versionName": version_name,
            "commitSha": "a" * 40,
            "packageName": "local.abu",
            "apkName": apk,
            "size": len(body),
            "sha256": hashlib.sha256(body).hexdigest(),
        }

    def seed_release(self, tag="commit-build", release_id=1001, draft=False, target=None):
        (self.state / ("release-" + tag + ".json")).write_text(
            json.dumps({"id": release_id, "tag_name": tag, "draft": draft, "target_commitish": target}),
            encoding="utf-8")

    def seed_tag(self, tag):
        (self.state / ("tag-" + tag + ".json")).write_text("{}", encoding="utf-8")

    def seed_asset(self, tag, name, payload=b"old"):
        target = self.state / "assets" / tag / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
        items = self.asset_list()
        items.append({"id": 9000 + len(items), "name": name, "tag": tag, "size": len(payload)})
        (self.state / "assets.json").write_text(json.dumps(items), encoding="utf-8")

    def seed_pair(self, tag, code, body=b"old"):
        self.seed_asset(tag, "Abu-commit-" + str(code) + ".apk", body)
        self.seed_asset(tag, "update-" + str(code) + ".json", b"old-metadata")

    def asset_list(self):
        path = self.state / "assets.json"
        return json.loads(path.read_text(encoding="utf-8")) if path.exists() else []

    def asset_names(self, tag="commit-build"):
        return sorted(a["name"] for a in self.asset_list() if a["tag"] == tag)

    def pair_codes(self, tag="commit-build"):
        names = self.asset_names(tag)
        apks = {name[len("Abu-commit-"):-4] for name in names
                if name.startswith("Abu-commit-") and name.endswith(".apk")}
        metas = {name[len("update-"):-5] for name in names
                 if name.startswith("update-") and name.endswith(".json")}
        return sorted(int(code) for code in apks & metas)

    def draft_exists(self, tag="commit-build"):
        path = self.state / ("release-" + tag + ".json")
        return path.exists() and json.loads(path.read_text(encoding="utf-8")).get("draft") is True

    def tag_marker(self, tag="commit-build"):
        return (self.state / ("tag-" + tag + ".json")).exists()


class CommitBuildPipelineTest(PipelineFixture):
    def test_first_commit_build_uploads_apk_before_versioned_metadata(self):
        info = self.publish_commit()
        self.publish()
        calls = self.calls()
        create = next(call for call in calls if call[:2] == ["release", "create"])
        self.assertIn("--prerelease", create)
        uploads = [call for call in calls if call[:2] == ["release", "upload"]]
        self.assertEqual(2, len(uploads))
        self.assertTrue(uploads[0][-1].endswith(info["apkName"]))
        self.assertTrue(uploads[1][-1].endswith("update-" + str(info["versionCode"]) + ".json"))
        for call in calls:
            self.assertNotIn("--clobber", call)
        self.assertEqual([info["versionCode"]], self.pair_codes())
        self.assertTrue(self.tag_marker())

    def test_first_publish_interrupted_then_recovered_from_the_draft(self):
        info = self.publish_commit()
        meta_name = "update-" + str(info["versionCode"]) + ".json"
        self.publish(expect=1, env={"GH_FAIL_UPLOAD": meta_name})
        self.assertTrue(self.draft_exists())
        self.assertFalse(self.tag_marker())
        self.assertEqual(1, len([c for c in self.calls() if c[:2] == ["release", "create"]]))
        self.assertEqual([], self.pair_codes())

        self.log.unlink(missing_ok=True)
        self.publish()
        # 恢复时复用已有草稿，不再创建第二个发行。
        self.assertEqual(0, len([c for c in self.calls() if c[:2] == ["release", "create"]]))
        self.assertEqual([info["versionCode"]], self.pair_codes())
        self.assertTrue(self.tag_marker())
        self.assertFalse(self.draft_exists())

    def test_draft_is_retargeted_to_the_new_commit_without_moving_a_tag(self):
        first = self.publish_commit()
        meta_name = "update-" + str(first["versionCode"]) + ".json"
        self.publish(expect=1, env={"GH_FAIL_UPLOAD": meta_name})
        self.assertEqual([], self.pair_codes())
        new_sha = self.commit("next commit")
        second = self.publish_commit()
        self.log.unlink(missing_ok=True)
        self.publish()
        flat = self.flat()
        self.assertFalse(any("git/refs/tags" in line for line in flat), flat)
        self.assertTrue(
            any("releases/1001" in line and ("target_commitish=" + new_sha) in line for line in flat), flat)
        self.assertEqual(0, len([c for c in self.calls() if c[:2] == ["release", "create"]]))
        self.assertEqual([second["versionCode"]], self.pair_codes())

    def test_published_rolling_release_moves_its_tag(self):
        self.seed_release(draft=False)
        self.seed_tag("commit-build")
        self.seed_pair("commit-build", 4)
        info = self.publish_commit()
        self.log.unlink(missing_ok=True)
        self.publish()
        flat = self.flat()
        self.assertTrue(
            any("git/refs/tags/commit-build" in line and "force=true" in line for line in flat), flat)
        self.assertFalse(any("/releases/" in line and "target_commitish" in line for line in flat), flat)
        self.assertEqual([4, info["versionCode"]], self.pair_codes())

    def test_failed_metadata_upload_keeps_previous_pair_and_next_run_recovers(self):
        self.seed_release(draft=False)
        self.seed_tag("commit-build")
        self.seed_pair("commit-build", 4)
        info = self.publish_commit()
        meta_name = "update-" + str(info["versionCode"]) + ".json"
        self.publish(expect=1, env={"GH_FAIL_UPLOAD": meta_name})
        self.assertEqual([4], self.pair_codes())
        self.assertIn(info["apkName"], self.asset_names())
        self.assertNotIn(meta_name, self.asset_names())
        self.assertEqual([], [c for c in self.calls() if c[:2] == ["release", "edit"]])

        self.log.unlink(missing_ok=True)
        self.publish()
        self.assertEqual([4, info["versionCode"]], self.pair_codes())
        self.assertIn("--draft=false", next(c for c in self.calls() if c[:2] == ["release", "edit"]))

    def test_second_run_with_the_same_build_verifies_instead_of_reuploading(self):
        self.publish_commit()
        self.publish()
        self.log.unlink(missing_ok=True)
        self.publish()
        self.assertEqual([], [c for c in self.calls() if c[:2] == ["release", "upload"]])

    def test_conflicting_asset_is_refused_and_left_untouched(self):
        info = self.publish_commit()
        self.seed_release(draft=False)
        self.seed_asset("commit-build", info["apkName"], b"different-content")
        self.seed_asset("commit-build", "update-" + str(info["versionCode"]) + ".json",
                        json.dumps(self.release_manifest(info["versionCode"])).encode())
        result = self.publish(expect=1)
        self.assertIn("拒绝覆盖", result.stderr)
        stored = self.state / "assets" / "commit-build" / info["apkName"]
        self.assertEqual(b"different-content", stored.read_bytes())

    def test_legacy_update_json_does_not_block_publishing(self):
        self.seed_release(draft=False)
        self.seed_asset("commit-build", "update.json", b"legacy")
        self.seed_asset("commit-build", "Abu-commit-2.apk", b"old")
        info = self.publish_commit()
        self.publish()
        self.assertIn(info["versionCode"], self.pair_codes())
        self.assertIn("update.json", self.asset_names())

    def test_prune_keeps_only_the_newest_two_pairs(self):
        self.seed_release(draft=False)
        self.seed_tag("commit-build")
        for code in (2, 4):
            self.seed_pair("commit-build", code)
        info = self.publish_commit()
        self.publish()
        self.assertEqual([4, info["versionCode"]], self.pair_codes())

    def test_commit_outside_main_first_parent_is_refused(self):
        self.git("checkout", "-q", "-b", "side")
        self.git("commit", "-q", "--allow-empty", "-m", "side")
        result = self.script("prepare", "--channel", "commit", "--folder", "dist", expect=1)
        self.assertIn("main first-parent", result.stderr)


class StableReleasePipelineTest(PipelineFixture):
    def setUp(self):
        super().setUp()
        self.seed_tag("v0.1.0")
        gradle = self.repo / "android/app/build.gradle.kts"
        gradle.write_text('versionName = "0.1.0"\n', encoding="utf-8")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "release version")
        self.git("update-ref", "refs/remotes/origin/main", self.git("rev-parse", "HEAD").strip())

    def older_release(self, tag, code):
        manifest = self.release_manifest(code, channel="stable")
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

    def seed_history(self, pages, manifests):
        (self.state / "releases-pages.json").write_text(json.dumps(pages), encoding="utf-8")
        for tag, manifest in manifests.items():
            (self.state / ("download-" + tag + ".json")).write_text(json.dumps(manifest), encoding="utf-8")

    def test_stable_release_is_draft_until_both_assets_are_uploaded(self):
        info = self.prepare("stable", tag="v0.1.0")
        self.package(info)
        self.publish()
        calls = self.calls()
        create = next(call for call in calls if call[:2] == ["release", "create"])
        self.assertEqual("v0.1.0", create[2])
        self.assertIn("--verify-tag", create)
        self.assertIn("--draft", create)
        self.assertNotIn("--prerelease", create)
        uploads = [call for call in calls if call[:2] == ["release", "upload"]]
        self.assertEqual(1, len(uploads))
        self.assertTrue(any(str(part).endswith("Abu-v0.1.0.apk") for part in uploads[0]))
        self.assertTrue(any(str(part).endswith("update.json") for part in uploads[0]))
        edit = next(call for call in calls if call[:2] == ["release", "edit"])
        self.assertIn("--latest=true", edit)

    def test_stable_release_never_moves_or_creates_a_tag(self):
        info = self.prepare("stable", tag="v0.1.0")
        self.package(info)
        self.publish()
        for call in self.calls():
            self.assertNotIn("git/refs/tags", " ".join(str(part) for part in call))

    def test_older_stable_release_does_not_take_latest(self):
        info = self.prepare("stable", tag="v0.1.0")
        self.package(info)
        (self.state / "latest.json").write_text(json.dumps({"tag_name": "v0.9.0"}), encoding="utf-8")
        self.publish()
        edit = next(call for call in self.calls() if call[:2] == ["release", "edit"])
        self.assertIn("--latest=false", edit)

    def test_published_stable_release_is_never_overwritten(self):
        info = self.prepare("stable", tag="v0.1.0")
        manifest = self.package(info)
        self.seed_release(tag="v0.1.0", draft=False)
        self.seed_asset("v0.1.0", manifest["apkName"], b"published-apk")
        (self.state / "assets" / "v0.1.0" / "update.json").write_text(
            json.dumps(dict(manifest, sha256="b" * 64)), encoding="utf-8")
        result = self.publish(expect=1)
        self.assertIn("拒绝覆盖", result.stderr)

    def test_two_page_release_list_is_read_for_the_baseline(self):
        info = self.prepare("stable", tag="v0.1.0")
        manifest = self.package(info)
        older_8 = self.release_manifest(3, channel="stable")
        older_9 = self.release_manifest(5, channel="stable")
        self.seed_history(
            [[self.older_release("v0.0.8", 3)], [self.older_release("v0.0.9", 5)]],
            {"v0.0.8": older_8, "v0.0.9": older_9},
        )
        self.assertGreater(manifest["versionCode"], 5)
        self.publish()
        self.assertIn("--draft=false", next(c for c in self.calls() if c[:2] == ["release", "edit"]))

    def test_history_apk_digest_mismatch_blocks_the_stable_release(self):
        info = self.prepare("stable", tag="v0.1.0")
        self.package(info)
        older = self.release_manifest(3, channel="stable")
        release = self.older_release("v0.0.8", 3)
        release["assets"][0]["digest"] = "sha256:" + "b" * 64
        self.seed_history([[release]], {"v0.0.8": older})
        result = self.publish(expect=1)
        self.assertIn("digest", result.stderr)

    def test_history_apk_asset_missing_blocks_the_stable_release(self):
        info = self.prepare("stable", tag="v0.1.0")
        self.package(info)
        older = self.release_manifest(3, channel="stable")
        release = self.older_release("v0.0.8", 3)
        release["assets"] = [{"name": "update.json", "size": 10, "digest": "sha256:" + "b" * 64}]
        self.seed_history([[release]], {"v0.0.8": older})
        result = self.publish(expect=1)
        self.assertIn("APK", result.stderr)

    def test_missing_published_metadata_blocks_the_next_stable_release(self):
        info = self.prepare("stable", tag="v0.1.0")
        self.package(info)
        self.seed_history([[self.older_release("v0.0.9", 5)]], {})
        result = self.script("verify-baseline", "--folder", "dist", expect=1)
        self.assertIn("update.json", result.stderr)

    def test_stable_prepare_requires_the_matching_tag(self):
        self.script("prepare", "--channel", "stable", "--tag", "v0.1.1", "--folder", "dist", expect=1)
        self.script("prepare", "--channel", "stable", "--folder", "dist", expect=1)
        info = self.prepare("stable", tag="v0.1.0")
        self.assertEqual("0.1.0", info["versionName"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
