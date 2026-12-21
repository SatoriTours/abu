package httpapi

import (
	"abu.local/backend/internal/model"
	"context"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func TestTaskSessionScope(t *testing.T) {
	started := make(chan context.Context, 2)
	release := make(chan struct{})
	api := openTaskAPI(t, filepath.Join(t.TempDir(), "tasks.json"), taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
		started <- ctx
		<-release
		return "late", nil
	}), time.Minute)
	releaseWorker := sync.OnceFunc(func() { close(release) })
	defer releaseWorker()
	post := func(body string, code int) { taskCall(t, api, "POST", "", body, code) }
	const first = `{"id":"shared","sessionId":"alpha","content":"first"}`
	post(first, 201)
	var active context.Context
	select {
	case active = <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("worker not started")
	}
	post(first, 200)
	post(`{"id":"shared","sessionId":"alpha","content":"second"}`, 409)
	post(`{"id":"shared","sessionId":"beta","content":"second"}`, 409)
	for _, query := range []string{"?sessionId=", "?sessionId=bad%2fid", "?sessionId=alpha&sessionId=beta", "?sessionId=%zz", "?sessionId=alpha&extra=1"} {
		taskCall(t, api, "GET", "/shared"+query, "", 400)
		taskCall(t, api, "POST", "/shared/cancel"+query, "", 400)
	}
	taskCall(t, api, "GET", "/shared?sessionId=alpha", "", 200)
	taskCall(t, api, "GET", "/shared", "", 200)
	taskCall(t, api, "POST", "/shared/cancel?botId=other&sessionId=alpha", "", 404)
	taskCall(t, api, "POST", "/shared/cancel?sessionId=beta", "", 404)
	// Pre-existing duplicate IDs can occur in different session rows.
	api.mu.Lock()
	other, err := readOne[storedTask](api, "kind='task' AND session='alpha' AND id='shared'")
	other.SessionID = "beta"
	other.Content = "second"
	other.Status = "queued"
	ok := err == nil && api.persist(other)
	api.mu.Unlock()
	if !ok {
		t.Fatal("seed duplicate")
	}
	post(first, 200)
	taskCall(t, api, "GET", "/shared", "", 409)
	taskCall(t, api, "POST", "/shared/cancel", "", 409)
	if got := taskCall(t, api, "POST", "/shared/cancel?sessionId=beta", "", 200).Task; got.Content != "second" || got.Status != "cancelled" {
		t.Fatal(got)
	}
	if active.Err() != nil {
		t.Fatal("other session cancelled the worker")
	}
	if got := taskCall(t, api, "POST", "/shared/cancel?sessionId=alpha", "", 200).Task; got.Content != "first" || got.Status != "cancelled" {
		t.Fatal(got)
	}
	if active.Err() == nil {
		t.Fatal("worker still live")
	}
	releaseWorker()
	stopTaskAPI(t, api)
	post(first, 200)
	for _, sid := range []string{"alpha", "beta"} {
		if got := taskCall(t, api, "GET", "/shared?sessionId="+sid, "", 200).Task; got.Status != "cancelled" || got.Result != "" {
			t.Fatal(got)
		}
	}
	if len(started) != 0 {
		t.Fatal("duplicate execution")
	}
}

func TestTaskSessionLegacy(t *testing.T) {
	api := openTaskAPI(t, filepath.Join(t.TempDir(), "tasks.json"), taskProviderFunc(func(context.Context, []model.Message) (string, error) { return "done", nil }), time.Minute)
	taskCall(t, api, "POST", "", `{"id":"old","content":"one"}`, 201)
	taskCall(t, api, "GET", "/old?sessionId=default", "", 404)
	taskCall(t, api, "POST", "/old/cancel?sessionId=default", "", 404)
	taskCall(t, api, "GET", "/old", "", 200)
	taskCall(t, api, "POST", "/old/cancel", "", 200)
}
