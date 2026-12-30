package httpapi

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestReplyFallbackConfirmedOnceAndSessionRoutePreserved(t *testing.T) {
	var calls atomic.Int32
	arrived := make(chan string, 1)
	release := make(chan struct{}, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		var body struct {
			Model    string
			Stream   bool
			Messages []model.Message
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) == 0 {
			http.Error(w, "invalid fixture body", 400)
			return
		}
		question := body.Messages[len(body.Messages)-1].Content
		if body.Model == "main" && question == "retry only this question" {
			http.Error(w, "fixture outage", 503)
			return
		}
		if body.Model == "spare" {
			if len(body.Messages) != 1 || question != "retry only this question" || body.Messages[0].Role != "user" {
				t.Errorf("extra context sent to spare: %+v", body.Messages)
			}
			select {
			case arrived <- question:
			case <-r.Context().Done():
				return
			}
			select {
			case <-release:
			case <-r.Context().Done():
				return
			}
		}
		if body.Stream {
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintf(w, "data: {\"model\":%q,\"choices\":[{\"delta\":{\"content\":\"backup answer\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", body.Model+"-actual")
		} else {
			fmt.Fprintf(w, `{"model":%q,"choices":[{"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}]}`, body.Model+"-actual")
		}
	}))
	defer upstream.Close()
	meter, err := openModelMeter(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer meter.db.Close()
	p, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, Model: "main", APIKey: "fixture-key",
		Catalog: `[{"id":"backup","name":"Backup fixture","model":"spare","vision":true},{"id":"future","name":"Future fixture","model":"steady","vision":false}]`})
	if err != nil {
		t.Fatal(err)
	}
	p = p.WithMeter(meter, "")
	env := newHouseholdEnv(t, t.TempDir(), p, "")
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	call := func(method, path, body string, code int) string {
		t.Helper()
		return apiRequest(t, env, method, "/api/chat/"+path, alice, body, code)
	}
	call("POST", "messages", `{"id":"history","content":"private history"}`, 201)
	call("POST", "replies", `{"messageId":"history","runId":"history-run"}`, 200)
	call("POST", "messages", `{"id":"failed","content":"retry only this question"}`, 201)
	call("POST", "replies", `{"messageId":"failed","runId":"original"}`, 502)
	failed := groupFeatureJSON[Message](t, call("GET", "messages/failed", "", 200))
	if !failed.FallbackAllowed || failed.FallbackRoute != "" || failed.ReplyModel != "main" {
		t.Fatalf("failed message eligibility: %+v", failed)
	}
	options := model.Options(p)
	body := func(revision, target, confirmation string) string {
		return fmt.Sprintf(`{"messageId":"failed","runId":"backup-run","retry":true,"routingRevision":%q,
			"fallback":{"modelId":"backup","destinationId":%q,"confirm":%q}}`, revision, target, confirmation)
	}
	list := call("POST", "replies/fallback", `{"messageId":"failed","runId":"backup-run","fallback":{}}`, 200)
	if !strings.Contains(list, "Backup fixture") || strings.Contains(list, "服务默认模型") {
		t.Fatalf("model selection %s", list)
	}
	preview := func(revision string) string {
		var view struct {
			Confirm, Original, Question, Model, Scope string
			Vision                                    bool
		}
		if err := json.Unmarshal([]byte(call("POST", "replies/fallback", body(revision, options[1].DestinationID, ""), 200)), &view); err != nil ||
			view.Original != "main" || view.Question != failed.Content || view.Model != "spare" || !view.Vision ||
			view.Scope != "question_only" || len(view.Confirm) != 64 {
			t.Fatalf("wrong preview: %+v (%v)", view, err)
		}
		return view.Confirm
	}
	old := preview("")
	call("POST", "replies", body("", options[1].DestinationID, ""), 400)
	call("POST", "replies", body("", "obsolete-target", old), 409)
	call("POST", "replies/fallback", fmt.Sprintf(`{"messageId":"failed","runId":"backup-run",
		"fallback":{"modelId":"","destinationId":%q}}`, options[0].DestinationID), 409)
	apiRequest(t, env, "POST", "/api/chat/replies", bob, body("", options[1].DestinationID, old), 404)
	login := groupFeatureJSON[struct{ Token string }](t, apiRequest(t, env, "POST", "/api/auth/login", "",
		loginBody("alice", "test-password"), 200))
	if err := env.store.Logout(login.Token); err != nil {
		t.Fatal(err)
	}
	apiRequest(t, env, "POST", "/api/chat/replies", login.Token, body("", options[1].DestinationID, old), 401)
	switched := groupFeatureJSON[Session](t, call("PUT", "sessions/default/model",
		`{"modelSource":"selected","modelId":"future","confirm":true,"routingRevision":""}`, 200))
	call("POST", "replies", body("", options[1].DestinationID, old), 409)
	call("POST", "replies", body(switched.RoutingRevision, options[1].DestinationID, old), 409)
	call("POST", "replies", fmt.Sprintf(`{"messageId":"failed","retry":true,"routingRevision":%q}`, switched.RoutingRevision), 409)
	confirm := body(switched.RoutingRevision, options[1].DestinationID, preview(switched.RoutingRevision))
	if calls.Load() != 2 {
		t.Fatal("preview, cancellation or a stale request invoked a model")
	}
	done := make(chan string, 1)
	go func() {
		code, data, err := householdCall(env.server.Client(), env.server.URL, "POST", "/api/chat/replies/stream", alice, confirm)
		if err != nil || code != 200 {
			t.Errorf("confirmed stream: %d %v %s", code, err, data)
		}
		done <- data
	}()
	select {
	case <-arrived:
	case <-time.After(5 * time.Second):
		t.Fatal("confirmed fallback did not call spare")
	}
	call("POST", "replies", confirm, 200)
	release <- struct{}{}
	if stream := <-done; !strings.Contains(stream, "backup answer") || !strings.Contains(stream, "spare-actual") {
		t.Fatalf("stream did not return the actual alternative answer: %s", stream)
	}
	result := groupFeatureJSON[Message](t, call("GET", "messages/failed", "", 200))
	if result.ReplyStatus != "completed" || result.FallbackAllowed || result.FallbackFrom != "main" || result.ReplyModel != "spare-actual" ||
		result.RoutingRevision != failed.RoutingRevision {
		t.Fatalf("alternate changed original route or lost original failure: %+v", result)
	}
	call("POST", "replies", confirm, 200)
	call("POST", "messages", fmt.Sprintf(`{"id":"future","content":"next","routingRevision":%q}`, switched.RoutingRevision), 201)
	next := groupFeatureJSON[Message](t, call("POST", "replies", fmt.Sprintf(`{"messageId":"future","routingRevision":%q}`, switched.RoutingRevision), 200))
	if next.ReplyModel != "steady-actual" || calls.Load() != 4 {
		t.Fatalf("future model or replay changed calls: %+v, %d", next, calls.Load())
	}
	var original, repeated int
	if err := meter.db.QueryRow(`SELECT
		sum(upstream='main' AND purpose='chat' AND state='failed'),
		sum(upstream='spare-actual' AND purpose='fallback_retry' AND state='completed') FROM model_calls`).Scan(&original, &repeated); err != nil ||
		original != 1 || repeated != 1 {
		t.Fatalf("original and alternate usage missing: %d / %d (%v)", original, repeated, err)
	}
}

