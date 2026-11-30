package model

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

// streamText sends one SSE text frame and flushes it so the client sees the reply before
// the response body ends.
func streamText(t *testing.T, w http.ResponseWriter, content, finish string) {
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

// TestDraftStreamKeepsChatReplyCapOutOfTheWay pins that a bounded stream may carry more than
// one chat turn while the chat path keeps its own 16000-rune limit.
func TestDraftStreamKeepsChatReplyCapOutOfTheWay(t *testing.T) {
	long := strings.Repeat("好", MaxReplyRunes+4000)
	handler := func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, long, "stop")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	}
	t.Run("chat-cap-still-applies", func(t *testing.T) {
		client := newStreamClient(t, handler)
		if _, err := client.CompleteStream(context.Background(), []Message{{Role: "user", Content: "hi"}}, nil); err == nil {
			t.Fatal("chat stream accepted more than MaxReplyRunes")
		}
	})
	t.Run("draft-budget-accepts", func(t *testing.T) {
		client := newStreamClient(t, handler)
		got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 768<<10, nil)
		if err != nil || got != long {
			t.Fatalf("runes=%d err=%v", utf8.RuneCountInString(got), err)
		}
	})
}

func TestDraftStreamStopsAtItsOwnBound(t *testing.T) {
	long := strings.Repeat("好", 4000)
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		for i := 0; i < 3; i++ {
			streamText(t, w, long, "")
		}
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 1000, nil)
	if err == nil || got != "" {
		t.Fatalf("result=%q err=%v", got, err)
	}
	if class, _ := FailureOf(err); class != FailureInvalidResponse {
		t.Fatalf("over-bound class=%v", class)
	}
}

// TestDraftStreamReportsEarlyDeltas shows the reply starts flowing before the body ends,
// which is the whole point of streaming a draft.
func TestDraftStreamReportsEarlyDeltas(t *testing.T) {
	first := make(chan struct{})
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, "early", "")
		select {
		case <-first:
		case <-time.After(3 * time.Second):
		}
		streamText(t, w, "late", "stop")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	var deltas []string
	got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 4096, func(delta string) error {
		deltas = append(deltas, delta)
		if delta == "early" {
			close(first)
		}
		return nil
	})
	if err != nil || got != "earlylate" || len(deltas) != 2 {
		t.Fatalf("result=%q deltas=%v err=%v", got, deltas, err)
	}
}

func TestDraftStreamClassifiesFailures(t *testing.T) {
	stop := "data: [DONE]\n\n"
	for _, tc := range []struct {
		name   string
		handle http.HandlerFunc
		want   Failure
		status int
	}{
		{
			name: "upstream-status",
			handle: func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(http.StatusGatewayTimeout)
				_, _ = w.Write([]byte("secret-provider-error"))
			},
			want: FailureStatus, status: 504,
		},
		{
			name: "cut-before-finish",
			handle: func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "text/event-stream")
				_, _ = io.WriteString(w, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n")
			},
			want: FailureConnection,
		},
		{
			name: "provider-length",
			handle: func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "text/event-stream")
				streamText(t, w, "partial", "length")
				_, _ = io.WriteString(w, stop)
			},
			want: FailureTruncated,
		},
		{
			name: "invalid-chunk",
			handle: func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "text/event-stream")
				_, _ = io.WriteString(w, "data: not-json-secret\n\n"+stop)
			},
			want: FailureInvalidResponse,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			client := newStreamClient(t, tc.handle)
			got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 768<<10, nil)
			if err == nil || got != "" {
				t.Fatalf("result=%q err=%v", got, err)
			}
			class, status := FailureOf(err)
			if class != tc.want || status != tc.status {
				t.Fatalf("class=%v status=%d want %v/%d (%v)", class, status, tc.want, tc.status, err)
			}
			if strings.Contains(err.Error(), "secret") {
				t.Fatalf("provider text leaked: %v", err)
			}
		})
	}
}

func TestDraftStreamRejectsInvalidBound(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		t.Error("provider contacted for an invalid bound")
	})
	if _, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 0, nil); err == nil {
		t.Fatal("accepted a zero bound")
	}
}

// TestStreamKeepsFirstTerminalReason pins that a later stop frame cannot turn a reply the
// provider already marked as cut into success.
func TestStreamKeepsFirstTerminalReason(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, "{\"a\":1}", "length")
		streamText(t, w, "", "stop")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 4096, nil)
	if err == nil || got != "" {
		t.Fatalf("result=%q err=%v", got, err)
	}
	if class, _ := FailureOf(err); class != FailureTruncated {
		t.Fatalf("class=%v err=%v", class, err)
	}
}

// TestStreamRejectsTextAfterTerminalFrame pins that a reply cannot be completed by a frame
// that arrives after the one carrying the terminal reason.
func TestStreamRejectsTextAfterTerminalFrame(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, "{\"a\":1", "stop")
		streamText(t, w, "}", "")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	var deltas []string
	got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 4096, func(delta string) error {
		deltas = append(deltas, delta)
		return nil
	})
	if err == nil || got != "" {
		t.Fatalf("result=%q err=%v", got, err)
	}
	if class, _ := FailureOf(err); class != FailureInvalidResponse {
		t.Fatalf("class=%v err=%v", class, err)
	}
	for _, delta := range deltas {
		if strings.Contains(delta, "}") && delta != "{\"a\":1" {
			t.Fatalf("post-terminal text delivered: %v", deltas)
		}
	}
}

func TestStreamRejectsSecondTerminalReason(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, "complete", "stop")
		streamText(t, w, "", "stop")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 4096, nil)
	if err == nil || got != "" {
		t.Fatalf("result=%q err=%v", got, err)
	}
	if class, _ := FailureOf(err); class != FailureInvalidResponse {
		t.Fatalf("class=%v err=%v", class, err)
	}
}

// TestStreamAllowsQuietFramesAfterTerminal keeps the legal tail: usage-only choices, comments,
// blank lines and the sentinel are not reply text.
func TestStreamAllowsQuietFramesAfterTerminal(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, "final", "stop")
		_, _ = io.WriteString(w, ": keep-alive\n\n")
		_, _ = io.WriteString(w, "data: {\"choices\":[],\"usage\":{\"total_tokens\":3}}\n\n")
		_, _ = io.WriteString(w, "\n")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	got, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 4096, nil)
	if err != nil || got != "final" {
		t.Fatalf("result=%q err=%v", got, err)
	}
	if got, err := client.CompleteStream(context.Background(), []Message{{Role: "user", Content: "hi"}}, nil); err != nil || got != "final" {
		t.Fatalf("chat result=%q err=%v", got, err)
	}
}
