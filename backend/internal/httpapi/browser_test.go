package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

type fakeBrowserRuntime struct {
	mu           sync.Mutex
	url          string
	snapshot     string
	calls        []string
	snapCount    int
	blockAt      int
	gate         chan struct{}
	ignoreCancel bool
	closed       bool
	clicked      []string
	fills        []string
	typed        []string
	tabs         map[string]string
	activeTab    string
	tabSeq       int
	failTabClose bool
	failTabList  bool
	closeGate    chan struct{}
	closeErr     error
	openErr      error
	html         string
	text         string
	textGate     chan struct{}
	textURL      string
	title        string
	htmlGate     chan struct{}
	newTabGate   chan struct{}
}

func (f *fakeBrowserRuntime) record(call string) {
	f.mu.Lock()
	f.calls = append(f.calls, call)
	f.mu.Unlock()
}

func (f *fakeBrowserRuntime) Open(_ context.Context, url string) error {
	f.record("open " + url)
	f.mu.Lock()
	if f.openErr != nil {
		err := f.openErr
		f.mu.Unlock()
		return err
	}
	f.url = url
	if f.tabs == nil {
		f.tabs = map[string]string{}
	}
	f.tabs["t1"] = url
	f.activeTab = "t1"
	f.mu.Unlock()
	return nil
}

func (f *fakeBrowserRuntime) Navigate(_ context.Context, url string) error {
	f.record("navigate " + url)
	f.mu.Lock()
	f.url = url
	if f.tabs != nil && f.activeTab != "" {
		f.tabs[f.activeTab] = url
	}
	f.mu.Unlock()
	return nil
}

