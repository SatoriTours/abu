"""Verify the Activity, package and in-app update contract in packaged manifests."""

import sys
import unittest
from pathlib import Path
from xml.etree import ElementTree

ANDROID = "{http://schemas.android.com/apk/res/android}"
# 测试包用 applicationIdSuffix ".debug" 与正式包隔离；类名仍按 namespace 解析为 local.abu.*。
EXPECTED_PACKAGE = {"debug": "local.abu.debug", "release": "local.abu"}
MAIN = "local.abu.MainActivity"
PROBE = "local.abu.miniapps.probe.MiniAppProbeActivity"
INSTALL_PERMISSION = "android.permission.REQUEST_INSTALL_PACKAGES"
FILE_PROVIDER = "androidx.core.content.FileProvider"


def manifest_path(variant):
    return Path("app/build/intermediates/packaged_manifests") / variant / (
        f"process{variant.capitalize()}ManifestForPackage/AndroidManifest.xml"
    )


def activities(path):
    root = ElementTree.parse(path).getroot()
    package = root.attrib["package"]

    def qualified(name):
        if name.startswith("."):
            return package + name
        return name if "." in name else package + "." + name

    return package, {
        qualified(activity.attrib[ANDROID + "name"]): activity
        for activity in root.findall("application/activity")
    }


def permissions(path):
    root = ElementTree.parse(path).getroot()
    return {entry.attrib[ANDROID + "name"] for entry in root.findall("uses-permission")}


def providers(path):
    root = ElementTree.parse(path).getroot()
    return {entry.attrib[ANDROID + "name"]: entry for entry in root.findall("application/provider")}


class UiModeManifestTest(unittest.TestCase):
    def test_debug_and_release_main_handle_only_ui_mode(self):
        for variant, expected_package in EXPECTED_PACKAGE.items():
            with self.subTest(variant=variant):
                package, entries = activities(manifest_path(variant))
                self.assertEqual(package, expected_package)
                self.assertIn(MAIN, entries)
                self.assertEqual(entries[MAIN].get(ANDROID + "configChanges"), "uiMode")
                if variant == "debug":
                    self.assertIn(PROBE, entries)
                    self.assertNotIn("uiMode", entries[PROBE].get(ANDROID + "configChanges", "").split("|"))
                else:
                    self.assertNotIn(PROBE, entries)


class UpdateInstallContractTest(unittest.TestCase):
    """正式包独占应用内更新的安装能力；测试包既没有权限也不带 FileProvider。"""

    def test_release_declares_install_permission_and_scoped_file_provider(self):
        path = manifest_path("release")
        package = ElementTree.parse(path).getroot().attrib["package"]
        self.assertIn(INSTALL_PERMISSION, permissions(path))
        entries = providers(path)
        self.assertIn(FILE_PROVIDER, entries)
        provider = entries[FILE_PROVIDER]
        self.assertEqual(provider.attrib[ANDROID + "authorities"], package + ".update.fileprovider")
        self.assertEqual(provider.attrib[ANDROID + "exported"], "false")
        self.assertEqual(provider.attrib[ANDROID + "grantUriPermissions"], "true")

    def test_debug_has_no_install_permission_or_file_provider(self):
        path = manifest_path("debug")
        self.assertNotIn(INSTALL_PERMISSION, permissions(path))
        self.assertNotIn(FILE_PROVIDER, providers(path))


if __name__ == "__main__":
    unittest.main(verbosity=2)
