package model

import (
	"context"
	"io"
	"net/http"
	"testing"
	"time"
)

// TestStreamPhasesReportFramesAndAuxiliaryDeltas separates "the upstream produced complete SSE
// frames but no reply text" from "not even one frame arrived". Both stay silent failures; the
// booleans describe only what the adapter read, never an upstream cause.
func TestStreamPhasesReportFramesAndAuxiliaryDeltas(t *testing.T) {
	cases := []struct {
		name                          string
		body                          string
		wantFrames, wantAux, wantText bool
	}{
		{"keepalive-comments-only", ": keep-alive\n\n", false, false, false},
		{"role-only-delta", `data: {"choices":[{"delta":{"role":"assistant"}}]}

`, true, true, false},
		{"usage-only-frame", `data: {"choices":[]}

`, true, true, false},
		{"finish-only-frame", `data: {"choices":[{"delta":{},"finish_reason":null}]}

`, true, true, false},
		{"text-delta", `data: {"choices":[{"delta":{"content":"hello"}}]}

`, true, false, true},
		{"done-only", "data: [DONE]\n\n", true, false, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "text/event-stream")
				w.WriteHeader(http.StatusOK)
				_, _ = io.WriteString(w, tc.body)
				w.(http.Flusher).Flush()
				waitForCancel(r)
			})
			ctx, cancel := context.WithTimeout(context.Background(), 120*time.Millisecond)
			defer cancel()
			_, err := client.CompleteStreamBounded(ctx, []Message{{Role: "user", Content: "hi"}}, 4096, nil)
			if err == nil {
				t.Fatal("expected a failed stream")
			}
			phases, ok := StreamPhasesOf(err)
			if !ok {
				t.Fatal("no phases")
			}
			if phases.FramesSeen != tc.wantFrames || phases.AuxSeen != tc.wantAux || phases.TextSeen != tc.wantText {
				t.Fatalf("frames=%v aux=%v text=%v", phases.FramesSeen, phases.AuxSeen, phases.TextSeen)
			}
		})
	}
}
