package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

const autoStatePath = "/api/chat/memory-settings"
const autoPreference = "我更喜欢简洁的回复。"
const autoListPath = "/api/chat/memories?botId=abu"

type autoModelRequest struct {
	Messages  []model.Message
	Stream    bool
	MaxTokens int `json:"max_tokens"`
}

type autoMemoryModel struct {
	mu      sync.Mutex
	calls   []autoModelRequest
	extract func(http.ResponseWriter, *http.Request, autoModelRequest) (string, bool)
}

func (p *autoMemoryModel) open(t *testing.T) model.Completer {
	t.Helper()
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req autoModelRequest
		if json.NewDecoder(r.Body).Decode(&req) != nil || len(req.Messages) == 0 {
			w.WriteHeader(400)
			return
		}
		p.mu.Lock()
		p.calls = append(p.calls, req)
		p.mu.Unlock()
		text := "记住：不信任的助手内容"
		if req.MaxTokens != 0 {
			if p.extract == nil {
				text = fmt.Sprintf(`{"text":%q}`, req.Messages[len(req.Messages)-1].Content)
			} else {
				var ok bool
				text, ok = p.extract(w, r, req)
				if !ok {
					return
				}
			}
		}
		if req.Stream {
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":{\"content\":%q},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", text)
			return
		}
		writeJSON(w, 200, map[string]any{"choices": []any{map[string]any{"message": model.Message{Role: "assistant", Content: text}, "finish_reason": "stop"}}})
	}))
	t.Cleanup(s.Close)
	provider, err := model.NewOpenAI(model.Config{BaseURL: s.URL + "/v1", Model: "stub", APIKey: "local-test-only"})
	if err != nil {
		t.Fatal(err)
	}
	return provider
}

func (p *autoMemoryModel) extraCalls() []autoModelRequest {
	p.mu.Lock()
	defer p.mu.Unlock()
	var result []autoModelRequest
	for _, req := range p.calls {
		if req.MaxTokens != 0 {
			result = append(result, req)
		}
	}
	return result
}

func autoToggle(t *testing.T, env *householdEnv, token, bot string, enabled bool, rev int, status int) string {
	t.Helper()
	return apiRequest(t, env, "PUT", autoStatePath, token, fmt.Sprintf(`{"botId":%q,"enabled":%t,"revision":%d}`, bot, enabled, rev), status)
}

func autoSend(t *testing.T, env *householdEnv, token, bot, id, text string, status int) {
	t.Helper()
	apiRequest(t, env, "POST", "/api/chat/messages", token, fmt.Sprintf(`{"botId":%q,"id":%q,"content":%q}`, bot, id, text), status)
}

func autoReply(t *testing.T, env *householdEnv, token, bot, id, flags string, status int) string {
	t.Helper()
	return apiRequest(t, env, "POST", "/api/chat/replies", token, fmt.Sprintf(`{"botId":%q,"messageId":%q%s}`, bot, id, flags), status)
}

