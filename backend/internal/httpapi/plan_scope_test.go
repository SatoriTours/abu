package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
)

func assertPlanResponse(t *testing.T, raw, session, status string) taskPlan {
	t.Helper()
	var body struct{ Plan taskPlan }
	if err := json.Unmarshal([]byte(raw), &body); err != nil ||
		body.Plan.SessionID != session || body.Plan.Status != status {
		t.Fatalf("expected session %q and status %q: %s (%v)", session, status, raw, err)
	}
	return body.Plan
}

func TestScopedPlanLegacyClientLifecycleAndPausedRestart(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	now := base
	var calls atomic.Int32
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) {
		calls.Add(1)
		return "test only", nil
	})
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }}
	env := newHouseholdEnvOpts(t, dir, provider, "", opts)
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "POST", "/api/chat/sessions", token, `{"id":"s1","title":"S1"}`, 201)
	body := oncePlanWithSession("future", "ai_task", "s1", base.Add(time.Hour))
	path := "/api/task-plans/future?botId=abu"
	assertPlanResponse(t, apiRequest(t, env, "POST", "/api/task-plans", token, body, 201), "s1", "active")
	assertPlanResponse(t, apiRequest(t, env, "GET", path, token, "", 200), "s1", "active")
	pause := func() {
		t.Helper()
		p := assertPlanResponse(t, apiRequest(t, env, "PUT", path, token, `{"paused":true}`, 200), "s1", "paused")
		if p.NextAt != "" {
			t.Fatalf("paused plan still has next run: %s", p.NextAt)
		}
	}
	pause()
	env.cleanup()
	// Preserve the same data directory and credentials across real household reconstruction.
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	assertPlanResponse(t, apiRequest(t, env, "GET", path, token, "", 200), "s1", "paused")
	resumed := assertPlanResponse(t, apiRequest(t, env, "PUT", path, token, `{"paused":false}`, 200), "s1", "active")
	if resumed.NextAt != stamp(base.Add(time.Hour)) {
		t.Fatalf("resume lost original run time: %s", resumed.NextAt)
	}
	pause()
	env.cleanup()
	now = base.Add(2 * time.Hour)
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	assertPlanResponse(t, apiRequest(t, env, "GET", path, token, "", 200), "s1", "paused")
	if wait, due := env.household.spaces["alice"].space.Tasks.due(); due || calls.Load() != 0 {
		t.Fatalf("paused plan scheduled after restart: wait=%v due=%t calls=%d", wait, due, calls.Load())
	}
	apiRequest(t, env, "DELETE", path, token, "", 204)
	if raw := apiRequest(t, env, "GET", path, token, "", 410); !strings.Contains(raw, "plan_deleted") {
		t.Fatal(raw)
	}
	apiRequest(t, env, "POST", "/api/task-plans", token, body, 409)
}

func TestScopedPlanReplayAndAmbiguousLegacyAddress(t *testing.T) {
	now := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	env := newHouseholdEnvOpts(t, t.TempDir(), nil, "", auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }})
	token := registerMember(t, env, "alice", "password")
	for _, id := range []string{"s1", "s2"} {
		apiRequest(t, env, "POST", "/api/chat/sessions", token, fmt.Sprintf(`{"id":%q,"title":"测试"}`, id), 201)
	}
	at := now.Add(time.Hour)
	root := "/api/task-plans"
	path := root + "/same?botId=abu"
	a := oncePlanWithSession("same", "reminder", "s1", at)
	b := oncePlanWithSession("same", "reminder", "s2", at)
	legacy := oncePlan("same", "reminder", at)
	apiRequest(t, env, "POST", root, token, a, 201)
	apiRequest(t, env, "POST", root, token, a, 200)
	apiRequest(t, env, "POST", root, token, strings.Replace(a, "整理内容", "不可覆盖", 1), 409)
	for _, method := range []string{"GET", "PUT", "DELETE"} {
		body := ""
		if method == "PUT" {
			body = `{"paused":true}`
		}
		apiRequest(t, env, method, path+"&sessionId=s2", token, body, 404)
	}
	apiRequest(t, env, "PUT", path+"&legacy=true", token, `{"paused":true}`, 404)
	assertPlanResponse(t, apiRequest(t, env, "GET", path+"&sessionId=s1", token, "", 200), "s1", "active")
	apiRequest(t, env, "POST", root, token, b, 201)
	apiRequest(t, env, "POST", root, token, legacy, 201)
	for _, method := range []string{"GET", "PUT", "DELETE"} {
		body := ""
		if method == "PUT" {
			body = `{"paused":true}`
		}
		if raw := apiRequest(t, env, method, path, token, body, 409); !strings.Contains(raw, "id_conflict") {
			t.Fatal(raw)
		}
	}
	for _, query := range []string{"&sessionId=s1&legacy=true", "&sessionId=s1&sessionId=s2", "&legacy=false", "&sessionId=s%201"} {
		apiRequest(t, env, "PUT", path+query, token, `{"paused":true}`, 400)
	}
	assertPlanResponse(t, apiRequest(t, env, "GET", path+"&sessionId=s1", token, "", 200), "s1", "active")
	assertPlanResponse(t, apiRequest(t, env, "GET", path+"&sessionId=s2", token, "", 200), "s2", "active")
	assertPlanResponse(t, apiRequest(t, env, "GET", path+"&legacy=true", token, "", 200), "", "active")
	assertPlanResponse(t, apiRequest(t, env, "PUT", path+"&sessionId=s1", token, `{"paused":true}`, 200), "s1", "paused")
	assertPlanResponse(t, apiRequest(t, env, "PUT", path+"&legacy=true", token, `{"paused":true}`, 200), "", "paused")
	apiRequest(t, env, "DELETE", path+"&sessionId=s1", token, "", 204)
	apiRequest(t, env, "GET", path+"&sessionId=s1", token, "", 410)
	apiRequest(t, env, "POST", root, token, a, 409)
	apiRequest(t, env, "DELETE", path+"&legacy=true", token, "", 204)
	apiRequest(t, env, "GET", path+"&legacy=true", token, "", 410)
	// Deleted receipts still reserve their target. An old retry must not mutate S2.
	apiRequest(t, env, "PUT", path, token, `{"paused":true}`, 409)
	assertPlanResponse(t, apiRequest(t, env, "GET", path+"&sessionId=s2", token, "", 200), "s2", "active")
}

