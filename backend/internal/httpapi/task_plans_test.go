package httpapi

import (
	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func oncePlan(id, kind string, at time.Time) string {
	return fmt.Sprintf(`{"id":%q,"botId":"abu","kind":%q,"frequency":"once","timeZone":"UTC","content":"private reminder","runAt":%q}`, id, kind, at.UTC().Format(time.RFC3339))
}
func eventsOf(t *testing.T, env *householdEnv, token, cursor string, limit int) (events []map[string]any, next string, more bool) {
	t.Helper()
	raw := apiRequest(t, env, "GET", fmt.Sprintf("/api/task-events?after=%s&limit=%d", url.QueryEscape(cursor), limit), token, "", 200)
	var page struct {
		Events     []map[string]any
		NextCursor string
		HasMore    bool
	}
	if e := json.Unmarshal([]byte(raw), &page); e != nil || page.Events == nil || page.NextCursor == "" {
		t.Fatalf("bad feed: %s", raw)
	}
	return page.Events, page.NextCursor, page.HasMore
}
func waitEvent(t *testing.T, env *householdEnv, token, after string) map[string]any {
	t.Helper()
	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		rows, _, _ := eventsOf(t, env, token, after, 1)
		if len(rows) > 0 {
			return rows[0]
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatal("due event did not arrive")
	return nil
}
func TestScheduledReminderRestartsWithoutLoginAndDoesNotRunModel(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	now := base
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }}
	env := newHouseholdEnvOpts(t, dir, nil, "", opts)
	alice := registerMember(t, env, "alice", "password")
	bob := registerMember(t, env, "bob", "password")
	// Bob has no work. Opening his private space on restart would initialize/migrate stores.
	_, head, _ := eventsOf(t, env, bob, "latest", 10)
	if head != "0" {
		t.Fatal(head)
	}
	at := base.Add(2 * time.Hour)
	body := oncePlan("once", "reminder", at)
	apiRequest(t, env, "POST", "/api/task-plans", alice, body, 201)
	apiRequest(t, env, "POST", "/api/task-plans", alice, body, 200)
	apiRequest(t, env, "POST", "/api/task-plans", alice, strings.Replace(body, "private", "changed", 1), 409)
	env.cleanup()
	now = at.Add(time.Minute)
	env = newHouseholdEnvOpts(t, dir, nil, "", opts)
	env.household.mu.Lock()
	warm := env.household.spaces["alice"] != nil
	cold := env.household.spaces["bob"] == nil
	env.household.mu.Unlock()
	if !warm || !cold {
		t.Fatalf("scheduled=%t inactive cold=%t", warm, cold)
	}
	event := waitEvent(t, env, alice, "0")
	if event["kind"] != "reminder" || event["planId"] != "once" || event["status"] != "reminded" {
		t.Fatal(event)
	}
	if rows, _, _ := eventsOf(t, env, bob, "0", 50); len(rows) != 0 {
		t.Fatal("cross-account events")
	}
	if raw := apiRequest(t, env, "GET", "/api/task-plans?botId=abu&history=true", alice, "", 200); !strings.Contains(raw, `"lastStatus":"reminded"`) {
		t.Fatal(raw)
	}
	env.cleanup()
	env = newHouseholdEnvOpts(t, dir, nil, "", opts)
	rows, _, _ := eventsOf(t, env, alice, "0", 50)
	if len(rows) != 1 || rows[0]["id"] != event["id"] {
		t.Fatal(rows)
	}
	env.household.mu.Lock()
	cold = env.household.spaces["alice"] == nil
	env.household.mu.Unlock()
	if !cold {
		t.Fatal("read-only event fetch started an idle account")
	}
}

