package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestBrowserTaskPageIsCleanedBeforeNextTask(t *testing.T) {
	provider := &fakeBrowserModel{}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	if status, body := browserTaskCreate(t, b, "default", "task-a", defaultBotID, "read"); status != 201 {
		t.Fatalf("task a: %d %s", status, body)
	}
	browserWait(t, "task a completion and page cleanup", func() bool {
		task, ok := b.store.task("task-a")
		b.mu.Lock()
		cleaned := b.sessions["default"] != nil && b.sessions["default"].pageTask == ""
		b.mu.Unlock()
		return ok && task.Status == browserTaskCompleted && cleaned
	})
	runtime.mu.Lock()
	clean := len(runtime.tabs) == 1 && runtime.tabs[runtime.activeTab] == "about:blank"
	if !clean {
		tabs := runtime.tabs
		runtime.mu.Unlock()
		t.Fatalf("A page remained after terminal cleanup: %+v", tabs)
	}
	runtime.mu.Unlock()
	if status, body := browserTaskCreate(t, b, "default", "task-c", defaultBotID, "needs a person"); status != 201 {
		t.Fatalf("task c: %d %s", status, body)
	}
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		taskC, _ := b.store.task("task-c")
		if taskC.Status == browserTaskWaiting || taskC.Status == browserTaskFailed || taskC.Status == browserTaskCompleted || taskC.Status == browserTaskInterrupted {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if taskC, _ := b.store.task("task-c"); taskC.Status != browserTaskWaiting {
		b.mu.Lock()
		s := b.sessions["default"]
		holder, taskID, pageTask := s.holder, s.taskID, s.pageTask
		b.mu.Unlock()
		t.Fatalf("task c on a clean page: %+v session holder=%q task=%q pageTask=%q", taskC, holder, taskID, pageTask)
	}
	runtime.mu.Lock()
	defer runtime.mu.Unlock()
	if len(runtime.tabs) != 1 || runtime.tabs[runtime.activeTab] != "about:blank" {
		t.Fatalf("C page contained A content: %+v", runtime.tabs)
	}
}

func TestBrowserHandoverKeepsTheSameTaskTab(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	if status, body := browserTaskCreate(t, b, "default", "task-a", defaultBotID, "needs a person"); status != 201 {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "task waiting", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	b.mu.Lock()
	session := b.sessions["default"]
	pageTab := session.pageTab
	generation := session.generation
	b.mu.Unlock()
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	browserWait(t, "task waiting again", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	b.mu.Lock()
	if session.pageTab != pageTab {
		b.mu.Unlock()
		t.Fatalf("handover changed task tab: %q -> %q", pageTab, session.pageTab)
	}
	b.mu.Unlock()
	runtime.mu.Lock()
	defer runtime.mu.Unlock()
	if len(runtime.tabs) != 1 {
		t.Fatalf("handover created extra tabs: %+v", runtime.tabs)
	}
}

func TestBrowserCleanupFailureQuarantinesIdentity(t *testing.T) {
	provider := &fakeBrowserModel{gate: make(chan struct{})}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	browserTaskCreate(t, b, "default", "task-a", defaultBotID, "read")
	browserTaskCreate(t, b, "default", "task-c", defaultBotID, "queued")
	browserWait(t, "task a running", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskRunning
	})
	runtime.mu.Lock()
	runtime.failTabClose = true
	runtime.mu.Unlock()
	close(provider.gate)
	browserWait(t, "page quarantine", func() bool {
		b.mu.Lock()
		defer b.mu.Unlock()
		return b.sessions["default"].pageError == "page_cleanup_failed"
	})
	task, _ := b.store.task("task-c")
	if task.Status != browserTaskQueued {
		t.Fatalf("queued work advanced after cleanup failure: %s", task.Status)
	}
}

func TestBrowserTaskResultReturnsToItsConversation(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "task-deliver", "botId": defaultBotID, "content": "read the page", "sessionId": "session-1",
	})
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "task completion", func() bool {
		task, ok := b.store.task("task-deliver")
		return ok && task.Status == browserTaskCompleted
	})
	browserWait(t, "delivery", func() bool {
		sink.mu.Lock()
		defer sink.mu.Unlock()
		return len(sink.delivered) == 1
	})
	sink.mu.Lock()
	defer sink.mu.Unlock()
	if !strings.Contains(sink.delivered[0], "browser-task-deliver") || !strings.Contains(sink.delivered[0], "session-1") {
		t.Fatalf("unexpected delivery: %s", sink.delivered[0])
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "task-bad-session", "botId": defaultBotID, "content": "read", "sessionId": "missing",
	})
	if status != http.StatusNotFound {
		t.Fatalf("missing session accepted: %d %s", status, body)
	}
}

