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

func TestRealFixturePublicPageReadIsAnonymousAndBounded(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the public page fixture")
	}
	var cookieSeen atomic.Bool
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		switch r.URL.Path {
		case "/a":
			w.Header().Set("Set-Cookie", "private=1; Path=/")
			fmt.Fprint(w, "<html><head><title>Site A title</title></head><body><h1>Site A body</h1></body></html>")
		case "/a-again":
			cookieSeen.Store(r.Header.Get("Cookie") != "")
			fmt.Fprint(w, "<html><head><title>Site A second</title></head><body><p>cookie isolated</p></body></html>")
		case "/redirect":
			http.Redirect(w, r, "https://fixture-b.example.org/final", http.StatusFound)
		case "/final":
			fmt.Fprint(w, "<html><head><title>Site B title</title></head><body><p>Site B body</p></body></html>")
		case "/form":
			fmt.Fprint(w, "<html><head><title>Form page</title></head><body><input value=\"form-secret\"><div style=\"display:none\">hidden-secret</div><p>visible public form page</p></body></html>")
		case "/bad-redirect":
			http.Redirect(w, r, "https://outside.example.org/final", http.StatusFound)
		case "/bad-query":
			http.Redirect(w, r, "https://fixture-b.example.org/final?token=secret", http.StatusFound)
		default:
			http.NotFound(w, r)
		}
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
	rules, err := parseDomainRules([]string{"fixture-a.example.org", "fixture-b.example.org"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"fixture-a.example.org", "fixture-b.example.org"}, rules: rules,
		MaxSteps: 1, Timeout: 55 * time.Second,
		sandbox: testBrowserSandboxConfig(t), allowPrivate: true,
		proxyTestPort: fmt.Sprintf("%d", port), extraArgs: []string{"--ignore-https-errors"},
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	// Exercise the real sandboxed Chromium leg; the fixture has a self-signed TLS certificate.
	b.publicHTTP = dynamicFixture
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	create := func(id, target string) {
		t.Helper()
		status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
			"id": id, "botId": defaultBotID, "kind": browserTaskPublicPageRead, "content": target,
		})
		if status != http.StatusCreated {
			t.Fatalf("task %s: %d %s", id, status, body)
		}
	}
	wait := func(id string) browserTask {
		t.Helper()
		deadline := time.Now().Add(40 * time.Second)
		for time.Now().Before(deadline) {
			task, _ := b.store.task(id)
			if task.Status == browserTaskCompleted || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
				return task
			}
			time.Sleep(100 * time.Millisecond)
		}
		task, _ := b.store.task(id)
		t.Fatalf("task %s did not finish: %+v", id, task)
		return browserTask{}
	}
	create("read-a", "https://fixture-a.example.org/a")
	a := wait("read-a")
	if a.Status != browserTaskCompleted || !strings.Contains(a.Result, "Site A title") || !strings.Contains(a.Result, "Site A body") {
		t.Fatalf("site A read failed: %+v", a)
	}
	create("read-again", "https://fixture-a.example.org/a-again")
	again := wait("read-again")
	if again.Status != browserTaskCompleted || !strings.Contains(again.Result, "cookie isolated") || cookieSeen.Load() {
		t.Fatalf("cookie leaked across reads: %+v cookie=%t", again, cookieSeen.Load())
	}
	create("read-b", "https://fixture-b.example.org/final")
	bb := wait("read-b")
	if bb.Status != browserTaskCompleted || !strings.Contains(bb.Result, "Site B title") || !strings.Contains(bb.Result, "Site B body") {
		t.Fatalf("site B read failed: %+v", bb)
	}
	create("read-form", "https://fixture-a.example.org/form")
	form := wait("read-form")
	if form.Status != browserTaskCompleted || !strings.Contains(form.Result, "visible public form page") || strings.Contains(form.Result, "form-secret") || strings.Contains(form.Result, "hidden-secret") {
		t.Fatalf("form or hidden content leaked: %+v", form)
	}
	create("read-redirect", "https://fixture-a.example.org/redirect")
	redirect := wait("read-redirect")
	if redirect.Status != browserTaskCompleted || !strings.Contains(redirect.Result, "https://fixture-b.example.org/final") || !strings.Contains(redirect.Result, "Site B body") {
		t.Fatalf("allowed redirect failed: %+v", redirect)
	}
	create("read-bad-redirect", "https://fixture-a.example.org/bad-redirect")
	bad := wait("read-bad-redirect")
	if bad.Status != browserTaskFailed || bad.Error != "public_page_source_rejected" || strings.Contains(bad.Result, "Site B") {
		t.Fatalf("disallowed redirect was not rejected: %+v", bad)
	}
	create("read-error", "https://fixture-a.example.org/missing")
	errorPage := wait("read-error")
	if errorPage.Status != browserTaskFailed || errorPage.Error != "public_page_unavailable" || strings.Contains(errorPage.Result, "404") {
		t.Fatalf("error page was treated as content: %+v", errorPage)
	}
	create("read-bad-query", "https://fixture-a.example.org/bad-query")
	badQuery := wait("read-bad-query")
	if badQuery.Status != browserTaskFailed || badQuery.Error != "public_page_source_rejected" || strings.Contains(badQuery.Result, "secret") || strings.Contains(badQuery.Result, "Site B") {
		t.Fatalf("sensitive final query was not rejected: %+v", badQuery)
	}
}
