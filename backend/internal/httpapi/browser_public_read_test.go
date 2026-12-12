package httpapi

import (
	"context"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"
)

func TestPublicPageReadCompletesWithoutModel(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtime := &fakeBrowserRuntime{
		snapshot: "- heading \"Public title\"\n- text \"Visible body for public reading.\"",
		text:     "Visible body for public reading.",
		title:    "Public title",
	}
	runtimes.factory = func(string) *fakeBrowserRuntime { return runtime }
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-read", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/article", "sessionId": "session-1",
	})
	if status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "public read completion", func() bool {
		task, ok := b.store.task("public-read")
		return ok && task.Status == browserTaskCompleted
	})
	task, _ := b.store.task("public-read")
	for _, want := range []string{"网页标题：Public title", "最终来源：https://app.example.org/article", "可见正文摘录", "Visible body for public reading."} {
		if !strings.Contains(task.Result, want) {
			t.Fatalf("result missing %q: %s", want, task.Result)
		}
	}
	browserWait(t, "delivery", func() bool {
		sink.mu.Lock()
		defer sink.mu.Unlock()
		return len(sink.delivered) == 1
	})
}

func TestPublicPageReadRejectsUnsafeTargetsBeforePersistence(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	for _, raw := range []string{
		"http://app.example.org/article",
		"https://user:password@app.example.org/article",
		"https://app.example.org/article?access_token=secret",
		"https://app.example.org/article#oauth-token",
		"https://not-allowed.example.org/article",
	} {
		status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
			"id":    "public-read-unsafe",
			"botId": defaultBotID, "kind": browserTaskPublicPageRead, "content": raw,
		})
		if status != http.StatusBadRequest || !strings.Contains(string(body), "browser_url_not_allowed") {
			t.Fatalf("wrong rejection for %q: %d %s", raw, status, body)
		}
	}
	if len(b.store.tasksFor("default")) != 0 {
		t.Fatal("unsafe target was persisted")
	}
}

func TestPublicPageReadBlocksLoginAndEmptyContent(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := &fakeBrowserRuntime{
		snapshot: "- heading \"Sign in\"\n- text \"Please sign in\"",
		text:     "Please sign in",
		title:    "Sign in",
	}
	runtimes.factory = func(string) *fakeBrowserRuntime { return runtime }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-login", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/article",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "login failure", func() bool {
		task, ok := b.store.task("public-login")
		return ok && task.Status == browserTaskFailed
	})
	if task, _ := b.store.task("public-login"); task.Error != "public_page_login_required" {
		t.Fatalf("unexpected login error: %+v", task)
	}
	runtime.mu.Lock()
	runtime.text = ""
	runtime.title = "Empty"
	runtime.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-empty", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/empty",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "empty failure", func() bool {
		task, ok := b.store.task("public-empty")
		return ok && task.Status == browserTaskFailed
	})
	if task, _ := b.store.task("public-empty"); task.Error != "public_page_empty" {
		t.Fatalf("unexpected empty error: %+v", task)
	}
}

func TestPublicPageReadCancellationDoesNotDeliverLateResult(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtime := &fakeBrowserRuntime{
		snapshot: "- heading \"Late\"\n- text \"Late body\"",
		text:     "Late body",
		title:    "Late",
		textGate: make(chan struct{}),
	}
	runtimes.factory = func(string) *fakeBrowserRuntime { return runtime }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-cancel", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/slow", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "read running", func() bool {
		task, ok := b.store.task("public-cancel")
		return ok && task.Status == browserTaskRunning
	})
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/tasks/public-cancel/cancel", nil); status != http.StatusOK {
		t.Fatalf("cancel: %d %s", status, body)
	}
	browserWait(t, "cancelled", func() bool {
		task, ok := b.store.task("public-cancel")
		return ok && task.Status == browserTaskCancelled
	})
	close(runtime.textGate)
	time.Sleep(100 * time.Millisecond)
	sink.mu.Lock()
	deliveries := len(sink.delivered)
	sink.mu.Unlock()
	if deliveries != 0 {
		t.Fatalf("cancelled read delivered %d late results", deliveries)
	}
}

