package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// Real OpenAI adapter over loopback. Responses select targets from the current directed task,
// not from call number. Capture the provider-side wire input (including actual stream mode).
type collabProbe struct {
	mu       sync.Mutex
	requests []struct {
		messages  []model.Message
		stream    bool
		maxTokens int
	}
}

func (p *collabProbe) provider(t *testing.T) *model.OpenAI {
	t.Helper()
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Messages  []model.Message
			Stream    bool
			MaxTokens int `json:"max_tokens"`
		}
		if json.NewDecoder(r.Body).Decode(&req) != nil || len(req.Messages) == 0 {
			http.Error(w, "bad model request", 400)
			return
		}
		p.mu.Lock()
		p.requests = append(p.requests, struct {
			messages  []model.Message
			stream    bool
			maxTokens int
		}{req.Messages, req.Stream, req.MaxTokens})
		p.mu.Unlock()
		result := "记住：助手不是授权"
		switch req.Messages[len(req.Messages)-1].Content {
		case "先写再校":
			result = `{"toBotId":"writer","instruction":"写短句"}`
		case "写短句":
			result = `{"toBotId":"editor","instruction":"核对短句：你好"}`
		case "核对短句：你好":
			result = `{"result":"短句通过"}`
		case "先校再写":
			result = `{"toBotId":"editor","instruction":"列规范"}`
		case "列规范":
			result = `{"toBotId":"writer","instruction":"按规范写一句"}`
		case "按规范写一句":
			result = `{"result":"春天来了"}`
		}
		if req.Stream {
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":{\"content\":%q},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", result)
			return
		}
		writeJSON(w, 200, map[string]any{"choices": []any{map[string]any{"message": model.Message{Role: "assistant", Content: result}, "finish_reason": "stop"}}})
	}))
	t.Cleanup(upstream.Close)
	pvd, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL + "/v1", Model: "controlled", APIKey: "local-test-only"})
	if err != nil {
		t.Fatal(err)
	}
	return pvd
}
func (p *collabProbe) count() int { p.mu.Lock(); defer p.mu.Unlock(); return len(p.requests) }
func (p *collabProbe) checkInput(t *testing.T, n int, want, deny []string, stream, dispatch bool) {
	t.Helper()
	p.mu.Lock()
	defer p.mu.Unlock()
	if n >= len(p.requests) {
		t.Fatal("missing provider call", n)
	}
	req := p.requests[n]
	wire, _ := json.Marshal(req.messages)
	for _, s := range want {
		if !strings.Contains(string(wire), s) {
			t.Errorf("call %d lacks %q", n, s)
		}
	}
	for _, s := range deny {
		if strings.Contains(string(wire), s) {
			t.Errorf("call %d leaked %q", n, s)
		}
	}
	for _, m := range req.messages {
		if strings.Contains(m.Content, `"savedMemory"`) && m.Role != "user" {
			t.Error("memory elevated to system")
		}
	}
	if stream != req.stream {
		t.Error("wrong stream mode")
	}
	if dispatch && (req.maxTokens <= 0 || req.maxTokens > 4096) {
		t.Errorf("call %d has no bounded model output budget: %d", n, req.maxTokens)
	}
}
func runBody(id, task string, revision int) string {
	return fmt.Sprintf(`{"id":%q,"botId":"abu","sessionId":"default","task":%q,"revision":%d}`, id, task, revision)
}

const enableDefault = `{"botId":"abu","sessionId":"default","revision":0,"enabled":true}`

