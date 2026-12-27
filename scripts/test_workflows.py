"""静态核对发布流水线：触发方式、权限边界与共用的签名模块。"""

from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parent.parent
CI = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
CHECKS = (ROOT / ".github/workflows/checks.yml").read_text(encoding="utf-8")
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

    def test_branch_builds_cannot_cancel_each_other_or_elevate(self):
        triggers = top_level(CI)["on"]
        self.assertEqual(["push:", "branches: ['**']", "workflow_dispatch:"],
                         [line.strip() for line in triggers.splitlines() if line.strip()])
        self.assertNotIn("concurrency", top_level(CI))
        for name, job in self.jobs.items():
            if "secrets." in job or "contents: write" in job:
                self.assertIn(MAIN_GUARD, job)
            if name.startswith("publish-"):
                self.assertIn("concurrency:", job)
            else:
                self.assertNotIn("concurrency:", job)
        self.assertIn("queue: max", self.jobs["publish-commit-build"])
        self.assertNotIn("cancel-in-progress: true", CI)
        self.assertNotIn("secrets: inherit", CI)
        self.assertIn("uses: ./.github/workflows/desktop.yml", self.jobs["desktop"])

    def test_native_builds_are_independent_read_only_and_pinned(self):
        path = ROOT / ".github/workflows/desktop.yml"
        self.assertTrue(path.is_file())
        workflow = path.read_text(encoding="utf-8")
        self.assertEqual("workflow_call:", top_level(workflow)["on"].strip())
        self.assertEqual("contents: read", top_level(workflow)["permissions"].strip())
        self.assertNotIn("secrets.", workflow)
        self.assertNotIn(": write", workflow)
        self.assertNotIn("windows-check", workflow)
        for marker in ("fail-fast: false", "windows-2022", "ubuntu-24.04", "x86_64-w64-mingw32",
                       "--atleast-version=4.14 gtk4", "repository: SatoriTours/Leaf",
                       "desktop/LEAF_COMMIT", "ref: ${{ steps.lock.outputs.sha }}",
                       "git -C leaf rev-parse HEAD", "go-version-file: backend/go.mod",
                       "nim-2.2.6-linux_x64.tar.xz", "nim-2.2.6-windows_x64.zip",
                       "release.py build", "release.py test", "release.py pack",
                       "scripts/package_arch.sh", "Omarchy-Arch", "if-no-files-found: error"):
            self.assertIn(marker, workflow)
        for text in (CI, CHECKS, workflow, RELEASE, ACTION):
            for line in text.splitlines():
                if "uses:" in line and "./" not in line:
                    self.assertRegex(line, r"@[0-9a-f]{40}(?:\s|$)")
            for job in job_blocks(text).values() if "jobs:" in text else ():
                if "runs-on:" in job:
                    self.assertRegex(job, r"timeout-minutes: [1-9][0-9]*")

    def test_debug_artifact_is_still_produced_on_main_push(self):
        call = self.jobs["test-and-package"]
        self.assertIn("uses: ./.github/workflows/checks.yml", call)
        self.assertIn("upload_debug_artifact: 'true'", call)
        checks = job_blocks(CHECKS)["test-and-package"]
        self.assertIn("name: abu-debug-apk", checks)
        self.assertIn("if: env.ABU_UPLOAD_DEBUG_APK == 'true'", checks)
        self.assertIn("path: android/app/build/outputs/apk/debug/app-debug.apk", checks)
        self.assertIn("workflow_call", top_level(CHECKS)["on"])
        self.assertIn("upload_debug_artifact", CHECKS)

    def test_quality_gate_runs_script_and_manifest_contracts(self):
        checks_job = job_blocks(CHECKS)["test-and-package"]
        self.assertIn("python3 -m unittest discover -s scripts", checks_job)
        self.assertIn("verify-ui-mode.py", checks_job)
        self.assertIn(":app:testDebugUnitTest", checks_job)
        self.assertIn(":app:assembleDebug", checks_job)
        self.assertIn(":app:assembleRelease", checks_job)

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
        call = self.jobs["test-and-package"]
        self.assertIn("uses: ./.github/workflows/checks.yml", call)
        checks = job_blocks(CHECKS)["test-and-package"]
        self.assertIn("name: abu-debug-apk", checks)
        self.assertIn("path: android/app/build/outputs/apk/debug/app-debug.apk", checks)
        self.assertNotIn(COMMIT_GATE, call)

    def test_only_the_publish_jobs_can_write(self):
        writers = [name for name, body in self.jobs.items() if "contents: write" in body]
        self.assertEqual(["publish-test-apk", "publish-commit-build"], writers)
        self.assertIn("permissions:\n  contents: read", CI)
        self.assertIn("permissions:\n  contents: read", CHECKS)
        self.assertNotIn("contents: write", CHECKS)

    def test_test_release_only_publishes_verified_main_pushes(self):
        publish = self.jobs["publish-test-apk"]
        self.assertIn("needs: [test-and-package, desktop]", publish)
        self.assertIn(MAIN_GUARD, publish)
        self.assertIn("needs.test-and-package.result == 'success'", publish)
        self.assertIn("needs.desktop.result == 'success'", publish)
        self.assertIn("group: abu-publish-test-b${{ github.run_number }}-r${{ github.run_attempt }}", publish)
        for marker in ('test "$(git rev-parse HEAD)" = "$GITHUB_SHA"',
                       "Abu-Desktop-v%s-Windows-x64-%s", "desktop/VERSION", "${GITHUB_SHA:0:12}",
                       "python3 scripts/ci_test_apk.py publish", "--backend-folder dist-backend",
                       "--windows-folder dist-windows", '--build-number "$GITHUB_RUN_NUMBER"',
                       '--run-id "$GITHUB_RUN_ID"', '--attempt "$GITHUB_RUN_ATTEMPT"',
                       '--sha "$GITHUB_SHA"', "actions: read"):
            self.assertIn(marker, publish)
        self.assertNotIn("secrets.", publish)
        self.assertNotIn("vars.", publish)
        self.assertIn("contents: write", publish)

    def test_partial_rerun_uses_exact_names_in_the_same_run(self):
        downloads = [step for step in self.jobs["publish-test-apk"].split("      - name: ")
                     if "uses: actions/download-artifact" in step]
        self.assertEqual(3, len(downloads))
        for step, name, path in zip(downloads,
                                    ("abu-debug-apk", "abu-backend-linux-amd64", "${{ steps.windows.outputs.name }}"),
                                    ("dist", "dist-backend", "dist-windows")):
            self.assertIn(f"name: {name}\n", step)
            self.assertIn(f"path: {path}\n", step)
            self.assertIn("github-token: ${{ github.token }}", step)
            self.assertIn("run-id: ${{ github.run_id }}", step)
            self.assertNotIn("pattern:", step)
        overwrite = "overwrite: ${{ " + MAIN_GUARD.removeprefix("if: ") + " && github.run_attempt > 1 }}"
        desktop = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        for workflow in (CHECKS, desktop):
            uploads = workflow.split("uses: actions/upload-artifact")[1:]
            self.assertTrue(uploads)
            for step in uploads:
                self.assertIn(overwrite, step)

    def test_ci_is_push_only_and_not_a_reusable_entry(self):
        triggers = top_level(CI)["on"]
        self.assertNotIn("workflow_call", CI)
        self.assertIn("push:", triggers)
        self.assertIn("workflow_dispatch:", triggers)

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
        self.assertIn("uses: ./.github/workflows/checks.yml", self.jobs["checks"])
        self.assertIn("upload_debug_artifact: 'false'", self.jobs["checks"])

    def test_release_gate_uses_the_read_only_checks_workflow(self):
        self.assertIn("uses: ./.github/workflows/checks.yml", self.jobs["checks"])
        self.assertNotIn("secrets: inherit", RELEASE)


class ChecksWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.jobs = job_blocks(CHECKS)

    def test_backend_artifact_is_built_after_go_tests_and_uploaded_separately(self):
        checks_job = self.jobs["server"]
        self.assertIn("go build ./...", checks_job)
        self.assertIn("go vet ./...", checks_job)
        self.assertIn("go test -race", checks_job)
        self.assertIn("CGO_ENABLED=0", checks_job)
        self.assertIn("GOOS=linux", checks_job)
        self.assertIn("GOARCH=amd64", checks_job)
        self.assertIn("GOAMD64=v1", checks_job)
        self.assertIn("-mod=readonly", checks_job)
        self.assertIn("-trimpath", checks_job)
        self.assertIn("./cmd/abu", checks_job)
        self.assertIn("abu-backend", checks_job)
        self.assertIn("SHA256SUMS", checks_job)
        self.assertIn("name: abu-backend-linux-amd64", checks_job)
        self.assertIn("if-no-files-found: error", checks_job)
        self.assertIn("retention-days", checks_job)
        # race 门禁必须保留真实 CGO，只有交叉构建才关掉 CGO
        self.assertEqual(1, checks_job.count("CGO_ENABLED=0"))
        race_step = checks_job.split("go test -race")[0].rsplit("- name:", 1)[-1]
        self.assertNotIn("CGO_ENABLED", race_step)
        # 产物检查必须明确断言，不用 || true 假装检查
        self.assertNotIn("file abu-linux-amd64 || true", checks_job)
        self.assertIn("ELF 64-bit LSB executable, x86-64", checks_job)
        self.assertIn("statically linked", checks_job)
        # 顺序：Go 测试 -> Linux 构建 -> 上传后端工件
        self.assertLess(checks_job.index("go test -race"), checks_job.index("CGO_ENABLED=0"))
        self.assertLess(checks_job.index("CGO_ENABLED=0"), checks_job.index("name: abu-backend-linux-amd64"))
        # 检查只读，无 secrets；联合投递仅在调用方 main push 中执行。
        self.assertNotIn("contents: write", CHECKS)
        self.assertNotIn("secrets.", CHECKS)
        self.assertEqual(1, CI.count("name: abu-backend-linux-amd64"))
        self.assertEqual(1, CHECKS.count("name: abu-backend-linux-amd64"))
    def test_only_reusable_and_read_only(self):
        triggers = top_level(CHECKS)["on"]
        self.assertIn("workflow_call:", triggers)
        self.assertNotIn("push:", triggers)
        self.assertNotIn("workflow_dispatch", triggers)
        self.assertEqual({"test-and-package", "server"}, set(self.jobs))
        for name, kind in (("test-and-package", "android"), ("server", "server")):
            job = self.jobs[name]
            self.assertNotIn("needs:", job)
            self.assertIn("scripts/ci_artifacts.py " + kind, job)
            self.assertIn("name: ${{ steps.package.outputs.name }}", job)
        self.assertIn("apksigner", self.jobs["test-and-package"])
        self.assertIn("permissions:\n  contents: read", CHECKS)
        self.assertNotIn("contents: write", CHECKS)
        self.assertNotIn("secrets.", CHECKS)


