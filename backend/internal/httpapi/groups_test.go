package httpapi

import (
	"context"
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

func TestGroupsInvitationsRoutingAndReload(t *testing.T) {
	var callsMu sync.Mutex
	calls := map[string]int{}
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Model    string
			Messages []model.Message
		}
		if r.Header.Get("Authorization") != "Bearer synthetic-group-key" || r.URL.Path != "/v1/chat/completions" ||
			json.NewDecoder(r.Body).Decode(&req) != nil {
			t.Error("invalid synthetic model request")
			w.WriteHeader(400)
			return
		}
		raw, _ := json.Marshal(req.Messages)
		if strings.Contains(string(raw), "PRIVATE_CHAT_SECRET") {
			t.Error("private chat reached group model")
		}
		callsMu.Lock()
		calls[req.Model]++
		callsMu.Unlock()
		reply := `{"decision":"reply","text":"群内回答"}`
		switch req.Model {
		case "quiet-model":
			reply = `{"decision":"silent","text":""}`
		case "bad-model":
			reply = `{"decision":"reply","text":"must not appear","extra":true}`
		}
		fmt.Fprintf(w, `{"choices":[{"message":{"role":"assistant","content":%q},"finish_reason":"stop"}]}`, reply)
	}))
	t.Cleanup(upstream.Close)
	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL + "/v1", APIKey: "synthetic-group-key", Model: "default-model",
		Catalog: `[{"id":"quiet","name":"安静","model":"quiet-model"},{"id":"invalid","name":"无效","model":"bad-model"}]`})
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, provider, testToken)
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	charlie := registerMember(t, env, "charlie", "test-password")
	apiRequest(t, env, "GET", "/api/groups", testToken, "", 401)
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"private","content":"PRIVATE_CHAT_SECRET"}`, 201)
	const quietRole = `{"id":"quiet","name":"静思","avatar":"leaf","instructions":"群中可选择保持沉默","modelId":"quiet"}`
	apiRequest(t, env, "POST", "/api/bots", alice, quietRole, 201)
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"invalid","name":"故障夹具","avatar":"leaf","instructions":"","modelId":"invalid"}`, 201)
	var room groupSummary
	if err := json.Unmarshal([]byte(apiRequest(t, env, "POST", "/api/groups", alice, `{"title":"只讨论群里内容","botId":"abu"}`, 201)), &room); err != nil || room.ID == "" {
		t.Fatal("missing room")
	}
	base := "/api/groups/" + room.ID
	apiRequest(t, env, "POST", base+"/bots", alice, `{"botId":"quiet"}`, 200)
	apiRequest(t, env, "POST", base+"/bots", alice, `{"botId":"invalid"}`, 200)
	apiRequest(t, env, "GET", base, bob, "", 404)
	apiRequest(t, env, "POST", base+"/messages", bob, `{"id":"no","text":"no"}`, 404)
	apiRequest(t, env, "POST", base+"/messages", alice, `{"id":"before","text":"入群前的消息"}`, 201)
	apiRequest(t, env, "POST", base+"/invites", alice, `{"username":"bob"}`, 200)
	apiRequest(t, env, "POST", base+"/invites", alice, `{"username":"charlie"}`, 200)
	invite := func(token string) groupSummary {
		t.Helper()
		var listing struct{ Invitations []groupSummary }
		if err := json.Unmarshal([]byte(apiRequest(t, env, "GET", "/api/groups", token, "", 200)), &listing); err != nil || len(listing.Invitations) != 1 {
			t.Fatal("directed invitation absent")
		}
		return listing.Invitations[0]
	}
	bobInvite := invite(bob)
	charlieInvite := invite(charlie)
	apiRequest(t, env, "DELETE", base+"/invites/"+charlieInvite.InviteID, alice, "", 200)
	apiRequest(t, env, "POST", base+"/join", charlie, fmt.Sprintf(`{"inviteId":%q}`, charlieInvite.InviteID), 404)
	apiRequest(t, env, "POST", base+"/join", charlie, fmt.Sprintf(`{"inviteId":%q}`, bobInvite.InviteID), 404)
	apiRequest(t, env, "GET", base, bob, "", 404)
	apiRequest(t, env, "POST", base+"/join", bob, fmt.Sprintf(`{"inviteId":%q}`, bobInvite.InviteID), 200)
	apiRequest(t, env, "POST", base+"/invites", alice, `{"username":"charlie"}`, 200)
	apiRequest(t, env, "POST", base+"/join", charlie, fmt.Sprintf(`{"inviteId":%q}`, invite(charlie).InviteID), 200)
	if raw := apiRequest(t, env, "GET", base, bob, "", 200); !strings.Contains(raw, "入群前的消息") || strings.Contains(raw, "PRIVATE_CHAT_SECRET") || strings.Contains(raw, "synthetic-group-key") {
		t.Fatal("member cannot see prior history, or private data appeared")
	}
	apiRequest(t, env, "POST", base+"/bots", bob, `{"botId":"abu"}`, 403)
	apiRequest(t, env, "POST", base+"/invites", bob, `{"username":"charlie"}`, 403)
	wait := func(want int, expected []string) {
		t.Helper()
		deadline := time.Now().Add(5 * time.Second)
		for {
			var view struct{ Messages []groupMessage }
			raw := apiRequest(t, env, "GET", base, bob, "", 200)
			if json.Unmarshal([]byte(raw), &view) == nil && len(view.Messages) == want {
				for _, text := range expected {
					if !strings.Contains(raw, text) {
						t.Fatalf("missing expected group event %q", text)
					}
				}
				if strings.Contains(raw, "must not appear") || strings.Contains(raw, "PRIVATE_CHAT_SECRET") {
					t.Fatal("invalid or private text became visible")
				}
				return
			}
			if time.Now().After(deadline) {
				t.Fatalf("expected %d events, got %d", want, len(view.Messages))
			}
			time.Sleep(15 * time.Millisecond)
		}
	}
	wait(4, []string{"silent", "invalid_decision", "群内回答"})
	duplicates := make(chan int, 8)
	for range cap(duplicates) {
		go func() {
			status, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", base+"/messages", bob, `{"id":"same","text":"并发群消息"}`)
			duplicates <- status
		}()
	}
	created := 0
	for range cap(duplicates) {
		switch status := <-duplicates; status {
		case 201:
			created++
		case 200:
		default:
			t.Fatalf("unexpected replay status %d", status)
		}
	}
	if created != 1 {
		t.Fatalf("%d duplicate messages created", created)
	}
	apiRequest(t, env, "POST", base+"/messages", bob, `{"id":"same","text":"changed"}`, 409)
	wait(8, []string{"并发群消息"})
	if visible := apiRequest(t, env, "GET", base, charlie, "", 200); !strings.Contains(visible, "并发群消息") ||
		!strings.Contains(visible, `"members":["alice","bob","charlie"]`) {
		t.Fatal("third member could not see the same room and history")
	}
	callsMu.Lock()
	if calls["default-model"] != 2 || calls["quiet-model"] != 2 || calls["bad-model"] != 2 {
		t.Errorf("unexpected model calls: %v", calls)
	}
	callsMu.Unlock()

	apiRequest(t, env, "DELETE", "/api/bots/quiet", alice, "", 200)
	apiRequest(t, env, "POST", "/api/bots", alice, quietRole, 201)
	apiRequest(t, env, "POST", base+"/messages", bob, `{"id":"recreated","text":"角色重建后"}`, 201)
	wait(12, []string{"bot_unavailable"})
	callsMu.Lock()
	if calls["quiet-model"] != 2 {
		t.Error("same role ID inherited old group membership")
	}
	callsMu.Unlock()

	// A process may stop after the human message and its jobs commit. Reopening
	// records an interruption instead of repeating a possibly billed call.
	env.household.groups.mu.Lock()
	stored, err := env.household.groups.room(room.ID)
	if err == nil {
		job := groupJob{Scope: room.ID, ID: "recovery-fixture", Owner: stored.Owner, Sender: stored.Members[1], Bot: stored.Bots[0]}
		err = putRow(env.household.groups.db, "group_job", job)
	}
	env.household.groups.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	env.cleanup()
	env = newHouseholdEnv(t, dir, provider, testToken)
	wait(13, []string{"入群前的消息", "并发群消息", "角色重建后", "interrupted"})
	callsMu.Lock()
	if calls["default-model"] != 3 {
		t.Error("restart repeated model work")
	}
	callsMu.Unlock()
	var page struct {
		Cursor   int64
		Messages []groupMessage
	}
	if err := json.Unmarshal([]byte(apiRequest(t, env, "GET", base, bob, "", 200)), &page); err != nil || page.Cursor <= 0 {
		t.Fatal("missing cursor")
	}
	incremental := apiRequest(t, env, "GET", fmt.Sprintf("%s?after=%d", base, page.Cursor), bob, "", 200)
	if !strings.Contains(incremental, `"messages":[]`) {
		t.Fatal("cursor repeated old messages")
	}
	if raw := apiRequest(t, env, "GET", "/api/chat/messages", bob, "", 200); strings.Contains(raw, "并发群消息") {
		t.Fatal("group leaked into private chat")
	}
	apiRequest(t, env, "DELETE", base+"/members/bob", bob, "", 200)
	apiRequest(t, env, "GET", base, bob, "", 404)
	apiRequest(t, env, "POST", base+"/join", bob, fmt.Sprintf(`{"inviteId":%q}`, bobInvite.InviteID), 404)
	apiRequest(t, env, "POST", base+"/invites", alice, `{"username":"bob"}`, 200)
	newInvite := invite(bob)
	apiRequest(t, env, "POST", base+"/join", bob, fmt.Sprintf(`{"inviteId":%q}`, newInvite.InviteID), 200)
	apiRequest(t, env, "DELETE", base+"/members/bob", alice, "", 200)
	apiRequest(t, env, "GET", base, bob, "", 404)
	if returned := apiRequest(t, env, "GET", base, alice, "", 200); !strings.Contains(returned, "并发群消息") {
		t.Fatal("leaving removed shared history")
	}
	if status := apiRequest(t, env, "POST", "/api/auth/delete-account", bob, `{"currentPassword":"test-password","confirmUsername":"bob"}`, 204); status != "" {
		t.Fatal("account deletion response has body")
	}
	if returned := apiRequest(t, env, "GET", base, alice, "", 200); strings.Contains(returned, "并发群消息") {
		t.Fatal("account deletion retained author's messages")
	}
	apiRequest(t, env, "DELETE", base+"/members/alice", alice, "", 200)
	apiRequest(t, env, "GET", base, alice, "", 404)
}

