package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

const (
	readingIndex = `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="./app.css"></head><body><h1>阅读记录</h1><ul id="records"></ul><button id="add">记录</button><script src="./app.js"></script></body></html>`
	readingCSS   = `body{font-family:sans-serif}`
	readingJS    = `window.addEventListener("message",function(e){if(e.data!=="abu-generated-v1"||e.ports.length!==1)return;var port=e.ports[0];port.onmessage=function(m){var s=JSON.parse(m.data);if(s.document&&s.document.records){document.getElementById("records").textContent=s.document.records.map(function(r){return r.title}).join(",")}};port.start();port.postMessage(JSON.stringify(["read"]))})`
)

// generatedJourneyProvider returns a free-form three-file bundle for a draft and one replacement
// document for a data proposal, and counts every model call.
func generatedJourneyProvider(t *testing.T, calls *atomic.Int32) model.Completer {
	t.Helper()
	bundle, err := json.Marshal(map[string]string{"index.html": readingIndex, "app.css": readingCSS, "app.js": readingJS})
	if err != nil {
		t.Fatal(err)
	}
	return taskProviderFunc(func(_ context.Context, messages []model.Message) (string, error) {
		calls.Add(1)
		if strings.Contains(messages[0].Content, "DATA PROPOSAL") {
			return `{"document":{"records":[{"title":"新书"}]}}`, nil
		}
		return string(bundle), nil
	})
}

func journeyReady(t *testing.T, g http.Handler, id string) generatedJobView {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		var view generatedJobView
		if err := json.Unmarshal([]byte(generatedCall(t, g, "GET", "/api/app-drafts/"+id, testToken, "", 200)), &view); err != nil {
			t.Fatal(err)
		}
		switch view.Status {
		case "ready":
			return view
		case "failed", "interrupted", "cancelled":
			t.Fatalf("job %s ended %s (%s)", id, view.Status, view.Error)
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("job %s did not finish", id)
	return generatedJobView{}
}

func journeySession(t *testing.T, g http.Handler, app string) string {
	t.Helper()
	var issued struct {
		AppToken string
	}
	raw := generatedCall(t, g, "POST", "/api/generated-apps/"+app+"/session", testToken, "", 200)
	if err := json.Unmarshal([]byte(raw), &issued); err != nil || issued.AppToken == "" {
		t.Fatalf("application session %q: %v", raw, err)
	}
	return issued.AppToken
}

// TestGeneratedAppWorksWithoutModel covers the everyday path after installation: the model
// configuration is gone, yet the installed page still lists resources, opens a session, reads
// and writes confirmed data, while any new generation is refused instead of silently retried.
func TestGeneratedAppWorksWithoutModel(t *testing.T) {
	dir := t.TempDir()
	var calls atomic.Int32
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, generatedJourneyProvider(t, &calls), 2*time.Second, 2*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { stopTaskAPI(t, api) })
	const request = `{"id":"draft","botId":"abu","appId":"gen-reader","name":"阅读记录","request":"按书名和日期记录阅读页数，并列出当日合计","baseVersion":0}`
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, request, 201)
	draft := journeyReady(t, g, "draft")
	if draft.Manifest == nil || draft.Hash == "" {
		t.Fatalf("no verified draft: %+v", draft)
	}
	publish := `{"hash":"` + draft.Hash + `","expectedVersion":0,"expectedRevision":0}`
	generatedCall(t, g, "POST", "/api/app-drafts/draft/publish", testToken, publish, 200)
	session := journeySession(t, g, "gen-reader")
	const dataPath = "/api/generated-apps/gen-reader/data"
	const update = `{"mutationId":"m1","baseRevision":0,"document":{"records":[{"title":"第一本","pages":12}]}}`
	first := generatedCall(t, g, "PUT", dataPath, session, update, 200)

	// The model goes away; only the existing Go API remains.
	stopTaskAPI(t, api)

	catalog := generatedCall(t, g, "GET", "/api/generated-apps", testToken, "", 200)
	if !strings.Contains(catalog, `{"id":"gen-reader","name":"阅读记录","currentVersion":1`) {
		t.Fatalf("catalog changed without the model: %s", catalog)
	}
	if got := generatedCall(t, g, "GET", "/api/app-drafts", testToken, "", 200); !strings.Contains(got, `"modelConfigured":false`) {
		t.Fatalf("job list still claims a model: %s", got)
	}
	manifest := generatedCall(t, g, "GET", "/api/generated-apps/gen-reader/versions/1", testToken, "", 200)
	if !strings.Contains(manifest, draft.Hash) || !strings.Contains(manifest, `"version":1`) {
		t.Fatalf("installed manifest: %s", manifest)
	}
	for _, tc := range []struct{ path, body, mime string }{
		{"/api/generated-apps/gen-reader/versions/1/assets/index.html", readingIndex, "text/html; charset=utf-8"},
		{"/api/generated-apps/gen-reader/versions/1/assets/app.css", readingCSS, "text/css; charset=utf-8"},
		{"/api/generated-apps/gen-reader/versions/1/assets/app.js", readingJS, "text/javascript; charset=utf-8"},
	} {
		w := generatedRaw(g, "GET", tc.path, testToken, "")
		if w.Code != 200 || w.Body.String() != tc.body {
			t.Fatalf("%s: %d %q", tc.path, w.Code, w.Body.String())
		}
		assertResourceHeaders(t, tc.path, w, tc.mime)
	}
	// The page never holds the account token: a fresh application session keeps reading and
	// writing its own revision.
	reopened := journeySession(t, g, "gen-reader")
	if got := generatedCall(t, g, "GET", dataPath, reopened, "", 200); got != first {
		t.Fatalf("reopened page lost confirmed data: %s", got)
	}
	second := generatedCall(t, g, "PUT", dataPath, reopened, `{"mutationId":"m2","baseRevision":1,"document":{"records":[{"title":"第二本","pages":20}]}}`, 200)
	if !strings.Contains(second, `"revision":2`) || !strings.Contains(second, "第二本") {
		t.Fatalf("confirmed write: %s", second)
	}
	// A new generation or proposal is refused for lack of a model, never silently retried.
	for _, tc := range []struct{ path, body string }{
		{"/api/app-drafts", strings.Replace(request, "draft", "again", 1)},
		{"/api/generated-apps/gen-reader/proposals", `{"id":"suggest","botId":"abu","request":"加一本","baseRevision":2}`},
	} {
		w := generatedRaw(g, "POST", tc.path, testToken, tc.body)
		if w.Code != 503 || !strings.Contains(w.Body.String(), `"error":"generation_unavailable"`) {
			t.Fatalf("%s without a model: %d %s", tc.path, w.Code, w.Body.String())
		}
	}
	if calls.Load() != 1 {
		t.Fatalf("daily use called the model %d times", calls.Load())
	}
}

