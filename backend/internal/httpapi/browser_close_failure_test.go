package httpapi

import (
	"context"
	"errors"
	"net/http"
	"os"
	"strings"
	"testing"
)

func browserSessionForTest(b *Browser, identityID string) *browserSession {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.sessions[identityID]
}

type supervisedCloseProbe struct {
	runs       int
	running    bool
	closeCalls int
	firstErr   error
}

func (p *supervisedCloseProbe) Run(context.Context, []string, string, []string, []byte) ([]byte, error) {
	p.runs++
	return []byte(`{"success":true}`), nil
}

func (p *supervisedCloseProbe) Running() bool { return p.running }

func (p *supervisedCloseProbe) Close() error {
	p.closeCalls++
	if p.closeCalls == 1 {
		return p.firstErr
	}
	return nil
}

func TestBrowserCloseUsesSupervisedExitNotCLIStatus(t *testing.T) {
	probe := &supervisedCloseProbe{running: false, firstErr: errors.New("not yet confirmed")}
	runtime := newCLIBrowserRuntimeWithRunner("/bin/true", "s", "/p", "/h", "/t", strings.Repeat("a", 64), "http://127.0.0.1:1", "/policy", "/bin/true", probe, probe.Close)
	if err := runtime.Close(context.Background()); err == nil {
		t.Fatal("unconfirmed supervised exit reported success")
	}
	if probe.runs != 0 || probe.closeCalls != 1 {
		t.Fatalf("close lazily started a command: runs=%d closes=%d", probe.runs, probe.closeCalls)
	}
	if err := runtime.Close(context.Background()); err != nil {
		t.Fatalf("confirmed retry failed: %v", err)
	}
	if probe.runs != 0 || probe.closeCalls != 2 {
		t.Fatalf("confirmed retry started a command: runs=%d closes=%d", probe.runs, probe.closeCalls)
	}
}

func TestBrowserCloseIgnoresCLIStatusWhenSupervisorConfirmsExit(t *testing.T) {
	probe := &supervisedCloseProbe{running: true}
	runtime := newCLIBrowserRuntimeWithRunner("/bin/true", "s", "/p", "/h", "/t", strings.Repeat("a", 64), "http://127.0.0.1:1", "/policy", "/bin/true", probe, probe.Close)
	if err := runtime.Close(context.Background()); err != nil {
		t.Fatalf("supervised exit rejected: %v", err)
	}
	if probe.runs != 1 || probe.closeCalls != 1 {
		t.Fatalf("expected one graceful request and one confirmation: runs=%d closes=%d", probe.runs, probe.closeCalls)
	}
}

func TestBrowserCloseWithoutSupervisorDoesNotClaimExit(t *testing.T) {
	probe := &supervisedCloseProbe{running: true}
	runtime := newCLIBrowserRuntime("/bin/true", "s", "/p", "/h", "/t", strings.Repeat("a", 64), "http://127.0.0.1:1", "/policy", "/bin/true", probe)
	if err := runtime.Close(context.Background()); err == nil {
		t.Fatal("unsupervised CLI exit was reported as confirmed")
	}
}

