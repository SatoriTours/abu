package httpapi

import (
	"encoding/json"
	"fmt"
	"maps"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestGroupMentionBoundaries(t *testing.T) {
	names := map[string]string{
		"abu": "阿布", "helper": "阿布助手", "lamp": "灯", "ascii-lamp": "lamp", "same1": "同名",
		"same2": "同名", "double": "A B", "single": "A", "domain": "model.example",
	}
	for _, tc := range []struct {
		text string
		want map[string]bool
	}{
		{"@阿布、＠阿布助手！ （@灯） @阿布", map[string]bool{"abu": true, "helper": true, "lamp": true}},
		{"“@灯”\t@A B；@[abu]，＠[same2]", map[string]bool{"lamp": true, "double": true, "abu": true, "same2": true}},
		{"@同名、@阿布助手外号 @A Bob", nil},
		{"user@阿布.example user+qa@灯 @阿布.example @灯光 阿布", nil},
		{`"mail box"@model.example "escaped\"quote"@model.example "@灯"`, map[string]bool{"lamp": true}},
		{`联络 "@lamp"@example.com 即可`, nil},
		{`请 "@lamp"，以及 "@[lamp]" 确认`, map[string]bool{"ascii-lamp": true, "lamp": true}},
		{`联络 "@灯"@model.example 或 "@[lamp]"@example.com 即可`, nil},
		{`"a\" @灯 ＠[same1]"@example.com、"@[same2]"@[127.0.0.1]`, nil},
		{`（"@[lamp]"）和 "mail @灯"@example.com，"@阿布"`, map[string]bool{"lamp": true, "abu": true}},
		{"@unknown @[other-room] @[same1x] @阿布助手-别名", nil},
		{"@[same1]你好 @阿布. 继续 @阿布助手。", map[string]bool{"same1": true, "abu": true, "helper": true}},
		{"@[oops @灯]", nil},
	} {
		if got := groupMentions(tc.text, names); !maps.Equal(got, tc.want) {
			t.Errorf("groupMentions(%q) = %v, want %v", tc.text, got, tc.want)
		}
	}
}

func TestGroupDirectReplyRejectsControlAndEmptyOutput(t *testing.T) {
	for _, raw := range []string{
		"", "  ", "silENT。", "保持沉默", "【沉默】", "[SILENT]", " `silent` ", "```text\nsilent\n```",
		`{"decision":"silent","text":""}`,
		`{"decision":"silent","text":"","reason":"无需发言"}`,
		`{"Decision":" sIlEnt  ","reason":"无需发言"}`,
		" ```JSON\n{\"decision\":\"reply\",\"text\":\"not for display\"}\n```",
		`{"decision":" REPLY "}`,
		`{"decision":"reply","text":null,"actionId":2}`,
		`说明：{"\u0064ecision":"silent","text":""}`, `[{"decision":"silent"}]`,
		`{"result":[{"\u0044ecision":" \u0052eply ","\u0074ext":"隐藏","source":"model"}]}`,
		strings.Repeat("答", groupMessageRunes+1),
	} {
		if text, state := groupDirectReply(raw); text != "" || state != "invalid_reply" {
			t.Fatalf("invalid reply %q yielded %q", raw, state)
		}
	}
	for _, raw := range []string{
		"我来回答。\n可以先看第二项。", "reply", "{这个是占位符}之后还有正文",
		`{"decision":"approved","text":"申请已通过"}`, `{"decision":"reply","actionId":2}`,
		`{"decision":"REPLY","actionId":2,"data":{"text":"业务结果"}}`,
		`{"example":"{\"decision\":\"silent\",\"text\":\"\"}"}`,
		`[{"id":1},{"id":2}]`, `["silent"]`, "```json\n{\"text\":\"好\"}\n```",
		"```json\n[\"silent\"]\n```",
		"```go\nmap[string]int{\"count\": 2}\n```",
	} {
		if text, state := groupDirectReply("  " + raw + " "); text != raw || state != "replied" {
			t.Errorf("reply %q yielded %q, %q", raw, text, state)
		}
	}
}

type groupMentionCall struct {
	Bot, Message string
	Direct       bool
}

func TestGroupsMentionDispatchOnceAndIgnoreHistory(t *testing.T) {
	const structured = "```json\n{\"decision\":\"reply\",\"actionId\":2}\n```"
	var mu sync.Mutex
	var calls []groupMentionCall
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct{ Messages []model.Message }
		if json.NewDecoder(r.Body).Decode(&req) != nil {
			t.Error("invalid upstream payload")
			w.WriteHeader(400)
			return
		}
		var identity struct{ BotID, Name string }
		var turn struct{ Text string }
		var call groupMentionCall
		for _, msg := range req.Messages {
			if msg.Role == "system" && strings.Contains(msg.Content, "必须以自己的身份和职责直接回答") {
				call.Direct = true
			}
			if msg.Role == "system" && strings.HasPrefix(msg.Content, "{") {
				_ = json.Unmarshal([]byte(msg.Content), &identity)
			}
		}
		_ = json.Unmarshal([]byte(req.Messages[len(req.Messages)-1].Content), &turn)
		call.Bot, call.Message = identity.BotID, turn.Text
		if identity.Name == "" || call.Bot == "" || call.Message == "" {
			t.Error("missing model identity or triggering message")
		}
		mu.Lock()
		calls = append(calls, call)
		mu.Unlock()
		if call.Direct && strings.Contains(call.Message, "上游错误") {
			w.WriteHeader(503)
			return
		}
		raw := `{"decision":"silent","text":""}`
		if call.Direct {
			switch {
			case strings.Contains(call.Message, "返回控制"):
				raw = `{"decision":"silent","text":"","reason":"无需发言"}`
				if call.Bot == "lamp" {
					raw = `{"result":[{"decision":" REPLY ","text":"隐藏","source":"model"}]}`
				}
			case strings.Contains(call.Message, "返回业务 JSON"):
				raw = structured
			default:
				raw = identity.Name + "的直接回复，内容提到 @灯。"
			}
		}
		fmt.Fprintf(w, `{"choices":[{"message":{"role":"assistant","content":%q},"finish_reason":"stop"}]}`, raw)
	}))
	t.Cleanup(upstream.Close)
	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, Model: "fixture", APIKey: "synthetic-mention-fixture"})
	if err != nil {
		t.Fatal(err)
	}
	env := newHouseholdEnv(t, t.TempDir(), provider, "")
	alice := registerMember(t, env, "alice", "test-password")
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"helper","name":"阿布助手","avatar":"leaf","instructions":"合成角色"}`, 201)
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"lamp","name":"灯","avatar":"flame","instructions":"合成角色"}`, 201)
	var room groupSummary
	if err := json.Unmarshal([]byte(apiRequest(t, env, "POST", "/api/groups", alice, `{"title":"测试","botId":"abu"}`, 201)), &room); err != nil {
		t.Fatal(err)
	}
	path := "/api/groups/" + room.ID
	apiRequest(t, env, "POST", path+"/bots", alice, `{"botId":"helper"}`, 200)
	apiRequest(t, env, "POST", path+"/bots", alice, `{"botId":"lamp"}`, 200)
	const first = "（@阿布助手、＠[abu]）@[helper] 先答"
	request := fmt.Sprintf(`{"id":"once","text":%q}`, first)
	statuses := make(chan int, 8)
	for range cap(statuses) {
		go func() {
			status, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", path+"/messages", alice, request)
			statuses <- status
		}()
	}
	created := 0
	for range cap(statuses) {
		switch status := <-statuses; status {
		case 201:
			created++
		case 200:
		default:
			t.Fatalf("unexpected retry status %d", status)
		}
	}
	if created != 1 {
		t.Fatalf("created %d copies", created)
	}

	const rejected = "@[helper] @[lamp] 返回控制"
	const failure = "@阿布，上游错误"
	const unrelated = `联系 user@灯.example 或 "@[lamp]"@example.com 或 "@灯"@example.com 与 @阿布助手外号`
	const requestedJSON = `"@[lamp]"，请返回业务 JSON`
	for i, text := range []string{rejected, failure, unrelated, requestedJSON} {
		apiRequest(t, env, "POST", path+"/messages", alice, fmt.Sprintf(`{"id":"more%d","text":%q}`, i, text), 201)
	}
	apiRequest(t, env, "POST", path+"/messages", alice, fmt.Sprintf(`{"id":"more0","text":%q}`, rejected), 200)
	var page struct{ Messages []groupMessage }
	deadline := time.Now().Add(6 * time.Second)
	for {
		if err := json.Unmarshal([]byte(apiRequest(t, env, "GET", path, alice, "", 200)), &page); err != nil {
			t.Fatal(err)
		}
		if len(page.Messages) == 20 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("incomplete results: %+v", page.Messages)
		}
		time.Sleep(15 * time.Millisecond)
	}
	mu.Lock()
	defer mu.Unlock()
	want := map[string]map[string]bool{
		first: {"abu": true, "helper": true}, rejected: {"helper": true, "lamp": true},
		failure: {"abu": true}, unrelated: {}, requestedJSON: {"lamp": true},
	}
	seen := map[groupMentionCall]bool{}
	for _, call := range calls {
		if seen[call] || call.Direct != want[call.Message][call.Bot] {
			t.Fatalf("duplicate or misrouted call: %+v", call)
		}
		seen[call] = true
	}
	if len(calls) != 15 {
		t.Fatalf("got %d upstream calls, want one per bot per human message", len(calls))
	}
	var replies, silent, failed int
	invalid := make(map[string]bool)
	var receivedJSON bool
	for _, event := range page.Messages {
		switch event.State {
		case "replied":
			replies++
		case "silent":
			silent++
		case "invalid_reply":
			if event.Kind != "decision" || event.Text != "" || invalid[event.Role] {
				t.Fatalf("expected one failure event without upstream text: %+v", event)
			}
			invalid[event.Role] = true
		case "failed":
			failed++
		}
		if event.Kind == "bot" && event.Role == "lamp" && event.Text == structured {
			receivedJSON = true
		} else if strings.Contains(event.Text, `"decision"`) {
			t.Fatal("control JSON escaped into group history")
		}
	}
	if !receivedJSON || replies != 3 || silent != 9 || !maps.Equal(invalid, map[string]bool{"helper": true, "lamp": true}) || failed != 1 {
		t.Fatalf("bad reply outcomes: replies=%d silent=%d invalid=%v failed=%d structured=%t", replies, silent, invalid, failed, receivedJSON)
	}
}