func TestReplyFallbackRejectsUnsupportedTurnsAndPartialStream(t *testing.T) {
	var calls atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		_, _ = io.Copy(io.Discard, r.Body)
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprint(w, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\ndata: invalid\n\n")
	}))
	defer upstream.Close()
	p, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: "only-fixture", Model: "main",
		Catalog: `[{"id":"backup","name":"Backup","model":"spare","vision":false}]`})
	if err != nil {
		t.Fatal(err)
	}
	h, err := NewChatHandlerWithBots(t.TempDir()+"/messages.json", testToken, p, nil)
	if err != nil {
		t.Fatal(err)
	}
	if res := postTo(h, "/api/chat/messages", `{"id":"partial","content":"test partial"}`); res.Code != 201 {
		t.Fatalf("seed partial: %s", res.Body)
	}
	stream := postTo(h, "/api/chat/replies/stream", `{"messageId":"partial","runId":"old"}`).Body.String()
	if !strings.Contains(stream, "event: delta") || !strings.Contains(stream, "event: error") {
		t.Fatalf("fixture did not emit a partial followed by a failure: %s", stream)
	}
	try := func(id string) {
		t.Helper()
		res := postTo(h, replyFallbackPath, fmt.Sprintf(`{"messageId":%q,"runId":"new","fallback":{}}`, id))
		if res.Code != 409 || !strings.Contains(res.Body.String(), "reply_fallback_unavailable") {
			t.Fatalf("unsafe fallback for %s: %d %s", id, res.Code, res.Body)
		}
	}
	try("partial")
	for _, item := range []Message{
		{ID: "legacy", FallbackRoute: ""},
		{ID: "material", FallbackRoute: "proof", MaterialName: "private material"},
		{ID: "quote", FallbackRoute: "proof", QuoteID: "removed-source"},
		{ID: "source", FallbackRoute: "proof", UsesSource: true},
	} {
		item.BotID, item.SessionID, item.Content = defaultBotID, defaultSessionID, "restricted question"
		item.CreatedAt, item.ReplyStatus = nowStamp(), "failed"
		seedChatMessage(t, h, item)
		try(item.ID)
	}
	if calls.Load() != 1 {
		t.Fatalf("rejected previews called the upstream: %d", calls.Load())
	}
}