func (f *fakeBrowserRuntime) Snapshot(ctx context.Context) (string, error) {
	f.mu.Lock()
	f.snapCount++
	count := f.snapCount
	gate := f.gate
	blockAt := f.blockAt
	f.mu.Unlock()
	f.record("snapshot")
	if blockAt > 0 && count == blockAt {
		if f.ignoreCancel {
			<-gate
		} else {
			select {
			case <-gate:
			case <-ctx.Done():
				return "", ctx.Err()
			}
		}
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.snapshot, nil
}

func (f *fakeBrowserRuntime) Screenshot(_ context.Context, path string) error {
	f.record("screenshot")
	return os.WriteFile(path, []byte{0xff, 0xd8, 0xff, 0xd9}, 0600)
}

func (f *fakeBrowserRuntime) Click(_ context.Context, ref string) error {
	f.mu.Lock()
	f.clicked = append(f.clicked, ref)
	f.mu.Unlock()
	f.record("click " + ref)
	return nil
}

func (f *fakeBrowserRuntime) Fill(_ context.Context, ref, text string) error {
	f.mu.Lock()
	f.fills = append(f.fills, ref+"="+text)
	f.mu.Unlock()
	f.record("fill " + ref)
	return nil
}

func (f *fakeBrowserRuntime) InsertText(_ context.Context, text string) error {
	f.mu.Lock()
	f.typed = append(f.typed, text)
	f.mu.Unlock()
	f.record("inserttext")
	return nil
}

func (f *fakeBrowserRuntime) Press(_ context.Context, key string) error {
	f.record("press " + key)
	return nil
}

func (f *fakeBrowserRuntime) Wheel(_ context.Context, dy int) error {
	f.record(fmt.Sprintf("wheel %d", dy))
	return nil
}

func (f *fakeBrowserRuntime) Tap(_ context.Context, x, y int) error {
	f.record(fmt.Sprintf("tap %d %d", x, y))
	return nil
}

func (f *fakeBrowserRuntime) CurrentURL(context.Context) (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if value, ok := f.tabs[f.activeTab]; ok {
		return value, nil
	}
	return f.url, nil
}

func (f *fakeBrowserRuntime) GetHTML(_ context.Context, selector string) (string, error) {
	f.mu.Lock()
	gate := f.htmlGate
	f.mu.Unlock()
	if gate != nil {
		<-gate
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if selector == "body" {
		return "<p>" + html.EscapeString(f.text) + "</p>", nil
	}
	return f.html, nil
}

func (f *fakeBrowserRuntime) GetText(ctx context.Context, _ string) (string, error) {
	f.mu.Lock()
	gate := f.textGate
	f.mu.Unlock()
	if gate != nil {
		select {
		case <-gate:
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}
	f.mu.Lock()
	text := f.text
	if f.textURL != "" {
		f.url = f.textURL
		if f.tabs != nil && f.activeTab != "" {
			f.tabs[f.activeTab] = f.textURL
		}
	}
	f.mu.Unlock()
	return text, nil
}

func (f *fakeBrowserRuntime) GetTitle(context.Context) (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.title, nil
}

func (f *fakeBrowserRuntime) NewTab(ctx context.Context, url string) (string, error) {
	f.record("tab new " + url)
	f.mu.Lock()
	gate := f.newTabGate
	f.mu.Unlock()
	if gate != nil {
		select {
		case <-gate:
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.tabs == nil {
		f.tabs = map[string]string{}
	}
	f.tabSeq++
	id := fmt.Sprintf("t%d", f.tabSeq+1)
	f.tabs[id] = url
	f.activeTab = id
	return id, nil
}

func (f *fakeBrowserRuntime) ListTabs(context.Context) ([]browserTab, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.failTabList {
		return nil, errors.New("tab list failed")
	}
	tabs := make([]browserTab, 0, len(f.tabs))
	for id, url := range f.tabs {
		tabs = append(tabs, browserTab{TabID: id, TargetID: id, URL: url, Active: id == f.activeTab})
	}
	return tabs, nil
}

func (f *fakeBrowserRuntime) CloseTab(_ context.Context, targetID string) error {
	f.record("tab close " + targetID)
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.failTabClose {
		return errors.New("tab close failed")
	}
	delete(f.tabs, targetID)
	if f.activeTab == targetID {
		f.activeTab = ""
		for id := range f.tabs {
			f.activeTab = id
			break
		}
	}
	return nil
}

func (f *fakeBrowserRuntime) SelectTab(_ context.Context, targetID string) error {
	f.record("tab select " + targetID)
	f.mu.Lock()
	defer f.mu.Unlock()
	if _, ok := f.tabs[targetID]; !ok {
		return errors.New("tab missing")
	}
	f.activeTab = targetID
	return nil
}

func (f *fakeBrowserRuntime) Login(context.Context, string, string) error {
	f.record("login")
	return nil
}

func (f *fakeBrowserRuntime) Close(ctx context.Context) error {
	f.mu.Lock()
	gate := f.closeGate
	err := f.closeErr
	f.mu.Unlock()
	f.record("close")
	if gate != nil {
		select {
		case <-gate:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	if err != nil {
		return err
	}
	f.mu.Lock()
	f.closed = true
	f.mu.Unlock()
	return nil
}

type fakeBrowserRuntimes struct {
	mu       sync.Mutex
	runtimes map[string]*fakeBrowserRuntime
	factory  func(string) *fakeBrowserRuntime
	created  int
}

func (s *fakeBrowserRuntimes) get(identity string) *fakeBrowserRuntime {
	s.mu.Lock()
	defer s.mu.Unlock()
	if runtime, ok := s.runtimes[identity]; ok {
		return runtime
	}
	runtime := &fakeBrowserRuntime{url: "https://app.example.org/login", snapshot: "- textbox \"Email\" [ref=e1]"}
	if s.factory != nil {
		runtime = s.factory(identity)
	}
	s.runtimes[identity] = runtime
	s.created++
	return runtime
}

type fakeBrowserModel struct {
	mu      sync.Mutex
	replies map[string][]string
	used    map[string]int
	calls   int
	gate    chan struct{}
	prompts []string
}

func (m *fakeBrowserModel) Complete(ctx context.Context, messages []model.Message) (string, error) {
	m.mu.Lock()
	gate := m.gate
	m.mu.Unlock()
	if gate != nil {
		select {
		case <-gate:
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.used == nil {
		m.used = map[string]int{}
	}
	m.calls++
	prompt := messages[len(messages)-1].Content
	m.prompts = append(m.prompts, prompt)
	for task, replies := range m.replies {
		if !strings.Contains(prompt, "Task: "+task) {
			continue
		}
		index := m.used[task]
		if index >= len(replies) {
			return `{"action":"done","result":"ok"}`, nil
		}
		m.used[task] = index + 1
		return replies[index], nil
	}
	return `{"action":"done","result":"ok"}`, nil
}

type fakeBrowserRunner struct {
	mu    sync.Mutex
	calls [][]string
	envs  [][]string
	stdin [][]byte
	fail  bool
}

func (r *fakeBrowserRunner) Run(_ context.Context, env []string, binary string, args []string, stdin []byte) ([]byte, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.calls = append(r.calls, append([]string{binary}, args...))
	r.envs = append(r.envs, append([]string(nil), env...))
	r.stdin = append(r.stdin, append([]byte(nil), stdin...))
	if r.fail {
		return nil, errors.New("runner failed")
	}
	return []byte(`{"success":true,"data":{}}`), nil
}

func fakeBrowserConfig() *BrowserConfig {
	domains := []string{"app.example.org", "sub.example.org", "other.example.org", "example.com", "iana.org", "www.iana.org", "youtube.com", "www.youtube.com"}
	rules, _ := parseDomainRules(domains)
	return &BrowserConfig{
		Enabled: true, Binary: "/bin/true", Chromium: "/bin/true",
		AllowedDomains: domains,
		MaxOutput:      1000, MaxSteps: 6, Timeout: 3 * time.Second, rules: rules,
	}
}

func newFakeBrowser(t *testing.T, provider model.Completer) (*Browser, *fakeBrowserRuntimes, *fakeBrowserRunner) {
	t.Helper()
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), "")
	if err != nil {
		t.Fatal(err)
	}
	cfg := fakeBrowserConfig()
	b := newBrowser(dir, "", bots, provider, cfg, false)
	b.publicHTTP = dynamicFixture
	if b.disabledReason != "" {
		t.Fatalf("browser unexpectedly disabled: %s", b.disabledReason)
	}
	runtimes := &fakeBrowserRuntimes{runtimes: map[string]*fakeBrowserRuntime{}}
	b.setRuntimeFactoryForTest(func(identityID, sessionName, profileDir, homeDir, tmpDir, keyHex, proxyURL, policyPath string) (browserRuntime, error) {
		runtime := runtimes.get(identityID)
		if strings.HasPrefix(identityID, "read-") {
			runtime.mu.Lock()
			runtime.snapshot = runtime.text
			runtime.mu.Unlock()
		}
		return runtime, nil
	})
	runner := &fakeBrowserRunner{}
	b.setRunnerForTest(runner)
	return b, runtimes, runner
}

func browserDo(t *testing.T, b *Browser, method, path string, body any) (int, []byte) {
	t.Helper()
	var reader io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		reader = bytes.NewReader(raw)
	}
	req := httptest.NewRequest(method, path, reader)
	recorder := httptest.NewRecorder()
	b.Handler().ServeHTTP(recorder, req)
	return recorder.Code, recorder.Body.Bytes()
}

func browserIdentityCreate(t *testing.T, b *Browser, id string) {
	t.Helper()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities", map[string]any{"id": id, "name": id})
	if status != http.StatusCreated {
		t.Fatalf("create identity %s: %d %s", id, status, body)
	}
}

func browserGrant(t *testing.T, b *Browser, identity, bot string, granted bool) {
	t.Helper()
	revision := int64(0)
	if current, ok := b.store.identity(identity); ok {
		revision = current.Revision
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity+"/grants", map[string]any{"botId": bot, "granted": granted, "confirmShare": true, "expectedRevision": revision})
	if status != http.StatusOK {
		t.Fatalf("grant: %d %s", status, body)
	}
}

type browserSessionJSON struct {
	IdentityID string
	Generation int64
	Holder     string
	Token      string
	URL        string
}

func browserOpenSession(t *testing.T, b *Browser, identity, url string) browserSessionJSON {
	t.Helper()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity+"/sessions", map[string]any{"url": url})
	if status != http.StatusCreated && status != http.StatusOK {
		t.Fatalf("open session: %d %s", status, body)
	}
	var view browserSessionJSON
	if err := json.Unmarshal(body, &view); err != nil {
		t.Fatal(err)
	}
	if view.Token == "" || view.Generation < 1 {
		t.Fatalf("missing control token: %+v", view)
	}
	return view
}

func browserOpenReady(t *testing.T, b *Browser, identity, url string) browserSessionJSON {
	t.Helper()
	view := browserOpenSession(t, b, identity, url)
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity+"/release", map[string]any{
		"generation": view.Generation, "token": view.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	return view
}

func browserTaskCreate(t *testing.T, b *Browser, identity, id, bot, content string) (int, []byte) {
	t.Helper()
	return browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity+"/tasks", map[string]any{"id": id, "botId": bot, "content": content})
}

func browserWait(t *testing.T, what string, condition func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if condition() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func browserCreateBot(t *testing.T, b *Browser, id, name string) {
	t.Helper()
	body := strings.NewReader(`{"id":"` + id + `","name":"` + name + `","instructions":"","avatar":"abu"}`)
	req := httptest.NewRequest(http.MethodPost, "/api/bots", body)
	recorder := httptest.NewRecorder()
	b.bots.handler.ServeHTTP(recorder, req)
	if recorder.Code != http.StatusCreated {
		t.Fatalf("create bot %s: %d %s", id, recorder.Code, recorder.Body.String())
	}
}

func browserEnsureIdentity(t *testing.T, b *Browser, botID string) browserIdentityView {
	t.Helper()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/ensure", map[string]any{"botId": botID})
	if status != http.StatusOK {
		t.Fatalf("ensure identity %s: %d %s", botID, status, body)
	}
	var view browserIdentityView
	if err := json.Unmarshal(body, &view); err != nil {
		t.Fatal(err)
	}
	return view
}

func browserGoogleTaskCreate(t *testing.T, b *Browser, identity, id, query string) (int, []byte) {
	t.Helper()
	return browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity+"/tasks", map[string]any{
		"id": id, "botId": defaultBotID, "content": query, "kind": "google_first_result",
	})
}

func TestBrowserGoogleFirstResultReadsFirstExternalLink(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.html = `<a href="https://www.google.com/search?q=nav">Next</a>
<div class="ad"><a href="https://www.googleadservices.com/pagead/aclk?ad=1"><h3>Sponsored result</h3></a></div>
<div class="g"><a href="/url?q=https://www.iana.org/help/example-domains&sa=U"><h3>IANA Example Domains</h3></a><a href="https://example.com/">secondary snippet link</a></div>
<div class="g"><a href="https://example.com/"><h3>Second result</h3></a></div>`
	runtime.title = "IANA Example Domains"
	runtime.text = "Example Domains  This domain is for use in documentation examples."
	query := "site:iana.org/help/example-domains IANA Example Domains"
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "google-task", "botId": defaultBotID, "content": query, "kind": "google_first_result", "sessionId": "session-1",
	})
	if status != http.StatusCreated {
		t.Fatalf("create google task: %d %s", status, body)
	}
	deadline := time.Now().Add(3 * time.Second)
	var task browserTask
	for time.Now().Before(deadline) {
		task, _ = b.store.task("google-task")
		if task.Status == browserTaskCompleted || task.Status == browserTaskFailed || task.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if task.Status != browserTaskCompleted {
		t.Fatalf("google task did not complete: %+v", task)
	}
	for _, want := range []string{query, "https://www.iana.org/help/example-domains", "IANA Example Domains", "Example Domains This domain"} {
		if !strings.Contains(task.Result, want) {
			t.Fatalf("google result missing %q: %s", want, task.Result)
		}
	}
	if strings.Contains(task.Result, "googleadservices") || strings.Contains(task.Result, "https://example.com/") {
		t.Fatalf("google result used a non-first link: %s", task.Result)
	}
	browserWait(t, "google result delivery", func() bool {
		sink.mu.Lock()
		defer sink.mu.Unlock()
		return len(sink.delivered) == 1
	})
	sink.mu.Lock()
	delivered := sink.delivered[0]
	sink.mu.Unlock()
	if !strings.Contains(delivered, "session-1") || !strings.Contains(delivered, "https://www.iana.org/help/example-domains") {
		t.Fatalf("google result did not return to the conversation: %s", delivered)
	}
	runtime.mu.Lock()
	defer runtime.mu.Unlock()
	for _, call := range runtime.calls {
		if strings.HasPrefix(call, "click") || strings.HasPrefix(call, "fill") || strings.HasPrefix(call, "press") {
			t.Fatalf("google flow drove the page interactively: %s", call)
		}
		if strings.HasPrefix(call, "navigate") && strings.Contains(call, "example.com/") {
			t.Fatalf("google flow followed the second link: %s", call)
		}
	}
}

func TestBrowserGoogleUsesResultStructureNotDomainBlacklist(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.html = `<a href="https://app.example.org/external-navigation">Next</a>
<div><span>Sponsored</span><a href="https://sub.example.org/plain-ad"><h3>Plain ad</h3></a></div>
<div class="sponsored-group"><span>Sponsored</span>
<div class="g"><a href="https://sub.example.org/promoted-one"><h3>Promoted one</h3></a></div>
<div class="g"><a href="https://sub.example.org/promoted-two"><h3>Promoted two</h3></a></div>
</div>
<div class="g"><a href="https://www.youtube.com/watch?v=organic"><h3>YouTube organic result</h3></a><a href="https://sub.example.org/secondary">secondary</a></div>
<div class="g"><a href="https://app.example.org/later"><h3>Later result</h3></a></div>`
	runtime.title = "YouTube organic result"
	runtime.text = "Organic YouTube body"
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-structure", "youtube query"); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "structured result", func() bool {
		task, ok := b.store.task("google-structure")
		return ok && (task.Status == browserTaskCompleted || task.Status == browserTaskFailed)
	})
	task, _ := b.store.task("google-structure")
	if task.Status != browserTaskCompleted || !strings.Contains(task.Result, "https://www.youtube.com/watch?v=organic") {
		t.Fatalf("structured organic result not selected: %+v", task)
	}
	if strings.Contains(task.Result, "sub.example.org/plain-ad") || strings.Contains(task.Result, "sub.example.org/promoted") || strings.Contains(task.Result, "external-navigation") {
		t.Fatalf("navigation/ad link was selected: %s", task.Result)
	}
}

func TestBrowserGoogleVerificationHandoverResumesSameTask(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtime := runtimes.get("default")
	runtime.html = "<div class='g'><a href='https://www.iana.org/help/example-domains'><h3>IANA</h3></a></div>"
	runtime.title = "Google"
	runtime.text = "Our systems have detected unusual traffic from your computer network."
	query := "site:iana.org/help/example-domains IANA Example Domains"
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "google-verify", "botId": defaultBotID, "content": query, "kind": "google_first_result", "sessionId": "session-1",
	})
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "verification waiting", func() bool {
		task, ok := b.store.task("google-verify")
		return ok && task.Status == browserTaskWaiting && task.Stage == googleStageSearchVerification
	})
	task, _ := b.store.task("google-verify")
	if task.Result != "google_verification_required" {
		t.Fatalf("unexpected waiting result: %+v", task)
	}
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	runtime.mu.Lock()
	runtime.text = "Search results"
	runtime.title = "Google Search"
	runtime.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/google-verify/resume", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	browserWait(t, "task completion", func() bool {
		task, ok := b.store.task("google-verify")
		return ok && task.Status == browserTaskCompleted
	})
	task, _ = b.store.task("google-verify")
	if !strings.Contains(task.Result, "https://www.iana.org/help/example-domains") || !strings.Contains(task.Result, "IANA") {
		t.Fatalf("result not read from same page: %s", task.Result)
	}
	runtime.mu.Lock()
	searchNavigations := 0
	for _, call := range runtime.calls {
		if strings.HasPrefix(call, "navigate") && strings.Contains(call, "google.com/search") {
			searchNavigations++
		}
	}
	runtime.mu.Unlock()
	if searchNavigations != 1 {
		t.Fatalf("Google search navigated %d times, want 1", searchNavigations)
	}
	browserWait(t, "delivery", func() bool {
		sink.mu.Lock()
		defer sink.mu.Unlock()
		return len(sink.delivered) == 1
	})
}

