package model

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

// waitForCancel keeps a fixture handler alive until the client gives up, with a bounded tail
// so a broken test cannot hang the suite.
func waitForCancel(r *http.Request) {
	select {
	case <-r.Context().Done():
	case <-time.After(3 * time.Second):
	}
}

// TestStreamPhasesDistinguishAdapterStages pins the three stages an operator needs when a
// draft stream fails: no response headers, headers without reply text, and reply text without
// completion. Only ordering is asserted, never wall-clock constants.
func TestStreamPhasesDistinguishAdapterStages(t *testing.T) {
	cases := []struct {
		name        string
		handle      http.HandlerFunc
		wantHeaders bool
		wantText    bool
	}{
		{
			name: "no-headers",
			handle: func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.Copy(io.Discard, r.Body)
				waitForCancel(r)
			},
		},
		{
			name:        "headers-without-text",
			wantHeaders: true,
			handle: func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "text/event-stream")
				w.WriteHeader(http.StatusOK)
				w.(http.Flusher).Flush()
				for {
					select {
					case <-r.Context().Done():
						return
					case <-time.After(5 * time.Millisecond):
						_, _ = io.WriteString(w, ": keep-alive\n\n")
						w.(http.Flusher).Flush()
					}
				}
			},
		},
		{
			name: "text-without-completion",
			handle: func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "text/event-stream")
				w.WriteHeader(http.StatusOK)
				_, _ = io.WriteString(w, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
				w.(http.Flusher).Flush()
				waitForCancel(r)
			},
			wantHeaders: true,
			wantText:    true,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			client := newStreamClient(t, tc.handle)
			ctx, cancel := context.WithTimeout(context.Background(), 120*time.Millisecond)
			defer cancel()
			_, err := client.CompleteStreamBounded(ctx, []Message{{Role: "user", Content: "hi"}}, 4096, nil)
			if err == nil {
				t.Fatal("expected a failed stream")
			}
			if class, _ := FailureOf(err); class != FailureTimeout {
				t.Fatalf("class=%v err=%v", class, err)
			}
			phases, ok := StreamPhasesOf(err)
			if !ok {
				t.Fatalf("no phases attached: %v", err)
			}
			if phases.HeadersSeen != tc.wantHeaders || phases.TextSeen != tc.wantText {
				t.Fatalf("phases=%+v want headers=%v text=%v", phases, tc.wantHeaders, tc.wantText)
			}
			if phases.TotalMS <= 0 {
				t.Fatalf("total=%d", phases.TotalMS)
			}
			if tc.wantHeaders && (phases.HeadersMS < 0 || phases.HeadersMS > phases.TotalMS) {
				t.Fatalf("headers=%d total=%d", phases.HeadersMS, phases.TotalMS)
			}
			if tc.wantText && (phases.TextMS < phases.HeadersMS || phases.TextMS > phases.TotalMS) {
				t.Fatalf("headers=%d text=%d total=%d", phases.HeadersMS, phases.TextMS, phases.TotalMS)
			}
			if !tc.wantHeaders && phases.HeadersMS != 0 || !tc.wantText && phases.TextMS != 0 {
				t.Fatalf("unseen stage carries a duration: %+v", phases)
			}
		})
	}
}

// TestStreamPhasesOnlyDescribeFailedCalls keeps success free of observability data.
func TestStreamPhasesOnlyDescribeFailedCalls(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		streamText(t, w, "complete", "stop")
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	if _, err := client.CompleteStreamBounded(context.Background(), []Message{{Role: "user", Content: "hi"}}, 4096, nil); err != nil {
		t.Fatal(err)
	}
	if _, ok := StreamPhasesOf(nil); ok {
		t.Fatal("nil error reported phases")
	}
}

// TestStreamPhasesSkipWhitespaceOnlyText pins that a delta holding only blanks does not mark
// the first-text stage, because the final reply check treats such text as empty. The blanks
// themselves are still delivered, never filtered.
func TestStreamPhasesSkipWhitespaceOnlyText(t *testing.T) {
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, "data: {\"choices\":[{\"delta\":{\"content\":\" \\n\\t\"}}]}\n\n")
		w.(http.Flusher).Flush()
		waitForCancel(r)
	})
	var deltas []string
	ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancel()
	_, err := client.CompleteStreamBounded(ctx, []Message{{Role: "user", Content: "hi"}}, 4096, func(delta string) error {
		deltas = append(deltas, delta)
		return nil
	})
	if err == nil {
		t.Fatal("expected a failed stream")
	}
	if class, _ := FailureOf(err); class != FailureTimeout {
		t.Fatalf("class=%v err=%v", class, err)
	}
	phases, ok := StreamPhasesOf(err)
	if !ok || !phases.HeadersSeen {
		t.Fatalf("phases=%+v ok=%v", phases, ok)
	}
	if phases.TextSeen || phases.TextMS != 0 {
		t.Fatalf("blank text marked the first-text stage: %+v", phases)
	}
	if len(deltas) != 1 || strings.TrimSpace(deltas[0]) != "" {
		t.Fatalf("blank delta was filtered or duplicated: %q", deltas)
	}
}

// TestStreamPhasesStartClockAtFirstNonBlankDelta proves the stage is measured from the first
// delta that actually carries text, not from an earlier blank one. The handler is released by
// the callback, so both observations share the caller's timeline.
func TestStreamPhasesStartClockAtFirstNonBlankDelta(t *testing.T) {
	release := make(chan struct{})
	var wsAt, textAt time.Time
	client := newStreamClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, "data: {\"choices\":[{\"delta\":{\"content\":\"\\n\\t \"}}]}\n\n")
		w.(http.Flusher).Flush()
		<-release
		_, _ = io.WriteString(w, "data: {\"choices\":[{\"delta\":{\"content\":\"text\"}}]}\n\n")
		w.(http.Flusher).Flush()
		waitForCancel(r)
	})
	start := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), 700*time.Millisecond)
	defer cancel()
	_, err := client.CompleteStreamBounded(ctx, []Message{{Role: "user", Content: "hi"}}, 4096, func(delta string) error {
		if strings.TrimSpace(delta) == "" {
			wsAt = time.Now()
			time.Sleep(120 * time.Millisecond)
			close(release)
			return nil
		}
		textAt = time.Now()
		return nil
	})
	if err == nil {
		t.Fatal("expected a failed stream")
	}
	phases, ok := StreamPhasesOf(err)
	if !ok || !phases.TextSeen {
		t.Fatalf("phases=%+v ok=%v", phases, ok)
	}
	ws, text := wsAt.Sub(start).Milliseconds(), textAt.Sub(start).Milliseconds()
	if text-ws < 50 {
		t.Fatalf("fixture gap too small: ws=%d text=%d", ws, text)
	}
	if got := phases.TextMS; got < text-50 || got > text+50 {
		t.Fatalf("first-text clock started early: text_ms=%d ws=%d text=%d", got, ws, text)
	}
}
