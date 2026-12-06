package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
)

func TestTaskDeliveryIsIdempotentAndSessionScoped(t *testing.T) {
	dir := t.TempDir()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), testToken)
	if err != nil {
		t.Fatal(err)
	}
	h, err := NewChatHandlerWithBots(filepath.Join(dir, "messages.json"), testToken, nil, bots)
	if err != nil {
		t.Fatal(err)
	}
	store := h.(*chatHandler).store
	if err := store.DeliverTaskResult("abu", "default", "task-1", "整理好的结果"); err != nil {
		t.Fatal(err)
	}
	// A repeated completion/recovery must not duplicate the turn.
	if err := store.DeliverTaskResult("abu", "default", "task-1", "整理好的结果"); err != nil {
		t.Fatal(err)
	}
	// A session that does not exist is refused instead of being attached elsewhere.
	if err := store.DeliverTaskResult("abu", "missing", "task-2", "x"); err == nil {
		t.Fatal("missing session accepted")
	}
	if err := store.DeliverTaskResult("ghost", "default", "task-3", "x"); err == nil {
		t.Fatal("missing role accepted")
	}
	w := request(h, "GET", "", testToken)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var payload struct {
		Messages []Message `json:"messages"`
	}
	if json.Unmarshal(w.Body.Bytes(), &payload) != nil {
		t.Fatal(w.Body.String())
	}
	delivered := 0
	for _, m := range payload.Messages {
		if m.TaskDeliveryID == "task-1" {
			delivered++
			if m.Reply != "整理好的结果" || m.ReplyStatus != "completed" || m.SessionID != "default" {
				t.Fatalf("delivered message=%+v", m)
			}
		}
	}
	if delivered != 1 {
		t.Fatalf("delivered messages=%d", delivered)
	}
}

func oncePlanWithSession(id, kind, sessionID string, at time.Time) string {
	return fmt.Sprintf(
		"{\"id\":%q,\"botId\":\"abu\",\"kind\":%q,\"frequency\":\"once\",\"timeZone\":\"UTC\",\"content\":\"整理内容\",\"runAt\":%q,\"sessionId\":%q}",
		id, kind, at.UTC().Format(time.RFC3339), sessionID,
	)
}

func TestScheduledAIResultReturnsToItsConversationOnce(t *testing.T) {
	dir := t.TempDir()
	base := time.Date(2027, 4, 2, 9, 0, 0, 0, time.UTC)
	now := base
	provider := taskProviderFunc(func(_ context.Context, messages []model.Message) (string, error) {
		return "会话内的执行结果", nil
	})
	opts := auth.Options{Invite: householdTestInvite, Now: func() time.Time { return now }}
	env := newHouseholdEnvOpts(t, dir, provider, "", opts)
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "GET", "/api/chat/messages?botId=abu&sessionId=default", token, "", 200)
	apiRequest(t, env, "POST", "/api/task-plans", token,
		oncePlanWithSession("session-run", "ai_task", "default", base.Add(time.Minute)), 201)
	// An unknown session is rejected at creation instead of silently not delivering later.
	apiRequest(t, env, "POST", "/api/task-plans", token,
		oncePlanWithSession("ghost-session", "ai_task", "missing", base.Add(time.Minute)), 404)

	env.cleanup()
	now = base.Add(2 * time.Minute)
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	deadline := time.Now().Add(5 * time.Second)
	delivered := ""
	for time.Now().Before(deadline) {
		raw := apiRequest(t, env, "GET", "/api/chat/messages?botId=abu&sessionId=default", token, "", 200)
		if strings.Contains(raw, "taskDeliveryId") {
			delivered = raw
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if delivered == "" {
		rows, _, _ := eventsOf(t, env, token, "0", 20)
		t.Fatalf("scheduled result was not delivered; events=%v history=%s", rows,
			apiRequest(t, env, "GET", "/api/chat/messages?botId=abu&sessionId=default", token, "", 200))
	}
	if !strings.Contains(delivered, "会话内的执行结果") || strings.Count(delivered, "taskDeliveryId") != 1 {
		t.Fatal(delivered)
	}
	// A restart after delivery must not duplicate the result.
	env.cleanup()
	env = newHouseholdEnvOpts(t, dir, provider, "", opts)
	time.Sleep(100 * time.Millisecond)
	raw := apiRequest(t, env, "GET", "/api/chat/messages?botId=abu&sessionId=default", token, "", 200)
	if strings.Count(raw, "taskDeliveryId") != 1 {
		t.Fatal(raw)
	}
	// The client can still reach the plan and its status from the same account.
	if plans := apiRequest(t, env, "GET", "/api/task-plans?botId=abu&history=true", token, "", 200); !strings.Contains(plans, "session-run") {
		t.Fatal(plans)
	}
}
