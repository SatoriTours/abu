"""Stage the download pair for a read-only Actions job, not a Release."""
import argparse
import os
from pathlib import Path
import re
import shutil
import tempfile

from ci_release import sha256_file
from ci_test_apk import build_backend_archive, validate_apk


def stage(source, directory, name, extension, expected=None):
    directory.mkdir()
    target = directory / (name + extension)
    shutil.copyfile(source, target)
    digest = sha256_file(target)
    if expected is not None and digest != expected:
        raise ValueError("archive digest mismatch")
    (directory / (target.name + ".sha256")).write_bytes(f"{digest}  {target.name}\n".encode("ascii"))
    if "GITHUB_OUTPUT" in os.environ:
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
            print("name=" + name, file=out)
    print(digest, target.name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=["android", "server", "linux", "windows"])
    parser.add_argument("source", type=Path)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    sha = os.environ["GITHUB_SHA"]
    build = os.environ["GITHUB_RUN_NUMBER"]
    if not re.fullmatch("[0-9a-f]{40}", sha) or not re.fullmatch("[1-9][0-9]*", build):
        raise ValueError("invalid build identity")
    stamp = f"b{build}-{sha[:12]}"
    if args.platform == "android":
        validate_apk(args.source)
        stage(args.source, args.directory, "Abu-Android-Debug-" + stamp, ".apk")
    elif args.platform == "server":
        with tempfile.TemporaryDirectory() as tmp:
            archive, digest = build_backend_archive(args.source, tmp, int(build), 1)
            stage(archive, args.directory, "Abu-Server-Linux-amd64-" + stamp, ".tar.gz", digest)
    else:
        version = Path("desktop/VERSION").read_text(encoding="ascii").strip()
        if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
            raise ValueError("invalid desktop version")
        label, extension = ("Windows-x64", ".zip") if args.platform == "windows" else ("Linux-x86_64", ".tar.gz")
        source = args.source / f"Abu-{version}-{label.lower()}{extension}"
        digest = sha256_file(source)
        if Path(str(source) + ".sha256").read_text(encoding="ascii") != f"{digest}  {source.name}\n":
            raise ValueError("release.py digest mismatch")
        name = f"Abu-Desktop-v{version}-{label}-{sha[:12]}"
        stage(source, args.directory, name, extension, digest)


if __name__ == "__main__":
    main()