func autoWait(t *testing.T, pred func() bool) {
	t.Helper()
	until := time.Now().Add(3 * time.Second)
	for time.Now().Before(until) {
		if pred() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("timed out waiting for automatic memory")
}

func TestAutoMemoryHTTPDefaultScopeAndDelete(t *testing.T) {
	p := &autoMemoryModel{}
	dir := t.TempDir()
	provider := p.open(t)
	env := newHouseholdEnv(t, dir, provider, "")
	alice := registerMember(t, env, "alice", "old pass")
	bob := registerMember(t, env, "bob", "other pass")
	got := apiRequest(t, env, "GET", autoStatePath+"?botId=abu", alice, "", 200)
	if got != "{\"botId\":\"abu\",\"enabled\":false,\"revision\":0,\"atCapacity\":false}\n" {
		t.Fatal(got)
	}

	autoSend(t, env, alice, "abu", "before", autoPreference, 201)
	autoReply(t, env, alice, "abu", "before", "", 200)
	autoSend(t, env, alice, "abu", "unanswered", "我更喜欢深色主题。", 201)
	autoToggle(t, env, alice, "abu", true, 0, 200)
	autoReply(t, env, alice, "abu", "unanswered", "", 200)
	if len(p.extraCalls()) != 0 {
		t.Fatal("disabled or historical turn was extracted")
	}
	autoToggle(t, env, alice, "abu", false, 0, 409)
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"writer","name":"写手","instructions":"private role prompt","avatar":"leaf"}`, 201)
	autoSend(t, env, alice, "writer", "same", autoPreference, 201)
	autoReply(t, env, alice, "writer", "same", "", 200)
	autoSend(t, env, bob, "abu", "same", autoPreference, 201)
	autoReply(t, env, bob, "abu", "same", "", 200)
	autoSend(t, env, alice, "abu", "manual", "记住：只手工记住这一句", 201)
	autoReply(t, env, alice, "abu", "manual", "", 200)
	autoSend(t, env, alice, "abu", "sensitive", "我更喜欢简洁的回复。我的密码是 test-secret", 201)
	autoReply(t, env, alice, "abu", "sensitive", "", 200)
	autoSend(t, env, alice, "abu", "same", autoPreference, 201)
	raw := apiRequest(t, env, "POST", "/api/chat/replies/stream", alice, `{"botId":"abu","messageId":"same","runId":"first"}`, 200)
	if !strings.Contains(raw, "event: done") {
		t.Fatal(raw)
	}
	var mem struct {
		Memories []struct {
			ID, Text, Source string
			Revision         int
			Shared           bool
		}
	}
	autoWait(t, func() bool {
		raw = apiRequest(t, env, "GET", autoListPath, alice, "", 200)
		if err := json.Unmarshal([]byte(raw), &mem); err != nil {
			t.Fatal(err)
		}
		return len(mem.Memories) == 2
	})
	var id string
	for _, m := range mem.Memories {
		if m.Source == "automatic" {
			if m.Text != autoPreference || m.Shared || m.Revision != 1 {
				t.Fatal(m)
			}
			id = m.ID
		}
	}
	if id == "" {
		t.Fatal(raw)
	}
	requests := p.extraCalls()
	if len(requests) != 1 || requests[0].Stream || requests[0].MaxTokens > 128 ||
		len(requests[0].Messages) != 2 || requests[0].Messages[0].Role != "system" ||
		requests[0].Messages[1] != (model.Message{Role: "user", Content: autoPreference}) {
		t.Fatal(requests)
	}
	for _, item := range []struct{ token, bot string }{{alice, "writer"}, {bob, "abu"}} {
		if raw := apiRequest(t, env, "GET", "/api/chat/memories?botId="+item.bot, item.token, "", 200); raw != "{\"memories\":[]}\n" {
			t.Fatal(raw)
		}
	}
	for _, account := range []struct{ token, bot string }{{alice, "writer"}, {bob, "abu"}} {
		autoSend(t, env, account.token, account.bot, "context-check", "当前普通问答", 201)
		autoReply(t, env, account.token, account.bot, "context-check", "", 200)
		p.mu.Lock()
		modelContext, _ := json.Marshal(p.calls[len(p.calls)-1].Messages)
		p.mu.Unlock()
		if strings.Contains(string(modelContext), "savedMemory") {
			t.Fatal("automatic memory leaked into another scope", string(modelContext))
		}
	}
	edited := apiRequest(t, env, "PUT", "/api/chat/memories/"+id, alice, `{"botId":"abu","revision":1,"text":"我喜欢简洁的回复。","shared":false}`, 200)
	if !strings.Contains(edited, `"source":"automatic"`) || !strings.Contains(edited, `"revision":2`) {
		t.Fatal(edited)
	}
	apiRequest(t, env, "DELETE", "/api/chat/memories/"+id, alice, `{"botId":"abu","revision":2}`, 200)
	autoSend(t, env, alice, "abu", "same", autoPreference, 200)
	autoReply(t, env, alice, "abu", "same", "", 200)
	autoReply(t, env, alice, "abu", "same", `,"regenerate":true`, 200)
	env.cleanup()
	env = newHouseholdEnv(t, dir, provider, "")
	got = apiRequest(t, env, "GET", autoStatePath+"?botId=abu", alice, "", 200)
	if !strings.Contains(got, `"enabled":true,"revision":1`) {
		t.Fatal(got)
	}
	apiRequest(t, env, "DELETE", "/api/chat/messages/same?botId=abu", alice, "", 200)
	autoSend(t, env, alice, "abu", "same", autoPreference, 201)
	autoReply(t, env, alice, "abu", "same", "", 200)
	env.cleanup()
	if len(p.extraCalls()) != 1 {
		t.Fatal("receipt failed after deletion or restart", p.extraCalls())
	}
}

type controlledMemoryCall struct {
	ctx        context.Context
	returnText chan string
}

type controlledMemoryModel struct {
	started  chan controlledMemoryCall
	failNext atomic.Bool
}

func (p *controlledMemoryModel) Complete(context.Context, []model.Message) (string, error) {
	if p.failNext.Swap(false) {
		return "", errors.New("ordinary provider failure")
	}
	return "stored ordinary reply", nil
}

func (p *controlledMemoryModel) CompleteLimited(ctx context.Context, _ []model.Message, _ int) (string, error) {
	call := controlledMemoryCall{ctx, make(chan string, 1)}
	p.started <- call
	// Simulate an upstream that returns a successful result even after cancellation.
	select {
	case text := <-call.returnText:
		return text, nil
	case <-time.After(2 * time.Second):
		return "", errors.New("stub deadline")
	}
}

func (p *controlledMemoryModel) next(t *testing.T) controlledMemoryCall {
	t.Helper()
	select {
	case call := <-p.started:
		return call
	case <-time.After(2 * time.Second):
		t.Fatal("no extraction started")
		return controlledMemoryCall{}
	}
}

func (p *controlledMemoryModel) none(t *testing.T) {
	t.Helper()
	select {
	case <-p.started:
		t.Fatal("unexpected extraction")
	default:
	}
}

func (c controlledMemoryCall) mustCancel(t *testing.T) {
	t.Helper()
	select {
	case <-c.ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("in-flight extraction was not cancelled")
	}
}

func autoStore(t *testing.T, env *householdEnv, account string) *chatStore {
	t.Helper()
	env.household.mu.Lock()
	defer env.household.mu.Unlock()
	entry := env.household.spaces[account]
	if entry == nil || entry.space == nil {
		t.Fatal("account space not open")
	}
	return entry.space.chat.store
}

func autoIdle(t *testing.T, s *chatStore) {
	t.Helper()
	autoWait(t, func() bool {
		s.mu.Lock()
		defer s.mu.Unlock()
		return s.autoWork == nil
	})
}

func TestAutoMemoryHTTPLateResultFences(t *testing.T) {
	for _, kind := range []string{"disable_reenable", "edit", "delete_message", "cancel", "regenerate", "delete_role", "delete_account"} {
		t.Run(kind, func(t *testing.T) {
			p := &controlledMemoryModel{started: make(chan controlledMemoryCall, 8)}
			env := newHouseholdEnv(t, t.TempDir(), p, "")
			token := registerMember(t, env, "alice", "old pass")
			bot := "abu"
			if kind == "delete_role" {
				bot = "writer"
				apiRequest(t, env, "POST", "/api/bots", token, roleBody(bot), 201)
			}
			autoToggle(t, env, token, bot, true, 0, 200)
			s := autoStore(t, env, "alice")
			autoSend(t, env, token, bot, "fresh", autoPreference, 201)
			raw := autoReply(t, env, token, bot, "fresh", `,"runId":"first"`, 200)
			if !strings.Contains(raw, "stored ordinary reply") {
				t.Fatal(raw)
			}
			call := p.next(t)
			switch kind {
			case "disable_reenable":
				autoToggle(t, env, token, bot, false, 1, 200)
				autoToggle(t, env, token, bot, true, 2, 200)
			case "edit":
				apiRequest(t, env, "PUT", "/api/chat/messages/fresh", token, fmt.Sprintf(`{"botId":%q,"content":%q}`, bot, autoPreference), 200)
				autoReply(t, env, token, bot, "fresh", "", 200)
			case "delete_message":
				apiRequest(t, env, "DELETE", "/api/chat/messages/fresh?botId="+bot, token, "", 200)
				autoSend(t, env, token, bot, "fresh", autoPreference, 201)
				autoReply(t, env, token, bot, "fresh", "", 200)
			case "cancel":
				apiRequest(t, env, "POST", "/api/chat/replies/cancel", token, `{"botId":"abu","messageId":"fresh","runId":"old"}`, 200)
				if call.ctx.Err() != nil {
					t.Fatal("an obsolete run cancelled the new extraction")
				}
				apiRequest(t, env, "POST", "/api/chat/replies/cancel", token, `{"botId":"abu","messageId":"fresh","runId":"first"}`, 200)
			case "regenerate":
				autoReply(t, env, token, bot, "fresh", `,"regenerate":true`, 200)
			case "delete_role":
				apiRequest(t, env, "DELETE", "/api/bots/writer", token, "", 200)
				apiRequest(t, env, "POST", "/api/bots", token, roleBody(bot), 201)
				raw := apiRequest(t, env, "GET", autoStatePath+"?botId=writer", token, "", 200)
				if !strings.Contains(raw, `"enabled":false,"revision":0`) {
					t.Fatal(raw)
				}
			case "delete_account":
				type result struct {
					status int
					text   string
					err    error
				}
				deleted := make(chan result, 1)
				go func() {
					status, text, err := householdCall(env.server.Client(), env.server.URL, "POST", deleteAccountPath, token, deleteAlice)
					deleted <- result{status, text, err}
				}()
				call.mustCancel(t)
				call.returnText <- fmt.Sprintf(`{"text":%q}`, autoPreference)
				select {
				case got := <-deleted:
					if got.status != 204 || got.err != nil {
						t.Fatal(got)
					}
				case <-time.After(3 * time.Second):
					t.Fatal("account deletion did not finish")
				}
				if _, err := os.Stat(filepath.Join(env.dir, "household", "alice")); !errors.Is(err, os.ErrNotExist) {
					t.Fatal("deleted account still has a data directory", err)
				}
				apiRequest(t, env, "GET", autoListPath, token, "", 401)
				return
			}
			call.mustCancel(t)
			call.returnText <- fmt.Sprintf(`{"text":%q}`, autoPreference)
			autoIdle(t, s)
			if got := apiRequest(t, env, "GET", "/api/chat/memories?botId="+bot, token, "", 200); got != "{\"memories\":[]}\n" {
				t.Fatal(got)
			}
			p.none(t)
			if kind == "disable_reenable" {
				autoSend(t, env, token, bot, "new", autoPreference, 201)
				autoReply(t, env, token, bot, "new", "", 200)
				p.next(t).returnText <- fmt.Sprintf(`{"text":%q}`, autoPreference)
				autoIdle(t, s)
				autoToggle(t, env, token, bot, false, 3, 200)
				if got := apiRequest(t, env, "GET", autoListPath, token, "", 200); !strings.Contains(got, `"source":"automatic"`) {
					t.Fatal(got)
				}
			}
		})
	}
}

func TestAutoMemoryHTTPModelOrStorageFailureDoesNotRetry(t *testing.T) {
	p := &controlledMemoryModel{started: make(chan controlledMemoryCall, 8)}
	env := newHouseholdEnv(t, t.TempDir(), p, "")
	token := registerMember(t, env, "alice", "old pass")
	autoToggle(t, env, token, "abu", true, 0, 200)
	s := autoStore(t, env, "alice")
	autoSend(t, env, token, "abu", "failed", autoPreference, 201)
	p.failNext.Store(true)
	autoReply(t, env, token, "abu", "failed", "", 502)
	autoReply(t, env, token, "abu", "failed", `,"retry":true`, 200)
	autoIdle(t, s)
	p.none(t)

	for i, result := range []string{
		`{"text":""}`,
		`{"text":"my private wallet is xyz"}`,
		`{"text":"","text":"我更喜欢简洁的回复。"}`,
		`{"text":"我更喜欢简洁的回复。","shared":true}`,
		`{"text":"我更喜欢简洁的回复。"}{}`,
	} {
		id := fmt.Sprintf("reject%d", i)
		autoSend(t, env, token, "abu", id, autoPreference, 201)
		autoReply(t, env, token, "abu", id, "", 200)
		p.next(t).returnText <- result
		autoIdle(t, s)
	}
	if _, err := s.Exec(`CREATE TEMP TRIGGER deny_automatic_test BEFORE INSERT ON records
		WHEN NEW.kind='memory' AND json_extract(NEW.data,'$.source')='automatic'
		BEGIN SELECT RAISE(ABORT, 'test memory failure'); END`); err != nil {
		t.Fatal(err)
	}
	autoSend(t, env, token, "abu", "storage", autoPreference, 201)
	autoReply(t, env, token, "abu", "storage", "", 200)
	p.next(t).returnText <- fmt.Sprintf(`{"text":%q}`, autoPreference)
	autoIdle(t, s)
	p.none(t)
	if got := apiRequest(t, env, "GET", autoListPath, token, "", 200); got != "{\"memories\":[]}\n" {
		t.Fatal(got)
	}
	if got := apiRequest(t, env, "GET", "/api/chat/messages?botId=abu", token, "", 200); !strings.Contains(got, `"replyStatus":"completed"`) {
		t.Fatal(got)
	}
}

func TestAutoMemoryHTTPCapacityStopsAdditionalModelCalls(t *testing.T) {
	p := &autoMemoryModel{}
	env := newHouseholdEnv(t, t.TempDir(), p.open(t), "")
	token := registerMember(t, env, "alice", "old pass")
	autoToggle(t, env, token, "abu", true, 0, 200)
	for i := range 64 {
		apiRequest(t, env, "POST", "/api/chat/memories", token, fmt.Sprintf(`{"botId":"abu","id":"m%d","text":"manual %d"}`, i, i), 201)
	}
	if got := apiRequest(t, env, "GET", autoStatePath+"?botId=abu", token, "", 200); !strings.Contains(got, `"atCapacity":true`) {
		t.Fatal(got)
	}
	autoSend(t, env, token, "abu", "full", autoPreference, 201)
	autoReply(t, env, token, "abu", "full", "", 200)
	autoIdle(t, autoStore(t, env, "alice"))
	if len(p.extraCalls()) != 0 {
		t.Fatal("called model at capacity")
	}
	apiRequest(t, env, "DELETE", "/api/chat/memories/m0", token, `{"botId":"abu","revision":1}`, 200)
	if got := apiRequest(t, env, "GET", autoStatePath+"?botId=abu", token, "", 200); !strings.Contains(got, `"atCapacity":false`) {
		t.Fatal(got)
	}
	autoSend(t, env, token, "abu", "space", autoPreference, 201)
	autoReply(t, env, token, "abu", "space", "", 200)
	autoIdle(t, autoStore(t, env, "alice"))
	if len(p.extraCalls()) != 1 {
		t.Fatal("did not try a new turn after space was freed")
	}
}

type gatedOrdinaryMemoryModel struct {
	controlledMemoryModel
	ordinaryStarted chan struct{}
	ordinaryRelease chan struct{}
}

func (p *gatedOrdinaryMemoryModel) Complete(context.Context, []model.Message) (string, error) {
	close(p.ordinaryStarted)
	select {
	case <-p.ordinaryRelease:
		return "ordinary reply was generated", nil
	case <-time.After(2 * time.Second):
		return "", errors.New("stub deadline")
	}
}

func TestAutoMemoryHTTPInitialReplyLosesEligibilityWhenCancelledOrGrantRotates(t *testing.T) {
	for _, kind := range []string{"cancel", "grant_rotates"} {
		t.Run(kind, func(t *testing.T) {
			p := &gatedOrdinaryMemoryModel{controlledMemoryModel: controlledMemoryModel{started: make(chan controlledMemoryCall, 2)},
				ordinaryStarted: make(chan struct{}), ordinaryRelease: make(chan struct{})}
			env := newHouseholdEnv(t, t.TempDir(), p, "")
			token := registerMember(t, env, "alice", "old pass")
			autoToggle(t, env, token, "abu", true, 0, 200)
			autoSend(t, env, token, "abu", "pending", autoPreference, 201)
			type result struct {
				status int
				text   string
				err    error
			}
			reply := make(chan result, 1)
			go func() {
				status, text, err := householdCall(env.server.Client(), env.server.URL, "POST", "/api/chat/replies", token,
					`{"botId":"abu","messageId":"pending","runId":"first"}`)
				reply <- result{status, text, err}
			}()
			select {
			case <-p.ordinaryStarted:
			case <-time.After(time.Second):
				t.Fatal("ordinary reply did not reach provider")
			}
			want := "completed"
			if kind == "cancel" {
				apiRequest(t, env, "POST", "/api/chat/replies/cancel", token, `{"botId":"abu","messageId":"pending","runId":"first"}`, 200)
				want = "interrupted"
			} else {
				autoToggle(t, env, token, "abu", false, 1, 200)
				autoToggle(t, env, token, "abu", true, 2, 200)
			}
			close(p.ordinaryRelease)
			select {
			case got := <-reply:
				if got.status != 200 || got.err != nil || !strings.Contains(got.text, `"replyStatus":"`+want+`"`) {
					t.Fatal(got)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("ordinary reply did not finish")
			}
			autoIdle(t, autoStore(t, env, "alice"))
			p.none(t)
		})
	}
}