func roleBody(id string) string {
	return fmt.Sprintf(`{"id":%q,"name":%q,"instructions":%q,"avatar":"leaf"}`, id, id, id+"职责")
}
func waitRun(t *testing.T, fetch func() string, id string) CollaborationRun {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		var page struct{ Runs []CollaborationRun }
		if err := json.Unmarshal([]byte(fetch()), &page); err != nil {
			t.Fatal(err)
		}
		for _, r := range page.Runs {
			if r.ID == id && r.Status != "running" {
				return r
			}
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatal("no terminal run", id)
	return CollaborationRun{}
}

func TestThreeBotModelDelegationIsScopedAndRecoverable(t *testing.T) {
	dir := t.TempDir()
	p := &collabProbe{}
	provider := p.provider(t)
	env := newHouseholdEnv(t, dir, provider, testToken)
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "correct horse")
	call := func(token, method, path, body string, status int) string {
		return apiRequest(t, env, method, "/api/"+path, token, body, status)
	}
	for _, id := range []string{"writer", "editor"} {
		call(alice, "POST", "bots", roleBody(id), 201)
	}
	call(alice, "POST", "chat/messages", `{"id":"p","content":"private-chat-991"}`, 201)
	for _, id := range []string{"abu", "writer", "editor"} {
		call(alice, "POST", "chat/memories", fmt.Sprintf(`{"id":"p","botId":%q,"text":"private-memory-991"}`, id), 201)
	}
	call(alice, "PUT", "chat/collaboration", enableDefault, 200)
	if p.count() != 0 {
		t.Fatal("implicit model call")
	}
	for i, task := range []string{"先写再校", "先校再写"} {
		id := fmt.Sprint("r", i)
		body := runBody(id, task, 1)
		call(alice, "POST", "chat/collaboration/runs", body, 201)
		r := waitRun(t, func() string { return call(alice, "GET", "chat/collaboration", "", 200) }, id)
		from, to, want := "writer", "editor", "短句通过"
		if i != 0 {
			from, to, want = to, from, "春天来了"
		}
		if r.Status != "completed" || r.Result != want || len(r.Steps) != 2 || r.Steps[0].From != "abu" || r.Steps[0].To != from || r.Steps[1].From != from || r.Steps[1].To != to {
			t.Fatalf("wrong route %+v", r)
		}
		deny := []string{"private-memory-991", "private-chat-991"}
		p.checkInput(t, i*3, []string{task, "writer", "editor"}, append(deny, "writer职责", "editor职责"), false, true)
		p.checkInput(t, i*3+1, []string{from + "职责", r.Steps[0].Instruction}, append(deny, task, to+"职责"), false, true)
		p.checkInput(t, i*3+2, []string{to + "职责", r.Steps[1].Instruction}, append(deny, task, r.Steps[0].Instruction, from+"职责"), false, true)
		call(alice, "POST", "chat/collaboration/runs", body, 200)
		call(alice, "POST", "chat/collaboration/runs", runBody(id, "different", 1), 409)
	}
	for _, other := range []string{bob, testToken} {
		if raw := call(other, "GET", "chat/collaboration", "", 200); !strings.Contains(raw, `"runs":[]`) {
			t.Fatal(raw)
		}
		call(other, "POST", "chat/collaboration/runs", runBody("r0", "先写再校", 1), 403)
		call(other, "POST", "chat/collaboration/runs/r0/cancel", `{"botId":"abu","sessionId":"default"}`, 404)
		if strings.Contains(call(other, "GET", "chat/memories?botId=abu", "", 200), "991") {
			t.Fatal("cross-account memory")
		}
	}
	if raw := call(alice, "GET", "chat/collaboration?botId=writer", "", 200); !strings.Contains(raw, `"runs":[]`) {
		t.Fatal("receiver inherited source history")
	}
	env.cleanup()
	env = newHouseholdEnv(t, dir, provider, testToken)
	if raw := call(alice, "GET", "chat/collaboration", "", 200); !strings.Contains(raw, "春天来了") || !strings.Contains(raw, "短句通过") {
		t.Fatal(raw)
	}
	call(alice, "POST", "chat/collaboration/runs", runBody("r1", "先校再写", 1), 200)
	if p.count() != 6 {
		t.Fatal("non-explicit generation", p.count())
	}
}

func TestMemoryLifecycleAtActualModelInput(t *testing.T) {
	dir := t.TempDir()
	p := &collabProbe{}
	pvd := p.provider(t)
	env := newHouseholdEnv(t, dir, pvd, "")
	a := registerMember(t, env, "alice", "test memory password")
	call := func(method, path, body string, code int) string {
		return apiRequest(t, env, method, "/api/"+path, a, body, code)
	}
	call("POST", "bots", roleBody("writer"), 201)
	saved := call("POST", "chat/messages", `{"id":"source","content":"记住：橘色密码本"}`, 201)
	if !strings.Contains(saved, "source") {
		t.Fatal(saved)
	}
	call("POST", "chat/messages", `{"id":"source","content":"记住：橘色密码本"}`, 200)
	call("POST", "chat/messages", `{"id":"normal","content":"别把闲聊永久化"}`, 201)
	env.cleanup()
	env = newHouseholdEnv(t, dir, pvd, "")
	var mem struct{ Memories []BotMemory }
	if json.Unmarshal([]byte(call("GET", "chat/memories", "", 200)), &mem) != nil || len(mem.Memories) != 1 || mem.Memories[0].Shared {
		t.Fatal(mem)
	}
	m := mem.Memories[0]
	path := "chat/memories/" + m.ID
	call("POST", "chat/sessions", `{"id":"new"}`, 201)
	for _, bot := range []string{"abu", "writer"} {
		session := "default"
		if bot == "abu" {
			session = "new"
		}
		call("POST", "chat/messages", fmt.Sprintf(`{"id":"ask","botId":%q,"sessionId":%q,"content":"请回答"}`, bot, session), 201)
	}
	reply := func(bot, session string, stream bool, want, deny []string) {
		path := "chat/replies"
		if stream {
			path += "/stream"
		}
		n := p.count()
		raw := call("POST", path, fmt.Sprintf(`{"messageId":"ask","botId":%q,"sessionId":%q,"regenerate":true}`, bot, session), 200)
		if !strings.Contains(raw, "助手不是授权") {
			t.Fatal(raw)
		}
		p.checkInput(t, n, want, deny, stream, false)
	}
	reply("abu", "new", true, []string{"橘色密码本"}, []string{"别把闲聊永久化"})
	reply("writer", "default", false, nil, []string{"橘色密码本"})
	call("PUT", path, `{"botId":"abu","text":"蓝色手册","shared":true,"revision":1}`, 200)
	reply("writer", "default", true, []string{"蓝色手册"}, []string{"橘色密码本"})
	call("PUT", path, `{"botId":"abu","text":"蓝色手册","shared":false,"revision":2}`, 200)
	reply("writer", "default", false, nil, []string{"蓝色手册", "橘色密码本"})
	call("DELETE", path, `{"botId":"abu","revision":3}`, 200)
	call("DELETE", path, `{"botId":"abu","revision":3}`, 200)
	reply("abu", "new", false, nil, []string{"蓝色手册", "橘色密码本"})
	call("POST", "chat/memories", fmt.Sprintf(`{"botId":"abu","id":%q,"text":"橘色密码本"}`, m.ID), 409)
	env.cleanup()
	env = newHouseholdEnv(t, dir, pvd, "")
	if got := call("GET", "chat/memories", "", 200); !strings.Contains(got, `"memories":[]`) {
		t.Fatal("deleted/assistant memory persisted", got)
	}
}
