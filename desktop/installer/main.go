// Offline per-user installer. It never launches the payload or follows archive paths.
package main

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"
)

const windows = runtime.GOOS == "windows"
const limit = 64 << 20

var names = []string{"LICENSES.txt", "README.txt", "VERSION", "abu", "abu-setup", "icon.png", "platform"}
var versionRE = regexp.MustCompile(`^(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})\n$`)

type payload map[string][]byte

func fail(msg string) { panic(errors.New(msg)) }
func must(err error) {
	if err != nil {
		panic(err)
	}
}
func check(ok bool, msg string) {
	if !ok {
		fail(msg)
	}
}
func allowed(s string) bool {
	i := sort.SearchStrings(names, s)
	return s == "SHA256SUMS" || i < len(names) && names[i] == s
}
func sum(b []byte) string { return fmt.Sprintf("%x", sha256.Sum256(b)) }
func (p payload) verify() string {
	var manifest strings.Builder
	for _, name := range names {
		b := p[name]
		check(len(b) > 0, "missing package file")
		fmt.Fprintf(&manifest, "%s  %s\n", sum(b), name)
	}
	check(string(p["SHA256SUMS"]) == manifest.String(), "manifest mismatch")
	check(string(p["platform"]) == runtime.GOOS+"-amd64\n", "wrong platform")
	check(versionRE.Match(p["VERSION"]), "invalid version")
	return strings.TrimSpace(string(p["VERSION"]))
}
func regular(path string) os.FileInfo {
	info, err := os.Lstat(path)
	must(err)
	check(info.Mode().IsRegular() && info.Size() > 0 && info.Size() <= limit, "expected bounded regular file")
	return info
}
func rejectRemote(path string) {
	if windows {
		check(!strings.HasPrefix(path, `\\`) && !strings.HasPrefix(path, "//"), "local paths only")
	}
}
func archive(path, hash string) payload {
	rejectRemote(path)
	regular(path)
	b, err := os.ReadFile(path)
	must(err)
	check(len(b) <= limit && strings.EqualFold(sum(b), hash), "expected SHA-256 does not match")
	p := payload{}
	remaining := int64(limit)
	add := func(name string, r io.Reader) {
		check(allowed(name) && p[name] == nil, "unexpected or duplicate archive entry")
		data, e := io.ReadAll(io.LimitReader(r, remaining+1))
		must(e)
		remaining -= int64(len(data))
		check(remaining >= 0, "payload too large")
		p[name] = data
	}
	if windows {
		z, e := zip.NewReader(bytes.NewReader(b), int64(len(b)))
		must(e)
		for _, f := range z.File {
			check(f.Mode().IsRegular(), "unsafe ZIP entry")
			r, e := f.Open()
			must(e)
			add(f.Name, r)
			must(r.Close())
		}
	} else {
		gz, e := gzip.NewReader(bytes.NewReader(b))
		must(e)
		r := tar.NewReader(io.LimitReader(gz, limit+65536))
		for {
			h, e := r.Next()
			if e == io.EOF {
				break
			}
			must(e)
			check(h.Typeflag == tar.TypeReg, "unsafe tar entry")
			add(h.Name, r)
		}
		_, e = io.Copy(io.Discard, io.LimitReader(gz, 1))
		must(e)
		must(gz.Close())
	}
	p.verify()
	return p
}
func newer(a, b string) bool {
	left, right := strings.Split(a, "."), strings.Split(b, ".")
	for i, s := range left {
		x, _ := strconv.Atoi(s)
		y, _ := strconv.Atoi(right[i])
		if x != y {
			return x > y
		}
	}
	return false
}
func absent(path string) bool {
	_, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return true
	}
	must(err)
	return false
}
func directory(path string) {
	info, e := os.Lstat(path)
	must(e)
	check(info.IsDir() && info.Mode()&os.ModeSymlink == 0, "unsafe directory")
	if !windows {
		check(info.Mode().Perm()&0022 == 0, "shared writable directory")
	}
}
func parents(base string, create bool, path ...string) string {
	rejectRemote(base)
	check(filepath.IsAbs(base) && base == filepath.Clean(base), "invalid home")
	real, e := filepath.EvalSymlinks(base)
	must(e)
	check(real == base, "linked home not supported")
	directory(base)
	for _, s := range path {
		base = filepath.Join(base, s)
		if create && absent(base) {
			must(os.Mkdir(base, 0700))
		}
		directory(base)
	}
	return base
}
func write(path string, b []byte, mode os.FileMode) {
	f, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
	must(e)
	defer f.Close()
	_, e = f.Write(b)
	must(e)
	must(f.Sync())
}
func installed(path string) string {
	directory(path)
	list, e := os.ReadDir(path)
	must(e)
	check(len(list) == len(names)+1, "unexpected installed files")
	p := payload{}
	for _, item := range list {
		name := item.Name()
		check(allowed(name), "unknown installed file")
		file := filepath.Join(path, name)
		regular(file)
		p[name], e = os.ReadFile(file)
		must(e)
	}
	return p.verify()
}
func remove(path string) {
	installed(path)
	for _, s := range names {
		must(os.Remove(filepath.Join(path, s)))
	}
	must(os.Remove(filepath.Join(path, "SHA256SUMS")))
	must(os.Remove(path))
}
func stage(base string, p payload) string {
	dir, err := os.MkdirTemp(base, ".abu-stage-")
	must(err)
	ready := false
	defer func() {
		if !ready {
			os.RemoveAll(dir)
		}
	}()
	for n, b := range p {
		mode := os.FileMode(0600)
		if n == "abu" || n == "abu-setup" {
			mode = 0700
		}
		write(filepath.Join(dir, n), b, mode)
	}
	installed(dir)
	ready = true
	return dir
}
func run(args []string) {
	if windows {
		names[3] += ".exe"
		names[4] += ".exe"
	}
	sort.Strings(names)
	usage := "abu-setup check|install|upgrade ARCHIVE TRUSTED_SHA256  /  status|rollback|uninstall"
	check(len(args) > 0, usage)
	op := args[0]
	var p payload
	switch op {
	case "check", "install", "upgrade":
		check(len(args) == 3, usage)
		p = archive(args[1], args[2])
		fmt.Println("Verified Abu Desktop", p.verify(), runtime.GOOS, "amd64")
		if op == "check" {
			return
		}
	case "rollback", "uninstall", "status":
		check(len(args) == 1, usage)
	default:
		fail(usage)
	}
	fresh := op == "install"
	var parent, menu string
	if windows {
		parent = parents(os.Getenv("LOCALAPPDATA"), fresh, "Programs")
	} else {
		home, e := os.UserHomeDir()
		must(e)
		parent = parents(home, fresh, ".local", "share")
		menu = filepath.Join(parents(parent, fresh, "applications"), "local.abu.Desktop.desktop")
	}
	base := filepath.Join(parent, "abu-desktop")
	cur, prev := filepath.Join(base, "current"), filepath.Join(base, "previous")
	var launcher []byte
	if !windows {
		check(!strings.ContainsAny(cur, "\n\r\t\"\\$\x60%"), "unsafe menu path")
		launcher = []byte("[Desktop Entry]\nType=Application\nName=Abu Desktop\nExec=\"" + cur + "/abu\"\nIcon=" + cur + "/icon.png\nTerminal=false\nCategories=Network;Chat;\n")
	}
	lock := base + ".lock"
	must(os.Mkdir(lock, 0700))
	defer os.Remove(lock)
	if fresh {
		check(absent(base) && (windows || absent(menu)), "destination exists; nothing overwritten")
		must(os.Mkdir(base, 0700))
		defer os.Remove(base)
		st := stage(base, p)
		defer os.RemoveAll(st)
		if !windows {
			write(menu, launcher, 0600)
		}
		if e := os.Rename(st, cur); e != nil {
			if !windows {
				os.Remove(menu)
			}
			must(e)
		}
		fmt.Println("Installed Abu Desktop", p.verify())
		return
	}
	directory(base)
	list, e := os.ReadDir(base)
	must(e)
	for _, f := range list {
		check(f.Name() == "current" || f.Name() == "previous", "unknown entry; installation left intact")
	}
	if !windows {
		regular(menu)
		b, e := os.ReadFile(menu)
		must(e)
		check(bytes.Equal(b, launcher), "menu changed; installation left intact")
	}
	version := installed(cur)
	fmt.Println("Abu Desktop", version)
	backup := !absent(prev)
	if backup {
		fmt.Println("Backup", installed(prev))
	}
	if op == "status" {
		return
	}
	if op == "uninstall" {
		if backup {
			remove(prev)
		}
		remove(cur)
		must(os.Remove(base))
		if !windows {
			must(os.Remove(menu))
		}
		fmt.Println("Uninstalled; profile retained")
		return
	}
	var next string
	if op == "upgrade" {
		check(newer(p.verify(), version), "upgrade requires a newer version")
		next = stage(base, p)
		defer os.RemoveAll(next)
		if backup {
			remove(prev)
		}
	} else {
		check(backup, "no backup")
		next = prev
	}
	// All renames stay on one filesystem; recover the old version on failure.
	old := filepath.Join(base, "switching")
	must(os.Rename(cur, old))
	if e := os.Rename(next, cur); e != nil {
		must(os.Rename(old, cur))
		must(e)
	}
	must(os.Rename(old, prev))
	fmt.Println("Active Abu Desktop", installed(cur))
}
func main() {
	defer func() {
		if err := recover(); err != nil {
			fmt.Fprintln(os.Stderr, "Abu setup:", err)
			os.Exit(1)
		}
	}()
	run(os.Args[1:])
}
