"""Offline Abu data-tree backup, verification and restore on Linux."""

import argparse
from collections import Counter
from contextlib import contextmanager
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import stat
import sys
import zipfile


CHUNK = 1 << 20
MAX_MANIFEST = 32 << 20
FILE_MODE = stat.S_IFREG | 0o600
MANIFEST = "manifest.json"
FORMAT = "abu-offline-backup-v1"
READ_FLAGS = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
DIR_FLAGS = READ_FLAGS | os.O_DIRECTORY
interrupted = False


class BackupError(Exception):
    pass


def interrupt(signum, frame):
    global interrupted
    interrupted = True


def checkpoint():
    if interrupted:
        raise BackupError("interrupted")


@contextmanager
def location(raw):
    raw = os.fspath(raw)
    # Path drops empty and dot components, including the trailing slash of a file.
    if "\x00" in raw or any(part in ("", ".", "..") for part in raw.removeprefix("/").split("/")):
        raise BackupError(
            f"invalid path {raw!r}; use a named absolute or relative path without "
            "'.', '..', repeated slashes, or a trailing slash"
        )
    path = Path(raw)
    if not path.is_absolute():
        path = Path.cwd() / path
    fd = os.open("/", DIR_FLAGS)
    ancestors = set()
    try:
        ancestors.add(identity(os.fstat(fd)))
        for part in path.parts[1:-1]:
            child = os.open(part, DIR_FLAGS, dir_fd=fd)
            os.close(fd)
            fd = child
            ancestors.add(identity(os.fstat(fd)))
        yield fd, path.name, ancestors
    finally:
        os.close(fd)


def identity(info):
    return info.st_dev, info.st_ino


def stamp(info):
    return (identity(info), info.st_mode, info.st_uid, info.st_gid,
            info.st_nlink, info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def private(info, kind, name):
    mode = info.st_mode
    if stat.S_IFMT(mode) != kind or info.st_uid != os.geteuid() or mode & 0o7077:
        raise BackupError(f"expected a private entry owned by the current user: {name!r}")


def unchanged(fd, original, name, parent=None):
    if stamp(os.fstat(fd)) != stamp(original) or (
        parent is not None
        and stamp(os.stat(name, dir_fd=parent, follow_symlinks=False)) != stamp(original)
    ):
        raise BackupError(f"input changed: {name!r}")


def still_at(raw, fd, original, parent):
    with location(raw) as (current_parent, name, _):
        if identity(os.fstat(current_parent)) != identity(os.fstat(parent)):
            raise BackupError("input parent moved")
        unchanged(fd, original, name, current_parent)


def open_regular(parent, name, info):
    # Pin and inspect the inode before opening it for reading, even if the path is replaced.
    pinned = os.open(name, os.O_PATH | os.O_NOFOLLOW, dir_fd=parent)
    try:
        unchanged(pinned, info, name, parent)
        return os.open(f"/proc/self/fd/{pinned}", os.O_RDONLY | os.O_NONBLOCK)
    finally:
        os.close(pinned)


def mount_id(fd):
    # Device numbers alone do not distinguish a same-filesystem bind mount.
    with open(f"/proc/self/fdinfo/{fd}", encoding="ascii") as info:
        for line in info:
            if line.startswith("mnt_id:"):
                return line.split()[1]
    raise BackupError("cannot identify input mount")


def safe_path(name):
    parts = name.split("/")
    if (len(os.fsencode(name)) > 4000 or len(parts) > 128 or "\\" in name or "\x00" in name
            or re.match(r"^[a-zA-Z]:", name)
            or any(part in ("", ".", "..") or len(os.fsencode(part)) > 255 for part in parts)):
        raise BackupError(f"unsafe data path: {name!r}")


def walk(fd, mount, prefix=""):
    for part in sorted(os.listdir(fd)):
        checkpoint()
        name = prefix + part
        safe_path(name)
        info = os.stat(part, dir_fd=fd, follow_symlinks=False)
        kind = stat.S_IFMT(info.st_mode)
        if kind not in (stat.S_IFDIR, stat.S_IFREG):
            raise BackupError(f"unsupported file type: {name!r}")
        private(info, kind, name)
        if kind == stat.S_IFDIR:
            child = os.open(part, DIR_FLAGS, dir_fd=fd)
        else:
            child = open_regular(fd, part, info)
        try:
            unchanged(child, info, part, fd)
            if mount_id(child) != mount:
                raise BackupError(f"nested mount: {name!r}")
            yield name, info, child
            if kind == stat.S_IFDIR:
                yield from walk(child, mount, name + "/")
            unchanged(child, info, part, fd)
        finally:
            os.close(child)


def stream(source, size, target=None):
    digest = hashlib.sha256()
    left = size
    while left:
        checkpoint()
        data = source.read(min(left, CHUNK))
        if not data:
            raise BackupError("truncated file")
        if target is not None:
            target.write(data)
        digest.update(data)
        left -= len(data)
    if source.read(1):
        raise BackupError("file exceeds its declared size")
    return digest.hexdigest()


def space(fd, sizes, entries):
    fs = os.fstatvfs(fd)
    block = fs.f_frsize
    needed = sum((size + block - 1) // block * block for size in sizes)
    if (needed + entries * block > fs.f_bavail * block
            or (fs.f_files and entries > fs.f_favail)):
        raise BackupError("insufficient space or filesystem entries")


def absent(parent, name):
    try:
        os.stat(name, dir_fd=parent, follow_symlinks=False)
    except FileNotFoundError:
        return
    raise BackupError(f"destination already exists: {name!r}")


@contextmanager
def staging(parent):
    name = ".abu-backup-" + secrets.token_hex(12)
    os.mkdir(name, 0o700, dir_fd=parent)
    try:
        fd = os.open(name, DIR_FLAGS, dir_fd=parent)
        try:
            yield fd
        finally:
            os.close(fd)
    finally:
        shutil.rmtree(name, dir_fd=parent)


def publish(stage, leaf, parent, name, raw):
    with location(raw) as (current, _, _):
        if identity(os.fstat(current)) != identity(os.fstat(parent)):
            raise BackupError("destination parent moved")
        private(os.fstat(current), stat.S_IFDIR, "destination parent")
    rename = getattr(ctypes.CDLL(None, use_errno=True), "renameat2", None)
    if rename is None:
        raise BackupError("runtime does not support atomic no-replace rename")
    rename.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int,
                       ctypes.c_char_p, ctypes.c_uint]
    os.fsync(stage)
    checkpoint()
    if rename(stage, os.fsencode(leaf), parent, os.fsencode(name), 1):  # RENAME_NOREPLACE
        error = ctypes.get_errno()
        raise OSError(error, os.strerror(error), name)
    try:
        os.fsync(parent)
        os.fsync(stage)
    except OSError as error:
        raise BackupError(f"destination published, but directory sync failed: {error}") from error


def new_file(parent, name):
    return os.fdopen(os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                             0o600, dir_fd=parent), "wb")


