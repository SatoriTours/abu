package httpapi

import (
	"context"
	"net/http"
	"testing"
	"time"
)

func TestBrowserCloseCancelsQueuedTasksUnderIdentityGate(t *testing.T) {
	provider := &fakeBrowserModel{gate: make(chan struct{})}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtimes.get("default").snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	if status, body := browserTaskCreate(t, b, "default", "queue-a", defaultBotID, "hold"); status != http.StatusCreated {
		t.Fatalf("task a: %d %s", status, body)
	}
	if status, body := browserTaskCreate(t, b, "default", "queue-b", defaultBotID, "hold"); status != http.StatusCreated {
		t.Fatalf("task b: %d %s", status, body)
	}
	browserWait(t, "first running", func() bool {
		task, ok := b.store.task("queue-a")
		return ok && task.Status == browserTaskRunning
	})
	browserWait(t, "second queued", func() bool {
		task, ok := b.store.task("queue-b")
		return ok && task.Status == browserTaskQueued
	})
	b.mu.Lock()
	generation := b.sessions["default"].generation
	b.mu.Unlock()
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{"generation": generation}); status != http.StatusOK {
		t.Fatalf("close: %d %s", status, body)
	}
	browserWait(t, "queued work stopped", func() bool {
		first, _ := b.store.task("queue-a")
		second, _ := b.store.task("queue-b")
		return first.Status == browserTaskInterrupted && second.Status == browserTaskInterrupted
	})
	close(provider.gate)
}

func TestBrowserRevokeCancelsQueuedTasksUnderIdentityGate(t *testing.T) {
	provider := &fakeBrowserModel{gate: make(chan struct{})}
	b, runtimes, _ := newFakeBrowser(t, provider)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtimes.get("default").snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	browserTaskCreate(t, b, "default", "revoke-a", defaultBotID, "hold")
	browserTaskCreate(t, b, "default", "revoke-b", defaultBotID, "hold")
	browserWait(t, "first running", func() bool {
		task, ok := b.store.task("revoke-a")
		return ok && task.Status == browserTaskRunning
	})
	browserWait(t, "second queued", func() bool {
		task, ok := b.store.task("revoke-b")
		return ok && task.Status == browserTaskQueued
	})
	browserGrant(t, b, "default", defaultBotID, false)
	browserWait(t, "revoked work stopped", func() bool {
		first, _ := b.store.task("revoke-a")
		second, _ := b.store.task("revoke-b")
		return first.Status == browserTaskCancelled && second.Status == browserTaskCancelled
	})
	close(provider.gate)
}

func TestBrowserCancelUsesCurrentStoreStatus(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	if _, err := b.store.addTask(browserTask{ID: "cancel-current", IdentityID: "default", BotID: defaultBotID, Content: "work", Status: browserTaskQueued}); err != nil {
		t.Fatal(err)
	}
	if _, err := b.store.updateTask("cancel-current", func(task *browserTask) { task.Status = browserTaskRunning }); err != nil {
		t.Fatal(err)
	}
	task, previous, changed, err := b.store.cancelTask("cancel-current", "cancelled")
	if err != nil || !changed || previous != browserTaskRunning || task.Status != browserTaskCancelled {
		t.Fatalf("unexpected cancel result task=%+v previous=%s changed=%t err=%v", task, previous, changed, err)
	}
}

func TestBrowserCancelWhileWorkerWaitsToEnterRunning(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	runtime := runtimes.get("default")
	runtime.snapshot = "- heading \"Example Domain\""
	browserOpenReady(t, b, "default", "https://example.com/")
	gate := make(chan struct{})
	runtime.mu.Lock()
	runtime.newTabGate = gate
	runtime.mu.Unlock()
	if status, body := browserGoogleTaskCreate(t, b, "default", "queued-cancel", "query"); status != http.StatusCreated {
		t.Fatalf("task: %d %s", status, body)
	}
	browserWait(t, "task queued before page preparation", func() bool {
		task, ok := b.store.task("queued-cancel")
		return ok && task.Status == browserTaskQueued
	})
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/tasks/queued-cancel/cancel", map[string]any{}); status != http.StatusOK {
		t.Fatalf("cancel: %d %s", status, body)
	}
	close(gate)
	time.Sleep(100 * time.Millisecond)
	task, _ := b.store.task("queued-cancel")
	if task.Status != browserTaskCancelled {
		t.Fatalf("queued worker resurrected cancelled task: %+v", task)
	}
}
