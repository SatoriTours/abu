package model

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

// TestDraftThinkingOnlyForMeasuredCombination is the differential wire test: the same call to a
// draft completion gains exactly one field when the measured combination is selected, and chat,
// plain text and every other target keep their original bytes.
func TestDraftThinkingOnlyForMeasuredCombination(t *testing.T) {
	var mu sync.Mutex
	var bodies []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, err := io.ReadAll(r.Body)
		if err != nil {
			t.Error(err)
		}
		mu.Lock()
		bodies = append(bodies, string(raw))
		mu.Unlock()
		if !strings.Contains(string(raw), `"stream":true`) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = io.WriteString(w, `{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}`)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, `data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}

data: [DONE]

`)
	}))
	defer server.Close()
	client, err := NewOpenAI(Config{BaseURL: server.URL, Model: "group/deepseek-flash-4.1", APIKey: "local-test-key"})
	if err != nil {
		t.Fatal(err)
	}
	messages := []Message{{Role: "user", Content: "hi"}}
	original := draftThinkingTarget
	t.Cleanup(func() { draftThinkingTarget = original })
	draftThinkingTarget = func(string, string) bool { return true }

	if _, err := client.CompleteStreamBounded(context.Background(), messages, 4096, nil); err != nil {
		t.Fatal(err)
	}
	// The same measured target with a chat callback must not gain the field: selection is the
	// combination and the draft path, never the presence of an onDelta callback.
	if _, err := client.CompleteStream(context.Background(), messages, func(string) error { return nil }); err != nil {
		t.Fatal(err)
	}
	if _, err := client.Complete(context.Background(), messages); err != nil {
		t.Fatal(err)
	}
	draftThinkingTarget = func(string, string) bool { return false }
	if _, err := client.CompleteStreamBounded(context.Background(), messages, 4096, nil); err != nil {
		t.Fatal(err)
	}

	if len(bodies) != 4 {
		t.Fatalf("bodies=%d", len(bodies))
	}
	draft, chat, plain, unverified := bodies[0], bodies[1], bodies[2], bodies[3]
	const extra = `,"thinking":{"type":"disabled"}`
	if !strings.HasSuffix(draft, extra+"}") {
		t.Fatalf("draft body lacks the extra field: %s", draft)
	}
	if draft != unverified[:len(unverified)-1]+extra+"}" {
		t.Fatalf("verified draft differs beyond the extra field:\n%s\n%s", draft, unverified)
	}
	for name, body := range map[string]string{"chat": chat, "plain": plain, "unverified": unverified} {
		if strings.Contains(body, "thinking") {
			t.Fatalf("%s body gained the field: %s", name, body)
		}
	}
	for name, body := range map[string]string{"draft": draft, "chat": chat, "plain": plain, "unverified": unverified} {
		var decoded map[string]json.RawMessage
		if err := json.Unmarshal([]byte(body), &decoded); err != nil {
			t.Fatalf("%s body: %v", name, err)
		}
		want := 3
		if name == "draft" {
			want = 4
		}
		if len(decoded) != want {
			t.Fatalf("%s body keys=%d: %s", name, len(decoded), body)
		}
		if string(decoded["stream"]) != "true" && name != "plain" {
			t.Fatalf("%s stream flag: %s", name, body)
		}
	}
}

// TestDraftThinkingTargetMatchesRecordedCombination pins the recorded service and model, including
// URL normalization, and proves nothing else selects the field.
func TestDraftThinkingTargetMatchesRecordedCombination(t *testing.T) {
	original := draftThinkingTarget
	defer func() { draftThinkingTarget = original }()
	cases := []struct {
		base, model string
		want        bool
	}{
		{"https://magpie.home.jimxl.com/v1", "group/deepseek-flash-4.1", true},
		{"https://magpie.home.jimxl.com/v1/", "group/deepseek-flash-4.1", true},
		{"https://magpie.home.jimxl.com/v1", "group/deepseek-flash-4.2", false},
		{"https://magpie.home.jimxl.com/openai/v1", "group/deepseek-flash-4.1", false},
		{"https://other.example/v1", "group/deepseek-flash-4.1", false},
	}
	for _, tc := range cases {
		client, err := NewOpenAI(Config{BaseURL: tc.base, Model: tc.model, APIKey: "local-test-key"})
		if err != nil {
			t.Fatal(err)
		}
		if got := client.draftThinking(); got != tc.want {
			t.Fatalf("%s %s = %v, want %v (normalized %q)", tc.base, tc.model, got, tc.want, client.baseURL)
		}
	}
}