func TestScopedPlanPauseCancelsOnlyOwnedQueuedOccurrences(t *testing.T) {
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	var clock atomic.Int64
	clock.Store(base.Unix())
	started := make(chan struct{})
	var calls atomic.Int32
	provider := taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
		if calls.Add(1) == 1 {
			close(started)
		}
		<-ctx.Done()
		return "", ctx.Err()
	})
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return time.Unix(clock.Load(), 0).UTC() }}
	env := newHouseholdEnvOpts(t, t.TempDir(), provider, "", opts)
	token := registerMember(t, env, "alice", "password")
	for _, id := range []string{"s1", "s2"} {
		apiRequest(t, env, "POST", "/api/chat/sessions", token, fmt.Sprintf(`{"id":%q,"title":"测试"}`, id), 201)
	}
	apiRequest(t, env, "POST", "/api/tasks", token, `{"id":"gate","content":"hold worker"}`, 201)
	taskSignal(t, started)
	root := "/api/task-plans"
	for _, id := range []string{"s1", "s2"} {
		apiRequest(t, env, "POST", root, token, fmt.Sprintf(`{"id":"same","botId":"abu","kind":"ai_task","content":"weekly","frequency":"weekly","weekday":1,"localTime":"09:01","timeZone":"UTC","sessionId":%q}`, id), 201)
	}
	apiRequest(t, env, "POST", root, token, oncePlanWithSession("once", "ai_task", "s1", base.Add(time.Minute)), 201)
	api := env.household.spaces["alice"].space.Tasks
	clock.Store(base.Add(2 * time.Minute).Unix())
	api.notifyPlans()
	ids := map[string]string{}
	for deadline := time.Now().Add(3 * time.Second); len(ids) != 3; {
		var rows []taskPlan
		var err error
		rows, err = readRows[taskPlan](api, "kind='plan' AND bot='abu'")
		if err != nil {
			t.Fatal(err)
		}
		for _, row := range rows {
			if row.LastStatus == "queued" {
				ids[row.ID+"/"+row.SessionID] = row.LastTaskID
			}
		}
		if time.Now().After(deadline) {
			t.Fatalf("scheduled occurrences missing: %v", ids)
		}
		if len(ids) != 3 {
			time.Sleep(5 * time.Millisecond)
		}
	}
	oncePath := root + "/once?botId=abu"
	finished := assertPlanResponse(t, apiRequest(t, env, "GET", oncePath, token, "", 200), "s1", "finished")
	if finished.LastTaskID != ids["once/s1"] {
		t.Fatalf("finished card lost its occurrence: %+v", finished)
	}
	for range 2 {
		once := assertPlanResponse(t, apiRequest(t, env, "PUT", oncePath, token, `{"paused":true}`, 200), "s1", "finished")
		if once.LastStatus != "cancelled" {
			t.Fatalf("finished once did not record cancellation: %+v", once)
		}
	}
	apiRequest(t, env, "PUT", root+"/same?botId=abu&sessionId=s1", token, `{"paused":true}`, 200)
	assertQueue := func(item, session, status string) {
		t.Helper()
		row, err := readOne[storedTask](api, "kind='task' AND bot='abu' AND session=? AND id=?", session, ids[item])
		if err != nil || row.Status != status {
			t.Fatalf("%s expected %s, got %s (%v)", item, status, row.Status, err)
		}
	}
	assertQueue("once/s1", "s1", "cancelled")
	assertQueue("same/s1", "s1", "cancelled")
	assertQueue("same/s2", "s2", "queued")
	apiRequest(t, env, "DELETE", root+"/same?botId=abu&sessionId=s2", token, "", 204)
	assertQueue("same/s2", "s2", "cancelled")
	if calls.Load() != 1 {
		t.Fatalf("scheduled tasks contacted the stub model: %d total calls", calls.Load())
	}
}
