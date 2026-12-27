package httpapi

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func multiDocumentPreview(t *testing.T, e *householdEnv, token, session string, ids []string, mode, content, dest string, status int) map[string]any {
	t.Helper()
	input := map[string]any{"documentIds": ids, "content": content, "mode": mode, "modelId": "", "destinationId": dest}
	if session != "" {
		input["sessionId"] = session
	}
	body, err := json.Marshal(input)
	if err != nil {
		t.Fatal(err)
	}
	return docJSON(t, apiRequest(t, e, "POST", documentsURL+"/preview", token, string(body), status))
}

func TestDocumentsMultiPreviewComparisonAndQuestion(t *testing.T) {
	p := &documentModelProbe{dest: "model-A"}
	e := newHouseholdEnv(t, t.TempDir(), p, "")
	alice := registerMember(t, e, "alice", "test password")
	bob := registerMember(t, e, "bob", "test password")
	apiRequest(t, e, "POST", "/api/chat/sessions", alice, `{"id":"work"}`, 201)
	first := docUpload(t, e, alice, "a", "research.txt", "&sessionId=work", "First preamble.\n\nORCHID was blue.", 201)["id"].(string)
	second := docUpload(t, e, alice, "b", "research.txt", "&scope=library", "Second preamble.\n\nORCHID was white.", 201)["id"].(string)
	other := docUpload(t, e, bob, "private", "private.txt", "&scope=library", "ORCHID source from Bob", 201)["id"].(string)
	ids := []string{first, second}
	question := "Compare ORCHID reports."
	multiDocumentPreview(t, e, alice, "", ids, "compare", question, "model-A", 404)
	multiDocumentPreview(t, e, alice, "work", []string{first, other}, "compare", question, "model-A", 404)
	multiDocumentPreview(t, e, bob, "", []string{second, other}, "compare", question, "model-A", 404)
	multiDocumentPreview(t, e, alice, "work", []string{first, first}, "compare", question, "model-A", 400)
	multiDocumentPreview(t, e, alice, "work", []string{first}, "compare", question, "model-A", 400)
	multiDocumentPreview(t, e, alice, "work", ids, "ask", "unrelated", "model-A", 422)

	for i, mode := range []string{"compare", "ask", "summarize"} {
		pr := multiDocumentPreview(t, e, alice, "work", ids, mode, question, "model-A", 200)
		groups, ok := pr["documents"].([]any)
		if !ok || len(groups) != 2 {
			t.Fatalf("wrong preview groups for %s: %v", mode, pr)
		}
		wantParts := 2
		if mode == "ask" {
			wantParts = 1
		}
		for j, group := range groups {
			g := group.(map[string]any)
			if g["document"].(map[string]any)["id"] != ids[j] || len(g["segments"].([]any)) != wantParts {
				t.Fatalf("wrong source %d: %v", j, g)
			}
		}
		selection := pr["selection"].(map[string]any)
		message := func(id, content string) string {
			sel, _ := json.Marshal(selection)
			return fmt.Sprintf(`{"id":%q,"sessionId":"work","content":%q,"document":%s}`, id, content, sel)
		}
		selection["documentIds"] = []string{second, first}
		apiRequest(t, e, "POST", "/api/chat/messages", alice, message("reordered", question), 409)
		selection["documentIds"] = ids[:1]
		status := 409
		if mode == "compare" {
			status = 400
		}
		apiRequest(t, e, "POST", "/api/chat/messages", alice, message("missing-source", question), status)
		selection["documentIds"] = ids
		apiRequest(t, e, "POST", "/api/chat/messages", alice, message("changed-question", question+" More."), 409)
		apiRequest(t, e, "POST", "/api/chat/messages", alice, message(mode, question), 201)
		apiRequest(t, e, "POST", "/api/chat/messages", alice, message(mode, question), 200)
		if len(p.calls) != i {
			t.Fatal("preview or create called the model")
		}
		reply := fmt.Sprintf(`{"messageId":%q,"sessionId":"work","runId":%q}`, mode, "run-"+mode)
		apiRequest(t, e, "POST", "/api/chat/replies/stream", alice, reply, 200)
		apiRequest(t, e, "POST", "/api/chat/replies", alice, reply, 200)
		m := docJSON(t, apiRequest(t, e, "GET", "/api/chat/messages/"+mode+"?sessionId=work", alice, "", 200))
		citations := m["documentSources"].([]any)
		if len(citations) != wantParts*2 || citations[0].(map[string]any)["documentId"] != first ||
			citations[wantParts].(map[string]any)["documentId"] != second || m["usesSource"] != true {
			t.Fatalf("wrong %s citations: %v", mode, citations)
		}
		pack, _ := json.Marshal(p.calls[i])
		if len(p.calls) != i+1 || !strings.Contains(string(pack), "ORCHID was blue") ||
			!strings.Contains(string(pack), "ORCHID was white") ||
			strings.Contains(string(pack), "preamble") != (mode != "ask") {
			t.Fatalf("wrong %s model input: %s", mode, pack)
		}
	}
	apiRequest(t, e, "DELETE", documentsURL+"/"+second+"?scope=library", alice, "", 200)
	apiRequest(t, e, "POST", "/api/chat/replies", alice, `{"messageId":"summarize","sessionId":"work","runId":"after-delete","regenerate":true}`, 404)
	apiRequest(t, e, "POST", "/api/chat/replies", alice, `{"messageId":"summarize","sessionId":"work","runId":"run-summarize"}`, 200)
	if len(p.calls) != 3 {
		t.Fatal("reply replay or deleted source caused a model call")
	}
}
