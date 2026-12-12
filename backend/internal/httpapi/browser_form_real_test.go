package httpapi

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestRealFixtureCredentialSubmitRequiresConfirmation(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the fixture check")
	}
	var posts atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost && r.URL.Path == "/submit" {
			posts.Add(1)
			_ = r.ParseForm()
			if r.FormValue("user") != "fixture-user" || r.FormValue("pass") != "fixture-pass" {
				http.Error(w, "bad credentials", http.StatusUnauthorized)
				return
			}
			_, _ = w.Write([]byte("<h1>Logged in</h1>"))
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write([]byte(`<form method="post" action="/submit">
<input id="user" name="user" type="text">
<input id="pass" name="pass" type="password">
<button type="submit">Sign in</button>
</form>`))
	}))
	defer server.Close()
	port := server.Listener.Addr().(*net.TCPAddr).Port

	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	bots, err := NewBots(filepath.Join(dir, "bots.json"), "")
	if err != nil {
		t.Fatal(err)
	}
	rules, err := parseDomainRules([]string{"fixture.example.org"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"fixture.example.org"}, rules: rules,
		MaxSteps: 1, Timeout: 45 * time.Second,
		sandbox:      testBrowserSandboxConfig(t),
		allowPrivate: true, proxyTestPort: fmt.Sprintf("%d", port),
		extraArgs: []string{"--ignore-https-errors"},
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities", map[string]any{"id": "default", "name": "默认"}); status != http.StatusCreated {
		t.Fatalf("identity: %d %s", status, body)
	}
	browserGrant(t, b, "default", defaultBotID, true)
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/credentials", map[string]any{
		"identityId": "default", "name": "fixture", "url": "https://fixture.example.org/",
		"username": "fixture-user", "password": "fixture-pass", "bots": []string{defaultBotID},
	}); status != http.StatusCreated {
		t.Fatalf("save: %d %s", status, body)
	}
	if status, _ := browserDo(t, b, http.MethodPost, "/api/browser/credentials/fixture/login", map[string]any{}); status != http.StatusNotFound {
		t.Fatalf("legacy fill-only route still exists: %d", status)
	}
	view := browserOpenSession(t, b, "default", "https://fixture.example.org/")
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/credentials/fixture/submit-login", map[string]any{
		"identityId": "default", "generation": view.Generation, "token": view.Token,
	})
	if status != http.StatusBadRequest || !strings.Contains(string(body), "confirmation_required") {
		t.Fatalf("unconfirmed submit: %d %s", status, body)
	}
	time.Sleep(200 * time.Millisecond)
	if got := posts.Load(); got != 0 {
		t.Fatalf("POST happened before explicit confirmation: %d", got)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/credentials/fixture/submit-login", map[string]any{
		"identityId": "default", "generation": view.Generation, "token": view.Token, "confirm": true,
	})
	if status != http.StatusOK {
		t.Fatalf("confirmed submit: %d %s", status, body)
	}
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) && posts.Load() == 0 {
		time.Sleep(100 * time.Millisecond)
	}
	if posts.Load() != 1 {
		t.Fatalf("expected exactly one explicit login POST, got %d", posts.Load())
	}
}