func TestPublicPageReadRejectsMalformedQueryBeforePersistence(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	cases := []string{
		"https://app.example.org/article?x=%zz",
		"https://app.example.org/article?x=%FF",
		"https://app.example.org/article?x=1;y=2",
		"https://app.example.org/article?&&x=1",
	}
	for i, target := range cases {
		id := "public-bad-query-" + string(rune('a'+i))
		status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
			"id": id, "botId": defaultBotID, "kind": browserTaskPublicPageRead, "content": target,
		})
		if status != http.StatusBadRequest || !strings.Contains(string(body), "browser_url_not_allowed") {
			t.Fatalf("malformed query rejected with wrong result: %d %s", status, body)
		}
		if strings.Contains(string(body), "app.example.org") || strings.Contains(string(body), "x=") {
			t.Fatalf("URL leaked in rejection: %s", body)
		}
	}
	if len(b.store.tasksFor("default")) != 0 {
		t.Fatal("malformed query was stored in memory")
	}
	if b.store.path != "" {
		raw, err := os.ReadFile(b.store.path)
		if err == nil && (strings.Contains(string(raw), "app.example.org") || strings.Contains(string(raw), "%zz") || strings.Contains(string(raw), "%FF")) {
			t.Fatal("malformed URL leaked into the persistent snapshot")
		}
	}
}

func TestPublicPageReadRejectsNavigationDuringRead(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := &fakeBrowserRuntime{
		text:    "Visible body",
		textURL: "https://app.example.org/different",
		title:   "Original",
	}
	runtimes.factory = func(string) *fakeBrowserRuntime { return runtime }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-navigated", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/article",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "navigation rejection", func() bool {
		task, ok := b.store.task("public-navigated")
		return ok && task.Status == browserTaskFailed
	})
	task, _ := b.store.task("public-navigated")
	if task.Error != "public_page_source_rejected" || strings.Contains(task.Result, "Visible body") {
		t.Fatalf("navigation was not rejected: %+v", task)
	}
}

func TestPublicPageReadRevocationPreventsLateDelivery(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtime := &fakeBrowserRuntime{text: "Late body", textGate: make(chan struct{}), title: "Late"}
	runtimes.factory = func(string) *fakeBrowserRuntime { return runtime }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-revoked", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/slow", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "read running", func() bool {
		task, ok := b.store.task("public-revoked")
		return ok && task.Status == browserTaskRunning
	})
	browserGrant(t, b, "default", defaultBotID, false)
	browserWait(t, "revoked task cancelled", func() bool {
		task, ok := b.store.task("public-revoked")
		return ok && task.Status == browserTaskCancelled
	})
	close(runtime.textGate)
	time.Sleep(100 * time.Millisecond)
	sink.mu.Lock()
	deliveries := len(sink.delivered)
	sink.mu.Unlock()
	if deliveries != 0 {
		t.Fatalf("revoked read delivered %d late results", deliveries)
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-after-revoke", "botId": defaultBotID, "kind": browserTaskPublicPageRead, "content": "https://app.example.org/again",
	})
	if status != http.StatusForbidden {
		t.Fatalf("revoked admission accepted: %d %s", status, body)
	}
}

func TestPublicPageReadCloseCancelsRunningTask(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtime := &fakeBrowserRuntime{text: "Close body", textGate: make(chan struct{}), title: "Close"}
	runtimes.factory = func(string) *fakeBrowserRuntime { return runtime }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-close", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/slow", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "read running", func() bool {
		task, ok := b.store.task("public-close")
		return ok && task.Status == browserTaskRunning
	})
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{}); status != http.StatusOK {
		t.Fatalf("close: %d %s", status, body)
	}
	browserWait(t, "close cancels task", func() bool {
		task, ok := b.store.task("public-close")
		return ok && task.Status == browserTaskInterrupted
	})
	close(runtime.textGate)
	time.Sleep(100 * time.Millisecond)
	sink.mu.Lock()
	deliveries := len(sink.delivered)
	sink.mu.Unlock()
	if deliveries != 0 {
		t.Fatalf("closed read delivered %d late results", deliveries)
	}
}

