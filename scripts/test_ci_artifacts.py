"""Exercise the same offline packaging CLI used by branch builds."""
import hashlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile


CLI = Path(__file__).with_name("ci_artifacts.py").resolve()


class ArtifactsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / "native"
        self.source.mkdir()
        self.output = self.root / "out"
        (self.root / "desktop").mkdir()
        (self.root / "desktop/VERSION").write_text("0.1.2\n")
        self.env = dict(os.environ, GITHUB_OUTPUT=str(self.root / "outputs"),
                        GITHUB_SHA="abcdef012345" + "0" * 28, GITHUB_RUN_NUMBER="21")

    def package(self, kind, source, expected=None):
        result = subprocess.run([sys.executable, "-B", CLI, kind, source, self.output],
                                cwd=self.root, env=self.env, capture_output=True, text=True, timeout=15)
        if not expected:
            self.assertNotEqual(0, result.returncode)
            self.assertFalse((self.root / "outputs").exists())
            return
        self.assertEqual(0, result.returncode, result.stderr)
        path = self.output / expected
        sums = self.output / (expected + ".sha256")
        self.assertEqual({path, sums}, set(self.output.iterdir()))
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        self.assertEqual(digest + "  " + expected + "\n", sums.read_text())
        name = expected.removesuffix(".tar.gz").removesuffix(".zip").removesuffix(".apk")
        self.assertIn("name=" + name, (self.root / "outputs").read_text().splitlines())
        return path

    def server(self):
        binary = self.source / "abu-linux-amd64"
        binary.write_bytes(b"\x7fELFabc")
        digest = hashlib.sha256(binary.read_bytes()).hexdigest()
        (self.source / "SHA256SUMS").write_text(digest + "  abu-linux-amd64\n")
        return binary

    def test_server_has_only_original_executable_and_verified_manifest(self):
        binary = self.server()
        (self.source / "unrelated").write_bytes(b"private")
        path = self.package("server", self.source, "Abu-Server-Linux-amd64-b21-abcdef012345.tar.gz")
        with tarfile.open(path, "r:gz") as package:
            self.assertEqual(["abu-linux-amd64", "SHA256SUMS"], package.getnames())
            self.assertEqual(0o755, package.getmember(binary.name).mode)
            for name in package.getnames():
                self.assertEqual((self.source / name).read_bytes(), package.extractfile(name).read())

    def test_server_rejects_stale_checksum(self):
        self.server().write_bytes(b"\x7fELFchanged")
        self.package("server", self.source)

    def apk(self, package):
        path = self.source / "app-debug.apk"
        with zipfile.ZipFile(path, "w") as apk:
            apk.writestr("AndroidManifest.xml", package)
            apk.writestr("classes.dex", bytes(1 << 20))
        return path

    def test_apk_name_and_contents(self):
        source = self.apk("local.abu.debug")
        path = self.package("android", source, "Abu-Android-Debug-b21-abcdef012345.apk")
        self.assertEqual(source.read_bytes(), path.read_bytes())

    def test_not_a_debug_apk(self):
        self.package("android", self.apk("local.abu"))

    def test_invalid_sha_cannot_write_workflow_outputs(self):
        self.env["GITHUB_SHA"] = "a" * 40 + "\nname=override"
        self.package("android", self.apk("local.abu.debug"))

    def test_desktop_renaming_preserves_archive_and_rewrites_checksum(self):
        for target, suffix, public in [
            ("windows", "windows-x64.zip", "Windows-x64-abcdef012345.zip"),
            ("linux", "linux-x86_64.tar.gz", "Linux-x86_64-abcdef012345.tar.gz"),
        ]:
            with self.subTest(target=target):
                self.output = self.root / target
                archive = self.source / ("Abu-0.1.2-" + suffix)
                if target == "windows":
                    with zipfile.ZipFile(archive, "w") as package:
                        package.writestr("abu.exe", b"MZ")
                else:
                    with tarfile.open(archive, "w:gz") as package:
                        package.add(self.server(), arcname="abu")
                digest = hashlib.sha256(archive.read_bytes()).hexdigest()
                (self.source / (archive.name + ".sha256")).write_text(digest + "  " + archive.name + "\n")
                path = self.package(target, self.source, "Abu-Desktop-v0.1.2-" + public)
                self.assertEqual(archive.read_bytes(), path.read_bytes())

    def test_arch_rejects_wrong_platform_or_stale_inner_checksum_before_makepkg(self):
        # Even a correct outer checksum must not allow a stale payload to be repackaged.
        archive = self.root / "Abu-Desktop-v0.1.2-Linux-x86_64-abcdef012345.tar.gz"
        arch = CLI.with_name("package_arch.sh")
        (self.root / "scripts").symlink_to(CLI.parent, target_is_directory=True)
        (self.root / "desktop/abu-desktop.desktop").write_text(
            "[Desktop Entry]\nType=Application\nName=Abu\nExec=abu-desktop\nIcon=abu-desktop\n")
        files = {"abu": Path("/usr/bin/true").read_bytes(), "icon.png": b"image", "LICENSES.txt": b"text",
                 "VERSION": b"0.1.2\n", "platform": b"linux-amd64\n"}
        manifest = "".join(f"{hashlib.sha256(v).hexdigest()}  {k}\n" for k, v in files.items())
        for replace, reason in (({"platform": b"windows-amd64\n"}, "wrong version or platform"),
                                ({"abu": b"changed"}, "checksum mismatch: abu")):
            with self.subTest(replace=replace):
                with tarfile.open(archive, "w:gz") as package:
                    for key, data in dict(files, SHA256SUMS=manifest.encode(), **replace).items():
                        entry = tarfile.TarInfo(key)
                        entry.size = len(data)
                        package.addfile(entry, io.BytesIO(data))
                digest = hashlib.sha256(archive.read_bytes()).hexdigest()
                Path(str(archive) + ".sha256").write_text(digest + "  " + archive.name + "\n")
                result = subprocess.run(["bash", arch, archive, self.output], cwd=self.root, env=self.env,
                                        capture_output=True, text=True, timeout=15)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn(reason, result.stderr)
                self.assertFalse(self.output.exists())

    def test_tampered_desktop_archive_is_not_rehashed_as_trusted(self):
        path = self.source / "Abu-0.1.2-windows-x64.zip"
        path.write_bytes(b"tampered")
        (self.source / (path.name + ".sha256")).write_text("0" * 64 + "  " + path.name + "\n")
        self.package("windows", self.source)
