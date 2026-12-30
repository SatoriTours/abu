package httpapi

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestStage5FoldersQuestionSearchAndUploadReceipt(t *testing.T) {
	var calls atomic.Int32
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(context.Context, []model.Message) (string, error) {
		calls.Add(1)
		return "unexpected", nil
	}), "")
	alice := registerMember(t, env, "alice", "fixture-password")
	bob := registerMember(t, env, "bob", "fixture-password")
	call := func(method, path, body string, status int) string {
		t.Helper()
		return apiRequest(t, env, method, "/api/chat/documents"+path, alice, body, status)
	}
	call("POST", "/folders", `{"id":"work","name":"Work"}`, 201)
	var docs []documentInfo
	for i, text := range []string{strings.Repeat("unrelated ", 60) + "The orbital assay uses a graphite marker.", "The orbital assay calibration is daily."} {
		doc := groupFeatureJSON[documentInfo](t, call("POST", fmt.Sprintf("?scope=library&folder=work&uploadId=file%d&name=fixture%d.txt", i, i), text, 201))
		if doc.FolderID != "work" {
			t.Fatalf("folder: %+v", doc)
		}
		docs = append(docs, doc)
	}
	matched := call("GET", "/search?scope=library&folder=work&mode=question&q="+url.QueryEscape("How is the orbital assay calibrated?"), "", 200)
	if !strings.Contains(matched, "fixture0.txt") || !strings.Contains(matched, "fixture1.txt") || !strings.Contains(matched, "graphite marker") {
		t.Fatalf("multi-document question: %s", matched)
	}
	foreign := apiRequest(t, env, "GET", "/api/chat/documents/search?scope=library&q=orbital&mode=question", bob, "", 200)
	if strings.Contains(foreign, "fixture") || calls.Load() != 0 {
		t.Fatal("cross-account leakage or implicit model call")
	}
	call("DELETE", "/folders/work", `{"revision":1}`, 409)
	call("PUT", "/folder-moves/"+docs[0].ID, `{"folderId":"","previous":"work"}`, 200)
	call("DELETE", "/"+docs[1].ID+"?scope=library", "", 200)
	call("DELETE", "/folders/work", `{"revision":1}`, 200)
	call("POST", "?scope=library&folder=work&uploadId=file1&name=fixture1.txt", "The orbital assay calibration is daily.", 409)
	call("POST", "/folders", `{"id":"work","name":"Work"}`, 409)
}

