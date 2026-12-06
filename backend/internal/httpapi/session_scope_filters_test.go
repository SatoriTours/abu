package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestTaskListFiltersBySessionBeforePaging(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(_ context.Context, _ []model.Message) (string, error) {
		return "result", nil
	}), "")
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "POST", "/api/chat/sessions", token, "{\"id\":\"s1\",\"title\":\"会话一\"}", 201)
	apiRequest(t, env, "POST", "/api/chat/sessions", token, "{\"id\":\"s2\",\"title\":\"会话二\"}", 201)
	apiRequest(t, env, "POST", "/api/tasks", token, "{\"id\":\"t1\",\"content\":\"一\",\"sessionId\":\"s1\"}", 201)
	apiRequest(t, env, "POST", "/api/tasks", token, "{\"id\":\"t2\",\"content\":\"二\",\"sessionId\":\"s2\"}", 201)
	apiRequest(t, env, "POST", "/api/tasks", token, "{\"id\":\"t0\",\"content\":\"旧\"}", 201)
	apiRequest(t, env, "POST", "/api/tasks", token, "{\"id\":\"bad\",\"content\":\"x\",\"sessionId\":\"missing\"}", 404)

	one := apiRequest(t, env, "GET", "/api/tasks?botId=abu&sessionId=s1", token, "", 200)
	if strings.Contains(one, "t2") || !strings.Contains(one, "t1") || !strings.Contains(one, "s1") {
		t.Fatal(one)
	}
	two := apiRequest(t, env, "GET", "/api/tasks?botId=abu&sessionId=s2", token, "", 200)
	if strings.Contains(two, "t1") || !strings.Contains(two, "t2") {
		t.Fatal(two)
	}
	legacy := apiRequest(t, env, "GET", "/api/tasks?botId=abu&legacy=true", token, "", 200)
	if strings.Contains(legacy, "t1") || !strings.Contains(legacy, "t0") {
		t.Fatal(legacy)
	}
}

func TestPlanListFiltersBySession(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), nil, "")
	token := registerMember(t, env, "alice", "password")
	apiRequest(t, env, "POST", "/api/chat/sessions", token, "{\"id\":\"s1\",\"title\":\"会话一\"}", 201)
	apiRequest(t, env, "POST", "/api/chat/sessions", token, "{\"id\":\"s2\",\"title\":\"会话二\"}", 201)
	plan := func(id, session string) string {
		body := fmt.Sprintf("{\"id\":%q,\"botId\":\"abu\",\"kind\":\"reminder\",\"frequency\":\"weekly\",\"timeZone\":\"UTC\",\"content\":\"提醒\",\"weekday\":1,\"localTime\":\"09:00\"", id)
		if session != "" {
			body += fmt.Sprintf(",\"sessionId\":%q", session)
		}
		return body + "}"
	}
	apiRequest(t, env, "POST", "/api/task-plans", token, plan("p1", "s1"), 201)
	apiRequest(t, env, "POST", "/api/task-plans", token, plan("p2", "s2"), 201)
	apiRequest(t, env, "POST", "/api/task-plans", token, plan("p0", ""), 201)
	apiRequest(t, env, "POST", "/api/task-plans", token, plan("bad", "missing"), 404)

	var page struct {
		Plans []taskPlan `json:"plans"`
	}
	raw := apiRequest(t, env, "GET", "/api/task-plans?botId=abu&sessionId=s1", token, "", 200)
	if json.Unmarshal([]byte(raw), &page) != nil || len(page.Plans) != 1 || page.Plans[0].ID != "p1" {
		t.Fatal(raw)
	}
	raw = apiRequest(t, env, "GET", "/api/task-plans?botId=abu&legacy=true", token, "", 200)
	if json.Unmarshal([]byte(raw), &page) != nil || len(page.Plans) != 1 || page.Plans[0].ID != "p0" {
		t.Fatal(raw)
	}
}

func TestTaskSessionFilterAppliesBeforePageLimit(t *testing.T) {
	space, err := newSpace(t.TempDir(), testToken, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = space.Shutdown(ctx)
	}()
	now := time.Now().UTC()
	space.Tasks.mu.Lock()
	// More rows than the page limit, with every session-A row older than 200 session-B rows.
	for i := 0; i < 200; i++ {
		row := storedTask{task: task{ID: fmt.Sprintf("b-%03d", i), BotID: "abu", SessionID: "s2",
			Content: "B", Status: "completed", CreatedAt: now, UpdatedAt: now, DeliveryState: "delivered"}}
		if !space.Tasks.persist(row) {
			space.Tasks.mu.Unlock()
			t.Fatal("insert B failed")
		}
	}
	for i := 0; i < 30; i++ {
		row := storedTask{task: task{ID: fmt.Sprintf("a-%03d", i), BotID: "abu", SessionID: "s1",
			Content: "A", Status: "completed", CreatedAt: now, UpdatedAt: now, DeliveryState: "delivered"}}
		if !space.Tasks.persist(row) {
			space.Tasks.mu.Unlock()
			t.Fatal("insert A failed")
		}
	}
	space.Tasks.mu.Unlock()

	raw := spaceRequest(space.Handler, "GET", "/api/tasks?botId=abu&sessionId=s1", testToken, "").Body.String()
	var page struct {
		Tasks []task `json:"tasks"`
	}
	if json.Unmarshal([]byte(raw), &page) != nil || len(page.Tasks) != 30 {
		t.Fatalf("session A page length=%d raw=%s", len(page.Tasks), raw)
	}
	for _, row := range page.Tasks {
		if row.SessionID != "s1" {
			t.Fatalf("cross-session row leaked: %+v", row)
		}
	}
}
