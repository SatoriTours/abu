package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// draftSSE writes one text delta frame and flushes it so the draft starts arriving before the
// response ends.
func draftSSE(t *testing.T, w http.ResponseWriter, content, finish string) {
	t.Helper()
	quoted, err := json.Marshal(content)
	if err != nil {
		t.Error(err)
		return
	}
	reason := "null"
	if finish != "" {
		reason = fmt.Sprintf("%q", finish)
	}
	fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":{\"content\":%s},\"finish_reason\":%s}]}\n\n", quoted, reason)
	w.(http.Flusher).Flush()
}

// TestGeneratedDraftStreamsOneBoundedRequest proves the draft path uses one streaming request,
// keeps the full generated bundle (well past one chat turn), and still refuses cut, oversized
// and cancelled replies without ever writing a ready draft.
func TestGeneratedDraftStreamsOneBoundedRequest(t *testing.T) {
	code := "/*" + strings.Repeat("x", 40000) + "*/"
	bundle := map[string]string{"index.html": "<h1>Streamed</h1>", "app.css": "body{color:red}", "app.js": code}
	encoded, err := json.Marshal(bundle)
	if err != nil {
		t.Fatal(err)
	}
	compactRepair := draftOutput(t,
		`<link rel='stylesheet' href='./app.css'><button type='button' id='abu-save'>Save</button><script src='./app.js'></script>`,
		"", genPageMarkV2+"\nfunction init(){} function render(state){} function buildDocument(state){return false;}")
	var mu sync.Mutex
	seen := map[string]int{}
	record := func(kind string) {
		mu.Lock()
		seen[kind]++
		mu.Unlock()
	}
	var nonStreamAccept atomic.Value
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages            []model.Message `json:"messages"`
			Stream              bool            `json:"stream"`
			MaxTokens           json.RawMessage `json:"max_tokens"`
			MaxCompletionTokens json.RawMessage `json:"max_completion_tokens"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) == 0 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		last := body.Messages[len(body.Messages)-1].Content
		if !body.Stream {
			// Proposals keep the non-streaming shape; a draft must never arrive here.
			if strings.Contains(last, "proposal") {
				record("proposal-non-stream")
				_, _ = w.Write([]byte("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"document\\\":{\\\"note\\\":\\\"ok\\\"}}\"},\"finish_reason\":\"stop\"}]}"))
				return
			}
			nonStreamAccept.Store(r.Header.Get("Accept"))
			record("non-stream")
			w.WriteHeader(http.StatusGatewayTimeout)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		if body.MaxTokens != nil || body.MaxCompletionTokens != nil {
			t.Error("draft request changed the provider token budget")
		}
		switch {
		case strings.Contains(body.Messages[0].Content, "explicitly requested repair"):
			record("explicit-repair")
			for _, want := range []string{"about 4,000 characters total", "Regenerate a shorter full bundle from the start",
				"preserving every required action and the save lifecycle", "Do not continue a partial reply or return a patch"} {
				if !strings.Contains(body.Messages[0].Content, want) {
					t.Errorf("truncated-output repair prompt lost %q", want)
				}
			}
			if !strings.Contains(last, "lengththenstop draft") || strings.Contains(promptText(body.Messages), code) {
				t.Error("repair did not use the original request alone as the user request")
			}
			draftSSE(t, w, compactRepair, "stop")
			_, _ = fmt.Fprint(w, "data: [DONE]\n\n")
		case strings.Contains(last, "cut"):
			record("cut")
			_, _ = fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n")
		case strings.Contains(last, "oversize"):
			record("oversize")
			chunk := strings.Repeat("x", 300<<10)
			for i := 0; i < 3; i++ {
				draftSSE(t, w, chunk, "")
			}
			_, _ = fmt.Fprint(w, "data: [DONE]\n\n")
		case strings.Contains(last, "lengththenstop"):
			record("lengththenstop")
			// A complete reply that the provider itself marks as cut, followed by a stop
			// frame and the sentinel. The first reason must stay authoritative.
			draftSSE(t, w, string(encoded), "length")
			draftSSE(t, w, "", "stop")
			_, _ = fmt.Fprint(w, "data: [DONE]\n\n")
		case strings.Contains(last, "afterstop"):
			record("afterstop")
			// A stop frame carrying final text, then more text in a later frame. Nothing may
			// be assembled past the terminal frame.
			draftSSE(t, w, string(encoded[:len(encoded)-1]), "stop")
			draftSSE(t, w, "}", "")
			_, _ = fmt.Fprint(w, "data: [DONE]\n\n")
		case strings.Contains(last, "cancel"):
			record("cancel")
			draftSSE(t, w, "partial", "")
			select {
			case <-r.Context().Done():
			case <-time.After(5 * time.Second):
			}
		default:
			record("streamed")
			// Split the JSON body so the result is assembled from several deltas; the last
			// delta travels with the terminal reason, which stays legal. A usage-only frame
			// after the terminal frame is also legal.
			text := string(encoded)
			third, rest := text[:len(text)/3], text[len(text)/3:]
			draftSSE(t, w, third, "")
			draftSSE(t, w, rest, "stop")
			_, _ = fmt.Fprint(w, "data: {\"choices\":[],\"usage\":{\"total_tokens\":1}}\n\n")
			_, _ = fmt.Fprint(w, "data: [DONE]\n\n")
		}
	}))
	defer upstream.Close()
	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: "fixture", Model: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := NewTaskAPIWithGenerated(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)

	create := func(id, app, request string) {
		body := `{"id":"` + id + `","botId":"abu","appId":"` + app + `","name":"Fixture","request":"` + request + `","baseVersion":0}`
		generatedCall(t, g, "POST", "/api/app-drafts", testToken, body, 201)
	}

	create("streamed", "gen-streamed", "streamed draft")
	ready := waitGeneratedTerminal(t, g, "streamed")
	if ready.Status != "ready" || ready.Manifest == nil {
		t.Fatalf("streamed draft: %+v", ready)
	}
	if got := generatedCall(t, g, "GET", "/api/app-drafts/streamed/assets/app.js", testToken, "", 200); got != code {
		t.Fatalf("app.js length=%d", len(got))
	}
	if got := generatedCall(t, g, "GET", "/api/app-drafts/streamed/assets/index.html", testToken, "", 200); got != "<h1>Streamed</h1>" {
		t.Fatalf("index.html=%q", got)
	}

	// The proposal path must keep using the whole-body request.
	generatedCall(t, g, "POST", "/api/app-drafts/streamed/publish", testToken,
		`{"hash":"`+ready.Hash+`","expectedVersion":0,"expectedRevision":0}`, 200)
	generatedCall(t, g, "POST", "/api/generated-apps/gen-streamed/proposals", testToken,
		`{"id":"proposal","botId":"abu","request":"proposal change","baseRevision":0}`, 201)
	if j := waitGeneratedTerminal(t, g, "proposal"); j.Status != "ready" || j.Proposal == nil {
		t.Fatalf("proposal: %+v", j)
	}

	// A terminal reason survives later frames, so a provider-truncated reply stays failed.
	create("lengththenstop", "gen-lengththenstop", "lengththenstop draft")
	if j := waitGeneratedTerminal(t, g, "lengththenstop"); j.Status != "failed" || j.Error != "model_output_truncated" || j.Manifest != nil {
		t.Fatalf("length then stop: %+v", j)
	}
	generatedCall(t, g, "GET", "/api/app-drafts/lengththenstop/assets/index.html", testToken, "", 404)
	generatedCall(t, g, "POST", "/api/app-drafts/lengththenstop/publish", testToken,
		`{"hash":"`+strings.Repeat("a", 64)+`","expectedVersion":0,"expectedRevision":0}`, 409)
	mu.Lock()
	repairCalls := seen["explicit-repair"]
	mu.Unlock()
	if repairCalls != 0 {
		t.Fatal("truncated draft scheduled a repair without a request")
	}
	const repairPath = "/api/app-drafts/lengththenstop/repair"
	const repairBody = `{"id":"compact"}`
	generatedCall(t, g, "POST", repairPath, testToken, repairBody, 201)
	generatedCall(t, g, "POST", repairPath, testToken, repairBody, 200)
	if j := waitGeneratedTerminal(t, g, "compact"); j.Status != "ready" || j.Manifest == nil {
		t.Fatalf("compact repair: %+v", j)
	}

	// Text that only closes the JSON after the terminal frame must never become a draft.
	create("afterstop", "gen-afterstop", "afterstop draft")
	if j := waitGeneratedTerminal(t, g, "afterstop"); j.Status != "failed" || j.Error != "model_invalid_response" || j.Manifest != nil {
		t.Fatalf("content after stop: %+v", j)
	}
	generatedCall(t, g, "GET", "/api/app-drafts/afterstop/assets/app.js", testToken, "", 404)
	if got := generatedCall(t, g, "POST", "/api/app-drafts/afterstop/publish", testToken,
		`{"hash":"`+strings.Repeat("a", 64)+`","expectedVersion":0,"expectedRevision":0}`, 409); !strings.Contains(got, "draft_not_ready") {
		t.Fatal(got)
	}

	create("cut", "gen-cut", "cut draft")
	if j := waitGeneratedTerminal(t, g, "cut"); j.Status != "failed" || j.Error != "model_connection_failed" || j.Manifest != nil {
		t.Fatalf("cut draft: %+v", j)
	}
	generatedCall(t, g, "GET", "/api/app-drafts/cut/assets/index.html", testToken, "", 404)

	create("oversize", "gen-oversize", "oversize draft")
	if j := waitGeneratedTerminal(t, g, "oversize"); j.Status != "failed" || j.Error != "model_invalid_response" || j.Manifest != nil {
		t.Fatalf("oversize draft: %+v", j)
	}

	create("cancel", "gen-cancel", "cancel draft")
	deadline := time.Now().Add(3 * time.Second)
	for {
		var j generatedJobView
		if err := json.Unmarshal([]byte(generatedCall(t, g, "GET", "/api/app-drafts/cancel", testToken, "", 200)), &j); err != nil {
			t.Fatal(err)
		}
		if j.Status == "running" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("cancelled draft never ran: %+v", j)
		}
		time.Sleep(5 * time.Millisecond)
	}
	var cancelled generatedJobView
	if err := json.Unmarshal([]byte(generatedCall(t, g, "POST", "/api/app-drafts/cancel/cancel", testToken, "", 200)), &cancelled); err != nil {
		t.Fatal(err)
	}
	if cancelled.Status != "cancelled" {
		t.Fatalf("cancel: %+v", cancelled)
	}
	// A cancelled or failed stream must never be replayed as a second request.
	time.Sleep(150 * time.Millisecond)
	mu.Lock()
	got := map[string]int{}
	for kind, n := range seen {
		got[kind] = n
	}
	mu.Unlock()
	want := map[string]int{"streamed": 1, "cut": 1, "oversize": 1, "cancel": 1, "proposal-non-stream": 1,
		"lengththenstop": 1, "explicit-repair": 1, "afterstop": 1}
	for kind, n := range want {
		if got[kind] != n {
			t.Fatalf("request kind %q: %d requests, want %d (all %v)", kind, got[kind], n, got)
		}
	}
	if got["non-stream"] != 0 {
		t.Fatalf("draft used the non-streaming request: %v accept=%v", got, nonStreamAccept.Load())
	}
	if j := waitGeneratedTerminal(t, g, "cancel"); j.Status != "cancelled" {
		t.Fatalf("cancelled draft changed state: %+v", j)
	}
}