func TestBrowserGoogleStillBlockedOnResumeDoesNotRetry(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.html = "<div class='g'><a href='https://www.iana.org/help/example-domains'><h3>IANA</h3></a></div>"
	runtime.text = "Our systems have detected unusual traffic from your computer network."
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-retry", "query"); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "waiting", func() bool {
		task, ok := b.store.task("google-retry")
		return ok && task.Status == browserTaskWaiting
	})
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
			"generation": claimed.Generation, "token": claimed.Token,
		})
		if status != http.StatusOK {
			t.Fatalf("release %d: %d %s", i, status, body)
		}
		browserWait(t, "waiting again", func() bool {
			task, ok := b.store.task("google-retry")
			return ok && task.Status == browserTaskWaiting
		})
		b.mu.Lock()
		generation = b.sessions["default"].generation
		b.mu.Unlock()
		status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
		if status != http.StatusOK {
			t.Fatalf("reclaim: %d %s", status, body)
		}
		if err := json.Unmarshal(body, &claimed); err != nil {
			t.Fatal(err)
		}
	}
	runtime.mu.Lock()
	count := 0
	for _, call := range runtime.calls {
		if strings.HasPrefix(call, "navigate") && strings.Contains(call, "google.com/search") {
			count++
		}
	}
	runtime.mu.Unlock()
	if count != 1 {
		t.Fatalf("blocked resume issued %d Google searches, want 1", count)
	}
}