type groupQueueFixture struct {
	started chan struct{}
	release chan struct{}
}

func (f groupQueueFixture) Complete(ctx context.Context, _ []model.Message) (string, error) {
	f.started <- struct{}{}
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case <-f.release:
		return `{"decision":"silent","text":""}`, nil
	}
}

func TestGroupsScheduleAcrossBoundedModelSlots(t *testing.T) {
	provider := groupQueueFixture{make(chan struct{}, groupModelConcurrency+1), make(chan struct{})}
	env := newHouseholdEnv(t, t.TempDir(), provider, "")
	token := registerMember(t, env, "alice", "test-password")
	var room groupSummary
	if err := json.Unmarshal([]byte(apiRequest(t, env, "POST", "/api/groups", token, `{"title":"Queue","botId":"abu"}`, 201)), &room); err != nil {
		t.Fatal(err)
	}
	base := "/api/groups/" + room.ID
	for i := range groupModelConcurrency + 1 {
		apiRequest(t, env, "POST", base+"/messages", token, fmt.Sprintf(`{"id":"msg%d","text":"message"}`, i), 201)
	}
	deadline := time.After(3 * time.Second)
	for range groupModelConcurrency {
		select {
		case <-provider.started:
		case <-deadline:
			t.Fatal("model slots did not start")
		}
	}
	select {
	case <-provider.started:
		t.Fatal("concurrency bound exceeded")
	default:
	}
	close(provider.release)
	select {
	case <-provider.started:
	case <-deadline:
		t.Fatal("queued BOT did not run")
	}
}

