package httpapi

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestBrowserTempLocationKeepsRuntimeSocketsShort(t *testing.T) {
	profileRoot := filepath.Join(t.TempDir(), strings.Repeat("p", 50))
	path, err := browserTempLocation(profileRoot, t.TempDir(), "identity")
	if err != nil {
		t.Fatal(err)
	}
	chromeSocket := filepath.Join(path, "org.chromium.Chromium.123456", "SingletonSocket")
	if len(chromeSocket) > 103 {
		t.Fatalf("Chromium singleton socket path is too long: %d %q", len(chromeSocket), chromeSocket)
	}
	agentSocket := filepath.Join(path, "abu-1234567890abcdef.sock")
	if len(agentSocket) > 103 {
		t.Fatalf("agent-browser socket path is too long: %d %q", len(agentSocket), agentSocket)
	}
}

func TestBrowserRuntimeUsesShortAgentSocketDir(t *testing.T) {
	runtime := newCLIBrowserRuntime("/bin/true", "abu-1234567890abcdef", "/profile", "/home", "/tmp/short", "key", "http://127.0.0.1:1", "/policy", "/chromium", nil)
	env := runtime.(*cliBrowserRuntime).env()
	found := ""
	for _, entry := range env {
		if strings.HasPrefix(entry, "AGENT_BROWSER_SOCKET_DIR=") {
			found = strings.TrimPrefix(entry, "AGENT_BROWSER_SOCKET_DIR=")
		}
	}
	if found != "/tmp/short" {
		t.Fatalf("agent-browser socket dir is not the short temp dir: %q", found)
	}
}

func TestBrowserResourceIdentityIncludesPathQueryAndFragment(t *testing.T) {
	base := "https://fixture.example.org/start?step=first#one"
	if !sameBrowserResource(base, "https://fixture.example.org/start?step=first#one") {
		t.Fatal("identical resource was not accepted")
	}
	for _, other := range []string{
		"https://fixture.example.org/other?step=first#one",
		"https://fixture.example.org/start?step=second#one",
		"https://fixture.example.org/start?step=first#two",
	} {
		if sameBrowserResource(base, other) {
			t.Fatalf("different resource was accepted: %q", other)
		}
	}
}

func TestBrowserTempLocationWithLongTmpdirUsesShortFallback(t *testing.T) {
	root := t.TempDir()
	w := filepath.Join("/tmp", strings.Repeat("t", 23))
	if err := os.MkdirAll(w, 0700); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(w) })
	t.Setenv("TMPDIR", w)
	profileRoot := filepath.Join(w, "abu-browser-1000")
	if err := os.MkdirAll(profileRoot, 0700); err != nil {
		t.Fatal(err)
	}
	path, err := browserTempLocation(profileRoot, root, "identity")
	if err != nil {
		t.Fatal(err)
	}
	if strings.HasPrefix(path, profileRoot+string(os.PathSeparator)) {
		t.Fatalf("temp path still follows a long TMPDIR: %q", path)
	}
	chromeSocket := filepath.Join(path, "org.chromium.Chromium.123456", "SingletonSocket")
	if len(chromeSocket) > 103 {
		t.Fatalf("Chromium singleton socket path is too long: %d %q", len(chromeSocket), chromeSocket)
	}
}

type failingBrowserRunner struct{}

func (failingBrowserRunner) Run(context.Context, []string, string, []string, []byte) ([]byte, error) {
	return nil, errors.New("sensitive runner detail must not escape")
}

func TestBrowserBatchErrorUsesFixedStageWithoutLeaking(t *testing.T) {
	runtime := newCLIBrowserRuntime("/bin/true", "session", "/profile", "/home", "/tmp/short", "key", "http://127.0.0.1:1", "/policy", "/chromium", failingBrowserRunner{})
	err := runtime.Open(context.Background(), "about:blank")
	if err == nil {
		t.Fatal("expected batch failure")
	}
	if err.Error() != "browser_stage_batch_exec" {
		t.Fatalf("unexpected stage error: %q", err.Error())
	}
	if strings.Contains(err.Error(), "sensitive") || strings.Contains(err.Error(), "/profile") {
		t.Fatalf("runner detail leaked: %q", err.Error())
	}
}
