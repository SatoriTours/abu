package model

import (
	"io"
	"net/http"
	"testing"
	"time"
)

// TestChunkedHeartbeatStreamDeliversText is the one local fixture this diagnosis needed: a
// spec-conforming stream split across writes, with a comment heartbeat, a role-only delta, an
// empty usage frame and a multi-byte character split between writes, followed by ordinary text
// and a stop. It fails if the adapter only accepts text after a whole event or a whole body
// arrived, which would make "first_text=none" an artifact of framing rather than of the upstream.
func TestChunkedHeartbeatStreamDeliversText(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		flush := w.(http.Flusher)
		write := func(parts ...string) {
			for _, part := range parts {
				_, _ = io.WriteString(w, part)
				flush.Flush()
				time.Sleep(time.Millisecond)
			}
		}
		write(": keep-alive\n", "\n")
		write(`data: {"choices":[{"delta":{"role":"assistant"}}]}`, "\n", "\n")
		write(`data: {"choices":[]}` + "\n\n")
		// The opening quote, the three bytes of one character and the closing syntax arrive in
		// separate writes, so no read boundary can be mistaken for an event boundary.
		write(`data: {"choices":[{"delta":{"content":"`+"\xe9"+"\x98"+"\x85"+`"}}]}`, "\n", "\n")
		write(`data: {"choices":[{"delta":{"content":"`+"读"+`"},"finish_reason":"stop"}]}`, "\n\n")
		write("data: [DONE]\n\n")
	})
	var deltas []string
	got, err := client.CompleteStreamBounded(t.Context(), []Message{{Role: "user", Content: "hi"}}, 4096, func(delta string) error {
		deltas = append(deltas, delta)
		return nil
	})
	if err != nil || got != "阅读" {
		t.Fatalf("result=%q err=%v", got, err)
	}
	if len(deltas) != 2 || deltas[0] != "阅" || deltas[1] != "读" {
		t.Fatalf("deltas=%v", deltas)
	}
}