func TestStage5MemoryLifecycleTemporaryAndPrompts(t *testing.T) {
	var calls atomic.Int32
	prompt := make(chan string, 8)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		prompt <- string(raw)
		calls.Add(1)
		fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}]}`)
	}))
	defer upstream.Close()
	p, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, APIKey: "fixture", Model: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	env := newHouseholdEnv(t, t.TempDir(), p, "")
	alice := registerMember(t, env, "alice", "fixture-password")
	bob := registerMember(t, env, "bob", "fixture-password")
	call := func(method, path, body string, status int) string {
		t.Helper()
		return apiRequest(t, env, method, "/api/chat/"+path, alice, body, status)
	}
	call("POST", "messages", `{"id":"reference","content":"source message"}`, 201)
	call("POST", "memories", `{"botId":"abu","sessionId":"default","sourceMessageId":"reference","id":"left","text":"graphite reference","category":"work","tags":["fixture"]}`, 201)
	call("POST", "memories", `{"botId":"abu","id":"right","text":"expired-fixture","category":"work","expiresAt":1}`, 201)
	call("POST", "memories", `{"botId":"abu","id":"third","text":"other active work","category":"work"}`, 201)
	if body := call("GET", "memories?q=graphite&tag=fixture", "", 200); !strings.Contains(body, `"conflicts":["third"]`) || strings.Contains(body, "expired-fixture") {
		t.Fatalf("memory filters/conflicts: %s", body)
	}
	if source := call("GET", "memories/left/source?sessionId=default", "", 200); !strings.Contains(source, "source message") {
		t.Fatal(source)
	}
	call("PUT", "memory-settings", `{"botId":"abu","enabled":true,"revision":0}`, 200)
	call("POST", "sessions", `{"id":"temp","temporary":true,"title":"Temporary"}`, 201)
	call("POST", "messages", `{"id":"temp-text","sessionId":"temp","content":"我喜欢列表式回复"}`, 201)
	call("POST", "replies", `{"messageId":"temp-text","sessionId":"temp","runId":"temp-reply"}`, 200)
	if got := <-prompt; strings.Contains(got, "savedMemory") {
		t.Fatalf("temporary read memory: %s", got)
	}
	call("POST", "messages", `{"id":"remember","sessionId":"temp","content":"记住：never store this"}`, 409)
	call("GET", "memories?sessionId=temp", "", 409)
	call("POST", "memories", `{"botId":"abu","id":"leak","sessionId":"temp","sourceMessageId":"temp-text","text":"copy"}`, 409)
	call("POST", "sessions/temp/branch", `{"id":"temp-branch","messageId":"temp-text","part":"question"}`, 201)
	call("GET", "memories?sessionId=temp-branch", "", 409)
	call("POST", "messages", `{"id":"normal","content":"A normal question"}`, 201)
	call("POST", "replies", `{"messageId":"normal","runId":"normal-reply"}`, 200)
	if got := <-prompt; !strings.Contains(got, "graphite reference") || strings.Contains(got, "expired-fixture") {
		t.Fatalf("ordinary expiry check: %s", got)
	}
	merge := `{"botId":"abu","sourceId":"third","revision":1,"sourceRevision":1,"text":"user reviewed merge"}`
	result := call("POST", "memories/left/merge", merge, 200)
	if retry := call("POST", "memories/left/merge", merge, 200); retry != result {
		t.Fatal("a retried merge must return the original result")
	}
	call("POST", "memories/left/merge", `{"botId":"abu","sourceId":"third","revision":1,"sourceRevision":1,"text":"stale merge"}`, 409)
	call("POST", "memories", `{"botId":"abu","id":"third","text":"other active work","category":"work"}`, 409)
	call("DELETE", "messages/reference", "", 200)
	call("GET", "memories/left/source", "", 404)
	call("DELETE", "memories/left", `{"botId":"abu","revision":2}`, 200)
	call("POST", "memories/left/merge", merge, 409)
	call("POST", "prompts", `{"id":"prompt","name":"Ask","text":"do not auto run","revision":0}`, 200)
	if row := apiRequest(t, env, "GET", "/api/chat/prompts", bob, "", 200); strings.Contains(row, "auto run") {
		t.Fatal("prompt leaked to another account")
	}
	call("DELETE", "prompts/prompt", `{"revision":1}`, 200)
	call("POST", "prompts", `{"id":"prompt","name":"Ask","text":"do not auto run","revision":0}`, 409)
	if calls.Load() != 2 {
		t.Fatalf("unexpected model calls: %d", calls.Load())
	}
}

func TestStage5GroupKnowledgeWithdrawAndMembership(t *testing.T) {
	stub := groupFeatureModel{"knowledge-destination", make(chan groupFeatureCall, 8)}
	env := newHouseholdEnv(t, t.TempDir(), stub, "")
	alice := registerMember(t, env, "alice", "fixture-password")
	bob := registerMember(t, env, "bob", "fixture-password")
	path := groupFeatureRoom(t, env, alice, bob)
	call := func(method, suffix, body string, status int) string {
		t.Helper()
		return apiRequest(t, env, method, path+suffix, alice, body, status)
	}
	call("POST", "/actions", `{"op":"mode","mode":"mentions"}`, 200)
	call("POST", "/messages", `{"id":"private-history","text":"unrelated group history"}`, 201)
	for _, name := range []string{"one", "two"} {
		call("POST", "/attachments/"+name+"?name="+name+".txt", "The orbital assay source "+name, 201)
		call("POST", "/messages", fmt.Sprintf(`{"id":%q,"attachment":%q}`, "publish-"+name, name), 201)
	}
	page := groupFeatureJSON[groupFeaturePage](t, call("GET", "?page=latest", "", 200))
	for i := range 33 {
		id := fmt.Sprintf("filler-%02d", i)
		call("POST", "/attachments/"+id+"?name="+id+".txt", "unrelated passage", 201)
		call("POST", "/messages", fmt.Sprintf(`{"id":%q,"attachment":%q}`, "publish-"+id, id), 201)
	}
	if found := call("GET", "/knowledge?q=orbital", "", 200); !strings.Contains(found, "one.txt") || !strings.Contains(found, "two.txt") {
		t.Fatalf("search excluded older published attachments: %s", found)
	}
	dest := page.Bots[0].Destination
	build := func(id, files, confirm string) string {
		return fmt.Sprintf(`{"id":%q,"question":"orbital assay","files":%s,"ask":"abu","destination":%q,"confirm":%q}`, id, files, dest, confirm)
	}
	preview := func(id, files string) string {
		return groupFeatureJSON[struct{ Confirm string }](t, call("POST", "/knowledge", build(id, files, ""), 200)).Confirm
	}
	large := strings.Repeat("orbital assay "+strings.Repeat("空间校准", 20)+"\n", 100)
	for _, id := range []string{"big-a", "big-b", "big-c", "big-d"} {
		call("POST", "/attachments/"+id+"?name="+id+".txt", large, 201)
		call("POST", "/messages", fmt.Sprintf(`{"id":%q,"attachment":%q}`, "publish-"+id, id), 201)
	}
	call("POST", "/knowledge", build("over-limit", `["big-a","big-b","big-c","big-d"]`, ""), 413)
	first := preview("first", `["one","two"]`)
	call("DELETE", "/members/bob", "", 200)
	call("POST", "/knowledge", build("first", `["one","two"]`, first), 409)
	apiRequest(t, env, "GET", path+"/knowledge?q=orbital", bob, "", 404)
	second := preview("second", `["one","two"]`)
	for _, row := range page.Messages {
		if row.Attachment != nil && row.Attachment.ID == "one" {
			call("POST", "/actions", fmt.Sprintf(`{"op":"withdraw","seq":%d,"revision":%d}`, row.Seq, row.Revision), 200)
		}
	}
	call("POST", "/knowledge", build("second", `["one","two"]`, second), 409)
	call("POST", "/attachments/one?name=one.txt", "The orbital assay source one", 409)
	found := call("GET", "/knowledge?q=orbital", "", 200)
	if strings.Contains(found, "one.txt") || !strings.Contains(found, "two.txt") || len(stub.calls) != 0 {
		t.Fatalf("withdrawal or preview leakage: %s, calls %d", found, len(stub.calls))
	}
	final := build("final", `["two"]`, preview("final", `["two"]`))
	call("POST", "/knowledge", final, 201)
	select {
	case used := <-stub.calls:
		content := string(eventJSON(used.prompt))
		if !strings.Contains(content, "orbital assay source two") || strings.Contains(content, "unrelated group history") || strings.Contains(content, "source one") {
			t.Fatal(content)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("confirmed knowledge did not call model")
	}
	call("POST", "/knowledge", final, 200)
	if len(stub.calls) != 0 {
		t.Fatal("replayed knowledge invoked a model")
	}
	latest := groupFeatureJSON[groupFeaturePage](t, call("GET", "?page=latest", "", 200))
	var questionSeq int64
	for _, row := range latest.Messages {
		if len(row.KnowledgeSources) > 0 {
			questionSeq = row.Seq
		}
	}
	for _, row := range page.Messages {
		if row.Attachment != nil && row.Attachment.ID == "two" {
			call("POST", "/actions", fmt.Sprintf(`{"op":"withdraw","seq":%d,"revision":%d}`, row.Seq, row.Revision), 200)
		}
	}
	delta := groupFeatureJSON[groupFeaturePage](t, call("GET",
		fmt.Sprintf("?page=after&after=%d&generation=%s&changes=%d", latest.Cursor, latest.Generation, latest.Changes), "", 200))
	for _, patch := range delta.Patches {
		if patch.Seq == questionSeq && len(patch.KnowledgeSources) == 0 {
			return
		}
	}
	t.Fatal("withdrawing a source did not clear the knowledge references in the live group feed")
}

func TestStage5LocalOCRRealPages(t *testing.T) {
	path := os.Getenv("ABU_TEST_SCAN_PDF")
	if path == "" {
		t.Skip("requires isolated scanned PDF and installed English Tesseract")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := parseDocument(context.Background(), "pdf", raw); err != pdfNoText {
		t.Fatalf("fixture unexpectedly has a text layer: %v", err)
	}
	parts, err := parseDocumentOCR(context.Background(), "pdf", raw, "eng")
	if err != nil {
		t.Fatal(err)
	}
	found := map[int]string{}
	for _, part := range parts.parts {
		if !part.OCR {
			t.Fatal("scanned origin not marked")
		}
		found[part.Page] += part.Text
	}
	if len(found) != 2 || !strings.Contains(strings.ToLower(found[1]), "orchard") || !strings.Contains(strings.ToLower(found[2]), "satellite") {
		t.Fatalf("wrong OCR page mapping: %+v", found)
	}
	t.Logf("page 1 OCR: %s; page 2 OCR: %s", found[1], found[2])
	env := newHouseholdEnv(t, t.TempDir(), nil, "")
	token := registerMember(t, env, "reader", "fixture-password")
	apiRequest(t, env, "POST", "/api/chat/documents?scope=library&uploadId=scan&name=scan.pdf&ocr=eng", token, string(raw), 201)
	search := groupFeatureJSON[struct{ Hits []documentHit }](t, apiRequest(t, env, "GET",
		"/api/chat/documents/search?scope=library&mode=question&q=Satellite", token, "", 200))
	if len(search.Hits) == 0 || search.Hits[0].Page != 2 || !search.Hits[0].OCR {
		t.Fatalf("OCR search lost origin: %+v", search)
	}
	if blank := os.Getenv("ABU_TEST_BLANK_PDF"); blank != "" {
		data, err := os.ReadFile(blank)
		if err != nil {
			t.Fatal(err)
		}
		parts, err := parseDocumentOCR(context.Background(), "pdf", data, "eng")
		if err != pdfOCREmpty || len(parts.parts) != 0 {
			t.Fatalf("blank page was silently accepted: %v, parts=%d", err, len(parts.parts))
		}
		apiRequest(t, env, "POST", "/api/chat/documents?scope=library&uploadId=blank&name=blank.pdf&ocr=eng", token, string(data), 422)
		library := groupFeatureJSON[struct{ Documents []documentInfo }](t, apiRequest(t, env, "GET",
			"/api/chat/documents?scope=library", token, "", 200))
		if len(library.Documents) != 1 {
			t.Fatal("failed OCR left a partial document")
		}
		t.Log("a blank second page rejected the whole PDF")
	}
}
