package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestStage4MeterPricingAndStream(t *testing.T) {
	const key = "loopback-meter-only"
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if json.NewDecoder(r.Body).Decode(&body) != nil || r.Header.Get("Authorization") != "Bearer "+key {
			t.Error("fixture received invalid request")
			w.WriteHeader(400)
			return
		}
		if body["temperature"] != 0.5 || body["reasoning_effort"] != "low" || body["max_completion_tokens"] != float64(42) {
			t.Errorf("wrong inference controls: %v", body)
		}
		if body["stream"] == true {
			if body["stream_options"].(map[string]any)["include_usage"] != true {
				t.Error("SSE accounting not requested")
			}
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprint(w, "data: {\"model\":\"alpha\",\"choices\":[{\"delta\":{\"content\":\"answer\"},\"finish_reason\":\"stop\"}]}\n\n"+
				"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20}}\n\ndata: [DONE]\n\n")
			return
		}
		prompt := body["messages"].([]any)[0].(map[string]any)["content"]
		if prompt == "failed" {
			w.WriteHeader(429)
			return
		}
		if prompt == "unpriced actual" {
			fmt.Fprint(w, `{"model":"other","usage":{"prompt_tokens":100,"completion_tokens":20},"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}`)
			return
		}
		fmt.Fprint(w, `{"model":"alpha","usage":{"prompt_tokens":100,"completion_tokens":20},"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}`)
	}))
	defer upstream.Close()
	dir := t.TempDir()
	m, err := openModelMeter(dir)
	if err != nil {
		t.Fatal(err)
	}
	instant := time.Date(2026, 1, 31, 23, 59, 59, 0, time.UTC)
	m.now = func() time.Time { return instant }
	in, out := int64(1000000), int64(3000000)
	m.config.Daily = 100
	m.config.Rates = []modelRate{{Input: &in, Output: &out, Service: upstream.URL, Upstream: "alpha", Context: 1024,
		CallPolicy: model.CallPolicy{StreamUsage: true, Temperature: true, Reasoning: true, CompletionTokens: true}}}
	if err := saveBoundedSnapshot(m.path, ".test-*", m.config, 48<<10); err != nil {
		t.Fatal(err)
	}
	p, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: key, Model: "alpha"})
	if err != nil {
		t.Fatal(err)
	}
	p = p.WithMeter(m, "")
	temp := 0.5
	ctx := model.WithCall(context.Background(), model.CallScope{Owner: "one", Role: "abu", Session: "default", Kind: "chat",
		Inference: model.Inference{Temperature: &temp, MaxOutput: 42, Reasoning: "low"}})
	if _, e := p.CompleteStream(ctx, []model.Message{{Role: "user", Content: "private fixture"}}, nil); e != nil {
		t.Fatal(e)
	}
	if _, e := p.Complete(ctx, []model.Message{{Role: "user", Content: "unpriced actual"}}); e != nil {
		t.Fatal(e)
	}
	if _, e := p.Complete(ctx, []model.Message{{Role: "user", Content: "failed"}}); e == nil {
		t.Fatal("expected failure")
	}
	_, pending, err := m.Begin(model.CallInfo{CallScope: model.CallScope{Owner: "two", Role: "leaf", Group: "room", Kind: "moderator"}, Model: "alpha", Service: upstream.URL})
	if err != nil {
		t.Fatal(err)
	}
	instant = instant.Add(2 * time.Second)
	input, output := int64(100), int64(20)
	pending(model.Usage{Input: &input, Output: &output}, "cancelled")
	policy, _, err := m.Begin(model.CallInfo{CallScope: model.CallScope{Owner: "one"}, Model: "alpha", Service: upstream.URL})
	if err != nil || !policy.StreamUsage {
		t.Fatalf("pending call: %v", err)
	}
	prev, err := modelBudgetPeriod(m.db, "", "2026-01-31", "CNY", 100)
	if err != nil || prev.Used != 320 || !prev.Exceeded || prev.Unknown != 3 {
		t.Fatalf("accounting: %+v, %v", prev, err)
	}
	if err := m.db.Close(); err != nil {
		t.Fatal(err)
	}
	m, err = openModelMeter(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer m.db.Close()
	m.now = func() time.Time { return instant }
	response := httptest.NewRecorder()
	m.report(response, httptest.NewRequest("GET", "/api/model-usage", nil), "one")
	if body := response.Body.String(); response.Code != 200 || !strings.Contains(body, `"monthStart":"2026-02-01"`) ||
		!strings.Contains(body, `"state":"unknown"`) || strings.Contains(body, "private fixture") || strings.Contains(body, key) {
		t.Fatalf("restart or privacy: %s", body)
	}
}

