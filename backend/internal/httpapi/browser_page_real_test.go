package httpapi

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

func TestRealFixtureTaskPageIsolationAndHandover(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the fixture check")
	}
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/popup" {
			w.Header().Set("Content-Type", "text/html")
			_, _ = w.Write([]byte("<script>window.open('/popup2')</script><p>A popup page</p>"))
			return
		}
		if r.URL.Path == "/form" {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte(`<form><input id="user" name="user" type="text"><input id="pass" type="password"></form>`))
			return
		}
		http.SetCookie(w, &http.Cookie{Name: "fixture", Value: "shared", Path: "/"})
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write([]byte("<h1>A page</h1><p>only task A</p>"))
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
		MaxSteps: 1, Timeout: 30 * time.Second,
		sandbox:      testBrowserSandboxConfig(t),
		allowPrivate: true, proxyTestPort: fmt.Sprintf("%d", port),
		extraArgs: []string{"--ignore-https-errors"},
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	provider := &fakeBrowserModel{}
	b := newBrowser(dir, "", bots, provider, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	view := browserOpenSession(t, b, "default", "https://fixture.example.org/a")
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
		"generation": view.Generation, "token": view.Token,
	}); status != http.StatusOK {
		t.Fatalf("initial release: %d %s", status, body)
	}
	if status, body := browserTaskCreate(t, b, "default", "task-a", defaultBotID, "needs a person"); status != 201 {
		t.Fatalf("task a: %d %s", status, body)
	}
	browserWait(t, "task a waiting", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": view.Generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := jsonUnmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	// The person navigates and half-fills the form in task A's own tab.
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/input", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token, "action": "navigate", "url": "https://fixture.example.org/form",
	}); status != http.StatusOK {
		t.Fatalf("manual navigate: %d %s", status, body)
	}
	b.mu.Lock()
	session := b.sessions["default"]
	b.mu.Unlock()
	session.opMu.Lock()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	snapshot, err := session.runtime.Snapshot(ctx)
	if err != nil {
		cancel()
		session.opMu.Unlock()
		t.Fatal(err)
	}
	refs := regexp.MustCompile(`\[ref=([A-Za-z0-9]+)\]`).FindAllStringSubmatch(snapshot, -1)
	if len(refs) == 0 {
		cancel()
		session.opMu.Unlock()
		t.Fatalf("form refs missing: %s", snapshot)
	}
	if err := session.runtime.Fill(ctx, "@"+refs[0][1], "half-filled"); err != nil {
		cancel()
		session.opMu.Unlock()
		t.Fatal(err)
	}
	tab := session.pageTab
	cancel()
	session.opMu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	browserWait(t, "task a waiting after release", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	b.mu.Lock()
	if session.pageTab != tab || session.pageTask != "task-a" {
		b.mu.Unlock()
		t.Fatalf("half-filled task page was replaced: %+v", session)
	}
	generation := session.generation
	b.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim again: %d %s", status, body)
	}
	var claimedAgain browserSessionJSON
	if err := jsonUnmarshal(body, &claimedAgain); err != nil {
		t.Fatal(err)
	}
	// Navigating to a popup page creates a second tab; manual completion must close both.
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/input", map[string]any{
		"generation": claimedAgain.Generation, "token": claimedAgain.Token, "action": "navigate", "url": "https://fixture.example.org/popup",
	}); status != http.StatusOK {
		t.Fatalf("popup navigate: %d %s", status, body)
	}
	time.Sleep(500 * time.Millisecond)
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/task-a/resume", map[string]any{
		"generation": claimedAgain.Generation, "token": claimedAgain.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	b.mu.Lock()
	tabsAfterCleanup := session.runtime
	b.mu.Unlock()
	session.opMu.Lock()
	tabs, err := tabsAfterCleanup.ListTabs(context.Background())
	session.opMu.Unlock()
	if err != nil || len(tabs) != 1 || tabs[0].URL != "about:blank" {
		t.Fatalf("task popup/page remained after completion: %+v %v", tabs, err)
	}
	// C starts on a clean page, not A's form or popup.
	if status, body := browserTaskCreate(t, b, "default", "task-c", defaultBotID, "needs a person"); status != 201 {
		t.Fatalf("task c: %d %s", status, body)
	}
	browserWait(t, "task c waiting", func() bool {
		task, ok := b.store.task("task-c")
		return ok && task.Status == browserTaskWaiting
	})
	session.opMu.Lock()
	tabs, err = session.runtime.ListTabs(context.Background())
	session.opMu.Unlock()
	if err != nil || len(tabs) != 1 || tabs[0].URL != "about:blank" {
		t.Fatalf("C inherited A page: %+v %v", tabs, err)
	}
}
