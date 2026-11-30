package httpapi

import (
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// TestFailedDraftStreamLogsFrameProgress pins the two booleans added for the silent-stream case:
// they tell an operator whether the adapter read complete SSE frames (and whether any carried an
// auxiliary delta but no text) without recording content, ids, addresses or header values.
func TestFailedDraftStreamLogsFrameProgress(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []model.Message `json:"messages"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) == 0 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		if strings.Contains(body.Messages[len(body.Messages)-1].Content, "phase-frames") {
			_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n"))
		} else {
			_, _ = w.Write([]byte(": keep-alive\n\n"))
		}
		w.(http.Flusher).Flush()
		<-r.Context().Done()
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
	api, err := NewTaskAPIWithGenerated(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 90*time.Millisecond, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	for _, job := range []struct{ id, request string }{
		{"frames", "phase-frames SENSITIVE-PROMPT"},
		{"quiet", "phase-quiet SENSITIVE-PROMPT"},
	} {
		payload := `{"id":"` + job.id + `","botId":"abu","appId":"gen-` + job.id + `","name":"Fixture","request":"` + job.request + `","baseVersion":0}`
		generatedCall(t, g, "POST", "/api/app-drafts", testToken, payload, 201)
		if got := waitGeneratedTerminal(t, g, job.id); got.Status != "failed" || got.Error != "model_timeout" {
			t.Fatalf("%s: %+v", job.id, got)
		}
	}
	lines := map[string]string{}
	for _, line := range strings.Split(logs.String(), "\n") {
		if strings.Contains(line, "generated draft model stream failed") {
			if strings.Contains(line, "frames=true") {
				lines["frames"] = line
			} else {
				lines["quiet"] = line
			}
		}
	}
	if len(lines) != 2 {
		t.Fatalf("lines=%v", lines)
	}
	for _, want := range []string{"first_text=none", "frames=true", "aux=true", "headers=seen@", "total_ms="} {
		if !strings.Contains(lines["frames"], want) {
			t.Fatalf("frame line lost %q: %q", want, lines["frames"])
		}
	}
	for _, want := range []string{"first_text=none", "frames=false", "aux=false"} {
		if !strings.Contains(lines["quiet"], want) {
			t.Fatalf("quiet line lost %q: %q", want, lines["quiet"])
		}
	}
	all := lines["frames"] + lines["quiet"]
	for _, banned := range []string{"SENSITIVE", "sensitive-model-name", "sensitive-token-value", "127.0.0.1", "http://", "gen-"} {
		if strings.Contains(all, banned) {
			t.Fatalf("log leaked %q", banned)
		}
	}
}