func TestPlanPauseDeleteAndNotificationCursor(t *testing.T) {
	base := time.Now().UTC().Truncate(time.Second)
	env := newHouseholdEnv(t, t.TempDir(), householdProvider{}, "")
	token := registerMember(t, env, "alice", "password")
	body := oncePlan("once", "ai_task", base.Add(3*time.Hour))
	apiRequest(t, env, "POST", "/api/task-plans", token, body, 201)
	for _, paused := range []bool{true, false, true} {
		raw := apiRequest(t, env, "PUT", "/api/task-plans/once?botId=abu", token, fmt.Sprintf(`{"paused":%t}`, paused), 200)
		if paused != strings.Contains(raw, `"status":"paused"`) {
			t.Fatal(raw)
		}
	}
	apiRequest(t, env, "DELETE", "/api/task-plans/once?botId=abu", token, "", 204)
	apiRequest(t, env, "POST", "/api/task-plans", token, body, 409)
	_, cursor, _ := eventsOf(t, env, token, "latest", 1)
	for _, id := range []string{"first", "second"} {
		apiRequest(t, env, "POST", "/api/tasks", token, `{"id":"`+id+`","content":"hello"}`, 201)
		waitMemberTask(t, env, token, id)
	}
	first, next, more := eventsOf(t, env, token, cursor, 1)
	if len(first) != 1 || !more || first[0]["taskId"] != "first" || first[0]["status"] != "completed" {
		t.Fatal(first, more)
	}
	second, end, more := eventsOf(t, env, token, next, 1)
	if len(second) != 1 || more || second[0]["taskId"] != "second" || next == end {
		t.Fatal(second, more)
	}
	rows, same, _ := eventsOf(t, env, token, end, 50)
	if len(rows) != 0 || same != end {
		t.Fatal("not stable at end")
	}
	apiRequest(t, env, "GET", "/api/task-events?after=-1", token, "", 400)
	apiRequest(t, env, "GET", "/api/task-events?after=0&limit=1000", token, "", 400)
}

func TestScheduledAIQueuesOnceAndDoesNotReplayMissedRuns(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	now := base
	var calls atomic.Int32
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { calls.Add(1); return "result", nil })
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }}
	env := newHouseholdEnvOpts(t, dir, provider, "", opts)
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "POST", "/api/task-plans", token, oncePlan("stale", "ai_task", base.Add(time.Minute)), 201)
	apiRequest(t, env, "POST", "/api/task-plans", token, oncePlan("valid", "ai_task", base.Add(50*time.Hour)), 201)
	env.cleanup()
	now = base.Add(51 * time.Hour)
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	deadline := time.Now().Add(4 * time.Second)
	seen := map[string]bool{}
	for time.Now().Before(deadline) {
		rows, _, _ := eventsOf(t, env, token, "0", 50)
		for _, r := range rows {
			seen[fmt.Sprint(r["status"])] = true
		}
		if seen["completed"] && seen["missed"] {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if !seen["completed"] || !seen["missed"] || calls.Load() != 1 {
		t.Fatal(seen, calls.Load())
	}
	env.cleanup()
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	if rows, _, _ := eventsOf(t, env, token, "0", 50); len(rows) != 2 || calls.Load() != 1 {
		t.Fatal(rows, calls.Load())
	}
}

func TestReminderTimerWhileAIWorkerIsBusy(t *testing.T) {
	started, release := make(chan struct{}), make(chan struct{})
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
		close(started)
		select {
		case <-release:
		case <-ctx.Done():
		}
		return "hello", nil
	}), "")
	defer close(release)
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "POST", "/api/tasks", token, `{"id":"slow","content":"slow"}`, 201)
	taskSignal(t, started)
	apiRequest(t, env, "POST", "/api/task-plans", token, oncePlan("prompt", "reminder", time.Now().Add(2*time.Second)), 201)
	if got := waitEvent(t, env, token, "0"); got["status"] != "reminded" {
		t.Fatal(got)
	}
}

