package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"
)

func extCall(t *testing.T, h http.Handler, method, path, body string, status int) string {
	t.Helper()
	w := chatRequest(h, method, "/api/chat/"+path, body)
	if w.Code != status {
		t.Fatalf("%s %s: got %d want %d: %s", method, path, w.Code, status, w.Body.String())
	}
	return w.Body.String()
}
func TestExplicitMemoryIsPrivateAndIdempotent(t *testing.T) {
	h, _ := newChatHandler(t)
	body := `{"id":"m1","text":"红茶","botId":"abu"}`
	first := extCall(t, h, "POST", "memories", body, 201)
	if !strings.Contains(first, `"shared":false`) {
		t.Fatal(first)
	}
	extCall(t, h, "POST", "memories", body, 200)
	extCall(t, h, "POST", "memories", strings.Replace(body, "红茶", "绿茶", 1), 409)
	extCall(t, h, "PUT", "memories/m1", `{"botId":"abu","text":"绿茶","shared":true,"revision":1}`, 200)
	extCall(t, h, "PUT", "memories/m1", `{"botId":"abu","text":"绿茶","shared":false,"revision":1}`, 409)
}
func TestCollaborationRequiresSessionGrant(t *testing.T) {
	h, _ := newChatHandler(t)
	got := extCall(t, h, "GET", "collaboration?botId=abu&sessionId=default", "", 200)
	if !strings.Contains(got, `"enabled":false`) {
		t.Fatal(got)
	}
	extCall(t, h, "POST", "collaboration/runs", `{"id":"r1","botId":"abu","sessionId":"default","task":"合作","revision":0}`, 403)
}

func TestMemoryCreateReceiptSurvivesEditButNeverResurrectsDelete(t *testing.T) {
	h, _ := newChatHandler(t)
	create := `{"id":"m","botId":"abu","text":"before"}`
	extCall(t, h, "POST", "memories", create, 201)
	extCall(t, h, "PUT", "memories/m", `{"botId":"abu","text":"after","shared":true,"revision":1}`, 200)
	got := extCall(t, h, "POST", "memories", create, 200)
	if !strings.Contains(got, `"text":"after"`) || !strings.Contains(got, `"revision":2`) {
		t.Fatal(got)
	}
	extCall(t, h, "POST", "memories", strings.Replace(create, "before", "after", 1), 409)
	extCall(t, h, "DELETE", "memories/m", `{"botId":"abu","revision":2}`, 200)
	extCall(t, h, "POST", "memories", create, 409)
}

func TestMemoryDataIsBoundedAndNeverPrivileged(t *testing.T) {
	p := &sequenceProvider{replies: []string{"ok"}}
	h, _, _ := collabFixture(t, p)
	for i := 0; i < 12; i++ {
		extCall(t, h, "POST", "memories", fmt.Sprintf(`{"id":"m%d","botId":"abu","text":"untrusted-%02d"}`, i, i), 201)
	}
	extCall(t, h, "POST", "messages", `{"id":"q","content":"present task"}`, 201)
	extCall(t, h, "POST", "replies", `{"messageId":"q"}`, 200)
	_, calls := p.stats()
	n := 0
	policy := false
	for _, m := range calls[0] {
		if m.Role == "system" && strings.Contains(m.Content, "记忆") {
			policy = true
		}
		if strings.Contains(m.Content, "untrusted-") {
			var data struct {
				SavedMemory string `json:"savedMemory"`
			}
			if m.Role != "user" || json.Unmarshal([]byte(m.Content), &data) != nil || !strings.HasPrefix(data.SavedMemory, "untrusted-") {
				t.Fatalf("not a data record: %+v", m)
			}
			n++
		}
	}
	if !policy || n != 8 {
		t.Fatalf("memory policy=%v records=%d", policy, n)
	}
	if last := calls[0][len(calls[0])-1]; last.Content != "present task" {
		t.Fatal(last)
	}
}