func TestBrowserGoogleWrongSourceOnResumeFailsWithoutResult(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.html = "<div class='g'><a href='https://www.iana.org/help/example-domains'><h3>IANA</h3></a></div>"
	runtime.title = "Before you continue to Google"
	runtime.text = "Before you continue"
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-source", "query"); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "waiting", func() bool {
		task, ok := b.store.task("google-source")
		return ok && task.Status == browserTaskWaiting
	})
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	runtime.mu.Lock()
	runtime.title = "Google"
	runtime.text = "unrelated page"
	runtime.tabs[runtime.activeTab] = "https://app.example.org/unrelated"
	runtime.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/google-source/resume", map[string]any{"generation": claimed.Generation, "token": claimed.Token})
	if status != http.StatusOK {
		t.Fatalf("resume: %d %s", status, body)
	}
	browserWait(t, "source failure", func() bool {
		task, ok := b.store.task("google-source")
		return ok && task.Status == browserTaskFailed
	})
	if task, _ := b.store.task("google-source"); task.Error != "google_source_changed" {
		t.Fatalf("unexpected wrong-source error: %+v", task)
	}
}

func TestBrowserGoogleStopsAfterCancelOrClaim(t *testing.T) {
	for _, mode := range []string{"cancel", "claim"} {
		t.Run(mode, func(t *testing.T) {
			b, runtimes, _ := newFakeBrowser(t, nil)
			defer b.Shutdown(context.Background())
			browserIdentityCreate(t, b, "default")
			browserGrant(t, b, "default", defaultBotID, true)
			sink := &fakeBrowserSink{}
			b.SetResultSink(sink)
			b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
			runtime := runtimes.get("default")
			runtime.html = `<div class="g"><a href="https://www.iana.org/help/example-domains"><h3>IANA</h3></a></div>`
			runtime.title = "IANA"
			runtime.text = "IANA body"
			gate := make(chan struct{})
			runtime.mu.Lock()
			runtime.htmlGate = gate
			runtime.mu.Unlock()
			status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
				"id": "google-stop", "botId": defaultBotID, "content": "iana example", "kind": "google_first_result", "sessionId": "session-1",
			})
			if status != http.StatusCreated {
				t.Fatalf("task: %d %s", status, body)
			}
			browserWait(t, "google running", func() bool {
				task, ok := b.store.task("google-stop")
				return ok && task.Status == browserTaskRunning
			})
			if mode == "cancel" {
				if status, body := browserDo(t, b, http.MethodPost, "/api/browser/tasks/google-stop/cancel", map[string]any{}); status != http.StatusOK {
					t.Fatalf("cancel: %d %s", status, body)
				}
			} else {
				b.mu.Lock()
				generation := b.sessions["default"].generation
				b.mu.Unlock()
				go func() {
					browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
				}()
				browserWait(t, "claim interrupts task", func() bool {
					task, ok := b.store.task("google-stop")
					return ok && (task.Status == browserTaskInterrupted || task.Status == browserTaskCancelled)
				})
			}
			close(gate)
			browserWait(t, "stop state", func() bool {
				task, ok := b.store.task("google-stop")
				return ok && (task.Status == browserTaskCancelled || task.Status == browserTaskInterrupted)
			})
			time.Sleep(100 * time.Millisecond)
			task, _ := b.store.task("google-stop")
			if task.Status != browserTaskCancelled && task.Status != browserTaskInterrupted {
				t.Fatalf("stopped task was overwritten: %+v", task)
			}
			runtime.mu.Lock()
			for _, call := range runtime.calls {
				if strings.HasPrefix(call, "navigate") && strings.Contains(call, "iana.org") {
					runtime.mu.Unlock()
					t.Fatalf("Google navigated to the result after stop: %s", call)
				}
			}
			runtime.mu.Unlock()
			sink.mu.Lock()
			deliveries := len(sink.delivered)
			sink.mu.Unlock()
			if deliveries != 0 {
				t.Fatalf("stopped task delivered a late result: %d", deliveries)
			}
		})
	}
}