def member(name):
    entry = zipfile.ZipInfo(name)
    entry.external_attr = FILE_MODE << 16
    return entry


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise BackupError("duplicate manifest key")
        result[key] = value
    return result


def check_package(file, restore=None):
    with zipfile.ZipFile(file) as archive:
        members = archive.infolist()
        if not members or members[-1].orig_filename != MANIFEST:
            raise BackupError("missing backup manifest")
        for entry in members:
            if (entry.flag_bits or entry.compress_type != zipfile.ZIP_STORED
                    or entry.compress_size != entry.file_size
                    or entry.external_attr != FILE_MODE << 16):
                raise BackupError("unsupported archive member")
        manifest_entry = members[-1]
        if manifest_entry.file_size > MAX_MANIFEST:
            raise BackupError("backup manifest is too large")
        manifest = json.loads(archive.read(manifest_entry), object_pairs_hook=unique_object)
        if (not isinstance(manifest, dict) or set(manifest) != {"format", "tree"}
                or manifest["format"] != FORMAT or not isinstance(manifest["tree"], dict)):
            raise BackupError("invalid backup manifest")
        tree = manifest["tree"]
        files = {}
        for name, value in tree.items():
            checkpoint()
            safe_path(name)
            parent, _, _ = name.rpartition("/")
            if parent and (parent not in tree or tree[parent] is not None):
                raise BackupError(f"missing parent directory: {name!r}")
            if value is None:
                continue
            if (not isinstance(value, list) or len(value) != 2 or type(value[0]) is not int
                    or value[0] < 0 or not isinstance(value[1], str)
                    or not re.fullmatch(r"[0-9a-f]{64}", value[1])):
                raise BackupError(f"invalid file record: {name!r}")
            files[name] = value
        if len(members) != len(files) + 1:
            raise BackupError("archive member count does not match the manifest")
        for index, (entry, (size, _)) in enumerate(zip(members[:-1], files.values())):
            if entry.orig_filename != str(index) or entry.file_size != size:
                raise BackupError("archive member does not match the manifest")
        if restore is not None:
            directories = sorted((name for name in tree if tree[name] is None),
                                 key=lambda name: name.count("/"))
            space(restore, (size for size, _ in files.values()), len(tree) + 1)
            for name in directories:
                checkpoint()
                os.mkdir(name, 0o700, dir_fd=restore)
        for entry, (name, (size, expected)) in zip(members[:-1], files.items()):
            checkpoint()
            with archive.open(entry) as source:
                if restore is None:
                    actual = stream(source, size)
                else:
                    with new_file(restore, name) as target:
                        actual = stream(source, size, target)
                        target.flush()
                        os.fsync(target.fileno())
                if actual != expected:
                    raise BackupError(f"checksum mismatch: {name!r}")
        if restore is not None:
            for name in reversed(directories):
                checkpoint()
                fd = os.open(name, DIR_FLAGS, dir_fd=restore)
                try:
                    os.fsync(fd)
                finally:
                    os.close(fd)
            os.fsync(restore)


