package model

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// newFailureClient points a real adapter at a local upstream so every failure class is
// produced by the production code path, not by a stub error.
func newFailureClient(t *testing.T, h http.HandlerFunc) *OpenAI {
	t.Helper()
	server := httptest.NewServer(h)
	t.Cleanup(server.Close)
	client, err := NewOpenAI(Config{BaseURL: server.URL, Model: "fixture", APIKey: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	return client
}

func completeWith(t *testing.T, client *OpenAI, ctx context.Context) error {
	t.Helper()
	_, err := client.Complete(ctx, []Message{{Role: "user", Content: "hello"}})
	if err == nil {
		t.Fatal("expected a failure")
	}
	return err
}

func TestFailureOfClassifiesCompletionFailures(t *testing.T) {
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
			name: "connection-reset",
			handle: func(w http.ResponseWriter, r *http.Request) {
				conn, _, err := w.(http.Hijacker).Hijack()
				if err != nil {
					t.Error(err)
					return
				}
				_ = conn.Close()
			},
			want: FailureConnection,
		},
		{
			name: "truncated-output",
			handle: func(w http.ResponseWriter, r *http.Request) {
				_, _ = w.Write([]byte(`{"choices":[{"message":{"role":"assistant","content":"partial"},"finish_reason":"length"}]}`))
			},
			want: FailureTruncated,
		},
		{
			name: "incomplete-output",
			handle: func(w http.ResponseWriter, r *http.Request) {
				_, _ = w.Write([]byte(`{"choices":[{"message":{"role":"assistant","content":"ignored","tool_calls":[{}]},"finish_reason":"tool_calls"}]}`))
			},
			want: FailureIncomplete,
		},
		{
			name: "invalid-response",
			handle: func(w http.ResponseWriter, r *http.Request) {
				_, _ = w.Write([]byte("secret-provider-error"))
			},
			want: FailureInvalidResponse,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			client := newFailureClient(t, tc.handle)
			err := completeWith(t, client, context.Background())
			got, status := FailureOf(err)
			if got != tc.want || status != tc.status {
				t.Fatalf("class=%v status=%d want %v/%d (error %q)", got, status, tc.want, tc.status, err)
			}
			if strings.Contains(err.Error(), "secret-provider-error") {
				t.Fatal("provider body leaked into the error")
			}
		})
	}
}

func TestFailureOfReportsTimeoutsAndCancellation(t *testing.T) {
	client := newFailureClient(t, func(w http.ResponseWriter, r *http.Request) {
		// Flush the header and withhold the body so the full-call deadline governs.
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		select {
		case <-r.Context().Done():
		case <-time.After(3 * time.Second):
		}
	})
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
	defer cancel()
	if got, _ := FailureOf(completeWith(t, client, ctx)); got != FailureTimeout {
		t.Fatalf("deadline class=%v", got)
	}
	canceled, stop := context.WithCancel(context.Background())
	stop()
	if got, _ := FailureOf(completeWith(t, client, canceled)); got != FailureCanceled {
		t.Fatalf("cancel class=%v", got)
	}
}

func TestFailureOfLeavesUnknownErrorsUnclassified(t *testing.T) {
	if got, status := FailureOf(nil); got != FailureUnknown || status != 0 {
		t.Fatalf("nil class=%v status=%d", got, status)
	}
	if got, _ := FailureOf(errStop{}); got != FailureUnknown {
		t.Fatalf("foreign error class=%v", got)
	}
}

type errStop struct{}

func (errStop) Error() string { return "foreign" }