func TestBrowserGoogleFirstResultDoesNotFallBackFromBlockedFirstLink(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.html = `<div class="g"><a href="https://not-allowed.invalid/first"><h3>blocked first</h3></a></div>
<div class="g"><a href="https://www.iana.org/help/example-domains"><h3>allowed second</h3></a></div>`
	runtime.title = "Example"
	runtime.text = "Example"
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-blocked", "blocked first"); status != http.StatusCreated {
		t.Fatalf("create: %d %s", status, body)
	}
	browserWait(t, "google blocked result", func() bool {
		task, ok := b.store.task("google-blocked")
		return ok && task.Status == browserTaskFailed
	})
	task, _ := b.store.task("google-blocked")
	if task.Error != "google_first_result_not_allowed" {
		t.Fatalf("unexpected error: %+v", task)
	}
	runtime.mu.Lock()
	defer runtime.mu.Unlock()
	for _, call := range runtime.calls {
		if strings.HasPrefix(call, "navigate") && strings.Contains(call, "iana.org") {
			t.Fatalf("google flow fell back to the second link: %s", call)
		}
	}
}

func TestBrowserGoogleConsentWaitsForVerification(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.title = "Before you continue to Google"
	runtime.text = "Before you continue"
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-consent", "query"); status != http.StatusCreated {
		t.Fatalf("consent task: %d %s", status, body)
	}
	browserWait(t, "consent waiting", func() bool {
		task, ok := b.store.task("google-consent")
		return ok && task.Status == browserTaskWaiting && task.Stage == googleStageSearchVerification
	})
	task, _ := b.store.task("google-consent")
	if task.Result != "google_verification_required" {
		t.Fatalf("unexpected consent result: %+v", task)
	}
}

func TestBrowserGoogleFirstResultReportsNoResults(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.mu.Lock()
	runtime.html = `<a href="https://www.google.com/search?q=no-result">Next</a>`
	runtime.text = "Your search did not match any documents."
	runtime.mu.Unlock()
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-none", "query"); status != http.StatusCreated {
		t.Fatalf("no-result task: %d %s", status, body)
	}
	browserWait(t, "no-result failure", func() bool {
		task, ok := b.store.task("google-none")
		return ok && task.Status == browserTaskFailed
	})
	if task, _ := b.store.task("google-none"); task.Error != "google_no_results" {
		t.Fatalf("unexpected no-result error: %+v", task)
	}
	runtime.mu.Lock()
	runtime.html = `<div class="g"><a href="https://www.iana.org/help/example-domains">No heading</a></div>`
	runtime.text = "unexpected layout"
	runtime.mu.Unlock()
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-layout", "query"); status != http.StatusCreated {
		t.Fatalf("layout task: %d %s", status, body)
	}
	browserWait(t, "layout failure", func() bool {
		task, ok := b.store.task("google-layout")
		return ok && task.Status == browserTaskFailed
	})
	if task, _ := b.store.task("google-layout"); task.Error != "google_layout_unrecognized" {
		t.Fatalf("unexpected layout error: %+v", task)
	}
	runtime.mu.Lock()
	runtime.html = `<span>Sponsored</span><div class="g"><a href="https://www.iana.org/help/example-domains"><h3>ad without boundary</h3></a></div>`
	runtime.text = "unbounded label"
	runtime.mu.Unlock()
	if status, body := browserGoogleTaskCreate(t, b, "default", "google-ambiguous", "query"); status != http.StatusCreated {
		t.Fatalf("ambiguous task: %d %s", status, body)
	}
	browserWait(t, "ambiguous layout terminal", func() bool {
		task, ok := b.store.task("google-ambiguous")
		return ok && (task.Status == browserTaskFailed || task.Status == browserTaskCompleted || task.Status == browserTaskInterrupted)
	})
	if task, _ := b.store.task("google-ambiguous"); task.Error != "google_layout_unrecognized" {
		t.Fatalf("unexpected ambiguous result: %+v", task)
	}
}

