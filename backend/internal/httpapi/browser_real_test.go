package httpapi

import (
	"bytes"
	"context"
	"image/jpeg"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestRealAgentBrowserSmoke is the opt-in end-to-end check. It is skipped in ordinary test runs
// because it launches a real Chromium and needs network access. Run it with:
//
//	ABU_BROWSER_REAL_BIN=/path/to/agent-browser \
//	ABU_BROWSER_CHROMIUM=/usr/bin/chromium \
//	go test ./internal/httpapi -run TestRealAgentBrowserSmoke -v
func TestRealAgentBrowserSmoke(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the real browser check")
	}
	t.Setenv("HOME", t.TempDir())
	if !browserVersionMatches(browserBinaryVersion(binary)) {
		t.Fatalf("agent-browser version is not %s", browserAgentVersion)
	}
	rules, err := parseDomainRules([]string{"example.com"})
	if err != nil {
		t.Fatal(err)
	}
	var resolver func(context.Context, string) ([]net.IP, error)
	if target := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_URL")); target != "" && target != "about:blank" {
		// This host's DNS maps public names into the benchmark range that the production
		// policy correctly blocks. Pin the documented example.com address only in this
		// opt-in check so the real proxy/TLS path can still be exercised.
		resolver = func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("93.184.216.34")}, nil
		}
	}
	proxy, err := newBrowserProxyWith(rules, resolver, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer proxy.close()

	root := t.TempDir()
	if err := os.Chmod(root, 0700); err != nil {
		t.Fatal(err)
	}
	if err := ensureBrowserDirs(root, "real"); err != nil {
		t.Fatal(err)
	}
	policy, err := ensureBrowserPolicy(root)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := ensureBrowserInitScript(root); err != nil {
		t.Fatal(err)
	}
	key := strings.Repeat("a", 64)
	profileRoot, err := browserProfileRoot()
	if err != nil {
		t.Fatal(err)
	}
	profileActual, _, err := browserProfileLocation(profileRoot, root, "real")
	if err != nil {
		t.Fatal(err)
	}
	tempActual, err := browserTempLocation(profileRoot, root, "real")
	if err != nil {
		t.Fatal(err)
	}
	runtime := newCLIBrowserRuntime(binary, "abu-real-smoke", profileActual,
		browserChildHome(root, "real"), tempActual, key, proxy.url(), policy, chromium, execBrowserRunner{})
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	target := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_URL"))
	if target == "" {
		// about:blank proves the real CLI/Chromium launch and screenshot without depending on
		// this host's DNS. Set ABU_BROWSER_REAL_URL to a public, allowlisted page to test egress.
		target = "about:blank"
	}
	if err := runtime.Open(ctx, target); err != nil {
		t.Fatalf("open: %v", err)
	}
	defer func() { _ = runtime.Close(context.Background()) }()
	snapshot, err := runtime.Snapshot(ctx)
	if err != nil {
		t.Fatalf("snapshot: %v", err)
	}
	if target != "about:blank" && !strings.Contains(strings.ToLower(snapshot), "example") {
		t.Fatalf("snapshot did not contain the page: %s", snapshot)
	}
	shot := filepath.Join(browserTmpDir(root, "real"), "smoke.jpg")
	if err := runtime.Screenshot(ctx, shot); err != nil {
		t.Fatalf("screenshot: %v", err)
	}
	raw, err := readBoundedFile(shot, browserScreenLimit)
	if err != nil || len(raw) < 4 || !bytes.HasPrefix(raw, []byte{0xff, 0xd8}) {
		t.Fatalf("screenshot is not a JPEG: %v %d", err, len(raw))
	}
	config, err := jpeg.DecodeConfig(bytes.NewReader(raw))
	if err != nil || config.Width != browserViewportW || config.Height != browserViewportH {
		t.Fatalf("unexpected viewport: %+v %v", config, err)
	}
}
