package httpapi

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// TestGeneratedDraftFailureReasonsStayDistinguishable drives real failed drafts through the
// existing single worker and the production adapter. Each materially different upstream
// outcome must persist its own sanitized reason, because a stored "model_failed" cannot tell
// a gateway status from a reset connection, a truncated reply or an unusable body.
func TestGeneratedDraftFailureReasonsStayDistinguishable(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []model.Message `json:"messages"`
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) == 0 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		last := body.Messages[len(body.Messages)-1].Content
		switch {
		case strings.Contains(last, "gateway"):
			w.WriteHeader(http.StatusGatewayTimeout)
			_, _ = w.Write([]byte("secret-provider-error"))
		case strings.Contains(last, "reset"):
			if conn, _, err := w.(http.Hijacker).Hijack(); err == nil {
				_ = conn.Close()
			}
		case strings.Contains(last, "truncate"):
			w.Header().Set("Content-Type", "text/event-stream")
			_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"},\"finish_reason\":\"length\"}]}\n\n"))
			_, _ = w.Write([]byte("data: [DONE]\n\n"))
		case strings.Contains(last, "garbage"):
			w.Header().Set("Content-Type", "text/event-stream")
			_, _ = w.Write([]byte("data: secret-provider-error\n\n"))
			_, _ = w.Write([]byte("data: [DONE]\n\n"))
		case strings.Contains(last, "ratelimit"):
			w.WriteHeader(http.StatusTooManyRequests)
		default:
			w.WriteHeader(http.StatusBadRequest)
		}
	}))
	defer upstream.Close()
	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: "fixture", Model: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := NewTaskAPIWithGenerated(filepath.Join(dir, "tasks.json"), testToken, provider, 2*time.Second, 2*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)

	jobs := []struct{ id, app, request, want string }{
		{"gateway", "gen-gateway", "gateway failure", "model_http_504"},
		{"reset", "gen-reset", "reset failure", "model_connection_failed"},
		{"truncate", "gen-truncate", "truncate failure", "model_output_truncated"},
		{"garbage", "gen-garbage", "garbage failure", "model_invalid_response"},
		{"ratelimit", "gen-ratelimit", "ratelimit failure", "model_http_429"},
	}
	for _, job := range jobs {
		body := `{"id":"` + job.id + `","botId":"abu","appId":"` + job.app + `","name":"Fixture","request":"` + job.request + `","baseVersion":0}`
		generatedCall(t, g, "POST", "/api/app-drafts", testToken, body, 201)
	}
	got := make(map[string]string, len(jobs))
	for _, job := range jobs {
		j := waitGeneratedTerminal(t, g, job.id)
		if j.Status != "failed" || j.Manifest != nil {
			t.Fatalf("%s: %+v", job.id, j)
		}
		if j.Error != job.want {
			t.Fatalf("%s reason=%q want %q", job.id, j.Error, job.want)
		}
		if strings.Contains(j.Error, "secret") {
			t.Fatalf("%s reason leaked provider text: %q", job.id, j.Error)
		}
		if other, ok := got[j.Error]; ok {
			t.Fatalf("%s and %s share the same opaque reason %q", job.id, other, j.Error)
		}
		got[j.Error] = job.id
	}
}