func TestBrowserBotIdentitiesAreIsolatedAndSharedOnlyAfterConfirmation(t *testing.T) {
	provider := &fakeBrowserModel{}
	b, _, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserCreateBot(t, b, "writer", "Writer")
	browserCreateBot(t, b, "third", "Third")

	first := browserEnsureIdentity(t, b, defaultBotID)
	second := browserEnsureIdentity(t, b, "writer")
	if first.ID == second.ID || first.OwnerBotID != defaultBotID || second.OwnerBotID != "writer" {
		t.Fatalf("default identities are not bot-specific: %+v %+v", first, second)
	}
	if len(first.Grants) != 1 || first.Grants[0] != defaultBotID || len(second.Grants) != 1 || second.Grants[0] != "writer" {
		t.Fatalf("dedicated grants are not isolated: %+v %+v", first, second)
	}
	b.mu.Lock()
	if len(b.sessions) != 0 {
		b.mu.Unlock()
		t.Fatal("ensure identity opened a browser session")
	}
	b.mu.Unlock()
	if provider.calls != 0 {
		t.Fatalf("ensure identity called the model: %d", provider.calls)
	}
	if len(b.store.tasksFor(first.ID)) != 0 || len(b.store.tasksFor(second.ID)) != 0 {
		t.Fatal("ensure identity created a task")
	}

	// An old client cannot silently turn the dedicated identity into a shared one.
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/"+first.ID+"/grants", map[string]any{
		"botId": "writer", "granted": true,
	})
	if status != http.StatusBadRequest || !strings.Contains(string(body), "share_confirmation_required") {
		t.Fatalf("silent share accepted: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+first.ID+"/grants", map[string]any{
		"botId": "writer", "granted": true, "confirmShare": true, "expectedRevision": first.Revision,
	})
	if status != http.StatusOK {
		t.Fatalf("confirmed share: %d %s", status, body)
	}
	var shared browserIdentityView
	if err := json.Unmarshal(body, &shared); err != nil {
		t.Fatal(err)
	}
	if !slices.Contains(shared.Grants, "writer") || shared.Revision <= first.Revision {
		t.Fatalf("share was not recorded: %+v", shared)
	}
	// A concurrent/stale client using the old revision cannot overwrite the new state.
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+first.ID+"/grants", map[string]any{
		"botId": "third", "granted": true, "confirmShare": true, "expectedRevision": first.Revision,
	})
	if status != http.StatusConflict || !strings.Contains(string(body), "stale_identity") {
		t.Fatalf("stale grant accepted: %d %s", status, body)
	}
	// Revocation only blocks future access; the identity and its data remain.
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+first.ID+"/grants", map[string]any{
		"botId": "writer", "granted": false,
	})
	if status != http.StatusOK {
		t.Fatalf("revoke: %d %s", status, body)
	}
	if identity, ok := b.store.identity(first.ID); !ok || slices.Contains(identity.Grants, "writer") {
		t.Fatalf("revocation did not persist: %+v", identity)
	}
	if status, body := browserTaskCreate(t, b, first.ID, "writer-task", "writer", "blocked"); status != http.StatusForbidden {
		t.Fatalf("revoked bot task accepted: %d %s", status, body)
	}
	// Existing manual identities are not replaced or modified by ensure.
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities", map[string]any{"id": "default", "name": "默认"}); status != http.StatusCreated {
		t.Fatalf("manual identity: %d %s", status, body)
	}
	again := browserEnsureIdentity(t, b, defaultBotID)
	if again.ID != first.ID {
		t.Fatalf("ensure replaced the dedicated identity: %s", again.ID)
	}
	if _, ok := b.store.identity("default"); !ok {
		t.Fatal("manual identity was removed")
	}
}

func TestBrowserGrantPersistenceFailureRollsBack(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserCreateBot(t, b, "writer", "Writer")
	identity := browserEnsureIdentity(t, b, defaultBotID)
	dir := filepath.Dir(b.store.path)
	if err := os.Chmod(dir, 0500); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(dir, 0700)
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", map[string]any{
		"botId": "writer", "granted": true, "confirmShare": true, "expectedRevision": identity.Revision,
	})
	if status != http.StatusServiceUnavailable {
		t.Fatalf("persistence failure not reported: %d %s", status, body)
	}
	current, _ := b.store.identity(identity.ID)
	if slices.Contains(current.Grants, "writer") || current.Revision != identity.Revision {
		t.Fatalf("failed grant left an in-memory authorization: %+v", current)
	}
}