// TestGeneratedProposalNeedsConfirmationToWrite follows a chat data suggestion: the generated
// replacement is only a proposal, the person confirms it through the application data route, and
// the page then reads the very revision that confirmation returned.
func TestGeneratedProposalNeedsConfirmationToWrite(t *testing.T) {
	dir := t.TempDir()
	var calls atomic.Int32
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, generatedJourneyProvider(t, &calls), 2*time.Second, 2*time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { stopTaskAPI(t, api) })
	const request = `{"id":"draft","botId":"abu","appId":"gen-reader","name":"阅读记录","request":"记录阅读页数","baseVersion":0}`
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, request, 201)
	draft := journeyReady(t, g, "draft")
	generatedCall(t, g, "POST", "/api/app-drafts/draft/publish", testToken,
		`{"hash":"`+draft.Hash+`","expectedVersion":0,"expectedRevision":0}`, 200)
	session := journeySession(t, g, "gen-reader")
	const dataPath = "/api/generated-apps/gen-reader/data"
	current := generatedCall(t, g, "PUT", dataPath, session, `{"mutationId":"m1","baseRevision":0,"document":{"records":[{"title":"旧书"}]}}`, 200)

	generatedCall(t, g, "POST", "/api/generated-apps/gen-reader/proposals", testToken,
		`{"id":"suggest","botId":"abu","request":"把旧书换成新书","baseRevision":1}`, 201)
	suggestion := journeyReady(t, g, "suggest")
	if suggestion.Proposal == nil || suggestion.Proposal.BaseRevision != 1 || string(suggestion.Proposal.Document) != `{"records":[{"title":"新书"}]}` {
		t.Fatalf("proposal view: %+v", suggestion)
	}
	// Generating a suggestion still writes nothing.
	if got := generatedCall(t, g, "GET", dataPath, session, "", 200); got != current {
		t.Fatalf("proposal changed live data: %s", got)
	}
	// The native confirmation submits the reviewed replacement with its frozen base revision.
	confirm, err := json.Marshal(genUpdate{MutationID: "confirm", BaseRevision: suggestion.Proposal.BaseRevision, Document: suggestion.Proposal.Document})
	if err != nil {
		t.Fatal(err)
	}
	written := generatedCall(t, g, "PUT", dataPath, session, string(confirm), 200)
	var snapshot struct {
		Revision int64           `json:"revision"`
		Document json.RawMessage `json:"document"`
	}
	if err := json.Unmarshal([]byte(written), &snapshot); err != nil {
		t.Fatal(err)
	}
	if snapshot.Revision != 2 || string(snapshot.Document) != string(suggestion.Proposal.Document) {
		t.Fatalf("confirmation did not persist the reviewed document: %s", written)
	}
	// The page refresh sees exactly the confirmed revision and content.
	page := generatedCall(t, g, "GET", dataPath, session, "", 200)
	if page != written {
		t.Fatalf("page reads another revision: got %s want %s", page, written)
	}
	if retry := generatedCall(t, g, "PUT", dataPath, session, string(confirm), 200); retry != written {
		t.Fatalf("same confirmation bytes changed the revision: %s", retry)
	}
	// A second confirmation against the old revision must not overwrite newer data.
	generatedCall(t, g, "PUT", dataPath, session, `{"mutationId":"late","baseRevision":1,"document":{"records":[{"title":"过期"}]}}`, 409)
	if got := generatedCall(t, g, "GET", dataPath, session, "", 200); got != written {
		t.Fatalf("conflict overwrote confirmed data: %s", got)
	}
	if calls.Load() != 2 {
		t.Fatalf("model calls = %d, want one draft and one proposal", calls.Load())
	}
}

func generatedRaw(h http.Handler, method, path, token, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

// assertResourceHeaders pins the headers the native container relies on before it parses or
// caches a resource.
func assertResourceHeaders(t *testing.T, path string, w *httptest.ResponseRecorder, mime string) {
	t.Helper()
	for header, want := range map[string]string{
		"Content-Type":            mime,
		"Cache-Control":           "no-store",
		"X-Content-Type-Options":  "nosniff",
		"Content-Security-Policy": "default-src 'none'; sandbox",
	} {
		if got := w.Header().Get(header); got != want {
			t.Fatalf("%s: %s = %q, want %q", path, header, got, want)
		}
	}
}