func TestWeeklyCivilTimeSkipsGapAndUsesFirstFold(t *testing.T) {
	p := planInput{ID: "wk", BotID: "abu", Content: "weekly", Kind: "reminder", Frequency: "weekly", TimeZone: "America/New_York", Weekday: 7, LocalTime: "02:30"}
	parse := func(x string) time.Time {
		v, e := time.Parse(time.RFC3339, x)
		if e != nil {
			t.Fatal(e)
		}
		return v
	}
	loc, e := p.validate()
	if e != nil {
		t.Fatal(e)
	}
	for _, x := range []struct {
		hh, anchor, want string
		forward          bool
	}{
		{"02:30", "2027-03-13T12:00:00Z", "2027-03-21T06:30:00Z", true},
		{"01:30", "2027-11-06T12:00:00Z", "2027-11-07T05:30:00Z", true},
		{"01:30", "2027-11-07T05:31:00Z", "2027-11-14T06:30:00Z", true},
		{"01:30", "2027-11-07T06:31:00Z", "2027-11-07T05:30:00Z", false},
	} {
		p.LocalTime = x.hh
		actual, e := p.weekly(parse(x.anchor), loc, x.forward)
		if e != nil || !actual.Equal(parse(x.want)) {
			t.Fatalf("%+v: %v %v", x, actual, e)
		}
	}
}
func TestPlanRouteRoleDeleteAccountDeleteAndInvalidConfiguration(t *testing.T) {
	dir := t.TempDir()
	dev := strings.Repeat("z", 32)
	env := newHouseholdEnv(t, dir, nil, dev)
	a := registerMember(t, env, "alice", "old pass")
	b := registerMember(t, env, "bob", "other pass")
	page := memberAppToken(t, env, a)
	body := `{"id":"weekly","botId":"abu","content":"weekly","kind":"reminder","frequency":"weekly","weekday":1,"localTime":"11:14","timeZone":"UTC"}`
	for _, v := range []string{dev, page, ""} {
		apiRequest(t, env, "POST", "/api/task-plans", v, body, 401)
		apiRequest(t, env, "GET", "/api/task-events?after=0", v, "", 401)
	}
	for _, bad := range []string{strings.Replace(body, "UTC", "Local", 1), strings.Replace(body, "11:14", "24:00", 1), strings.Replace(body, "weekly\",\"weekday", "daily\",\"weekday", 1), strings.Replace(body, `"weekday":1`, `"weekday":0`, 1)} {
		apiRequest(t, env, "POST", "/api/task-plans", a, bad, 400)
	}
	apiRequest(t, env, "POST", "/api/task-plans", a, strings.Replace(body, "reminder", "ai_task", 1), 503)
	apiRequest(t, env, "POST", "/api/bots", a, `{"id":"red","name":"Red","instructions":"red","avatar":"leaf"}`, 201)
	apiRequest(t, env, "POST", "/api/task-plans", a, strings.Replace(body, "\"abu\"", "\"red\"", 1), 201)
	apiRequest(t, env, "DELETE", "/api/bots/red", a, "", 200)
	apiRequest(t, env, "POST", "/api/bots", a, `{"id":"red","name":"Again","instructions":"new","avatar":"leaf"}`, 201)
	if raw := apiRequest(t, env, "GET", "/api/task-plans?botId=red", a, "", 200); !strings.Contains(raw, `"plans":[]`) {
		t.Fatal(raw)
	}
	apiRequest(t, env, "POST", "/api/task-plans", a, body, 201)
	apiRequest(t, env, "DELETE", "/api/task-plans/weekly?botId=abu", b, "", 404)
	apiRequest(t, env, "POST", deleteAccountPath, a, deleteAlice, 204)
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	env.household.mu.Lock()
	revived := env.household.spaces["alice"] != nil
	env.household.mu.Unlock()
	if revived {
		t.Fatal("deleted account resumed background work")
	}
	apiRequest(t, env, "GET", "/api/task-events?after=0", a, "", 401)
}