func TestPublicPageReadAlreadyDeliveredCannotBeRetracted(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtimes.factory = func(string) *fakeBrowserRuntime { return &fakeBrowserRuntime{text: "Done body", title: "Done"} }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-done", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/done", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "completed", func() bool {
		task, ok := b.store.task("public-done")
		return ok && task.Status == browserTaskCompleted
	})
	browserWait(t, "delivered", func() bool {
		sink.mu.Lock()
		defer sink.mu.Unlock()
		return len(sink.delivered) == 1
	})
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/tasks/public-done/cancel", map[string]any{}); status != http.StatusOK {
		t.Fatalf("cancel after delivery: %d %s", status, body)
	}
	task, _ := b.store.task("public-done")
	if task.Status != browserTaskCompleted {
		t.Fatalf("delivered result was retracted: %+v", task)
	}
	sink.mu.Lock()
	deliveries := len(sink.delivered)
	sink.mu.Unlock()
	if deliveries != 1 {
		t.Fatalf("delivery count changed: %d", deliveries)
	}
}

func TestPublicPageReadRevokeWaitsForInFlightDelivery(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	started := make(chan struct{})
	sink := &fakeBrowserSink{started: started, gate: make(chan struct{})}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtimes.factory = func(string) *fakeBrowserRuntime { return &fakeBrowserRuntime{text: "Deliver body", title: "Deliver"} }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-deliver-revoke", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/done", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("delivery did not start")
	}
	identity, _ := b.store.identity("default")
	revokeDone := make(chan int, 1)
	go func() {
		status, _ := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/grants", map[string]any{
			"botId": defaultBotID, "granted": false, "confirmShare": true, "expectedRevision": identity.Revision,
		})
		revokeDone <- status
	}()
	select {
	case <-revokeDone:
		t.Fatal("revoke returned while delivery was still in flight")
	case <-time.After(100 * time.Millisecond):
	}
	close(sink.gate)
	if status := <-revokeDone; status != http.StatusOK {
		t.Fatalf("revoke status %d", status)
	}
	sink.mu.Lock()
	deliveries := len(sink.delivered)
	sink.mu.Unlock()
	if deliveries != 1 {
		t.Fatalf("delivered messages=%d", deliveries)
	}
	if task, _ := b.store.task("public-deliver-revoke"); task.Status != browserTaskCompleted {
		t.Fatalf("delivered task was retracted: %+v", task)
	}
}

func TestPublicPageReadCloseWaitsForInFlightDelivery(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	started := make(chan struct{})
	sink := &fakeBrowserSink{started: started, gate: make(chan struct{})}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtimes.factory = func(string) *fakeBrowserRuntime { return &fakeBrowserRuntime{text: "Deliver body", title: "Deliver"} }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-deliver-close", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/done", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("delivery did not start")
	}
	closeDone := make(chan int, 1)
	go func() {
		status, _ := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{})
		closeDone <- status
	}()
	select {
	case <-closeDone:
		t.Fatal("close returned while delivery was still in flight")
	case <-time.After(100 * time.Millisecond):
	}
	close(sink.gate)
	if status := <-closeDone; status != http.StatusOK {
		t.Fatalf("close status %d", status)
	}
	sink.mu.Lock()
	deliveries := len(sink.delivered)
	sink.mu.Unlock()
	if deliveries != 1 {
		t.Fatalf("delivered messages=%d", deliveries)
	}
}

func TestPublicPageReadDeliveryFailureReleasesRevoke(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	sink := &fakeBrowserSink{failure: true}
	b.SetResultSink(sink)
	b.SetSessionLookup(func(botID, sessionID string) bool { return botID == defaultBotID && sessionID == "session-1" })
	runtimes.factory = func(string) *fakeBrowserRuntime { return &fakeBrowserRuntime{text: "Fail body", title: "Fail"} }
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{
		"id": "public-deliver-fail", "botId": defaultBotID, "kind": browserTaskPublicPageRead,
		"content": "https://app.example.org/done", "sessionId": "session-1",
	}); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "delivery failed", func() bool {
		task, ok := b.store.task("public-deliver-fail")
		return ok && task.Status == browserTaskCompleted && task.DeliveryState == "failed"
	})
	identity, _ := b.store.identity("default")
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/grants", map[string]any{
		"botId": defaultBotID, "granted": false, "confirmShare": true, "expectedRevision": identity.Revision,
	})
	if status != http.StatusOK {
		t.Fatalf("revoke after failed delivery: %d %s", status, body)
	}
}
