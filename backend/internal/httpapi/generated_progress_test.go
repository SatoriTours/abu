package httpapi

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// progressProvider keeps one draft deliberately slow so every phase can be observed. Complete is
// immediate because it serves proposals; only the streamed draft path blocks.
type progressProvider struct {
	calls       atomic.Int32
	started     chan struct{}
	releaseText chan struct{}
	afterText   chan struct{}
	bundle      string
}

func newProgressProvider(t *testing.T) *progressProvider {
	t.Helper()
	return &progressProvider{
		started:     make(chan struct{}),
		releaseText: make(chan struct{}),
		afterText:   make(chan struct{}),
		bundle:      `{"index.html":"<h1>Reading</h1>","app.css":"","app.js":""}`,
	}
}

func (p *progressProvider) Complete(context.Context, []model.Message) (string, error) {
	return p.bundle, nil
}

func (p *progressProvider) CompleteStream(ctx context.Context, messages []model.Message, onDelta func(string) error) (string, error) {
	return p.CompleteStreamBounded(ctx, messages, 4096, onDelta)
}

func (p *progressProvider) CompleteStreamBounded(ctx context.Context, _ []model.Message, _ int, onDelta func(string) error) (string, error) {
	p.calls.Add(1)
	close(p.started)
	select {
	case <-p.releaseText:
	case <-ctx.Done():
		return "", ctx.Err()
	}
	if onDelta != nil {
		if err := onDelta("部分"); err != nil {
			return "", err
		}
	}
	select {
	case <-p.afterText:
	case <-ctx.Done():
		return "", ctx.Err()
	}
	return p.bundle, nil
}

type progressStream struct {
	resp   *http.Response
	reader *bufio.Reader
	cancel context.CancelFunc
}