func TestBrowserOwnerRegrantOfSharedIdentityNeedsConfirmation(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserCreateBot(t, b, "writer", "Writer")
	identity := browserEnsureIdentity(t, b, defaultBotID)
	// Share with Writer, then revoke the owner grant. ensure must not revive it.
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", map[string]any{
		"botId": "writer", "granted": true, "confirmShare": true, "expectedRevision": identity.Revision,
	})
	if status != http.StatusOK {
		t.Fatalf("share writer: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", map[string]any{
		"botId": defaultBotID, "granted": false,
	})
	if status != http.StatusOK {
		t.Fatalf("revoke owner: %d %s", status, body)
	}
	again := browserEnsureIdentity(t, b, defaultBotID)
	if slices.Contains(again.Grants, defaultBotID) {
		t.Fatalf("ensure revived revoked owner grant: %+v", again)
	}
	// Old/legacy client cannot add the owner back without explicit confirmation and revision.
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", map[string]any{
		"botId": defaultBotID, "granted": true,
	})
	if status != http.StatusBadRequest || !strings.Contains(string(body), "share_confirmation_required") {
		t.Fatalf("owner regrant without confirmation: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", map[string]any{
		"botId": defaultBotID, "granted": true, "confirmShare": true,
	})
	if status != http.StatusBadRequest || !strings.Contains(string(body), "identity_revision_required") {
		t.Fatalf("owner regrant without revision: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", map[string]any{
		"botId": defaultBotID, "granted": true, "confirmShare": true, "expectedRevision": again.Revision,
	})
	if status != http.StatusOK {
		t.Fatalf("explicit owner regrant: %d %s", status, body)
	}
	var regranted browserIdentityView
	if err := json.Unmarshal(body, &regranted); err != nil {
		t.Fatal(err)
	}
	if !slices.Contains(regranted.Grants, defaultBotID) || regranted.Revision <= again.Revision {
		t.Fatalf("owner regrant not committed: %+v", regranted)
	}
}

func TestBrowserLegacyZeroRevisionGrantIsSerialized(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserCreateBot(t, b, "writer", "Writer")
	browserCreateBot(t, b, "third", "Third")
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities", map[string]any{"id": "legacy", "name": "Legacy"}); status != http.StatusCreated {
		t.Fatalf("legacy identity: %d %s", status, body)
	}
	b.store.mu.Lock()
	for i := range b.store.snap.Identities {
		if b.store.snap.Identities[i].ID == "legacy" {
			b.store.snap.Identities[i].Revision = 0
		}
	}
	if err := b.store.saveLocked(); err != nil {
		b.store.mu.Unlock()
		t.Fatal(err)
	}
	b.store.mu.Unlock()
	// Missing revision cannot expand even with confirmation.
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/legacy/grants", map[string]any{
		"botId": "writer", "granted": true, "confirmShare": true,
	})
	if status != http.StatusBadRequest || !strings.Contains(string(body), "identity_revision_required") {
		t.Fatalf("missing revision expanded legacy identity: %d %s", status, body)
	}
	// Two different grants based on legacy revision 0: exactly one succeeds.
	type result struct {
		status int
		body   []byte
	}
	results := make(chan result, 2)
	var group sync.WaitGroup
	for _, botID := range []string{"writer", "third"} {
		group.Add(1)
		go func(botID string) {
			defer group.Done()
			payload, _ := json.Marshal(map[string]any{
				"botId": botID, "granted": true, "confirmShare": true, "expectedRevision": 0,
			})
			req := httptest.NewRequest(http.MethodPost, "/api/browser/identities/legacy/grants", bytes.NewReader(payload))
			recorder := httptest.NewRecorder()
			b.Handler().ServeHTTP(recorder, req)
			results <- result{recorder.Code, recorder.Body.Bytes()}
		}(botID)
	}
	group.Wait()
	close(results)
	okCount, conflictCount := 0, 0
	for result := range results {
		switch result.status {
		case http.StatusOK:
			okCount++
		case http.StatusConflict:
			conflictCount++
		default:
			t.Fatalf("unexpected legacy grant result: %d %s", result.status, result.body)
		}
	}
	if okCount != 1 || conflictCount != 1 {
		t.Fatalf("legacy revision 0 was not serialized: ok=%d conflict=%d", okCount, conflictCount)
	}
	current, _ := b.store.identity("legacy")
	if current.Revision != 1 || len(current.Grants) != 1 {
		t.Fatalf("legacy grant state not committed atomically: %+v", current)
	}
}

func TestBrowserConcurrentShareGrantsAreSerialized(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserCreateBot(t, b, "writer", "Writer")
	browserCreateBot(t, b, "third", "Third")
	identity := browserEnsureIdentity(t, b, defaultBotID)
	bodyFor := func(botID string) string {
		raw, _ := json.Marshal(map[string]any{
			"botId": botID, "granted": true, "confirmShare": true, "expectedRevision": identity.Revision,
		})
		return string(raw)
	}
	type result struct {
		status int
		body   []byte
	}
	results := make(chan result, 2)
	var group sync.WaitGroup
	for _, botID := range []string{"writer", "third"} {
		group.Add(1)
		go func(botID string) {
			defer group.Done()
			req := httptest.NewRequest(http.MethodPost, "/api/browser/identities/"+identity.ID+"/grants", strings.NewReader(bodyFor(botID)))
			recorder := httptest.NewRecorder()
			b.Handler().ServeHTTP(recorder, req)
			results <- result{recorder.Code, recorder.Body.Bytes()}
		}(botID)
	}
	group.Wait()
	close(results)
	okCount, conflictCount := 0, 0
	for result := range results {
		switch result.status {
		case http.StatusOK:
			okCount++
		case http.StatusConflict:
			conflictCount++
		default:
			t.Fatalf("unexpected concurrent grant result: %d %s", result.status, result.body)
		}
	}
	if okCount != 1 || conflictCount != 1 {
		t.Fatalf("concurrent grants were not serialized: ok=%d conflict=%d", okCount, conflictCount)
	}
	current, _ := b.store.identity(identity.ID)
	if current.Revision != identity.Revision+1 || len(current.Grants) != 2 {
		t.Fatalf("unexpected concurrent grant state: %+v", current)
	}
}

func TestBrowserBotIdentityIsAccountScoped(t *testing.T) {
	first, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer first.Shutdown(context.Background())
	second, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer second.Shutdown(context.Background())
	for _, b := range []*Browser{first, second} {
		browserCreateBot(t, b, "writer", "Writer")
	}
	firstIdentity := browserEnsureIdentity(t, first, defaultBotID)
	secondIdentity := browserEnsureIdentity(t, second, defaultBotID)
	if firstIdentity.ID != secondIdentity.ID {
		t.Fatalf("dedicated identity id is not deterministic: %s %s", firstIdentity.ID, secondIdentity.ID)
	}
	if status, body := browserDo(t, first, http.MethodPost, "/api/browser/identities/"+firstIdentity.ID+"/grants", map[string]any{
		"botId": "writer", "granted": true, "confirmShare": true, "expectedRevision": firstIdentity.Revision,
	}); status != http.StatusOK {
		t.Fatalf("account one share: %d %s", status, body)
	}
	if identity, _ := second.store.identity(secondIdentity.ID); slices.Contains(identity.Grants, "writer") {
		t.Fatalf("grant crossed account boundary: %+v", identity)
	}
}

