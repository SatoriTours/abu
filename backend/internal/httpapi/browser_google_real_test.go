package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestRealFixtureGoogleFirstResultFlow(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the fixture check")
	}
	var searchQuery, landingHit string
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search":
			searchQuery = r.URL.Query().Get("q")
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte(`<html><head><title>Search</title></head><body><div id="rso">
<a href="https://www.google.com/search?q=nav">Next</a>
<div class="ad"><a href="https://fixture.example.org/promoted"><h3>Sponsored</h3></a></div>
<div class="g"><a href="https://fixture.example.org/landing"><h3>Fixture Landing</h3></a><a href="https://fixture.example.org/secondary">secondary</a></div>
<div class="g"><a href="https://fixture.example.org/other"><h3>Other</h3></a></div>
</div></body></html>`))
		case "/landing":
			landingHit = r.URL.String()
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Fixture Landing Title</title></head><body><p>First result body text for the fixture.</p></body></html>"))
		default:
			_, _ = w.Write([]byte("<p>other</p>"))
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
		extraArgs:       []string{"--ignore-https-errors"},
		googleSearchURL: "https://fixture.example.org/search",
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	query := "site:iana.org/help/example-domains IANA Example Domains"
	status, body := browserGoogleTaskCreate(t, b, "default", "fixture-google", query)
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	deadline := time.Now().Add(20 * time.Second)
	var task browserTask
	for time.Now().Before(deadline) {
		task, _ = b.store.task("fixture-google")
		if task.Status == browserTaskCompleted || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if task.Status != browserTaskCompleted {
		t.Fatalf("google fixture task did not complete: %+v", task)
	}
	if searchQuery != query {
		t.Fatalf("query was not passed to the search page: %q", searchQuery)
	}
	for _, want := range []string{query, "https://fixture.example.org/landing", "Fixture Landing Title", "First result body text"} {
		if !strings.Contains(task.Result, want) {
			t.Fatalf("result missing %q: %s", want, task.Result)
		}
	}
	if strings.Contains(task.Result, "https://fixture.example.org/other") || strings.Contains(task.Result, "pagead") {
		t.Fatalf("flow selected a non-first link: %s", task.Result)
	}
	if landingHit == "" {
		t.Fatal("landing page was not followed")
	}
}