class SigningContractTest(unittest.TestCase):
    def test_signing_material_only_reaches_steps_not_workflow_env(self):
        for text in (CI, CHECKS, RELEASE):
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




class DesktopSyncWorkflowTest(unittest.TestCase):
    """桌面 Linux CI 接入真实 Go 家庭服务同步联测的行为契约。"""

    def setUp(self):
        self.workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.release = (ROOT / "desktop/release.py").read_text(encoding="utf-8")

    def steps(self):
        blocks = {}
        current = None
        for line in self.workflow.splitlines():
            if line.startswith("      - name: "):
                current = line.strip()[2:]
                blocks[current] = [line]
            elif current is not None:
                blocks[current].append(line)
        return {name: "\n".join(lines) for name, lines in blocks.items()}

    def release_cli(self, *arguments):
        return subprocess.run(
            [sys.executable, "-B", str(ROOT / "desktop/release.py"), *arguments],
            cwd=ROOT, capture_output=True, text=True, timeout=30)

    def test_linux_caches_backend_modules_once_without_writing_sums(self):
        steps = self.steps()
        cache = [name for name, body in steps.items() if "go mod download" in body]
        self.assertEqual(1, len(cache), list(steps))
        body = steps[cache[0]]
        self.assertIn("if: runner.os == 'Linux'", body)
        self.assertIn("working-directory: backend", body)
        self.assertNotIn("go get", body)
        self.assertNotIn("go mod tidy", body)
        # 下载后必须确认 go.mod/go.sum 未被改写。
        self.assertIn("go.mod", body)
        self.assertIn("go.sum", body)
        self.assertIn("--exit-code", body)
        tests = [name for name, body in steps.items() if "release.py test" in body]
        self.assertEqual(2, len(tests), tests)
        self.assertLess(self.workflow.index(cache[0]), self.workflow.index("release.py test"))

    def test_only_linux_test_step_passes_the_backend_snapshot(self):
        steps = self.steps()
        linux = [body for body in steps.values()
                 if "release.py test" in body and "runner.os == 'Linux'" in body]
        windows = [body for body in steps.values()
                   if "release.py test" in body and "runner.os == 'Windows'" in body]
        self.assertEqual(1, len(linux), list(steps))
        self.assertEqual(1, len(windows), list(steps))
        self.assertIn('--backend "$GITHUB_WORKSPACE/backend"', linux[0])
        self.assertNotIn("--backend", windows[0])
        self.assertNotIn("BUILD_ROOT/backend", self.workflow)
        self.assertNotIn("windows-check", self.workflow)
        self.assertNotIn("secrets.", self.workflow)
        self.assertLess(self.workflow.index("release.py test"),
                        self.workflow.index("release.py pack"))

    def test_release_cli_exposes_backend_only_for_linux(self):
        listed = self.release_cli("--help")
        self.assertEqual(0, listed.returncode, listed.stderr)
        self.assertIn("--backend", listed.stdout)
        rejected = self.release_cli(
            "test", "--target", "windows", "--out", str(ROOT / "unused-out"),
            "--leaf", str(ROOT), "--backend", str(ROOT))
        self.assertEqual(2, rejected.returncode, rejected.stderr)
        self.assertIn("--backend", rejected.stderr)
        self.assertIn("linux", rejected.stderr.lower())

    def test_integration_is_opt_in_offline_and_propagates_failures(self):
        self.assertIn('parser.add_argument("--backend"', self.release)
        self.assertIn("def sync_integration(", self.release)
        body = self.release[self.release.index("def test():"):self.release.index("def verify_binary")]
        guard = body.index("if args.backend:")
        self.assertIn("sync_integration(", body[guard:])
        self.assertNotIn("sync_integration(", body[:guard])
        region = self.release[self.release.index("def sync_integration("):self.release.index("def test():")]
        # 临时模块只读引用后端，不修改后端模块；离线 Go 构建。
        self.assertIn("tests/household.go", region)
        self.assertIn('"-mod=readonly"', region)
        self.assertIn("TemporaryDirectory", region)
        self.assertIn("replace abu.local/backend => ", region)
        for flag in ('CGO_ENABLED="0"', 'GOPROXY="off"', 'GOSUMDB="off"',
                     'GOTOOLCHAIN="local"', 'GOWORK="off"'):
            self.assertIn(flag, region)
        for case in ("tests/features_test.nim", "tests/chat_sync_test.nim", "tests/gtk_chat_sync.py"):
            self.assertIn(case, region)
        self.assertIn('"xvfb-run"', region)
        # 每个子进程都有有限超时，失败直接抛出而不是被吞掉。
        self.assertRegex(region, r"timeout=\d+")
        self.assertIn("check=True", region)
        self.assertNotIn("except", region)
        self.assertNotIn("check=False", self.release)
        self.assertNotIn("|| true", self.release)


if __name__ == "__main__":
    unittest.main(verbosity=2)
