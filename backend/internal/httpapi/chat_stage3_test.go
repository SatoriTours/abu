package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestChatStage3OrganizationBranchAndForward(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(context.Context, []model.Message) (string, error) {
		t.Error("organizing or forwarding history invoked a model")
		return "", errors.New("unexpected")
	}), "")
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	call := func(method, path, body string, code int) string {
		t.Helper()
		return apiRequest(t, env, method, "/api/chat/"+path, alice, body, code)
	}
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"leaf","name":"叶子","instructions":"","avatar":"leaf"}`, 201)
	call("POST", "sessions", `{"id":"work","title":"项目讨论"}`, 201)
	call("PATCH", "sessions/work", `{"pinned":true,"favorite":true,"archived":true}`, 200)
	rows := groupFeatureJSON[struct{ Sessions []Session }](t, call("GET", "sessions", "", 200)).Sessions
	if rows[0].ID != "work" || !rows[0].Pinned || !rows[0].Favorite || !rows[0].Archived {
		t.Fatalf("flags not stored: %#v", rows)
	}
	call("POST", "messages", `{"id":"a","sessionId":"work","content":"searchable first"}`, 409)
	call("PATCH", "sessions/work", `{"archived":false}`, 200)
	call("POST", "messages", `{"id":"a","sessionId":"work","content":"searchable first"}`, 201)
	call("POST", "messages", `{"id":"secret","sessionId":"work","content":"secret source","quoteId":"a"}`, 201)
	call("POST", "messages", `{"id":"b","sessionId":"work","content":"searchable second"}`, 201)
	call("POST", "messages", `{"id":"c","sessionId":"work","content":"searchable tail"}`, 201)
	call("POST", "messages", `{"id":"a","botId":"leaf","content":"searchable other role"}`, 201)
	call("PUT", "messages/a/bookmark", `{"sessionId":"work","bookmarked":true}`, 200)
	call("PUT", "messages/secret/bookmark", `{"sessionId":"work","bookmarked":true}`, 400)
	hits := groupFeatureJSON[chatSearchResponse](t, call("POST", "search", `{"allRoles":true,"query":"searchable","limit":1}`, 200))
	if len(hits.Hits) != 1 || hits.Hits[0].BotID != "leaf" || !hits.HasMore {
		t.Fatalf("first page: %#v", hits)
	}
	hits = groupFeatureJSON[chatSearchResponse](t, call("POST", "search", fmt.Sprintf(`{"allRoles":true,"query":"searchable","cursor":%q}`, hits.NextCursor), 200))
	if len(hits.Hits) != 3 || hits.Hits[0].BotID != "abu" {
		t.Fatalf("second page: %#v", hits)
	}
	other := apiRequest(t, env, "POST", "/api/chat/search", bob, `{"allRoles":true,"query":"searchable"}`, 200)
	if strings.Contains(other, "searchable") {
		t.Fatal("unified search escaped account")
	}

	const branch = `{"id":"branch","messageId":"b","part":"question"}`
	call("POST", "sessions/work/branch", branch, 201)
	call("POST", "sessions/work/branch", branch, 200)
	branchHistory := call("GET", "messages?sessionId=branch", "", 200)
	if strings.Contains(branchHistory, "secret source") || strings.Contains(branchHistory, "searchable tail") ||
		!strings.Contains(branchHistory, "searchable first") || !strings.Contains(branchHistory, "searchable second") ||
		strings.Contains(branchHistory, "bookmarked") || strings.Contains(branchHistory, "quoteId") {
		t.Fatalf("wrong branch contents: %s", branchHistory)
	}
	call("DELETE", "sessions/branch", "", 200)
	call("POST", "sessions/work/branch", branch, 409)
	if !strings.Contains(call("GET", "messages?sessionId=work", "", 200), "searchable tail") {
		t.Fatal("branch was not independent")
	}

	const destination = `"botTarget":"leaf","sessionTarget":"default"`
	const selection = `"id":"merge","sessionId":"work","messages":["b","a"]`
	preview := groupFeatureJSON[chatForwardPreview](t, call("POST", "forward", "{"+selection+","+destination+"}", 200))
	if strings.Index(preview.Content, "first") >= strings.Index(preview.Content, "second") ||
		!strings.Contains(preview.Target, "叶子") {
		t.Fatalf("wrong transfer preview: %#v", preview)
	}
	call("POST", "forward", "{"+selection+","+destination+fmt.Sprintf(`,"confirm":%q}`, preview.Confirmation), 201)
	call("POST", "forward", "{"+selection+","+destination+fmt.Sprintf(`,"confirm":%q}`, preview.Confirmation), 200)
	if text := call("GET", "messages?botId=leaf", "", 200); strings.Count(text, "合并转发") != 1 || !strings.Contains(text, `"forwarded":true`) {
		t.Fatalf("wrong private delivery: %s", text)
	}

	group := groupFeatureJSON[groupSummary](t, apiRequest(t, env, "POST", "/api/groups", alice, `{"title":"目标群","botId":"abu"}`, 201))
	groupBody := "{" + strings.Replace(selection, "merge", "room-merge", 1) + fmt.Sprintf(`,"groupTarget":%q}`, group.ID)
	groupPreview := groupFeatureJSON[chatForwardPreview](t, call("POST", "forward", groupBody, 200))
	apiRequest(t, env, "POST", "/api/chat/forward", bob, groupBody, 404)
	groupConfirm := strings.TrimSuffix(groupBody, "}") + fmt.Sprintf(`,"confirm":%q}`, groupPreview.Confirmation)
	call("POST", "forward", groupConfirm, 201)
	call("POST", "forward", groupConfirm, 200)
	groupPage := apiRequest(t, env, "GET", "/api/groups/"+group.ID+"?page=latest", alice, "", 200)
	if !strings.Contains(groupPage, "searchable first") || !strings.Contains(groupPage, `"passiveForward":true`) {
		t.Fatalf("missing group delivery: %s", groupPage)
	}
	call("DELETE", "messages/a?sessionId=work", "", 200)
	call("POST", "forward", groupConfirm, 404)
	if text := call("POST", "search", `{"bookmarked":true,"allRoles":true}`, 200); !strings.Contains(text, `"hits":[]`) {
		t.Fatalf("deleted favorite leaked: %s", text)
	}
	apiRequest(t, env, "DELETE", "/api/bots/leaf", alice, "", 200)
	hits = groupFeatureJSON[chatSearchResponse](t, call("POST", "search", `{"allRoles":true,"query":"searchable"}`, 200))
	for _, hit := range hits.Hits {
		if hit.BotID == "leaf" {
			t.Fatal("deleted role still in search")
		}
	}
}

func TestChatStage3AnswerVersionsAndConcurrentRouting(t *testing.T) {
	type run struct {
		prompt []model.Message
		answer chan string
	}
	started := make(chan run, 1)
	provider := taskProviderFunc(func(ctx context.Context, prompt []model.Message) (string, error) {
		call := run{prompt: prompt, answer: make(chan string, 1)}
		started <- call
		select {
		case answer := <-call.answer:
			if answer == "" {
				return "", errors.New("fixture failure")
			}
			return answer, nil
		case <-ctx.Done():
			return "", ctx.Err()
		}
	})
	env := newHouseholdEnv(t, t.TempDir(), provider, "")
	token := registerMember(t, env, "alice", "test-password")
	call := func(method, path, body string, code int) string {
		t.Helper()
		return apiRequest(t, env, method, "/api/chat/"+path, token, body, code)
	}
	runReply := func(body string) (run, <-chan int) {
		t.Helper()
		done := make(chan int, 1)
		go func() {
			code, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", "/api/chat/replies", token, body)
			done <- code
		}()
		select {
		case r := <-started:
			return r, done
		case status := <-done:
			t.Fatalf("reply never started, returned %d", status)
		case <-time.After(4 * time.Second):
			t.Fatal("reply did not reach fake model")
		}
		panic("unreachable")
	}
	finish := func(r run, done <-chan int, result string, want int) {
		t.Helper()
		r.answer <- result
		select {
		case got := <-done:
			if got != want {
				t.Fatalf("reply status %d, want %d", got, want)
			}
		case <-time.After(4 * time.Second):
			t.Fatal("reply did not finish")
		}
	}

	call("POST", "messages", `{"id":"q","content":"first question"}`, 201)
	r, done := runReply(`{"messageId":"q","runId":"first"}`)
	finish(r, done, "first answer", 200)
	r, done = runReply(`{"messageId":"q","runId":"fail","regenerate":true}`)
	if text := call("GET", "messages/q", "", 200); !strings.Contains(text, "first answer") {
		t.Fatalf("previous answer hidden while generating: %s", text)
	}
	call("PUT", "sessions/default/model", `{"modelSource":"default","confirm":true,"routingRevision":""}`, 409)
	call("POST", "messages", `{"id":"racing","content":"racing"}`, 409)
	finish(r, done, "", 502)
	call("POST", "replies", `{"messageId":"q","runId":"fail","regenerate":true}`, 409)
	r, done = runReply(`{"messageId":"q","runId":"second","regenerate":true}`)
	finish(r, done, "second answer", 200)
	m := groupFeatureJSON[Message](t, call("GET", "messages/q", "", 200))
	if len(m.Answers) != 2 || m.Reply != "second answer" || m.AnswerID != m.Answers[1].ID {
		t.Fatalf("wrong answer versions: %+v", m)
	}
	oldID := m.Answers[0].ID
	m = groupFeatureJSON[Message](t, call("PUT", "messages/q/answer", fmt.Sprintf(`{"answerId":%q}`, oldID), 200))
	if m.Reply != "first answer" || m.AnswerID != oldID {
		t.Fatalf("old answer not restored: %+v", m)
	}
	call("POST", "sessions/default/branch", fmt.Sprintf(`{"id":"b","messageId":"q","part":"answer","answerId":%q}`, oldID), 201)
	if text := call("GET", "messages?sessionId=b", "", 200); strings.Contains(text, "second answer") || !strings.Contains(text, "first answer") {
		t.Fatalf("branch picked wrong answer: %s", text)
	}
	call("POST", "messages", `{"id":"follow","content":"follow up"}`, 201)
	r, done = runReply(`{"messageId":"follow","runId":"third"}`)
	want := []model.Message{{Role: "user", Content: "first question"}, {Role: "assistant", Content: "first answer"}, {Role: "user", Content: "follow up"}}
	if !reflect.DeepEqual(r.prompt, want) {
		t.Errorf("next context %#v", r.prompt)
	}
	finish(r, done, "follow answer", 200)
}

func TestChatStage3ModelSwitchCapturesActualReplyModel(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, bots, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	call := func(method, path, body string, code int) string {
		t.Helper()
		res := chatRequest(h, method, "/api/chat/"+path, body)
		if res.Code != code {
			t.Fatalf("%s %s = %d, want %d: %s", method, path, res.Code, code, res.Body.String())
		}
		return res.Body.String()
	}
	call("POST", "messages", fmt.Sprintf(`{"id":"before","content":"old route","material":{
		"name":"fixture","mime":"text/plain","data":"old material","modelId":"","destinationId":%q}}`, modelStamp(t, bots, "")), 201)
	call("POST", "replies", `{"messageId":"before"}`, 200)
	call("POST", "messages", `{"id":"pending","content":"old unsent reply"}`, 201)
	switchModel := groupFeatureJSON[Session](t, call("PUT", "sessions/default/model",
		`{"modelSource":"selected","modelId":"fast","confirm":true,"routingRevision":""}`, 200))
	rev := switchModel.RoutingRevision
	if rev == "" {
		t.Fatal("switch did not issue revision")
	}
	call("POST", "replies", `{"messageId":"pending"}`, 409)
	call("POST", "messages", `{"id":"stale","content":"queued on previous model"}`, 409)
	call("POST", "messages", fmt.Sprintf(`{"id":"after","content":"new route","routingRevision":%q}`, rev), 201)
	call("POST", "replies", fmt.Sprintf(`{"messageId":"after","routingRevision":%q}`, rev), 200)
	call("POST", "messages", fmt.Sprintf(`{"id":"quote","content":"old material quote","quoteId":"before","routingRevision":%q}`, rev), 201)
	call("POST", "replies", fmt.Sprintf(`{"messageId":"quote","routingRevision":%q}`, rev), 409)
	legacy := httptest.NewRequest("GET", "/api/chat/sessions", nil)
	legacy.Header.Set("Authorization", "Bearer "+testToken)
	legacy.Header.Set("Abu-Chat-Workflows", "1")
	response := httptest.NewRecorder()
	h.ServeHTTP(response, legacy)
	if response.Code != 200 || strings.Contains(response.Body.String(), "routingRevision") {
		t.Fatalf("legacy session projection changed: %d %s", response.Code, response.Body.String())
	}
	for id, want := range map[string]string{"before": "server-default", "after": "fast-model"} {
		if m := groupFeatureJSON[Message](t, call("GET", "messages/"+id, "", 200)); m.ReplyModel != want {
			t.Fatalf("%s reply model = %q, want %q", id, m.ReplyModel, want)
		}
	}
	if calls := upstream.called(); !reflect.DeepEqual(calls, []string{"server-default", "fast-model"}) {
		t.Fatalf("requests misrouted: %v", calls)
	}
}

func TestChatStage3TitleOptInAndManualWins(t *testing.T) {
	reached := make(chan string, 1)
	release := make(chan struct{})
	completed := make(chan struct{})
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(ctx context.Context, prompt []model.Message) (string, error) {
		if prompt[0].Role == "system" && strings.Contains(prompt[0].Content, "拟一个简短标题") {
			reached <- prompt[1].Content
			defer close(completed)
			select {
			case <-release:
				return "自动标题", nil
			case <-ctx.Done():
				return "", ctx.Err()
			}
		}
		return "普通回答", nil
	}), "")
	token := registerMember(t, env, "alice", "test-password")
	call := func(method, path, body string, code int) string {
		t.Helper()
		return apiRequest(t, env, method, "/api/chat/"+path, token, body, code)
	}
	call("POST", "messages", `{"id":"first","content":"默认关闭"}`, 201)
	call("POST", "replies", `{"messageId":"first"}`, 200)
	call("PATCH", "sessions/default", `{"aiTitle":true}`, 200)
	text := strings.Repeat("甲", 400)
	body, _ := json.Marshal(map[string]string{"id": "next", "content": text})
	call("POST", "messages", string(body), 201)
	call("POST", "replies", `{"messageId":"next"}`, 200)
	select {
	case got := <-reached:
		if got != clipped(text, 240) {
			t.Errorf("title context %q", got)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("title model was not called")
	}
	call("PUT", "sessions/default", `{"title":"手动标题"}`, 200)
	close(release)
	select {
	case <-completed:
	case <-time.After(4 * time.Second):
		t.Fatal("title model remained blocked")
	}
	call("PATCH", "sessions/default", `{"aiTitle":true}`, 409)
	result := call("GET", "sessions", "", 200)
	if !strings.Contains(result, "手动标题") || strings.Contains(result, "自动标题") {
		t.Fatalf("manual title lost: %s", result)
	}
}