func TestPlanAtomicReceiptAndColdStartupDoNotRunGeneratedJob(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	now := base
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }}
	var calls atomic.Int32
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { calls.Add(1); return "should not run", nil })
	env := newHouseholdEnvOpts(t, dir, nil, "", opts)
	token := registerMember(t, env, "alice", "password")
	body := oncePlan("p", "reminder", base.Add(time.Minute))
	apiRequest(t, env, "POST", "/api/task-plans", token, body, 201)
	space := env.household.spaces["alice"].space
	if e := storeJob(space.generated.db, genJob{ID: "gen-wait", BotID: "abu", AppID: "gen-only", Kind: "draft", Name: "queued", Request: "build", Status: "queued"}); e != nil {
		t.Fatal(e)
	}
	if _, e := space.Tasks.Exec(`CREATE TRIGGER reject_advance BEFORE UPDATE ON records WHEN old.kind='plan' BEGIN SELECT RAISE(ABORT,'fixture'); END`); e != nil {
		t.Fatal(e)
	}
	env.cleanup()
	now = base.Add(2 * time.Minute)
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	space = env.household.spaces["alice"].space
	taskSignal(t, space.Tasks.done)
	if rows, _, _ := eventsOf(t, env, token, "0", 10); len(rows) != 0 {
		t.Fatal("partial receipt survived rollback")
	}
	var status string
	if e := space.Tasks.QueryRow("SELECT state FROM records WHERE kind='plan'").Scan(&status); e != nil || status != "active" {
		t.Fatal(status, e)
	}
	if _, e := space.Tasks.Exec("DROP TRIGGER reject_advance"); e != nil {
		t.Fatal(e)
	}
	env.cleanup()
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	if r := waitEvent(t, env, token, "0"); r["status"] != "reminded" {
		t.Fatal(r)
	}
	apiRequest(t, env, "GET", "/api/task-plans?botId=abu&history=true", token, "", 200)
	if calls.Load() != 0 {
		t.Fatal("read-only feed or schedule startup dispatched unrelated generated work")
	}
}

func TestPlanQuotaDoesNotCountHistoryAndHistoryHasStablePages(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), nil, "")
	token := registerMember(t, env, "alice", "password")
	at := time.Now().UTC().Add(24 * time.Hour)
	apiRequest(t, env, "POST", "/api/task-plans", token, oncePlan("live", "reminder", at), 201)
	s := env.household.spaces["alice"].space.Tasks
	e := transaction(s.DB, func(tx *sql.Tx) error {
		for i := 0; i < 110; i++ {
			p := taskPlan{planInput: planInput{ID: fmt.Sprintf("old%d", i), BotID: "abu", Content: "archived", Kind: "reminder", TimeZone: "UTC", Frequency: "once", RunAt: stamp(at)}, Status: "finished", LastAt: stamp(at), LastStatus: "reminded"}
			if e := putRow(tx, "plan", p); e != nil {
				return e
			}
		}
		for i := 0; i < 98; i++ {
			p := taskPlan{planInput: planInput{ID: fmt.Sprintf("paused%d", i), BotID: "abu", Content: "paused", Kind: "reminder", TimeZone: "UTC", Frequency: "once", RunAt: stamp(at)}, Status: "paused"}
			if e := putRow(tx, "plan", p); e != nil {
				return e
			}
		}
		return nil
	})
	if e != nil {
		t.Fatal(e)
	}
	apiRequest(t, env, "POST", "/api/task-plans", token, oncePlan("more", "reminder", at), 201)
	apiRequest(t, env, "POST", "/api/task-plans", token, oncePlan("over", "reminder", at), 409)
	seen := map[string]bool{}
	before := ""
	for _, n := range []int{50, 50, 10} {
		raw := apiRequest(t, env, "GET", "/api/task-plans?botId=abu&history=true"+before, token, "", 200)
		var page struct {
			Plans      []taskPlan
			NextBefore string
		}
		if e := json.Unmarshal([]byte(raw), &page); e != nil || len(page.Plans) != n {
			t.Fatal(e, len(page.Plans))
		}
		for _, p := range page.Plans {
			if seen[p.ID] || p.Status != "finished" {
				t.Fatal(p)
			}
			seen[p.ID] = true
		}
		if (page.NextBefore != "") != (n == 50) {
			t.Fatal(page.NextBefore)
		}
		before = "&before=" + page.NextBefore
	}
}
func TestPlanBrokenOtherAccountDoesNotBlockBoot(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	now := base
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }}
	env := newHouseholdEnvOpts(t, dir, nil, "", opts)
	a := registerMember(t, env, "alice", "password")
	b := registerMember(t, env, "bob", "password")
	for _, tok := range []string{a, b} {
		apiRequest(t, env, "POST", "/api/task-plans", tok, oncePlan("p", "reminder", base.Add(time.Minute)), 201)
	}
	env.cleanup()
	if e := os.Remove(filepath.Join(dir, "household", "bob", "tasks.json.sqlite")); e != nil {
		t.Fatal(e)
	}
	now = base.Add(2 * time.Minute)
	env = newHouseholdEnvOpts(t, dir, nil, "", opts)
	waitEvent(t, env, a, "0")
	apiRequest(t, env, "GET", "/api/task-events?after=0", b, "", 503)
}
func TestPlanRejectsAmbiguousAIConsent(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), householdProvider{}, "")
	token := registerMember(t, env, "alice", "password")
	body := oncePlan("p", "reminder", time.Now().Add(time.Hour))
	for _, bad := range []string{
		strings.Replace(body, `"kind":"reminder"`, `"kind":"reminder","kind":"ai_task"`, 1),
		strings.Replace(body, `"kind"`, `"Kind"`, 1),
		strings.Replace(body, `"runAt"`, `"weekday":null,"runAt"`, 1),
	} {
		apiRequest(t, env, "POST", "/api/task-plans", token, bad, 400)
	}
}

