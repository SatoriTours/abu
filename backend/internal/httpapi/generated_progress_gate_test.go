package httpapi

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// TestDraftProgressGateIsProcessWideAcrossSpaces keeps the documented process bound true when
// each account opens its own generated store: two spaces share the same gate, so the combined
// total refuses the next stream, and releasing it makes that space readable again.
func TestDraftProgressGateIsProcessWideAcrossSpaces(t *testing.T) {
	// Space A holds one open stream for the whole test.
	dirA := t.TempDir()
	gA := NewGenerated(filepath.Join(dirA, "generated.json"), testToken, nil)
	providerA := newProgressProvider(t)
	t.Cleanup(func() {
		closeOnce(providerA.releaseText)
		closeOnce(providerA.afterText)
	})
	apiA, err := newTaskAPI(filepath.Join(dirA, "tasks.json"), testToken, providerA, 5*time.Second, 5*time.Second, nil, gA)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { stopTaskAPI(t, apiA) })
	serverA := httptest.NewServer(gA)
	t.Cleanup(serverA.Close)
	generatedCall(t, gA, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	streamA := openProgress(t, serverA.Client(), serverA.URL, "draft", testToken)
	t.Cleanup(streamA.close)
	taskSignal(t, providerA.started)
	if phase := streamA.next(t); phase != "queued" && phase != "waiting" {
		t.Fatalf("space A first phase %q", phase)
	}

	// Space B has its own settled draft.
	dirB := t.TempDir()
	gB := NewGenerated(filepath.Join(dirB, "generated.json"), testToken, nil)
	providerB := &instantProvider{bundle: `{"index.html":"<h1>Reading</h1>","app.css":"","app.js":""}`}
	apiB, err := newTaskAPI(filepath.Join(dirB, "tasks.json"), testToken, providerB, 5*time.Second, 5*time.Second, nil, gB)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { stopTaskAPI(t, apiB) })
	serverB := httptest.NewServer(gB)
	t.Cleanup(serverB.Close)
	generatedCall(t, gB, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	deadline := time.Now().Add(2 * time.Second)
	for {
		if got := generatedCall(t, gB, "GET", "/api/app-drafts/draft", testToken, "", 200); strings.Contains(got, `"status":"ready"`) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("space B draft did not settle")
		}
		time.Sleep(5 * time.Millisecond)
	}

	t.Cleanup(func() {
		for len(progressGate) > 0 {
			<-progressGate
		}
	})
	pushed := 0
	for len(progressGate) < cap(progressGate) {
		progressGate <- struct{}{}
		pushed++
	}
	if status, body, contentType := progressResponse(t, serverB.Client(), serverB.URL, "draft", testToken); status != 503 ||
		!strings.Contains(body, `"error":"progress_unavailable"`) || strings.HasPrefix(contentType, "text/event-stream") {
		t.Fatalf("combined gate: %d %s %q", status, body, contentType)
	}

	// Releasing space A's slot and the manual fills frees the process gate again.
	streamA.close()
	for i := 0; i < pushed; i++ {
		<-progressGate
	}
	deadline = time.Now().Add(2 * time.Second)
	for len(progressGate) != 0 {
		if time.Now().After(deadline) {
			t.Fatalf("gate still held: %d", len(progressGate))
		}
		time.Sleep(time.Millisecond)
	}
	stream := openProgress(t, serverB.Client(), serverB.URL, "draft", testToken)
	defer stream.close()
	if phase := stream.next(t); phase != "ready" {
		t.Fatalf("space B after release: %q", phase)
	}
	stream.expectEOF(t)
}

// deadlineRecorder models what net/http does with a per-write deadline: once the deadline has
// expired, a write or flush reports an error instead of blocking forever.
type deadlineRecorder struct {
	mu         sync.Mutex
	deadline   time.Time
	flushDelay time.Duration
}

func (d *deadlineRecorder) Header() http.Header { return http.Header{} }
func (d *deadlineRecorder) WriteHeader(int)     {}
func (d *deadlineRecorder) SetWriteDeadline(at time.Time) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.deadline = at
	return nil
}
func (d *deadlineRecorder) Write(p []byte) (int, error) {
	if d.expired() {
		return 0, errors.New("write deadline exceeded")
	}
	return len(p), nil
}
func (d *deadlineRecorder) FlushError() error {
	time.Sleep(d.flushDelay)
	if d.expired() {
		return errors.New("write deadline exceeded")
	}
	return nil
}
func (d *deadlineRecorder) expired() bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	return !d.deadline.IsZero() && time.Now().After(d.deadline)
}
func (d *deadlineRecorder) currentDeadline() time.Time {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.deadline
}

// TestProgressWriteDeadlineCoversOnlyTheWrite pins the discipline: a short deadline is armed for
// the write and cleared afterwards, so idle waiting longer than the write deadline still allows
// the next event, while a genuinely slow write is reported instead of blocking.
func TestProgressWriteDeadlineCoversOnlyTheWrite(t *testing.T) {
	fast := &deadlineRecorder{}
	rc := http.NewResponseController(fast)
	if !writeProgressPhase(fast, rc, "waiting", 30*time.Millisecond) {
		t.Fatal("fast write failed")
	}
	if !fast.currentDeadline().IsZero() {
		t.Fatalf("write deadline still armed after success: %v", fast.currentDeadline())
	}
	time.Sleep(60 * time.Millisecond)
	if !writeProgressPhase(fast, rc, "receiving", 30*time.Millisecond) {
		t.Fatal("idle longer than the write deadline broke the next event")
	}

	slow := &deadlineRecorder{flushDelay: 80 * time.Millisecond}
	if writeProgressPhase(slow, http.NewResponseController(slow), "receiving", 20*time.Millisecond) {
		t.Fatal("slow write was not bounded")
	}
}

// TestDraftProgressIdleBeyondWriteDeadlineStillReachesTerminal runs the same discipline over a
// real HTTP response: the stream idles far longer than its configured write deadline, then still
// delivers the terminal phase.
func TestDraftProgressIdleBeyondWriteDeadlineStillReachesTerminal(t *testing.T) {
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	g.progressWrite = 40 * time.Millisecond
	g.progressLifetime = 3 * time.Second
	provider := newProgressProvider(t)
	t.Cleanup(func() {
		closeOnce(provider.releaseText)
		closeOnce(provider.afterText)
	})
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { stopTaskAPI(t, api) })
	server := httptest.NewServer(g)
	t.Cleanup(server.Close)
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	stream := openProgress(t, server.Client(), server.URL, "draft", testToken)
	defer stream.close()
	taskSignal(t, provider.started)
	if phase := stream.next(t); phase != "queued" && phase != "waiting" {
		t.Fatalf("first phase %q", phase)
	}
	time.Sleep(200 * time.Millisecond)
	close(provider.releaseText)
	for phase := stream.next(t); phase != "receiving"; phase = stream.next(t) {
	}
	close(provider.afterText)
	for {
		phase := stream.next(t)
		if phase == "ready" {
			break
		}
	}
	stream.expectEOF(t)
}