func TestBrowserQuarantinedIdentityRejectsNewTasks(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "a")
	browserIdentityCreate(t, b, "b")
	browserGrant(t, b, "a", defaultBotID, true)
	browserGrant(t, b, "b", defaultBotID, true)
	view := browserOpenSession(t, b, "a", "https://app.example.org/login")
	runtime := runtimes.get("a")
	runtime.mu.Lock()
	runtime.closeErr = errors.New("did not exit")
	runtime.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/a/close", map[string]any{
		"generation": view.Generation, "token": view.Token,
	}); status != http.StatusServiceUnavailable {
		t.Fatalf("close did not quarantine: %d %s", status, body)
	}
	if _, err := b.store.addTask(browserTask{ID: "old", IdentityID: "a", BotID: defaultBotID, Content: "old", Status: browserTaskCompleted}); err != nil {
		t.Fatal(err)
	}
	if status, body := browserTaskCreate(t, b, "a", "new-task", defaultBotID, "must not persist"); status != http.StatusConflict || !strings.Contains(string(body), "browser_quarantined") {
		t.Fatalf("quarantined identity accepted a new task: %d %s", status, body)
	}
	if _, ok := b.store.task("new-task"); ok {
		t.Fatal("rejected task was persisted")
	}
	if status, body := browserTaskCreate(t, b, "a", "old", defaultBotID, "old"); status != http.StatusOK {
		t.Fatalf("idempotent receipt was rejected: %d %s", status, body)
	}
	if status, body := browserTaskCreate(t, b, "b", "other-task", defaultBotID, "independent"); status != http.StatusCreated {
		t.Fatalf("other identity was blocked: %d %s", status, body)
	}
	browserWait(t, "other identity takes its turn", func() bool {
		task, ok := b.store.task("other-task")
		return ok && (task.Status == browserTaskQueued || task.Status == browserTaskRunning || task.Status == browserTaskWaiting)
	})
}

func TestBrowserOpenFailureCloseFailureQuarantines(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	runtime := runtimes.get("default")
	runtime.mu.Lock()
	runtime.openErr = errors.New("launch failed")
	runtime.closeErr = errors.New("did not exit")
	runtime.mu.Unlock()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/sessions", map[string]any{})
	if status != http.StatusServiceUnavailable || !strings.Contains(string(body), "browser_close_failed") {
		t.Fatalf("uncertain open cleanup reported success: %d %s", status, body)
	}
	session := browserSessionForTest(b, "default")
	if session == nil || session.pageError != "open_close_failed" {
		t.Fatalf("open cleanup failure was not quarantined: %+v", session)
	}
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/sessions", map[string]any{}); status != http.StatusConflict {
		t.Fatalf("quarantined identity reopened: %d %s", status, body)
	}
	runtime.mu.Lock()
	runtime.openErr = nil
	runtime.closeErr = nil
	runtime.mu.Unlock()
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{"generation": generation}); status != http.StatusOK {
		t.Fatalf("recovery close: %d %s", status, body)
	}
	if reopened := browserOpenSession(t, b, "default", "https://app.example.org/login"); reopened.Token == "" {
		t.Fatal("reopen after confirmed open-failure cleanup did not issue control")
	}
}

func TestBrowserCloseFailureDoesNotReleaseOrReopen(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserIdentityCreate(t, b, "other")
	view := browserOpenSession(t, b, "default", "https://app.example.org/login")
	actual, _, err := browserProfileLocation(b.profileRoot, b.root, "default")
	if err != nil {
		t.Fatal(err)
	}
	temp, err := browserTempLocation(b.profileRoot, b.root, "default")
	if err != nil {
		t.Fatal(err)
	}
	runtime := runtimes.get("default")
	runtime.mu.Lock()
	runtime.closeErr = errors.New("process did not exit")
	runtime.mu.Unlock()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{
		"generation": view.Generation, "token": view.Token,
	})
	if status == http.StatusOK || !strings.Contains(string(body), "browser_close_failed") {
		t.Fatalf("failed runtime close reported success: %d %s", status, body)
	}
	session := browserSessionForTest(b, "default")
	if session == nil || session.pageError != "close_failed" || session.holder != "quarantined" {
		t.Fatalf("identity was not quarantined after close failure: %+v", session)
	}
	if _, err := os.Stat(actual); err != nil {
		t.Fatalf("in-use profile was removed after close failure: %v", err)
	}
	if _, err := os.Stat(temp); err != nil {
		t.Fatalf("in-use temp was removed after close failure: %v", err)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/sessions", map[string]any{})
	if status != http.StatusConflict || !strings.Contains(string(body), "browser_quarantined") {
		t.Fatalf("quarantined identity reopened: %d %s", status, body)
	}
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/other/sessions", map[string]any{}); status != http.StatusCreated && status != http.StatusOK {
		t.Fatalf("other identity was blocked: %d %s", status, body)
	}
	runtime.mu.Lock()
	runtime.closeErr = nil
	runtime.mu.Unlock()
	b.mu.Lock()
	recoveryGeneration := b.sessions["default"].generation
	b.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{
		"generation": recoveryGeneration,
	}); status != http.StatusOK {
		t.Fatalf("recovery close: %d %s", status, body)
	}
	if browserSessionForTest(b, "default") != nil {
		t.Fatal("session remained after confirmed close")
	}
	reopened := browserOpenSession(t, b, "default", "https://app.example.org/login")
	if reopened.Token == "" {
		t.Fatal("reopen after confirmed close did not issue control")
	}
}