func TestStage4ComparisonReplayAndAccountScope(t *testing.T) {
	requests := make(chan string, 10)
	release, cancelRelease := context.WithCancel(context.Background())
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		var body struct {
			Model    string
			Messages []model.Message
		}
		if json.Unmarshal(raw, &body) != nil || len(body.Messages) != 1 ||
			body.Messages[0].Content != "same question" || body.Messages[0].Role != "user" {
			t.Error("comparison sent extra context")
		}
		requests <- body.Model
		select {
		case <-release.Done():
		case <-r.Context().Done():
			return
		}
		if body.Model == "second" {
			w.WriteHeader(502)
			return
		}
		fmt.Fprint(w, `{"usage":{"prompt_tokens":10,"completion_tokens":2},"choices":[{"message":{"role":"assistant","content":"compare result"},"finish_reason":"stop"}]}`)
	}))
	defer upstream.Close()
	defer cancelRelease()
	p, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: "test-only", Model: "first",
		Catalog: `[{"id":"next","name":"Next","model":"second","vision":false}]`})
	if err != nil {
		t.Fatal(err)
	}
	meter, err := openModelMeter(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer meter.db.Close()
	p = p.WithMeter(meter, "")
	env := newHouseholdEnv(t, t.TempDir(), p, "")
	token := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	options := model.Options(p)
	apiRequest(t, env, "POST", "/api/chat/messages", token, `{"id":"secret","content":"existing private history"}`, 201)
	payload := fmt.Sprintf(`{"id":"compare","question":"same question","confirm":true,"targets":[{"id":"","destinationId":%q},{"id":"next","destinationId":%q}]}`,
		options[0].DestinationID, options[1].DestinationID)
	route := "/api/chat/model-comparison"
	type response struct {
		status int
		body   string
		err    error
	}
	finished := make(chan response, 1)
	go func() {
		status, body, err := householdCall(env.server.Client(), env.server.URL, "POST", route, token, payload)
		finished <- response{status, body, err}
	}()
	timer := time.NewTimer(5 * time.Second)
	defer timer.Stop()
	for range 2 {
		select {
		case <-requests:
		case result := <-finished:
			t.Fatalf("comparison ended before both model calls: %+v", result)
		case <-timer.C:
			t.Fatal("comparison did not start both model calls")
		}
	}
	if body := apiRequest(t, env, "POST", route, token, payload, 200); !strings.Contains(body, `"state":"running"`) {
		t.Fatalf("replay lost the running comparison: %s", body)
	}
	apiRequest(t, env, "POST", route, token, strings.Replace(payload, "same question", "different", 1), 409)
	cancelRelease()
	result := <-finished
	if result.status != 200 || result.err != nil || !strings.Contains(result.body, "compare result") ||
		!strings.Contains(result.body, `"state":"failed"`) {
		t.Fatalf("comparison: %+v", result)
	}
	if replay := apiRequest(t, env, "POST", route, token, payload, 200); replay != result.body || len(requests) != 0 {
		t.Fatalf("replay changed the result or made extra calls: %s", replay)
	}
	var total, failed int
	if err := meter.db.QueryRow("SELECT count(*),sum(state='failed') FROM model_calls WHERE purpose='comparison' AND role='abu' AND owner!=''").Scan(&total, &failed); err != nil || total != 2 || failed != 1 {
		t.Fatalf("missing comparison accounting: %d %d %v", total, failed, err)
	}

	apiRequest(t, env, "POST", route, bob, strings.Replace(payload, options[0].DestinationID, "stale", 1), 409)
	apiRequest(t, env, "PUT", "/api/bots/abu/inference", token, `{"temperature":0.25,"maxOutput":300,"reasoning":"high"}`, 200)
	if body := apiRequest(t, env, "GET", "/api/bots/abu/inference", bob, "", 200); body != "{}\n" {
		t.Fatalf("other account received tuning: %s", body)
	}
}