func TestBrowserUnauthorizedBotAndRevocation(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")

	status, body := browserTaskCreate(t, b, "default", "task-unauth", defaultBotID, "check the page")
	if status != http.StatusForbidden || !strings.Contains(string(body), "browser_bot_not_authorized") {
		t.Fatalf("expected forbidden, got %d %s", status, body)
	}

	browserGrant(t, b, "default", defaultBotID, true)
	status, body = browserTaskCreate(t, b, "default", "task-auth", defaultBotID, "check the page")
	if status != http.StatusCreated {
		t.Fatalf("authorized task: %d %s", status, body)
	}
	browserGrant(t, b, "default", defaultBotID, false)
	status, body = browserTaskCreate(t, b, "default", "task-after-revoke", defaultBotID, "check again")
	if status != http.StatusForbidden {
		t.Fatalf("revoked task: %d %s", status, body)
	}
}

func TestBrowserStaleGenerationAndReconnect(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	view := browserOpenSession(t, b, "default", "https://app.example.org/login")

	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": view.Generation})
	if status != http.StatusConflict {
		t.Fatalf("claim without control token was accepted: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{"generation": view.Generation, "token": view.Token})
	if status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/input", map[string]any{
		"generation": view.Generation, "token": view.Token, "action": "type", "text": "stale",
	})
	if status != http.StatusConflict || !strings.Contains(string(body), "stale_generation") {
		t.Fatalf("stale input accepted: %d %s", status, body)
	}

	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": view.Generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("forced claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	if claimed.Generation <= view.Generation || claimed.Token == view.Token {
		t.Fatalf("claim did not rotate generation/token: %+v", claimed)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/input", map[string]any{
		"generation": view.Generation, "token": view.Token, "action": "type", "text": "old",
	})
	if status != http.StatusConflict {
		t.Fatalf("old token accepted: %d %s", status, body)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/input", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token, "action": "type", "text": "new",
	})
	if status != http.StatusOK {
		t.Fatalf("fresh input rejected: %d %s", status, body)
	}
}

func TestBrowserHandoverDoesNotBlockAnotherIdentity(t *testing.T) {
	provider := &fakeBrowserModel{}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "a")
	browserIdentityCreate(t, b, "b")
	browserGrant(t, b, "a", defaultBotID, true)
	browserGrant(t, b, "b", defaultBotID, true)
	// B has a reviewed read-only page; A is on an unknown page and must wait for a person.
	runtimes.get("b").snapshot = "- heading \"Example Domain\"\n- paragraph \"This domain is for use in illustrative examples.\""
	browserOpenReady(t, b, "b", "https://example.com/")

	status, body := browserTaskCreate(t, b, "a", "task-a", defaultBotID, "fill the form")
	if status != http.StatusCreated {
		t.Fatalf("task a: %d %s", status, body)
	}
	browserWait(t, "task a waiting for handover", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	status, body = browserTaskCreate(t, b, "b", "task-b", defaultBotID, "read the docs")
	if status != http.StatusCreated {
		t.Fatalf("task b: %d %s", status, body)
	}
	browserWait(t, "task b completion", func() bool {
		task, ok := b.store.task("task-b")
		return ok && task.Status == browserTaskCompleted
	})
	task, _ := b.store.task("task-a")
	if task.Result != "manual_required" {
		t.Fatalf("waiting result leaked page data: %q", task.Result)
	}
	if provider.calls != 1 {
		t.Fatalf("unknown page reached the model: %d calls", provider.calls)
	}
}

func TestBrowserRevokingGrantCancelsRunningTask(t *testing.T) {
	provider := &fakeBrowserModel{gate: make(chan struct{})}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtimes.get("default").snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	status, body := browserTaskCreate(t, b, "default", "task-revoke", defaultBotID, "hold")
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "task running", func() bool {
		task, ok := b.store.task("task-revoke")
		return ok && task.Status == browserTaskRunning
	})
	browserGrant(t, b, "default", defaultBotID, false)
	browserWait(t, "task cancelled after revoke", func() bool {
		task, ok := b.store.task("task-revoke")
		return ok && task.Status == browserTaskCancelled && task.Error == "grant_revoked"
	})
	close(provider.gate)
}

func TestBrowserSameIdentityQueuesAndShowsPosition(t *testing.T) {
	provider := &fakeBrowserModel{gate: make(chan struct{})}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtimes.get("default").snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")

	status, body := browserTaskCreate(t, b, "default", "task-1", defaultBotID, "first task")
	if status != http.StatusCreated {
		t.Fatalf("first task: %d %s", status, body)
	}
	status, body = browserTaskCreate(t, b, "default", "task-2", defaultBotID, "second task")
	if status != http.StatusCreated {
		t.Fatalf("second task: %d %s", status, body)
	}
	browserWait(t, "first task running", func() bool {
		task, ok := b.store.task("task-1")
		return ok && task.Status == browserTaskRunning
	})
	second, _ := b.store.task("task-2")
	if second.Status != browserTaskQueued {
		t.Fatalf("second task should queue, got %s", second.Status)
	}
	status, body = browserDo(t, b, http.MethodGet, "/api/browser/identities/default/tasks", nil)
	if status != http.StatusOK {
		t.Fatalf("list tasks: %d", status)
	}
	if !strings.Contains(string(body), `"queuePosition":1`) {
		t.Fatalf("queue position not visible: %s", body)
	}
	close(provider.gate)
	browserWait(t, "first completes and second starts from a clean page", func() bool {
		first, _ := b.store.task("task-1")
		second, _ := b.store.task("task-2")
		return first.Status == browserTaskCompleted && second.Status == browserTaskWaiting
	})
	first, _ := b.store.task("task-1")
	second, _ = b.store.task("task-2")
	if first.Result == "" || second.Result != "manual_required" {
		t.Fatalf("unexpected queue result: first=%+v second=%+v", first, second)
	}
}