func TestBrowserIdleNormalCloseAllowsReopen(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserOpenSession(t, b, "default", "https://app.example.org/login")
	session := browserSessionForTest(b, "default")
	b.mu.Lock()
	session.lastUsed = b.now().Add(-2 * browserIdleTimeout)
	b.mu.Unlock()
	b.expireIdle("default", session)
	if browserSessionForTest(b, "default") != nil {
		t.Fatal("idle cleanup did not remove the session")
	}
	reopened := browserOpenSession(t, b, "default", "https://app.example.org/login")
	if reopened.Token == "" {
		t.Fatal("reopen after idle cleanup did not issue control")
	}
}

func TestBrowserIdleCloseFailureKeepsQuarantine(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	view := browserOpenSession(t, b, "default", "https://app.example.org/login")
	runtime := runtimes.get("default")
	runtime.mu.Lock()
	runtime.closeErr = errors.New("process did not exit")
	runtime.mu.Unlock()
	session := browserSessionForTest(b, "default")
	b.mu.Lock()
	session.lastUsed = b.now().Add(-2 * browserIdleTimeout)
	b.mu.Unlock()
	b.expireIdle("default", session)
	session = browserSessionForTest(b, "default")
	if session == nil || session.pageError != "idle_close_failed" || session.holder != "quarantined" {
		t.Fatalf("idle close failure did not quarantine: %+v", session)
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/sessions", map[string]any{})
	if status != http.StatusConflict {
		t.Fatalf("quarantined identity reopened after idle failure: %d %s", status, body)
	}
	runtime.mu.Lock()
	runtime.closeErr = nil
	runtime.mu.Unlock()
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	_ = view
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{"generation": generation}); status != http.StatusOK {
		t.Fatalf("idle recovery close: %d %s", status, body)
	}
}

func TestBrowserClearLoginCloseFailureKeepsProfile(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	view := browserOpenSession(t, b, "default", "https://app.example.org/login")
	runtime := runtimes.get("default")
	runtime.mu.Lock()
	runtime.closeErr = errors.New("process did not exit")
	runtime.mu.Unlock()
	actual, _, err := browserProfileLocation(b.profileRoot, b.root, "default")
	if err != nil {
		t.Fatal(err)
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/clear-login", map[string]any{
		"generation": view.Generation, "token": view.Token,
	})
	if status == http.StatusOK || !strings.Contains(string(body), "browser_close_failed") {
		t.Fatalf("clear login ignored close failure: %d %s", status, body)
	}
	session := browserSessionForTest(b, "default")
	if session == nil || session.pageError != "clear_login_failed" {
		t.Fatalf("clear login failure did not quarantine: %+v", session)
	}
	if _, err := os.Stat(actual); err != nil {
		t.Fatalf("profile was removed while browser may still be alive: %v", err)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/sessions", map[string]any{})
	if status != http.StatusConflict {
		t.Fatalf("identity reopened after clear-login close failure: %d %s", status, body)
	}
	runtime.mu.Lock()
	runtime.closeErr = nil
	runtime.mu.Unlock()
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{"generation": generation}); status != http.StatusOK {
		t.Fatalf("clear-login recovery close: %d %s", status, body)
	}
}