def backup(source, destination):
    with location(source) as (parent, name, _), location(destination) as (out, leaf, ancestors):
        private(os.fstat(out), stat.S_IFDIR, "destination parent")
        absent(out, leaf)
        root = os.open(name, DIR_FLAGS, dir_fd=parent)
        try:
            original = os.fstat(root)
            private(original, stat.S_IFDIR, name)
            mount = mount_id(root)
            inventory = {path: info for path, info, _ in walk(root, mount)}
            dirs = {identity(original)}
            dirs.update(identity(info) for info in inventory.values() if stat.S_ISDIR(info.st_mode))
            if ancestors & dirs:
                raise BackupError("backup destination is within the source tree")
            files = [info for info in inventory.values() if stat.S_ISREG(info.st_mode)]
            links = Counter(map(identity, files))
            if any(links[identity(info)] != info.st_nlink for info in files):
                raise BackupError("source contains a hard link outside the data tree")
            # Allow for the manifest and ZIP headers plus the two staging entries.
            overhead = sum(256 + len(json.dumps(path)) for path in inventory) + 4096
            space(out, (sum(info.st_size for info in files) + overhead,), 2)
            with staging(out) as stage:
                with new_file(stage, "package") as file:
                    with zipfile.ZipFile(file, "w") as archive:
                        tree = {}
                        index = 0
                        for path, info, fd in walk(root, mount):
                            if path not in inventory or stamp(inventory[path]) != stamp(info):
                                raise BackupError(f"input changed: {path!r}")
                            if stat.S_ISDIR(info.st_mode):
                                tree[path] = None
                                continue
                            with os.fdopen(os.dup(fd), "rb") as data:
                                with archive.open(member(str(index)), "w", force_zip64=True) as target:
                                    tree[path] = [info.st_size, stream(data, info.st_size, target)]
                            index += 1
                        if inventory.keys() != tree.keys():
                            raise BackupError("source inventory changed")
                        manifest = json.dumps({"format": FORMAT, "tree": tree}).encode("ascii")
                        if len(manifest) > MAX_MANIFEST:
                            raise BackupError("backup manifest is too large")
                        archive.writestr(member(MANIFEST), manifest)
                    file.flush()
                    os.fsync(file.fileno())
                with os.fdopen(os.open("package", READ_FLAGS, dir_fd=stage), "rb") as file:
                    check_package(file)
                if ({path: stamp(info) for path, info in inventory.items()}
                        != {path: stamp(info) for path, info, _ in walk(root, mount)}):
                    raise BackupError("source inventory changed")
                still_at(source, root, original, parent)
                publish(stage, "package", out, leaf, destination)
        finally:
            os.close(root)


def read_package(source, destination=None):
    with location(source) as (parent, name, _):
        info = os.stat(name, dir_fd=parent, follow_symlinks=False)
        private(info, stat.S_IFREG, name)
        if info.st_nlink != 1:
            raise BackupError("backup package must have a single link")
        with os.fdopen(open_regular(parent, name, info), "rb") as file:
            unchanged(file.fileno(), info, name, parent)
            if destination is None:
                check_package(file)
                still_at(source, file.fileno(), info, parent)
                checkpoint()
                return
            with location(destination) as (out, leaf, _):
                private(os.fstat(out), stat.S_IFDIR, "destination parent")
                absent(out, leaf)
                space(out, (), 2)
                with staging(out) as stage:
                    os.mkdir("data", 0o700, dir_fd=stage)
                    target = os.open("data", DIR_FLAGS, dir_fd=stage)
                    try:
                        check_package(file, restore=target)
                    finally:
                        os.close(target)
                    still_at(source, file.fileno(), info, parent)
                    publish(stage, "data", out, leaf, destination)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    create = sub.add_parser("backup", help="package a stopped data directory or consistent snapshot")
    create.add_argument("source")
    create.add_argument("destination")
    verify = sub.add_parser("verify", help="check a package without extracting it")
    verify.add_argument("source")
    restore = sub.add_parser("restore", help="verify and restore to a new directory")
    restore.add_argument("source")
    restore.add_argument("destination")
    args = parser.parse_args()
    os.umask(0o077)
    signal.signal(signal.SIGINT, interrupt)
    signal.signal(signal.SIGTERM, interrupt)
    try:
        if args.command == "backup":
            backup(args.source, args.destination)
        else:
            read_package(args.source, getattr(args, "destination", None))
    except (BackupError, OSError, ValueError, zipfile.BadZipFile, RuntimeError,
            OverflowError) as error:
        print(f"{args.command}: {error}", file=sys.stderr)
        return 1
    print(f"{args.command}: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
