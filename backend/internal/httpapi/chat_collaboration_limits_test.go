package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

type blockingDispatch struct {
	entered chan []model.Message
	release chan struct{}
}

func (b *blockingDispatch) Complete(ctx context.Context, msg []model.Message) (string, error) {
	select {
	case b.entered <- msg:
	case <-ctx.Done():
		return "", ctx.Err()
	}
	// Simulate a provider that returns a late result after cancellation.
	select {
	case <-b.release:
	case <-time.After(5 * time.Second):
		return "", fmt.Errorf("test release timed out")
	}
	return `{"toBotId":"r1","instruction":"late-result"}`, nil
}

func collabFixture(t *testing.T, p model.Completer, ids ...string) (*chatHandler, *Bots, string) {
	t.Helper()
	dir := t.TempDir()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), testToken)
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range ids {
		if w := botCall(bots, "POST", "", testToken, roleBody(id)); w.Code != 201 {
			t.Fatal(w.Body.String())
		}
	}
	path := filepath.Join(dir, "messages.json")
	h, err := NewChatHandlerWithBots(path, testToken, p, bots)
	if err != nil {
		t.Fatal(err)
	}
	ch := h.(*chatHandler)
	t.Cleanup(func() {
		ctx, stop := context.WithTimeout(context.Background(), 5*time.Second)
		defer stop()
		if err := ch.shutdown(ctx); err != nil {
			t.Error(err)
		}
	})
	return ch, bots, path
}
func enter(t *testing.T, p *blockingDispatch) {
	t.Helper()
	select {
	case <-p.entered:
	case <-time.After(2 * time.Second):
		t.Fatal("worker did not enter")
	}
}
func waitWorkers(t *testing.T, s *chatStore) {
	t.Helper()
	done := make(chan struct{})
	go func() { s.workersDone.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("worker still active")
	}
}

func TestCollaborationCancellationRevocationRestartAndLateProvider(t *testing.T) {
	for _, mode := range []string{"cancel", "revoke"} {
		t.Run(mode, func(t *testing.T) {
			p := &blockingDispatch{make(chan []model.Message, 4), make(chan struct{})}
			h, bots, path := collabFixture(t, p, "r1")
			extCall(t, h, "PUT", "collaboration", enableDefault, 200)
			body := runBody("once", "single intended task", 1)
			extCall(t, h, "POST", "collaboration/runs", body, 201)
			enter(t, p)
			extCall(t, h, "POST", "collaboration/runs", body, 200)
			extCall(t, h, "POST", "collaboration/runs", runBody("two", "new task", 1), 409)
			if status, code := bots.remove("r1"); status != 409 || code != "bot_busy" {
				t.Fatal(status, code)
			}
			// A crash image gets its own directory; no second live writer opens the source files.
			snapshot, err := os.ReadFile(path + ".sqlite")
			if err != nil {
				t.Fatal(err)
			}
			crashPath := filepath.Join(t.TempDir(), "chat.json")
			if err = os.WriteFile(crashPath+".sqlite", snapshot, 0600); err != nil {
				t.Fatal(err)
			}
			crash, err := NewChatHandlerWithBots(crashPath, testToken, p, bots)
			if err != nil {
				t.Fatal(err)
			}
			if got := extCall(t, crash, "POST", "collaboration/runs", body, 200); !strings.Contains(got, `"status":"interrupted"`) {
				t.Fatal(got)
			}
			select {
			case <-p.entered:
				t.Fatal("recovery relaunched a worker")
			default:
			}
			switch mode {
			case "revoke":
				extCall(t, h, "PUT", "collaboration", `{"botId":"abu","sessionId":"default","revision":1,"enabled":false}`, 200)
				extCall(t, h, "POST", "collaboration/runs", runBody("stale", "new task", 1), 403)
				extCall(t, h, "PUT", "collaboration", `{"botId":"abu","sessionId":"default","revision":2,"enabled":true}`, 200)
				extCall(t, h, "POST", "collaboration/runs", runBody("stale", "new task", 1), 409)
			default:
				extCall(t, h, "POST", "collaboration/runs/once/cancel", `{"botId":"abu","sessionId":"default"}`, 200)
			}
			close(p.release)
			waitWorkers(t, h.store)
			got := extCall(t, h, "POST", "collaboration/runs", body, 200)
			if !strings.Contains(got, `"status":"cancelled"`) || strings.Contains(got, "late-result") {
				t.Fatal(got)
			}
			select {
			case <-p.entered:
				t.Fatal("extra call after stop")
			default:
			}
		})
	}
}

