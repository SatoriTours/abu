#!/usr/bin/env bash
# Run from the project root; no install, signing, downloads or root privileges.
set -euo pipefail
fail() { echo "Arch: $*" >&2; exit 1; }
archive=$(realpath -e "${1:?expected Linux archive}")
out=$(realpath -m "${2:?expected new output directory}")
version=$(<desktop/VERSION)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && $GITHUB_SHA =~ ^[0-9a-f]{40}$ && $GITHUB_RUN_NUMBER =~ ^[1-9][0-9]*$ ]]
sha=${GITHUB_SHA:0:12}
[[ ${archive##*/} == "Abu-Desktop-v$version-Linux-x86_64-$sha.tar.gz" ]] || fail "unexpected Linux filename"
[[ $(<"$archive.sha256") == "$(sha256sum "$archive" | cut -d' ' -f1)  ${archive##*/}" ]] || fail "archive digest mismatch"

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cp scripts/arch/PKGBUILD desktop/abu-desktop.desktop "$work/"
cd "$work"
# Extract only named regular payloads to fixed paths, never the user installer.
for member in abu icon.png LICENSES.txt VERSION platform SHA256SUMS; do
    tar -xOzf "$archive" -- "$member" > "$member"
    test -s "$member"
done
[[ $(<VERSION) == "$version" && $(<platform) == linux-amd64 ]] || fail "wrong version or platform"
for member in abu icon.png LICENSES.txt VERSION platform; do
    grep -Fxq "$(sha256sum "$member")" SHA256SUMS || fail "checksum mismatch: $member"
done
file -b abu | grep -Eq '^ELF 64-bit LSB (pie )?executable, x86-64'
desktop-file-validate abu-desktop.desktop
grep -Exq 'Exec=(/usr/bin/)?abu-desktop' abu-desktop.desktop
grep -Fxq 'Icon=abu-desktop' abu-desktop.desktop

export ABU_PKGVER="$version.r$GITHUB_RUN_NUMBER.g$sha"
# Ubuntu runners have no writable system pacman database. makepkg also queries
# pacman for .BUILDINFO, so give both queries the same private database.
mkdir "$work/bin" "$work/db"
printf '#!/bin/bash\nexec %q --dbpath %q "$@"\n' "$(type -P pacman)" "$work/db" > "$work/bin/pacman"
chmod 700 "$work/bin/pacman"
PATH="$work/bin:$PATH" PACMAN=pacman PKGDEST="$work" PKGEXT=.pkg.tar.zst \
    makepkg --nodeps --nosign --noconfirm
pkg="abu-desktop-$ABU_PKGVER-1-x86_64.pkg.tar.zst"
zstd -t "$pkg"
"$work/bin/pacman" -Qip "$pkg"
mkdir extracted
bsdtar -xf "$pkg" -C extracted
grep -Fxq 'depend = gtk4>=4.14' extracted/.PKGINFO
grep -Fxq 'arch = x86_64' extracted/.PKGINFO
test -x extracted/usr/bin/abu-desktop
cmp abu extracted/usr/bin/abu-desktop
cmp icon.png extracted/usr/share/icons/hicolor/72x72/apps/abu-desktop.png
cmp abu-desktop.desktop extracted/usr/share/applications/abu-desktop.desktop
cmp LICENSES.txt extracted/usr/share/licenses/abu-desktop/LICENSES.txt
test "$(find extracted/usr ! -type d | wc -l)" -eq 4

mkdir "$out"
mv "$pkg" "$out/"
cd "$out"
sha256sum "$pkg" > "$pkg.sha256"
sha256sum -c "$pkg.sha256"
if [[ -n ${GITHUB_OUTPUT:-} ]]; then
    printf 'version=%s\nsha=%s\n' "$version" "$sha" >> "$GITHUB_OUTPUT"
fi
