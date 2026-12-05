"""静态核对发布流水线：触发方式、权限边界与共用的签名模块。"""

from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent.parent
CI = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
RELEASE = (ROOT / ".github/workflows/android-release.yml").read_text(encoding="utf-8")
ACTION = (ROOT / ".github/actions/build-signed-apk/action.yml").read_text(encoding="utf-8")
MAIN_GUARD = "if: github.event_name == 'push' && github.ref == 'refs/heads/main'"
COMMIT_GATE = MAIN_GUARD + " && vars.ABU_COMMIT_CHANNEL_ENABLED == 'true'"


def job_blocks(text):
    lines = text.splitlines()
    try:
        start = lines.index("jobs:")
    except ValueError:
        raise AssertionError("工作流缺少 jobs: 段")
    blocks = {}
    current = None
    for line in lines[start + 1:]:
        if line.startswith("  ") and not line.startswith("   ") and line.rstrip().endswith(":"):
            current = line.strip()[:-1]
            blocks[current] = []
        elif current is not None:
            blocks[current].append(line)
    return {name: "\n".join(body) for name, body in blocks.items()}


def top_level(text):
    """只取缩进为 0 的段落，避免把 job 内的键当成工作流级配置。"""
    sections = {}
    current = None
    for line in text.splitlines():
        if line and not line.startswith(" ") and line.rstrip().endswith(":"):
            current = line.strip()[:-1]
            sections[current] = []
        elif current is not None:
            sections[current].append(line)
    return {name: "\n".join(body) for name, body in sections.items()}


class CiWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.jobs = job_blocks(CI)

    def test_debug_artifact_is_still_produced_on_main_push(self):
        package_job = self.jobs["test-and-package"]
        self.assertIn("name: abu-debug-apk", package_job)
        self.assertIn("if: env.ABU_UPLOAD_DEBUG_APK == 'true'", package_job)
        self.assertIn("path: android/app/build/outputs/apk/debug/app-debug.apk", package_job)
        self.assertIn("workflow_call", top_level(CI)["on"])
        self.assertIn("upload_debug_artifact", CI)

    def test_quality_gate_runs_script_and_manifest_contracts(self):
        package_job = self.jobs["test-and-package"]
        self.assertIn("python3 -m unittest discover -s scripts", package_job)
        self.assertIn("verify-ui-mode.py", package_job)
        self.assertIn(":app:testDebugUnitTest", package_job)
        self.assertIn(":app:assembleDebug", package_job)
        self.assertIn(":app:assembleRelease", package_job)

    def test_commit_build_only_runs_for_main_pushes_with_the_rollout_variable(self):
        self.assertIn(COMMIT_GATE, self.jobs["commit-build"])
        self.assertIn(COMMIT_GATE, self.jobs["publish-commit-build"])
        self.assertIn("needs: test-and-package", self.jobs["commit-build"])
        self.assertNotIn(MAIN_GUARD, self.jobs["test-and-package"])
        self.assertNotIn(COMMIT_GATE, self.jobs["test-and-package"])

    def test_signed_test_channel_is_off_unless_the_variable_is_true(self):
        # 未配置仓库变量时 gate 必然为假：不会签名、也不会产生预发行。
        self.assertEqual(2, CI.count("vars.ABU_COMMIT_CHANNEL_ENABLED"))
        self.assertEqual(2, CI.count(COMMIT_GATE))
        self.assertNotIn("ABU_COMMIT_CHANNEL_ENABLED", top_level(CI).get("env", ""))
        self.assertNotIn(COMMIT_GATE, top_level(CI).get("on", ""))
        self.assertNotIn("ABU_COMMIT_CHANNEL_ENABLED", RELEASE)

    def test_normal_ci_still_tests_and_publishes_the_debug_artifact(self):
        package_job = self.jobs["test-and-package"]
        self.assertIn("name: abu-debug-apk", package_job)
        self.assertIn("path: android/app/build/outputs/apk/debug/app-debug.apk", package_job)
        self.assertNotIn(COMMIT_GATE, package_job)

    def test_only_the_publish_job_can_write(self):
        writers = [name for name, body in self.jobs.items() if "contents: write" in body]
        self.assertEqual(["publish-commit-build"], writers)
        self.assertIn("permissions:\n  contents: read", CI)

    def test_commit_build_reuses_the_shared_signing_action(self):
        build = self.jobs["commit-build"]
        self.assertIn("uses: ./.github/actions/build-signed-apk", build)
        self.assertIn("prepare --channel commit", build)
        self.assertIn("publish-commit-build", CI)

    def test_publish_job_uses_the_release_script_and_checks_commit(self):
        publish = self.jobs["publish-commit-build"]
        self.assertIn("python3 scripts/ci_release.py publish --folder dist", publish)
        self.assertIn("EXPECTED_SHA", publish)


class ReleaseWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.jobs = job_blocks(RELEASE)

    def test_only_version_tags_trigger_release(self):
        self.assertIn("tags:\n      - 'v*.*.*'", RELEASE)
        self.assertNotIn("workflow_dispatch", RELEASE)
        self.assertIn("GITHUB_REF_TYPE", RELEASE)
        self.assertIn('!= "tag"', RELEASE)

    def test_validate_job_derives_version_and_checks_baseline(self):
        validate = self.jobs["validate"]
        self.assertIn("prepare --channel stable --tag", validate)
        self.assertIn("verify-baseline", validate)
        self.assertIn("compare/", validate)
        self.assertIn("gh api", validate)

    def test_build_reuses_shared_action_and_publish_is_the_only_writer(self):
        self.assertIn("uses: ./.github/actions/build-signed-apk", self.jobs["build"])
        writers = [name for name, body in self.jobs.items() if "contents: write" in body]
        self.assertEqual(["publish"], writers)
        self.assertIn("python3 scripts/ci_release.py publish --folder dist", self.jobs["publish"])
        self.assertIn("gh api", self.jobs["publish"])
        self.assertIn("uses: ./.github/workflows/ci.yml", self.jobs["checks"])
        self.assertIn("upload_debug_artifact: 'false'", self.jobs["checks"])

    def test_release_gate_passes_repo_secrets_to_the_called_workflow(self):
        self.assertIn("secrets: inherit", self.jobs["checks"])


class SigningContractTest(unittest.TestCase):
    def test_signing_material_only_reaches_steps_not_workflow_env(self):
        for text in (CI, RELEASE):
            self.assertNotIn("ABU_RELEASE_KEYSTORE_BASE64:", text)
            self.assertNotRegex(text, r"\n\s+env:\s*\n\s+ABU_RELEASE_KEYSTORE_BASE64")

    def test_action_builds_with_injected_version_and_cleans_up(self):
        self.assertIn("-PabuVersionCode", ACTION)
        self.assertIn("-PabuVersionName", ACTION)
        self.assertIn("-PabuVersionChannel", ACTION)
        self.assertIn("verify-apk", ACTION)
        self.assertIn("if: always()", ACTION)
        self.assertIn("rm -f", ACTION)

    def test_no_direct_remote_git_or_curl_github_calls(self):
        for text in (CI, RELEASE):
            self.assertNotIn("curl ", text)
            self.assertNotIn("git ls-remote", text)
        self.assertIn("gh ", CI + RELEASE)


if __name__ == "__main__":
    unittest.main(verbosity=2)