func TestCollaborationRejectsBadModelOrdersAndBoundsCallCount(t *testing.T) {
	dispatch := func(id string) string { return fmt.Sprintf(`{"toBotId":%q,"instruction":"go"}`, id) }
	for _, tc := range []struct {
		name    string
		replies []string
		code    string
	}{
		{"cycle", []string{dispatch("r1"), dispatch("abu")}, "dispatch_cycle"},
		{"hop limit", []string{dispatch("r1"), dispatch("r2"), dispatch("r3"), dispatch("r4")}, "hop_limit"},
		{"nonexistent", []string{dispatch("outside-account")}, "invalid_recipient"},
		{"not delegated", []string{`{"result":"avoid delegation"}`}, "dispatch_required"},
		{"unknown action", []string{`{"toBotId":"r1","instruction":"a","action":"external"}`}, "invalid_model_output"},
		{"mixed", []string{`{"result":"done","toBotId":"r1","instruction":"a"}`}, "invalid_model_output"},
		{"duplicate", []string{`{"toBotId":"r1","toBotId":"r2","instruction":"a"}`}, "invalid_model_output"},
		{"trailing", []string{dispatch("r1") + "{}"}, "invalid_model_output"},
		{"oversize", []string{dispatch("r1"), fmt.Sprintf(`{"result":%q}`, strings.Repeat("词", 1601))}, "invalid_model_output"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := &sequenceProvider{replies: tc.replies}
			h, _, _ := collabFixture(t, p, "r1", "r2", "r3", "r4")
			extCall(t, h, "PUT", "collaboration", enableDefault, 200)
			body := runBody("one", "task", 1)
			extCall(t, h, "POST", "collaboration/runs", body, 201)
			waitWorkers(t, h.store)
			got := extCall(t, h, "POST", "collaboration/runs", body, 200)
			var r CollaborationRun
			if json.Unmarshal([]byte(got), &r) != nil || r.Status != "failed" || r.Error != tc.code || r.Result != "" {
				t.Fatal(got)
			}
			if calls, _ := p.stats(); calls != len(tc.replies) {
				t.Fatal("additional calls", calls)
			}
		})
	}
}

func TestCollaborationAccountWorkerAndSessionRecordCaps(t *testing.T) {
	p := &blockingDispatch{make(chan []model.Message, 4), make(chan struct{})}
	h, _, _ := collabFixture(t, p, "r1")
	for i, session := range []string{"first", "second", "third"} {
		extCall(t, h, "POST", "sessions", fmt.Sprintf(`{"id":%q}`, session), 201)
		extCall(t, h, "PUT", "collaboration", strings.Replace(enableDefault, "default", session, 1), 200)
		body := strings.Replace(runBody("id", "work", 1), "default", session, 1)
		if i == 2 {
			extCall(t, h, "POST", "collaboration/runs", body, 409)
			continue
		}
		extCall(t, h, "POST", "collaboration/runs", body, 201)
		enter(t, p)
		extCall(t, h, "POST", "collaboration/runs/id/cancel", fmt.Sprintf(`{"botId":"abu","sessionId":%q}`, session), 200)
		// A cancelled worker still occupies its physical concurrency slot until it actually exits.
		extCall(t, h, "DELETE", "sessions/"+session, "", 409)
	}
	close(p.release)
	waitWorkers(t, h.store)
	extCall(t, h, "DELETE", "sessions/first", "", 200)
	extCall(t, h, "POST", "sessions", `{"id":"first"}`, 201)
	got := extCall(t, h, "GET", "collaboration?sessionId=first", "", 200)
	if !strings.Contains(got, `"runs":[]`) || !strings.Contains(got, `"enabled":false`) {
		t.Fatal(got)
	}
	h2, _, _ := collabFixture(t, &sequenceProvider{replies: []string{"invalid"}}, "r1")
	extCall(t, h2, "PUT", "collaboration", enableDefault, 200)
	for i := 0; i <= maxAccountRuns; i++ {
		extCall(t, h2, "POST", "collaboration/runs", runBody(fmt.Sprint(i), "q", 1), 201)
		waitWorkers(t, h2.store)
	}
	extCall(t, h2, "POST", "collaboration/runs", runBody("over", "q", 1), 201)
	waitWorkers(t, h2.store)
	// A delayed replay is still idempotent even outside the newest page.
	extCall(t, h2, "POST", "collaboration/runs", runBody("0", "q", 1), 200)
	var page struct{ Runs []CollaborationRun }
	get := func(path string) {
		t.Helper()
		if e := json.Unmarshal([]byte(extCall(t, h2, "GET", path, "", 200)), &page); e != nil {
			t.Fatal(e)
		}
	}
	get("collaboration")
	if len(page.Runs) != 32 || page.Runs[31].ID != "over" {
		t.Fatal("bad recent page")
	}
	get("collaboration?before=1")
	if len(page.Runs) != 1 || page.Runs[0].ID != "0" {
		t.Fatal("bad earliest page")
	}
}