func TestBrowserInterruptedRunIsNotReplayedAfterRestart(t *testing.T) {
	dir := t.TempDir()
	cfg := fakeBrowserConfig()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), "")
	if err != nil {
		t.Fatal(err)
	}
	b := newBrowser(dir, "", bots, &fakeBrowserModel{}, cfg, false)
	browserIdentityCreate(t, b, "default")
	if _, err := b.store.addTask(browserTask{ID: "task-running", IdentityID: "default", BotID: defaultBotID, Content: "do work", Status: browserTaskRunning}); err != nil {
		t.Fatal(err)
	}
	if err := b.Shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
	created := 0
	next := newBrowser(dir, "", bots, &fakeBrowserModel{}, cfg, false)
	next.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) {
		created++
		return &fakeBrowserRuntime{}, nil
	})
	defer next.Shutdown(context.Background())
	task, ok := next.store.task("task-running")
	if !ok || task.Status != browserTaskInterrupted || task.Error != "interrupted" {
		t.Fatalf("unfinished task not interrupted: %+v", task)
	}
	if created != 0 {
		t.Fatalf("restart replayed the interrupted task")
	}
}

func TestBrowserWaitingTaskKeepsIdentityReserved(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	if status, body := browserTaskCreate(t, b, "default", "task-a", defaultBotID, "needs a person"); status != 201 {
		t.Fatalf("task a: %d %s", status, body)
	}
	if status, body := browserTaskCreate(t, b, "default", "task-c", defaultBotID, "queued behind a"); status != 201 {
		t.Fatalf("task c: %d %s", status, body)
	}
	browserWait(t, "task a waiting", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	if second, _ := b.store.task("task-c"); second.Status != browserTaskQueued {
		t.Fatalf("task c ran during handover: %s", second.Status)
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/sessions", map[string]any{})
	if status != http.StatusCreated && status != http.StatusOK {
		t.Fatalf("open waiting session: %d %s", status, body)
	}
	var opened browserSessionJSON
	if err := json.Unmarshal(body, &opened); err != nil {
		t.Fatal(err)
	}
	if opened.Token != "" || opened.Holder != "handover" {
		t.Fatalf("open disturbed reservation: %+v", opened)
	}
	if second, _ := b.store.task("task-c"); second.Status != browserTaskQueued {
		t.Fatalf("task c ran after manual open: %s", second.Status)
	}
	b.mu.Lock()
	reservedGeneration := b.sessions["default"].generation
	b.mu.Unlock()
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": reservedGeneration, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := json.Unmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	if claimed.Token == "" {
		t.Fatal("claim did not issue a control token")
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
		"generation": claimed.Generation, "token": claimed.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	browserWait(t, "task a waiting again", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	if second, _ := b.store.task("task-c"); second.Status != browserTaskQueued {
		t.Fatalf("release started C before A: %s", second.Status)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/tasks/task-a/cancel", map[string]any{})
	if status != http.StatusOK {
		t.Fatalf("cancel: %d %s", status, body)
	}
	browserWait(t, "task c takes its turn", func() bool {
		task, ok := b.store.task("task-c")
		return ok && task.Status == browserTaskWaiting
	})
}