type groupIdentityProbe chan []model.Message

func (calls groupIdentityProbe) Complete(_ context.Context, prompt []model.Message) (string, error) {
	calls <- prompt
	for _, message := range prompt {
		var identity struct{ Name string }
		if message.Role == "system" && json.Unmarshal([]byte(message.Content), &identity) == nil && identity.Name == "小灯" {
			return `{"decision":"reply","text":"小灯收到"}`, nil
		}
	}
	return `{"decision":"silent","text":""}`, nil
}

func TestGroupsDispatchUsesLiveIdentityAndSpokenHistory(t *testing.T) {
	calls := make(groupIdentityProbe, 2)
	env := newHouseholdEnv(t, t.TempDir(), calls, "")
	alice := registerMember(t, env, "alice", "test-password")
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"private","content":"PRIVATE_NOT_FOR_GROUP"}`, 201)
	apiRequest(t, env, "PUT", "/api/bots/abu", alice, `{"name":"小钟","avatar":"abu","instructions":"按职责回答","revision":1}`, 200)
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"lamp","name":"旧名称","avatar":"leaf","instructions":"按职责回答"}`, 201)
	var room groupSummary
	if err := json.Unmarshal([]byte(apiRequest(t, env, "POST", "/api/groups", alice, `{"title":"群","botId":"abu"}`, 201)), &room); err != nil {
		t.Fatal(err)
	}
	base := "/api/groups/" + room.ID
	apiRequest(t, env, "POST", base+"/bots", alice, `{"botId":"lamp"}`, 200)
	apiRequest(t, env, "PUT", "/api/bots/lamp", alice, `{"name":"小灯","avatar":"leaf","instructions":"按职责回答","revision":1}`, 200)
	func() {
		groups := env.household.groups
		groups.mu.Lock()
		defer groups.mu.Unlock()
		insert := func(event groupEvent) {
			t.Helper()
			event.Scope, event.At = room.ID, groupTime()
			if err := putRow(groups.db, "group_event", event); err != nil {
				t.Fatal(err)
			}
		}
		for i := 1; i <= 12; i++ {
			text := fmt.Sprintf("earlier-%02d", i)
			insert(groupEvent{ID: text, Kind: "human", Author: "alice", Text: text})
		}
		insert(groupEvent{ID: "spoken", Kind: "bot", Author: "小钟", Text: "earlier-bot"})
		for i := range 51 {
			insert(groupEvent{ID: fmt.Sprintf("no-speech-%d", i), Kind: "decision", Author: "小钟", State: "silent"})
		}
		insert(groupEvent{ID: "failed-result", Kind: "decision", Author: "小灯", State: "failed"})
	}()
	apiRequest(t, env, "POST", base+"/messages", alice, `{"id":"ask","text":"请小灯回答"}`, 201)
	deadline := time.After(5 * time.Second)
	wanted := map[string]string{"abu": "小钟", "lamp": "小灯"}
	for range 2 {
		select {
		case prompt := <-calls:
			if len(prompt) != 3+groupContextTurns || prompt[0].Content != "按职责回答" ||
				prompt[1].Role != "system" || !strings.Contains(prompt[1].Content, "无需等待 @") ||
				!strings.Contains(prompt[1].Content, "不要盲目附和") || !strings.Contains(prompt[1].Content, "不要调用工具") {
				t.Fatal("role instructions or decision policy changed")
			}
			var identity struct{ BotID, Name string }
			if prompt[2].Role != "system" || json.Unmarshal([]byte(prompt[2].Content), &identity) != nil ||
				identity.Name == "" || wanted[identity.BotID] != identity.Name {
				t.Fatal("missing current BOT identity")
			}
			delete(wanted, identity.BotID)
			for i, message := range prompt[3:] {
				var line struct{ Kind, Text string }
				if message.Role != "user" || json.Unmarshal([]byte(message.Content), &line) != nil {
					t.Fatal("expected structured group message")
				}
				switch {
				case i < 10:
					if line.Kind != "human" || line.Text != fmt.Sprintf("earlier-%02d", i+3) {
						t.Fatal("silent results displaced spoken history")
					}
				case i == 10:
					if line.Kind != "bot" || line.Text != "earlier-bot" {
						t.Fatal("missing earlier BOT speech")
					}
				default:
					if line.Kind != "human" || line.Text != "请小灯回答" {
						t.Fatal("last item was not the triggering human message")
					}
				}
			}
		case <-deadline:
			t.Fatal("expected a model call for both BOTs")
		}
	}
	pages := "/api/groups/" + room.ID
	var position int64
	replied, silent := false, false
	for !replied || !silent {
		var page struct {
			Cursor   int64
			Messages []groupMessage
		}
		if err := json.Unmarshal([]byte(apiRequest(t, env, "GET", fmt.Sprintf("%s?after=%d", pages, position), alice, "", 200)), &page); err != nil {
			t.Fatal(err)
		}
		position = page.Cursor
		for _, row := range page.Messages {
			replied = replied || row.Kind == "bot" && row.Role == "lamp" && row.Text == "小灯收到"
			silent = silent || row.Kind == "decision" && row.Role == "abu" && row.State == "silent"
		}
		select {
		case <-deadline:
			t.Fatal("both outcomes were not recorded")
		default:
			time.Sleep(10 * time.Millisecond)
		}
	}
}
