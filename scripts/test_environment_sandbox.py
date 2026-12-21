"""在“没有任何 gh 登录、真实 gh 调用立即失败”的环境里跑其余脚本测试。

CI 里没有 GH_TOKEN；本机可能已登录 gh，从而掩盖没被模拟的调用（本次失败就是这样漏掉的）。
本用例在子进程里用空 HOME、清掉令牌变量、PATH 最前面放一个只会失败并写标记的假 gh，
再跑发布脚本、离线组装、合成流水线与工作流静态契约：任何测试真的调用 gh，假 gh 会写标记并失败。
"""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent
MODULES = ["test_ci_release", "test_ci_test_apk", "test_ci_artifacts", "test_release_pipeline", "test_workflows"]
TOKEN_VARIABLES = ("GH_TOKEN", "GITHUB_TOKEN", "GH_CONFIG_DIR", "GITHUB_ENTERPRISE_TOKEN", "GH_HOST")
FAKE_GH = """#!/bin/sh
echo "FAKE_GH_CALLED $*" >> "$ABU_GH_MARKER"
exit 1
"""


class SandboxedSuiteTest(unittest.TestCase):
    def test_scripts_suite_passes_without_any_gh_login(self):
        with tempfile.TemporaryDirectory() as root_name:
            root = Path(root_name)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            fake = bin_dir / "gh"
            fake.write_text(FAKE_GH, encoding="utf-8")
            fake.chmod(0o755)
            marker = root / "gh-called"
            home = root / "home"
            home.mkdir()
            env = {key: value for key, value in os.environ.items() if key not in TOKEN_VARIABLES}
            env.update(
                HOME=str(home),
                PATH=str(bin_dir) + os.pathsep + env.get("PATH", ""),
                ABU_GH_MARKER=str(marker),
            )
            result = subprocess.run(
                [sys.executable, "-m", "unittest", *MODULES],
                cwd=SCRIPTS,
                text=True,
                capture_output=True,
                timeout=300,
                env=env,
            )
            called = marker.read_text(encoding="utf-8") if marker.exists() else ""
            self.assertEqual("", called, "有测试真的调用了 gh（CI 无登录会失败）：" + called)
            self.assertEqual(0, result.returncode, result.stdout[-3000:] + result.stderr[-3000:])


if __name__ == "__main__":
    unittest.main(verbosity=2)