func openProgress(t *testing.T, client *http.Client, base, id, token string) *progressStream {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	req, err := http.NewRequestWithContext(ctx, "GET", base+"/api/app-drafts/"+id+"/progress", nil)
	if err != nil {
		cancel()
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := client.Do(req)
	if err != nil {
		cancel()
		t.Fatalf("open progress: %v", err)
	}
	if resp.StatusCode != 200 {
		cancel()
		t.Fatalf("open progress: %d", resp.StatusCode)
	}
	if got := resp.Header.Get("Content-Type"); !strings.HasPrefix(got, "text/event-stream") {
		cancel()
		t.Fatalf("content type %q", got)
	}
	if got := resp.Header.Get("Cache-Control"); got != "no-store" {
		cancel()
		t.Fatalf("cache control %q", got)
	}
	return &progressStream{resp: resp, reader: bufio.NewReader(resp.Body), cancel: cancel}
}

func (s *progressStream) close() { s.cancel(); _ = s.resp.Body.Close() }

// next reads one event and checks the frozen wire shape: a single data line holding exactly the
// phase object, followed by a blank line and nothing else.
func (s *progressStream) next(t *testing.T) string {
	t.Helper()
	type result struct {
		phase string
		err   error
	}
	ch := make(chan result, 1)
	go func() {
		var data []string
		for {
			line, err := s.reader.ReadString('\n')
			if err != nil {
				ch <- result{err: err}
				return
			}
			line = strings.TrimSuffix(strings.TrimSuffix(line, "\n"), "\r")
			if line == "" {
				break
			}
			if !strings.HasPrefix(line, "data: ") {
				ch <- result{err: fmt.Errorf("unexpected event line %q", line)}
				return
			}
			data = append(data, strings.TrimPrefix(line, "data: "))
		}
		if len(data) != 1 {
			ch <- result{err: fmt.Errorf("event data lines %v", data)}
			return
		}
		var payload map[string]string
		if err := json.Unmarshal([]byte(data[0]), &payload); err != nil {
			ch <- result{err: fmt.Errorf("event body %q: %w", data[0], err)}
			return
		}
		if len(payload) != 1 || payload["phase"] == "" || strings.Contains(data[0], "token") {
			ch <- result{err: fmt.Errorf("event body %q", data[0])}
			return
		}
		ch <- result{phase: payload["phase"]}
	}()
	select {
	case r := <-ch:
		if r.err != nil {
			t.Fatalf("progress event: %v", r.err)
		}
		return r.phase
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for a progress event")
		return ""
	}
}

func (s *progressStream) expectEOF(t *testing.T) {
	t.Helper()
	type result struct{ err error }
	ch := make(chan result, 1)
	go func() {
		_, err := s.reader.ReadString('\n')
		ch <- result{err}
	}()
	select {
	case r := <-ch:
		if r.err == nil {
			t.Fatal("progress stream kept sending after its terminal phase")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("progress stream did not close after its terminal phase")
	}
}

const progressDraft = `{"id":"draft","botId":"abu","appId":"gen-reader","name":"阅读记录","request":"记录书名与页数","baseVersion":0}`

// TestDraftProgressStreamsObservedPhases follows one real draft through the frozen phase wire
// shape: actual first phase, waiting before any text, receiving only after real text, then the
// terminal ready (validating may be too short for a client to observe), and the stream closes.
func TestDraftProgressStreamsObservedPhases(t *testing.T) {
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	provider := newProgressProvider(t)
	defer func() {
		closeOnce(provider.releaseText)
		closeOnce(provider.afterText)
	}()
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	server := httptest.NewServer(g)
	defer server.Close()
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	stream := openProgress(t, server.Client(), server.URL, "draft", testToken)
	defer stream.close()

	order := []string{"queued", "waiting", "receiving", "validating", "ready"}
	var seen []string
	appendPhase := func(phase string) {
		t.Helper()
		if len(seen) > 0 && seen[len(seen)-1] == phase {
			t.Fatalf("duplicate phase %q in %v", phase, seen)
		}
		index := slicesIndex(order, phase)
		if index < 0 {
			t.Fatalf("unknown phase %q", phase)
		}
		if len(seen) > 0 && slicesIndex(order, seen[len(seen)-1]) >= index {
			t.Fatalf("regressed phase %q after %v", phase, seen)
		}
		seen = append(seen, phase)
	}
	appendPhase(stream.next(t))
	if seen[0] != "queued" && seen[0] != "waiting" {
		t.Fatalf("first phase %q is not the job's real phase", seen[0])
	}
	taskSignal(t, provider.started)
	if seen[0] == "queued" {
		appendPhase(stream.next(t))
	}
	if seen[len(seen)-1] != "waiting" {
		t.Fatalf("expected waiting before text, got %v", seen)
	}
	close(provider.releaseText)
	for seen[len(seen)-1] != "receiving" {
		appendPhase(stream.next(t))
	}
	close(provider.afterText)
	for {
		phase := stream.next(t)
		appendPhase(phase)
		if phase == "ready" {
			break
		}
	}
	stream.expectEOF(t)
	if provider.calls.Load() != 1 {
		t.Fatalf("progress endpoint changed model calls: %d", provider.calls.Load())
	}
	var job generatedJobView
	if err := json.Unmarshal([]byte(generatedCall(t, g, "GET", "/api/app-drafts/draft", testToken, "", 200)), &job); err != nil || job.Status != "ready" {
		t.Fatalf("job %+v err=%v", job, err)
	}
}

func slicesIndex(list []string, value string) int {
	for i, item := range list {
		if item == value {
			return i
		}
	}
	return -1
}

func closeOnce(ch chan struct{}) {
	select {
	case <-ch:
	default:
		close(ch)
	}
}

// instantProvider settles a draft immediately so terminal-first behaviour can be observed.
type instantProvider struct {
	bundle string
	calls  atomic.Int32
}

func (p *instantProvider) Complete(context.Context, []model.Message) (string, error) {
	p.calls.Add(1)
	return p.bundle, nil
}

func (p *instantProvider) CompleteStreamBounded(context.Context, []model.Message, int, func(string) error) (string, error) {
	p.calls.Add(1)
	return p.bundle, nil
}

func progressResponse(t *testing.T, client *http.Client, base, id, token string) (int, string, string) {
	t.Helper()
	req, err := http.NewRequest("GET", base+"/api/app-drafts/"+id+"/progress", nil)
	if err != nil {
		t.Fatal(err)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if err != nil {
		t.Fatal(err)
	}
	return resp.StatusCode, string(body), resp.Header.Get("Content-Type")
}

// TestDraftProgressRefusesBeforeStream keeps every refusal a normal HTTP response, so a client
// can fall back to manual refresh, and rejects proposals that have no draft phases.
func TestDraftProgressRefusesBeforeStream(t *testing.T) {
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	provider := &instantProvider{bundle: `{"index.html":"<h1>Reading</h1>","app.css":"","app.js":""}`}
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	server := httptest.NewServer(g)
	defer server.Close()

	if status, body, contentType := progressResponse(t, server.Client(), server.URL, "missing", testToken); status != 404 ||
		!strings.Contains(body, `"error":"generated_not_found"`) || strings.HasPrefix(contentType, "text/event-stream") {
		t.Fatalf("missing job: %d %s %q", status, body, contentType)
	}
	if status, body, _ := progressResponse(t, server.Client(), server.URL, "draft", "wrong-token"); status != 401 ||
		!strings.Contains(body, `"error":"unauthorized"`) {
		t.Fatalf("wrong token: %d %s", status, body)
	}

	generatedCall(t, g, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	generatedCall(t, g, "GET", "/api/app-drafts/draft", testToken, "", 200)
	generatedCall(t, g, "POST", "/api/generated-apps/gen-reader/proposals", testToken,
		`{"id":"suggest","botId":"abu","request":"add one","baseRevision":0}`, 404)
	deadline := time.Now().Add(2 * time.Second)
	var job generatedJobView
	for {
		if err := json.Unmarshal([]byte(generatedCall(t, g, "GET", "/api/app-drafts/draft", testToken, "", 200)), &job); err != nil {
			t.Fatal(err)
		}
		if job.Status == "ready" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("draft did not settle: %+v", job)
		}
		time.Sleep(5 * time.Millisecond)
	}
	generatedCall(t, g, "POST", "/api/app-drafts/draft/publish", testToken,
		`{"hash":"`+job.Hash+`","expectedVersion":0,"expectedRevision":0}`, 200)
	generatedCall(t, g, "POST", "/api/generated-apps/gen-reader/proposals", testToken,
		`{"id":"suggest","botId":"abu","request":"add one","baseRevision":0}`, 201)
	if status, body, contentType := progressResponse(t, server.Client(), server.URL, "suggest", testToken); status != 409 ||
		!strings.Contains(body, `"error":"progress_unavailable"`) || strings.HasPrefix(contentType, "text/event-stream") {
		t.Fatalf("proposal job: %d %s %q", status, body, contentType)
	}
}

// TestDraftProgressFollowsCancellation shows the terminal cancel phase and that the stream then
// closes, without a second model call.
func TestDraftProgressFollowsCancellation(t *testing.T) {
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	provider := newProgressProvider(t)
	defer func() {
		closeOnce(provider.releaseText)
		closeOnce(provider.afterText)
	}()
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	server := httptest.NewServer(g)
	defer server.Close()
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	stream := openProgress(t, server.Client(), server.URL, "draft", testToken)
	defer stream.close()
	taskSignal(t, provider.started)
	for phase := stream.next(t); phase != "waiting"; phase = stream.next(t) {
	}
	generatedCall(t, g, "POST", "/api/app-drafts/draft/cancel", testToken, "", 200)
	if phase := stream.next(t); phase != "cancelled" {
		t.Fatalf("terminal phase %q", phase)
	}
	stream.expectEOF(t)
	if provider.calls.Load() != 1 {
		t.Fatalf("model calls %d", provider.calls.Load())
	}
	if got := generatedCall(t, g, "GET", "/api/app-drafts/draft", testToken, "", 200); !strings.Contains(got, `"status":"cancelled"`) {
		t.Fatal(got)
	}
}

// TestDraftProgressTerminalFirstNeverRestarts opens progress on a finished draft: it reports the
// stored terminal phase once, closes, and causes no model call.
func TestDraftProgressTerminalFirstNeverRestarts(t *testing.T) {
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	provider := &instantProvider{bundle: `{"index.html":"<h1>Reading</h1>","app.css":"","app.js":""}`}
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	server := httptest.NewServer(g)
	defer server.Close()
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	deadline := time.Now().Add(2 * time.Second)
	for {
		if got := generatedCall(t, g, "GET", "/api/app-drafts/draft", testToken, "", 200); strings.Contains(got, `"status":"ready"`) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("draft did not settle")
		}
		time.Sleep(5 * time.Millisecond)
	}
	before := provider.calls.Load()
	for i := 0; i < 2; i++ {
		stream := openProgress(t, server.Client(), server.URL, "draft", testToken)
		if phase := stream.next(t); phase != "ready" {
			stream.close()
			t.Fatalf("first phase %q", phase)
		}
		stream.expectEOF(t)
		stream.close()
	}
	if provider.calls.Load() != before {
		t.Fatalf("progress restarted the model: %d -> %d", before, provider.calls.Load())
	}
}

// TestDraftProgressDisconnectLeavesWorkerRunning drops the stream mid-run: the job must still
// finish and store its result, because progress is a read-only observer.
func TestDraftProgressDisconnectLeavesWorkerRunning(t *testing.T) {
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	provider := newProgressProvider(t)
	defer func() {
		closeOnce(provider.releaseText)
		closeOnce(provider.afterText)
	}()
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 5*time.Second, 5*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	server := httptest.NewServer(g)
	defer server.Close()
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, progressDraft, 201)
	stream := openProgress(t, server.Client(), server.URL, "draft", testToken)
	taskSignal(t, provider.started)
	_ = stream.next(t)
	stream.close()
	close(provider.releaseText)
	close(provider.afterText)
	deadline := time.Now().Add(2 * time.Second)
	for {
		if got := generatedCall(t, g, "GET", "/api/app-drafts/draft", testToken, "", 200); strings.Contains(got, `"status":"ready"`) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("worker stopped with the observer")
		}
		time.Sleep(5 * time.Millisecond)
	}
	if provider.calls.Load() != 1 {
		t.Fatalf("model calls %d", provider.calls.Load())
	}
}

