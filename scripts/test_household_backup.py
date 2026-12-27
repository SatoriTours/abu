"""Exercise the offline CLI with private, synthetic Abu data only."""

from contextlib import closing
from base64 import b64encode
import errno
import hashlib
import json
import os
from pathlib import Path
import signal
import sqlite3
import stat
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

import household_backup as backup


CLI = Path(backup.__file__).resolve()
DB_FORMATS = {"messages.json": "abu-chat-v1", "tasks.json": "abu-tasks-v1",
              "generated.json": "abu-generated-v1"}


class HouseholdBackupTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / "snapshot"
        self.source.mkdir(mode=0o700)
        self.package = self.root / "backup.zip"
        self.restored = self.root / "restored"

    def file(self, path, data):
        path.write_bytes(data)
        path.chmod(0o600)
        return path

    def cli(self, command, *args, error=None, cwd=None):
        result = subprocess.run([sys.executable, "-B", CLI, command, *args],
                                cwd=cwd if cwd is not None else self.root,
                                capture_output=True, text=True, timeout=15)
        if error is None:
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(f"{command}: OK\n", result.stdout)
        else:
            self.assertEqual(1, result.returncode, result.stderr)
            self.assertIn(error, result.stderr)
            self.assertFalse(result.stdout)
        return result

    def assert_no_stage(self):
        self.assertEqual([], list(self.root.glob(".abu-backup-*")))

    def db(self, space, name, owner, generation, wal=False):
        db_path = space / (name + ".sqlite")
        # Materialize a frozen WAL image before closing the isolated fixture database.
        temp = self.root / "fixture.sqlite" if wal else db_path
        with closing(sqlite3.connect(temp)) as db:
            if wal:
                db.execute("PRAGMA journal_mode=WAL")
                db.execute("PRAGMA wal_autocheckpoint=0")
            db.execute("CREATE TABLE meta(format, identity)")
            db.execute("CREATE TABLE records(owner, value)")
            db.execute("INSERT INTO meta VALUES (?, ?)", (DB_FORMATS[name], generation))
            db.execute("INSERT INTO records VALUES (?, ?)", (owner, f"data for {owner}"))
            db.commit()
            if wal:
                for suffix in ("", "-wal", "-shm"):
                    self.file(Path(str(db_path) + suffix), Path(str(temp) + suffix).read_bytes())
        db_path.chmod(0o600)
        marker = self.file(space / (name + ".sqlite.ready"), generation.encode("ascii"))
        ledger = space / ".abu-generations"
        ledger.mkdir(mode=0o700, exist_ok=True)
        os.link(marker, ledger / name)
        self.file(space / name, b"[]")  # Superseded JSON also belongs to the whole-tree backup.

    @staticmethod
    def contents(root):
        return {path.relative_to(root): (None if path.is_dir() else path.read_bytes())
                for path in root.rglob("*")}

    def test_complete_snapshot_round_trip_and_sqlite_isolation(self):
        household = self.source / "household"
        household.mkdir(mode=0o700)
        accounts = {"version": 1, "accounts": [], "sessions": []}
        for i, user in enumerate(("alice", "bob"), start=1):
            accounts["accounts"].append({
                "username": user, "kdf": "pbkdf2-sha256", "iterations": 600000,
                "salt": b64encode(bytes([i]) * 16).decode("ascii"),
                "key": b64encode(bytes([i]) * 32).decode("ascii"),
                "createdAt": "2025-01-01T00:00:00Z",
            })
            accounts["sessions"].append({
                "username": user, "tokenHash": b64encode(bytes([i + 2]) * 32).decode("ascii"),
                "createdAt": "2025-01-01T00:00:00Z", "expiresAt": "2025-01-31T00:00:00Z",
            })
            space = household / user
            space.mkdir(mode=0o700)
            for j, name in enumerate(DB_FORMATS):
                self.db(space, name, user, f"{i * 10 + j:032x}", wal=(i == 1 and j == 0))
            self.file(space / "app-personal-todo.json", json.dumps({"owner": user}).encode())
        self.file(household / "accounts.json", json.dumps(accounts).encode())
        self.file(self.source / "bots.json", b'{"scope":"development"}')
        self.file(self.source / ".hidden", b"hidden data")
        (self.source / ".empty").mkdir(mode=0o700)
        (self.source / ".hidden").chmod(0o400)
        self.source.chmod(0o500)
        self.addCleanup(self.source.chmod, 0o700)
        expected = self.contents(self.source)

        self.cli("backup", self.source, self.package)
        self.cli("verify", self.package)
        self.cli("restore", self.package, self.restored)
        self.assertEqual(0o600, stat.S_IMODE(self.package.stat().st_mode))
        self.assertEqual(0o700, stat.S_IMODE(self.restored.stat().st_mode))
        self.assertEqual(expected, self.contents(self.restored))
        for path in self.restored.rglob("*"):
            self.assertEqual(0o700 if path.is_dir() else 0o600, stat.S_IMODE(path.stat().st_mode))
        restored_accounts = json.loads((self.restored / "household/accounts.json").read_bytes())
        self.assertEqual(accounts, restored_accounts)
        for user in ("alice", "bob"):
            space = self.restored / "household" / user
            for name, expected_format in DB_FORMATS.items():
                with closing(sqlite3.connect(space / (name + ".sqlite"))) as db:
                    self.assertEqual([("ok",)], db.execute("PRAGMA integrity_check").fetchall())
                    self.assertEqual([(user, f"data for {user}")],
                                     db.execute("SELECT * FROM records").fetchall())
                    stored_format, generation = db.execute("SELECT format, identity FROM meta").fetchone()
                    self.assertEqual(expected_format, stored_format)
                    self.assertEqual(generation.encode(), (space / (name + ".sqlite.ready")).read_bytes())
                    self.assertEqual(generation.encode(), (space / ".abu-generations" / name).read_bytes())
                    db.execute("DELETE FROM records")
                    db.commit()
        self.assertEqual(expected, self.contents(self.source))
        self.cli("verify", self.package)
        self.assert_no_stage()

    def test_rejects_unsafe_source_entries_and_paths(self):
        outside = self.file(self.root / "outside", b"sentinel")
        bad = self.source / "bad"
        for create, error in (
            (lambda: bad.symlink_to(outside), "unsupported file type"),
            (lambda: os.mkfifo(bad, 0o600), "unsupported file type"),
            (lambda: os.link(outside, bad), "hard link outside"),
            (lambda: (bad.touch(), bad.chmod(0o644)), "private entry"),
        ):
            with self.subTest(error=error):
                create()
                self.cli("backup", self.source, self.package, error=error)
                self.assertFalse(self.package.exists())
                bad.unlink()
        self.cli("backup", self.source, self.source / "nested.zip", error="within the source")
        self.cli("backup", self.source, self.root / ".." / "backup.zip", error="invalid path")
        bad.symlink_to(self.source, target_is_directory=True)
        self.cli("backup", bad, self.package, error="Not a directory")
        self.assertEqual(b"sentinel", outside.read_bytes())
        self.assert_no_stage()

    def test_rejects_empty_backup_source_from_private_working_directory(self):
        self.file(self.source / "data", b"sentinel")
        self.cli("backup", "", self.package, cwd=self.source, error="invalid path")
        self.assertFalse(self.package.exists())
        self.assert_no_stage()

    def test_rejects_ambiguous_spelling_at_every_cli_path_position(self):
        self.cli("backup", "snapshot", "backup.zip")
        original = self.package.read_bytes()
        cases = (
            ("backup", (self.source, self.root / "new.zip")),
            ("verify", (self.package,)),
            ("restore", (self.package, self.restored)),
        )
        for command, paths in cases:
            for index, path in enumerate(paths):
                invalid_paths = (
                    "", ".", "..", "/", f"./{path.name}", f"{path}/.",
                    f"{path.parent}/./{path.name}", f"{path.parent}/../{path.parent.name}/{path.name}",
                    f"{path.parent}//{path.name}", f"/{path}", f"{path}/",
                )
                for invalid in invalid_paths:
                    with self.subTest(command=command, position=index, raw=invalid):
                        args = list(paths)
                        args[index] = invalid
                        self.cli(command, *args, error="invalid path")
                        self.assertFalse((self.root / "new.zip").exists())
                        self.assertFalse(self.restored.exists())
                        self.assert_no_stage()
        self.assertEqual(original, self.package.read_bytes())
        self.cli("verify", "backup.zip")
        self.cli("restore", "backup.zip", "restored")
        self.assertTrue(self.restored.is_dir())

    def test_destinations_and_backup_input_are_protected(self):
        self.cli("backup", self.source, self.package)
        original = self.package.read_bytes()
        self.cli("backup", self.source, self.package, error="already exists")
        self.cli("restore", self.package, self.source, error="already exists")
        self.restored.symlink_to(self.root / "uncreated")
        self.cli("restore", self.package, self.restored, error="already exists")
        self.assertTrue(self.restored.is_symlink())
        self.assertFalse((self.root / "uncreated").exists())
        public = self.root / "public"
        public.mkdir()
        public.chmod(0o755)
        self.cli("restore", self.package, public / "new", error="private entry")
        public.chmod(0o700)
        parent_link = self.root / "parent-link"
        parent_link.symlink_to(public, target_is_directory=True)
        self.cli("restore", self.package, parent_link / "new", error="Not a directory")
        self.cli("backup", self.source, parent_link / "new", error="Not a directory")
        package_link = self.root / "package-link"
        package_link.symlink_to(self.package)
        self.cli("verify", package_link, error="private entry")
        package_link.unlink()
        os.link(self.package, package_link)
        self.cli("verify", self.package, error="single link")
        package_link.unlink()
        self.package.chmod(0o644)
        self.cli("verify", self.package, error="private entry")
        self.package.chmod(0o600)
        self.assertEqual(original, self.package.read_bytes())
        self.assert_no_stage()

    def forge(self, tree, members=(), manifest=None):
        with zipfile.ZipFile(self.package, "w") as archive:
            for entry, data in members:
                archive.writestr(entry, data)
            if manifest is None:
                manifest = json.dumps({"format": backup.FORMAT, "tree": tree})
            archive.writestr(backup.member(backup.MANIFEST), manifest)
        self.package.chmod(0o600)

    def reject_package(self, error):
        original = self.package.read_bytes()
        for command, args in (("verify", ()), ("restore", (self.restored,))):
            self.cli(command, self.package, *args, error=error)
        self.assertEqual(original, self.package.read_bytes())
        self.assertFalse(self.restored.exists())
        self.assert_no_stage()

    def test_malformed_archives_are_rejected_without_output(self):
        payload = b"synthetic-payload"
        digest = hashlib.sha256(payload).hexdigest()
        for name in ("../escape", "/escape", "x/../../escape", "x\\escape", "C:/escape", "x//escape"):
            with self.subTest(name=name):
                self.forge({name: None})
                self.reject_package("unsafe data path")
        self.assertFalse((self.root / "escape").exists())
        self.forge({"x/y": None})
        self.reject_package("missing parent")
        self.forge({}, manifest='{"tree":{},"tree":{}}')
        self.reject_package("duplicate manifest key")
        link = backup.member("0")
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        self.forge({"file": [len(payload), digest]}, [(link, payload)])
        self.reject_package("unsupported archive member")
        self.forge({"file": [len(payload), digest]})
        self.reject_package("member count")
        self.forge({"file": [len(payload), digest]}, [(backup.member("extra"), payload)])
        self.reject_package("member does not match")
        self.forge({"file": [len(payload), "0" * 64]}, [(backup.member("0"), payload)])
        self.reject_package("checksum mismatch")
        self.forge({"file": [len(payload), digest]}, [(backup.member("0"), payload)])
        valid = self.package.read_bytes()
        self.file(self.package, valid.replace(payload, b"X" + payload[1:], 1))
        self.reject_package("CRC")
        self.file(self.package, valid[:-10])
        self.reject_package("zip file")

    def test_detects_source_change_and_leaves_no_partial_backup(self):
        data = self.file(self.source / "data", b"original")
        stream = backup.stream

        def change(source, size, target=None):
            result = stream(source, size, target)
            self.file(data, b"modified")
            return result

        with patch.object(backup, "stream", side_effect=change):
            with self.assertRaisesRegex(backup.BackupError, "input changed"):
                backup.backup(self.source, self.package)
        self.assertEqual(b"modified", data.read_bytes())
        self.assertFalse(self.package.exists())
        self.assert_no_stage()

    def test_publish_does_not_overwrite_concurrent_destination(self):
        publish = backup.publish

        def race(*args):
            self.restored.mkdir()
            self.file(self.restored / "marker", b"concurrent")
            publish(*args)

        self.cli("backup", self.source, self.package)
        with patch.object(backup, "publish", side_effect=race):
            with self.assertRaises(FileExistsError):
                backup.read_package(self.package, self.restored)
        self.assertEqual(b"concurrent", (self.restored / "marker").read_bytes())
        self.assert_no_stage()

    def test_replaced_package_prevents_restore_publication(self):
        self.file(self.source / "data", b"sentinel")
        self.cli("backup", self.source, self.package)
        original = self.package.read_bytes()
        replacement = self.file(self.root / "replacement", original)
        check = backup.check_package

        def replace(file, restore=None):
            check(file, restore)
            replacement.replace(self.package)

        with patch.object(backup, "check_package", side_effect=replace):
            with self.assertRaisesRegex(backup.BackupError, "input changed"):
                backup.read_package(self.package, self.restored)
        self.assertFalse(self.restored.exists())
        self.assertEqual(original, self.package.read_bytes())
        self.assert_no_stage()

    def test_space_error_enospc_and_signal_discard_staging(self):
        data = self.file(self.source / "data", b"sentinel")
        no_space = SimpleNamespace(f_frsize=4096, f_bavail=0, f_files=1, f_favail=0)
        with patch.object(backup.os, "fstatvfs", return_value=no_space):
            with self.assertRaisesRegex(backup.BackupError, "insufficient space"):
                backup.backup(self.source, self.package)
        self.assertFalse(self.package.exists())
        self.cli("backup", self.source, self.package)
        original = self.package.read_bytes()
        with patch.object(backup, "stream", side_effect=OSError(errno.ENOSPC, "disk full")):
            with self.assertRaisesRegex(OSError, "disk full"):
                backup.read_package(self.package, self.restored)
        stream = backup.stream

        def interrupt(source, size, target=None):
            backup.interrupt(signal.SIGTERM, None)
            return stream(source, size, target)

        with patch.object(backup, "interrupted", False), patch.object(backup, "stream", side_effect=interrupt):
            with self.assertRaisesRegex(backup.BackupError, "interrupted"):
                backup.read_package(self.package, self.restored)
        self.assertFalse(self.restored.exists())
        self.assertEqual(original, self.package.read_bytes())
        self.assertEqual(b"sentinel", data.read_bytes())
        self.assert_no_stage()


if __name__ == "__main__":
    unittest.main()