func TestPlanRevocationCancelsQueuedOccurrencesBeforeModelCall(t *testing.T) {
	base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
	var clock atomic.Int64
	clock.Store(base.Unix())
	started := make(chan struct{})
	release := make(chan struct{})
	var calls atomic.Int32
	provider := taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
		if calls.Add(1) == 1 {
			close(started)
		}
		select {
		case <-ctx.Done():
		case <-release:
		}
		return "reply", nil
	})
	env := newHouseholdEnvOpts(t, t.TempDir(), provider, "", auth.Options{Invite: householdTestInvite, Now: func() time.Time { return time.Unix(clock.Load(), 0).UTC() }})
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "POST", "/api/tasks", token, `{"id":"hold","content":"hold worker"}`, 201)
	taskSignal(t, started)
	for _, id := range []string{"pause", "delete"} {
		apiRequest(t, env, "POST", "/api/task-plans", token, `{"id":"`+id+`","botId":"abu","content":"explicit call","kind":"ai_task","frequency":"weekly","weekday":1,"localTime":"09:01","timeZone":"UTC"}`, 201)
	}
	clock.Store(base.Add(2 * time.Minute).Unix())
	api := env.household.spaces["alice"].space.Tasks
	api.notifyPlans()
	deadline := time.Now().Add(3 * time.Second)
	for {
		raw := apiRequest(t, env, "GET", "/api/task-plans?botId=abu", token, "", 200)
		if strings.Count(raw, `"lastStatus":"queued"`) == 2 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("occurrences not queued", raw)
		}
		time.Sleep(5 * time.Millisecond)
	}
	apiRequest(t, env, "PUT", "/api/task-plans/pause?botId=abu", token, `{"paused":true}`, 200)
	apiRequest(t, env, "DELETE", "/api/task-plans/delete?botId=abu", token, "", 204)
	for i := 0; i < 3; i++ {
		api.notifyPlans()
	}
	close(release)
	waitMemberTask(t, env, token, "hold")
	rows, _, _ := eventsOf(t, env, token, "0", 50)
	cancelled := map[string]bool{}
	for _, r := range rows {
		if r["status"] == "cancelled" {
			cancelled[r["planId"].(string)] = true
		}
	}
	if len(rows) != 3 || !cancelled["pause"] || !cancelled["delete"] || calls.Load() != 1 {
		t.Fatal(rows, calls.Load())
	}
}
func TestScheduleColdRecoveryRecordsInterruptedWithoutRetryingModel(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	tok := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "GET", "/api/task-plans?botId=abu", tok, "", 200)
	s := env.household.spaces["alice"].space.Tasks
	now := time.Now().UTC()
	row := storedTask{PlanID: "past", task: task{ID: "original", BotID: "abu", Content: "already dispatched", Status: "running", CreatedAt: now, UpdatedAt: now}}
	if e := putRow(s, "task", row); e != nil {
		t.Fatal(e)
	}
	env.cleanup()
	var calls atomic.Int32
	env = newHouseholdEnv(t, dir, taskProviderFunc(func(context.Context, []model.Message) (string, error) { calls.Add(1); return "wrong", nil }), "")
	event := waitEvent(t, env, tok, "0")
	if event["status"] != "interrupted" || event["taskId"] != "original" || event["planId"] != "past" || calls.Load() != 0 {
		t.Fatal(event, calls.Load())
	}
}