func TestMemoryStorageFaultLimitsAndRoleRecreation(t *testing.T) {
	h, bots, _ := collabFixture(t, nil, "owned")
	create := func(id string, status int) {
		extCall(t, h, "POST", "memories", fmt.Sprintf(`{"id":%q,"botId":"owned","text":"keep this"}`, id), status)
	}
	for i := 0; i < 64; i++ {
		create(fmt.Sprint(i), 201)
	}
	create("over", 409)
	extCall(t, h, "PUT", "memories/1", `{"botId":"owned","text":"shared note","shared":true,"revision":1}`, 200)
	queryOnly(t, h.store.rowStore, true)
	extCall(t, h, "DELETE", "memories/1", `{"botId":"owned","revision":2}`, 503)
	extCall(t, h, "POST", "messages", `{"id":"m","botId":"abu","content":"记住：不应保存"}`, 500)
	if got := extCall(t, h, "GET", "memories", "", 200); strings.Contains(got, "不应保存") {
		t.Fatal(got)
	}
	if got := extCall(t, h, "GET", "memories?botId=owned", "", 200); !strings.Contains(got, "shared note") {
		t.Fatal(got)
	}
	queryOnly(t, h.store.rowStore, false)
	if status, code := bots.remove("owned"); code != "" {
		t.Fatal(status, code)
	}
	if w := botCall(bots, "POST", "", testToken, roleBody("owned")); w.Code != 201 {
		t.Fatal(w.Body.String())
	}
	if got := extCall(t, h, "GET", "memories?botId=owned", "", 200); !strings.Contains(got, `"memories":[]`) {
		t.Fatal(got)
	}
}

func TestCorruptMemoryGrantDoesNotOpenOrRewriteStore(t *testing.T) {
	h, _, path := collabFixture(t, nil)
	extCall(t, h, "POST", "memories", `{"id":"x","botId":"abu","text":"one"}`, 201)
	x, e := readRows[savedMemory](h.store, "kind='memory'")
	if e != nil {
		t.Fatal(e)
	}
	b, err := json.Marshal(chatSnapshot{Version: 2, Sessions: []Session{}, Messages: []Message{}, Extras: &chatExtras{Memories: x}})
	if err != nil {
		t.Fatal(err)
	}
	path = filepath.Join(t.TempDir(), "legacy.json")
	for _, change := range []string{`"shared":true,"shared":false`, `"shared":null`, `"share":true`, `"shared":"false"`} {
		raw := strings.Replace(string(b), `"shared":false`, change, 1)
		if err := os.WriteFile(path, []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := NewChatHandler(path, testToken); err == nil {
			t.Fatal("corrupt grant accepted", change)
		}
		after, err := os.ReadFile(path)
		if err != nil || string(after) != raw {
			t.Fatal("corrupt snapshot rewritten")
		}
	}
}

func TestFailedCancelStopsDispatchUntilHealthyRestart(t *testing.T) {
	p := &blockingDispatch{make(chan []model.Message, 4), make(chan struct{})}
	h, _, _ := collabFixture(t, p, "r1")
	extCall(t, h, "PUT", "collaboration", enableDefault, 200)
	extCall(t, h, "POST", "collaboration/runs", runBody("id", "work", 1), 201)
	enter(t, p)
	queryOnly(t, h.store.rowStore, true)
	extCall(t, h, "POST", "collaboration/runs/id/cancel", `{"botId":"abu","sessionId":"default"}`, 503)
	queryOnly(t, h.store.rowStore, false)
	close(p.release)
	waitWorkers(t, h.store)
	select {
	case <-p.entered:
		t.Fatal("additional dispatch after cancel failed to persist")
	default:
	}
	extCall(t, h, "GET", "collaboration", "", 503)
}

func TestCollaborationProcessCapacityAcrossSpaces(t *testing.T) {
	p := &blockingDispatch{make(chan []model.Message, 16), make(chan struct{})}
	defer close(p.release)
	for i := 0; i < 9; i++ {
		h, _, _ := collabFixture(t, p, "r1")
		extCall(t, h, "PUT", "collaboration", enableDefault, 200)
		want := 201
		if i == 8 {
			want = 409
		}
		extCall(t, h, "POST", "collaboration/runs", runBody("same", "work", 1), want)
		if want == 201 {
			enter(t, p)
		}
	}
}

type deadlineDispatch struct{ budget chan time.Duration }

func (d deadlineDispatch) Complete(ctx context.Context, _ []model.Message) (string, error) {
	end, _ := ctx.Deadline()
	d.budget <- time.Until(end)
	return "", context.DeadlineExceeded
}
func TestDispatchTimeBudgetEndsWithoutRetry(t *testing.T) {
	p := deadlineDispatch{make(chan time.Duration, 2)}
	h, _, _ := collabFixture(t, p, "r1")
	extCall(t, h, "PUT", "collaboration", enableDefault, 200)
	body := runBody("slow", "work", 1)
	extCall(t, h, "POST", "collaboration/runs", body, 201)
	waitWorkers(t, h.store)
	got := extCall(t, h, "POST", "collaboration/runs", body, 200)
	if !strings.Contains(got, `"error":"time_limit"`) {
		t.Fatal(got)
	}
	if budget := <-p.budget; budget <= 0 || budget > 45*time.Second {
		t.Fatal("unbounded model call", budget)
	}
	select {
	case <-p.budget:
		t.Fatal("retry on timeout")
	default:
	}
}
