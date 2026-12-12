package httpapi

import (
	"bytes"
	"context"
	"image/jpeg"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestRealBrowserHTTPPath exercises the same HTTP surface the phone uses, with the real
// agent-browser CLI, Chromium and egress proxy. It remains opt-in like the runtime smoke.
func TestRealBrowserHTTPPath(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the real browser check")
	}
	home := t.TempDir()
	t.Setenv("HOME", home)
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	bots, err := NewBots(filepath.Join(dir, "bots.json"), "")
	if err != nil {
		t.Fatal(err)
	}
	rules, err := parseDomainRules([]string{"example.com"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"example.com"}, rules: rules,
		MaxSteps: 2, Timeout: 60 * time.Second, sandbox: testBrowserSandboxConfig(t),
		// This host maps public DNS into the benchmark range that production blocks. Pin the
		// documented example.com address only for this opt-in check.
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("93.184.216.34")}, nil
		},
	}
	provider := &fakeBrowserModel{}
	b := newBrowser(dir, "", bots, provider, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())

	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities", map[string]any{"id": "default", "name": "默认"}); status != http.StatusCreated {
		t.Fatalf("identity: %d %s", status, body)
	}
	browserGrant(t, b, "default", defaultBotID, true)
	view := browserOpenSession(t, b, "default", "https://example.com/")

	status, raw := browserDo(t, b, http.MethodGet, "/api/browser/identities/default/screen?generation="+itoa(view.Generation)+"&token="+url.QueryEscape(view.Token), nil)
	if status != http.StatusOK || len(raw) < 4 || !bytes.HasPrefix(raw, []byte{0xff, 0xd8}) {
		t.Fatalf("screen: %d %d", status, len(raw))
	}
	config, err := jpeg.DecodeConfig(bytes.NewReader(raw))
	if err != nil || config.Width != browserViewportW || config.Height != browserViewportH {
		t.Fatalf("unexpected viewport: %+v %v", config, err)
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
		"generation": view.Generation, "token": view.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	var released browserSessionJSON
	if err := jsonUnmarshal(body, &released); err != nil {
		t.Fatal(err)
	}

	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "real-read", "botId": defaultBotID, "content": "summarize the page",
	})
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	deadline := time.Now().Add(20 * time.Second)
	for time.Now().Before(deadline) {
		task, ok := b.store.task("real-read")
		if ok && task.Status == browserTaskCompleted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	task, ok := b.store.task("real-read")
	if !ok || task.Status != browserTaskCompleted || task.Result == "" {
		t.Fatalf("read-only adapter task did not complete: %+v", task)
	}

	b.mu.Lock()
	finalGeneration := b.sessions["default"].generation
	b.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{
		"generation": finalGeneration,
	}); status != http.StatusOK {
		t.Fatalf("close: %d %s", status, body)
	}
}

func itoa(value int64) string {
	if value == 0 {
		return "0"
	}
	var digits [20]byte
	index := len(digits)
	for value > 0 {
		index--
		digits[index] = byte('0' + value%10)
		value /= 10
	}
	return string(digits[index:])
}