func TestFinishedOncePlanStopsOnlyAnUnstartedOccurrence(t *testing.T) {
	for _, busy := range []bool{true, false} {
		t.Run(fmt.Sprintf("queued=%t", busy), func(t *testing.T) {
			base := time.Date(2027, 3, 1, 9, 0, 0, 0, time.UTC)
			var clock atomic.Int64
			clock.Store(base.Unix())
			started := make(chan struct{}, 2)
			release := make(chan struct{})
			var calls atomic.Int32
			provider := taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
				calls.Add(1)
				started <- struct{}{}
				select {
				case <-ctx.Done():
				case <-release:
				}
				return "done", nil
			})
			env := newHouseholdEnvOpts(t, t.TempDir(), provider, "", auth.Options{Invite: householdTestInvite, Now: func() time.Time { return time.Unix(clock.Load(), 0).UTC() }})
			tok := registerMember(t, env, "alice", "password")
			if busy {
				apiRequest(t, env, "POST", "/api/tasks", tok, `{"id":"gate","content":"hold worker"}`, 201)
				taskSignal(t, started)
			}
			body := oncePlan("once", "ai_task", base.Add(time.Minute))
			apiRequest(t, env, "POST", "/api/task-plans", tok, body, 201)
			clock.Store(base.Add(2 * time.Minute).Unix())
			env.household.spaces["alice"].space.Tasks.notifyPlans()
			if !busy {
				taskSignal(t, started)
			}
			deadline := time.Now().Add(2 * time.Second)
			var p taskPlan
			for p.LastTaskID == "" {
				raw := apiRequest(t, env, "GET", "/api/task-plans?botId=abu&history=true", tok, "", 200)
				var history struct{ Plans []taskPlan }
				if e := json.Unmarshal([]byte(raw), &history); e != nil {
					t.Fatal(e)
				}
				if len(history.Plans) == 1 {
					p = history.Plans[0]
					break
				}
				if time.Now().After(deadline) {
					t.Fatal("one-shot did not advance")
				}
				time.Sleep(5 * time.Millisecond)
			}
			path := "/api/task-plans/once?botId=abu"
			if busy {
				for i := 0; i < 2; i++ {
					raw := apiRequest(t, env, "PUT", path, tok, `{"paused":true}`, 200)
					var result struct{ Plan taskPlan }
					if e := json.Unmarshal([]byte(raw), &result); e != nil || result.Plan.Status != "finished" || result.Plan.LastStatus != "cancelled" || result.Plan.NextAt != "" || result.Plan.LastTaskID != p.LastTaskID {
						t.Fatal(raw)
					}
				}
			} else {
				apiRequest(t, env, "PUT", path, tok, `{"paused":true}`, 409)
			}
			apiRequest(t, env, "PUT", path, tok, `{"paused":false}`, 409)
			close(release)
			if busy {
				waitMemberTask(t, env, tok, "gate")
				if raw := apiRequest(t, env, "GET", "/api/tasks/"+p.LastTaskID, tok, "", 200); !strings.Contains(raw, `"status":"cancelled"`) {
					t.Fatal(raw)
				}
				rows, _, _ := eventsOf(t, env, tok, "0", 50)
				n := 0
				for _, r := range rows {
					if r["taskId"] == p.LastTaskID && r["status"] == "cancelled" {
						n++
					}
				}
				if n != 1 {
					t.Fatal(rows)
				}
			} else {
				waitMemberTask(t, env, tok, p.LastTaskID)
				apiRequest(t, env, "PUT", path, tok, `{"paused":true}`, 409)
			}
			if calls.Load() != 1 {
				t.Fatal("unexpected model calls", calls.Load())
			}
		})
	}
}