// TestHouseholdDraftProgressStaysInsideMember keeps the endpoint inside the space that owns the
// draft: another account cannot observe it even with the same job id.
func TestHouseholdDraftProgressStaysInsideMember(t *testing.T) {
	bundle := `{"index.html":"<h1>Reading</h1>","app.css":"","app.js":""}`
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(context.Context, []model.Message) (string, error) { return bundle, nil }), "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")
	apiRequest(t, env, "POST", "/api/app-drafts", alice, progressDraft, 201)
	deadline := time.Now().Add(3 * time.Second)
	for {
		var job generatedJobView
		if err := json.Unmarshal([]byte(apiRequest(t, env, "GET", "/api/app-drafts/draft", alice, "", 200)), &job); err != nil {
			t.Fatal(err)
		}
		if job.Status == "ready" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("draft did not settle: %+v", job)
		}
		time.Sleep(5 * time.Millisecond)
	}
	if status, body, contentType := progressResponse(t, env.server.Client(), env.server.URL, "draft", bob); status != 404 ||
		!strings.Contains(body, `"error":"generated_not_found"`) || strings.HasPrefix(contentType, "text/event-stream") {
		t.Fatalf("another member observed the draft: %d %s %q", status, body, contentType)
	}
	stream := openProgress(t, env.server.Client(), env.server.URL, "draft", alice)
	defer stream.close()
	if phase := stream.next(t); phase != "ready" {
		t.Fatalf("owner phase %q", phase)
	}
	stream.expectEOF(t)
}
