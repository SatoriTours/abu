package httpapi

import (
	"bytes"
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

// TestFailedDraftStreamLogsOneSanitizedPhaseLine pins the operator-facing diagnostic: a failed
// draft stream leaves exactly one line per failure with the adapter-visible stages and
// milliseconds, and no prompt, id, address, model name, token, header value, reply text or
// provider error text. Other model calls add no such line.
func TestFailedDraftStreamLogsOneSanitizedPhaseLine(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []model.Message `json:"messages"`
			Stream   bool            `json:"stream"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) == 0 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		last := body.Messages[len(body.Messages)-1].Content
		if !body.Stream {
			w.WriteHeader(http.StatusGatewayTimeout)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		switch {
		case strings.Contains(last, "phase-noheaders"):
			<-r.Context().Done()
		case strings.Contains(last, "phase-blank"):
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"content\":\" \\n\\t\"}}]}\n\n"))
			w.(http.Flusher).Flush()
			<-r.Context().Done()
		case strings.Contains(last, "phase-cut"):
			_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"content\":\"SENSITIVE-BODY\"}}]}\n"))
		default:
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"content\":\"SENSITIVE-BODY\"}}]}\n\n"))
			w.(http.Flusher).Flush()
			<-r.Context().Done()
		}
	}))
	defer upstream.Close()

	var logs lockedBuffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)

	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: "sensitive-token-value", Model: "sensitive-model-name"})
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := NewTaskAPIWithGenerated(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 150*time.Millisecond, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)

	create := func(id, request string) {
		body := `{"id":"` + id + `","botId":"abu","appId":"gen-` + id + `","name":"Fixture","request":"` + request + `","baseVersion":0}`
		generatedCall(t, g, "POST", "/api/app-drafts", testToken, body, 201)
	}
	for _, job := range []struct{ id, request, want string }{
		{"phases", "phase-timeout SENSITIVE-PROMPT", "model_timeout"},
		{"noh", "phase-noheaders SENSITIVE-PROMPT", "model_timeout"},
		{"blank", "phase-blank SENSITIVE-PROMPT", "model_timeout"},
		{"cut", "phase-cut SENSITIVE-PROMPT", "model_connection_failed"},
	} {
		create(job.id, job.request)
		if got := waitGeneratedTerminal(t, g, job.id); got.Status != "failed" || got.Error != job.want {
			t.Fatalf("%s: %+v", job.id, got)
		}
	}

	// A failed text task uses the same adapter but must not add a draft phase line.
	generatedCall(t, api, "POST", "/api/tasks", testToken, `{"id":"text","content":"text SENSITIVE-PROMPT"}`, 201)
	deadline := time.Now().Add(3 * time.Second)
	for {
		got := generatedCall(t, api, "GET", "/api/tasks/text", testToken, "", 200)
		if strings.Contains(got, `"error":"model_failed"`) {
			break
		}
		if strings.Contains(got, `"status":"completed"`) || time.Now().After(deadline) {
			t.Fatalf("text task did not fail: %s", got)
		}
		time.Sleep(5 * time.Millisecond)
	}

	var lines []string
	for _, line := range strings.Split(logs.String(), "\n") {
		if strings.Contains(line, "generated draft model stream failed") {
			lines = append(lines, line)
		}
	}
	if len(lines) != 4 {
		t.Fatalf("phase lines=%d: %q", len(lines), lines)
	}
	var sawHeaders, sawNoHeaders, sawText bool
	blankOnly := 0
	for _, line := range lines {
		if !strings.Contains(line, "reason=model_") || !strings.Contains(line, "total_ms=") {
			t.Fatalf("line=%q", line)
		}
		sawHeaders = sawHeaders || strings.Contains(line, "headers=seen@")
		sawNoHeaders = sawNoHeaders || strings.Contains(line, "headers=none")
		if strings.Contains(line, "first_text=seen@") {
			sawText = true
		}
		if strings.Contains(line, "headers=seen@") && strings.Contains(line, "first_text=none") {
			blankOnly++
		}
	}
	if !sawHeaders || !sawNoHeaders || !sawText {
		t.Fatalf("stages missing: headers=%v none=%v text=%v %q", sawHeaders, sawNoHeaders, sawText, lines)
	}
	// Only the reply that really carried text may mark the first-text stage; a blank delta
	// that ends in a timeout must stay none, exactly like the final empty-reply check.
	seenText := 0
	for _, line := range lines {
		if strings.Contains(line, "first_text=seen@") {
			seenText++
		}
	}
	if seenText != 1 || blankOnly != 2 {
		t.Fatalf("first_text stages wrong: seen=%d blank=%d %q", seenText, blankOnly, lines)
	}
	all := strings.Join(lines, "\n")
	for _, banned := range []string{"SENSITIVE", "sensitive-model-name", "sensitive-token-value", "127.0.0.1", "http://", "gen-"} {
		if strings.Contains(all, banned) {
			t.Fatalf("log leaked %q: %q", banned, lines)
		}
	}
}