func TestRealFixtureGoogleVerificationHandoverResumesSamePage(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the fixture check")
	}
	var mu sync.Mutex
	searchRequests := 0
	var searchQuery string
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search":
			mu.Lock()
			searchRequests++
			searchQuery = r.URL.Query().Get("q")
			mu.Unlock()
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			if r.URL.Query().Get("solved") != "1" {
				_, _ = w.Write([]byte("<html><head><title>Before you continue to Google</title></head><body>Our systems have detected unusual traffic from your computer network.</body></html>"))
				return
			}
			_, _ = w.Write([]byte("<html><head><title>Solved Search</title></head><body><div id='rso'><div class='g'><a href='https://fixture.example.org/landing'><h3>Fixture Landing</h3></a></div></div></body></html>"))
		case "/landing":
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Fixture Landing Title</title></head><body><p>First result body after manual verification.</p></body></html>"))
		default:
			_, _ = w.Write([]byte("<p>other</p>"))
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
	rules, err := parseDomainRules([]string{"fixture.example.org"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"fixture.example.org"}, rules: rules,
		MaxSteps: 1, Timeout: 45 * time.Second,
		sandbox: testBrowserSandboxConfig(t), allowPrivate: true,
		proxyTestPort:   fmt.Sprintf("%d", port),
		extraArgs:       []string{"--ignore-https-errors"},
		googleSearchURL: "https://fixture.example.org/search",
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	query := "site:iana.org/help/example-domains IANA Example Domains"
	status, body := browserGoogleTaskCreate(t, b, "default", "fixture-verify", query)
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	deadline := time.Now().Add(30 * time.Second)
	var task browserTask
	for time.Now().Before(deadline) {
		task, _ = b.store.task("fixture-verify")
		if task.Status == browserTaskWaiting || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if task.Status != browserTaskWaiting || task.Stage != googleStageSearchVerification {
		t.Fatalf("task did not wait for the fixture verification: %+v", task)
	}
	mu.Lock()
	if searchRequests != 1 || searchQuery != query {
		mu.Unlock()
		t.Fatalf("automatic search requests=%d query=%q", searchRequests, searchQuery)
	}
	mu.Unlock()

	b.mu.Lock()
	session := b.sessions["default"]
	tab := session.pageTab
	generation := session.generation
	b.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	// The person completes the challenge in the original tab. This manual navigation is the
	// fixture's stand-in for that action; the backend does not issue another search.
	if err := session.runtime.SelectTab(context.Background(), tab); err != nil {
		t.Fatal(err)
	}
	manualURL := "https://fixture.example.org/search?q=" + url.QueryEscape(query) + "&solved=1"
	if err := session.runtime.Navigate(context.Background(), manualURL); err != nil {
		t.Fatal(err)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/fixture-verify/resume", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	deadline = time.Now().Add(30 * time.Second)
	for time.Now().Before(deadline) {
		task, _ = b.store.task("fixture-verify")
		if task.Status == browserTaskCompleted || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if task.Status != browserTaskCompleted {
		t.Fatalf("resumed fixture task did not complete: %+v", task)
	}
	for _, want := range []string{query, "https://fixture.example.org/landing", "Fixture Landing Title", "First result body after manual verification"} {
		if !strings.Contains(task.Result, want) {
			t.Fatalf("result missing %q: %s", want, task.Result)
		}
	}
	mu.Lock()
	requests := searchRequests
	mu.Unlock()
	if requests != 2 {
		t.Fatalf("search requests=%d, want one automatic and one manual", requests)
	}
}

func TestRealFixtureGoogleLandingRejectsUnrelatedSameHostPage(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the fixture check")
	}
	var searchHits, landingHits, unrelatedHits int
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search":
			searchHits++
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Search</title></head><body><div id='rso'><div class='g'><a href='https://fixture.example.org/landing'><h3>Fixture Landing</h3></a></div></div></body></html>"))
		case "/landing":
			landingHits++
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Just a moment</title></head><body>Checking your browser.</body></html>"))
		case "/unrelated":
			unrelatedHits++
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Unrelated</title></head><body>This is not the selected first result.</body></html>"))
		default:
			_, _ = w.Write([]byte("<p>other</p>"))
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
	rules, err := parseDomainRules([]string{"fixture.example.org"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"fixture.example.org"}, rules: rules,
		MaxSteps: 1, Timeout: 45 * time.Second,
		sandbox: testBrowserSandboxConfig(t), allowPrivate: true,
		proxyTestPort:   fmt.Sprintf("%d", port),
		extraArgs:       []string{"--ignore-https-errors"},
		googleSearchURL: "https://fixture.example.org/search",
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	status, body := browserGoogleTaskCreate(t, b, "default", "fixture-landing-source", "query")
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	deadline := time.Now().Add(30 * time.Second)
	var task browserTask
	for time.Now().Before(deadline) {
		task, _ = b.store.task("fixture-landing-source")
		if task.Status == browserTaskWaiting || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if task.Status != browserTaskWaiting || task.Stage != googleStageLandingVerification || task.TargetHost != "fixture.example.org" {
		t.Fatalf("task did not wait on the fixture landing: %+v", task)
	}
	b.mu.Lock()
	session := b.sessions["default"]
	tab := session.pageTab
	generation := session.generation
	b.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	if err := session.runtime.SelectTab(context.Background(), tab); err != nil {
		t.Fatal(err)
	}
	if err := session.runtime.Navigate(context.Background(), "https://fixture.example.org/unrelated"); err != nil {
		t.Fatal(err)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/fixture-landing-source/resume", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	deadline = time.Now().Add(30 * time.Second)
	for time.Now().Before(deadline) {
		task, _ = b.store.task("fixture-landing-source")
		if task.Status == browserTaskFailed || task.Status == browserTaskCompleted || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if task.Status != browserTaskFailed || task.Error != "google_source_changed" {
		t.Fatalf("unrelated same-host page was not rejected: %+v", task)
	}
	if strings.Contains(task.Result, "This is not the selected first result") || strings.Contains(task.Result, "Unrelated") {
		t.Fatalf("unrelated page content leaked into result: %s", task.Result)
	}
	if searchHits != 1 || landingHits != 1 || unrelatedHits != 1 {
		t.Fatalf("unexpected request counts search=%d landing=%d unrelated=%d", searchHits, landingHits, unrelatedHits)
	}
}

func TestRealFixtureGoogleAutomaticRedirectKeepsFirstAndFinal(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the fixture check")
	}
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search":
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Search</title></head><body><div id='rso'><div class='g'><a href='https://fixture.example.org/start?step=first'><h3>Redirecting result</h3></a></div></div></body></html>"))
		case "/start":
			http.Redirect(w, r, "https://fixture.example.org/final?from=start", http.StatusFound)
		case "/final":
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte("<html><head><title>Final Fixture</title></head><body><p>Body reached through an automatic redirect.</p></body></html>"))
		default:
			_, _ = w.Write([]byte("<p>other</p>"))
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
	rules, err := parseDomainRules([]string{"fixture.example.org"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"fixture.example.org"}, rules: rules,
		MaxSteps: 1, Timeout: 45 * time.Second,
		sandbox: testBrowserSandboxConfig(t), allowPrivate: true,
		proxyTestPort:   fmt.Sprintf("%d", port),
		extraArgs:       []string{"--ignore-https-errors"},
		googleSearchURL: "https://fixture.example.org/search",
		resolver: func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	status, body := browserGoogleTaskCreate(t, b, "default", "fixture-redirect", "query")
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	deadline := time.Now().Add(30 * time.Second)
	var task browserTask
	for time.Now().Before(deadline) {
		task, _ = b.store.task("fixture-redirect")
		if task.Status == browserTaskCompleted || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if task.Status != browserTaskCompleted {
		t.Fatalf("automatic redirect did not complete: %+v", task)
	}
	for _, want := range []string{"首条链接：https://fixture.example.org/start?step=first", "最终 URL：https://fixture.example.org/final?from=start", "Final Fixture", "Body reached through an automatic redirect"} {
		if !strings.Contains(task.Result, want) {
			t.Fatalf("result missing %q: %s", want, task.Result)
		}
	}
}
