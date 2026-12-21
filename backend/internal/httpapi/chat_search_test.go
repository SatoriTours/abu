package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type searchHitJSON struct {
	MessageID string `json:"messageId"`
	SessionID string `json:"sessionId"`
	CreatedAt string `json:"createdAt"`
	Match     string `json:"match"`
	Excerpt   string `json:"excerpt"`
}

type searchPageJSON struct {
	Hits       []searchHitJSON `json:"hits"`
	SessionID  string          `json:"sessionId"`
	HasMore    bool            `json:"hasMore"`
	NextCursor string          `json:"nextCursor"`
}

func searchChat(t *testing.T, h http.Handler, body string) *httptest.ResponseRecorder {
	t.Helper()
	return postTo(h, "/api/chat/search", body)
}

func decodeSearch(t *testing.T, w *httptest.ResponseRecorder) searchPageJSON {
	t.Helper()
	if w.Code != 200 {
		t.Fatalf("search status=%d body=%s", w.Code, w.Body.String())
	}
	var page searchPageJSON
	if err := json.Unmarshal(w.Body.Bytes(), &page); err != nil {
		t.Fatalf("search body: %v (%s)", err, w.Body.String())
	}
	if page.Hits == nil {
		t.Fatalf("search hits must not be null: %s", w.Body.String())
	}
	return page
}

func searchIDs(page searchPageJSON) []string {
	ids := make([]string, 0, len(page.Hits))
	for _, hit := range page.Hits {
		ids = append(ids, hit.MessageID)
	}
	return ids
}

func seedChatMessage(t *testing.T, h http.Handler, m Message) {
	t.Helper()
	if err := putRow(h.(*chatHandler).store, "message", m); err != nil {
		t.Fatal(err)
	}
}

func searchStamp(offset time.Duration) string {
	return time.Date(2026, 2, 1, 8, 0, 0, 0, time.UTC).Add(offset).Format(time.RFC3339Nano)
}

func TestChatSearchAllHistoryAcrossSessionsAndPagination(t *testing.T) {
	h, _ := newChatHandler(t)
	if w := postTo(h, "/api/chat/sessions", `{"id":"work"}`); w.Code != 201 {
		t.Fatalf("create session status=%d body=%s", w.Code, w.Body.String())
	}
	seedChatMessage(t, h, Message{ID: "oldest", BotID: defaultBotID, SessionID: defaultSessionID, Content: "海边最早 orchid 记录", CreatedAt: searchStamp(0)})
	for i := 0; i < 204; i++ {
		seedChatMessage(t, h, Message{ID: fmt.Sprintf("progress-%d", i), BotID: defaultBotID, SessionID: defaultSessionID,
			Content: fmt.Sprintf("进度 %d", i), CreatedAt: searchStamp(time.Duration(i+1) * time.Second)})
	}
	seedChatMessage(t, h, Message{ID: "work-hit", BotID: defaultBotID, SessionID: "work", Content: "海边工作计划", CreatedAt: searchStamp(500 * time.Second)})

	page := decodeSearch(t, searchChat(t, h, `{"query":"海边"}`))
	if got := searchIDs(page); len(got) != 2 || got[0] != "work-hit" || got[1] != "oldest" {
		t.Fatalf("cross-session newest-first=%v", got)
	}
	if page.HasMore || page.NextCursor != "" || page.SessionID != "" {
		t.Fatalf("unexpected page meta=%+v", page)
	}
	for _, hit := range page.Hits {
		if hit.CreatedAt == "" || !strings.Contains(hit.Excerpt, "海边") || hit.SessionID == "" || hit.Match != "content" {
			t.Fatalf("incomplete hit=%+v", hit)
		}
	}

	for _, query := range []string{"orchid", "ORCHID", "Orchid"} {
		page := decodeSearch(t, searchChat(t, h, fmt.Sprintf(`{"query":%q}`, query)))
		if got := searchIDs(page); len(got) != 1 || got[0] != "oldest" {
			t.Fatalf("case-insensitive %q=%v", query, got)
		}
	}

	page = decodeSearch(t, searchChat(t, h, `{"query":"海边","sessionId":"default"}`))
	if got := searchIDs(page); len(got) != 1 || got[0] != "oldest" || page.SessionID != "default" {
		t.Fatalf("session scoped=%v meta=%+v", got, page)
	}

	// A literal query keeps SQL metacharacters inert.
	literal := "折扣 100%_'; DROP TABLE records; -- 结束"
	seedChatMessage(t, h, Message{ID: "literal", BotID: defaultBotID, SessionID: defaultSessionID, Content: literal, CreatedAt: searchStamp(600 * time.Second)})
	page = decodeSearch(t, searchChat(t, h, `{"query":"100%_'; DROP TABLE records; --"}`))
	if got := searchIDs(page); len(got) != 1 || got[0] != "literal" {
		t.Fatalf("literal search=%v", got)
	}
	page = decodeSearch(t, searchChat(t, h, `{"query":"%"}`))
	if got := searchIDs(page); len(got) != 1 || got[0] != "literal" {
		t.Fatalf("percent must be literal=%v", got)
	}

	// Every matching hit is reachable through the stable cursor.
	seen := []string{}
	cursor := ""
	for page := 0; ; page++ {
		body := `{"query":"进度","limit":50}`
		if cursor != "" {
			body = fmt.Sprintf(`{"query":"进度","limit":50,"cursor":%q}`, cursor)
		}
		result := decodeSearch(t, searchChat(t, h, body))
		seen = append(seen, searchIDs(result)...)
		if !result.HasMore {
			if result.NextCursor != "" {
				t.Fatalf("final page cursor=%q", result.NextCursor)
			}
			break
		}
		if result.NextCursor == "" || len(result.Hits) != 50 {
			t.Fatalf("page %d cursor=%q hits=%d", page, result.NextCursor, len(result.Hits))
		}
		if page == 0 {
			replay := decodeSearch(t, searchChat(t, h, fmt.Sprintf(`{"query":"进度","limit":50,"cursor":%q}`, result.NextCursor)))
			again := decodeSearch(t, searchChat(t, h, fmt.Sprintf(`{"query":"进度","limit":50,"cursor":%q}`, result.NextCursor)))
			if got, want := searchIDs(replay), searchIDs(again); strings.Join(got, ",") != strings.Join(want, ",") {
				t.Fatalf("cursor not stable: %v != %v", got, want)
			}
		}
		cursor = result.NextCursor
		if page > 10 {
			t.Fatal("cursor did not terminate")
		}
	}
	if len(seen) != 204 {
		t.Fatalf("paged hits=%d", len(seen))
	}
	seenSet := map[string]bool{}
	for i, id := range seen {
		want := fmt.Sprintf("progress-%d", 203-i)
		if id != want || seenSet[id] {
			t.Fatalf("hit %d=%s want=%s", i, id, want)
		}
		seenSet[id] = true
	}

	// The default page keeps its bounded size and a next cursor.
	defaultPage := decodeSearch(t, searchChat(t, h, `{"query":"进度"}`))
	if len(defaultPage.Hits) != 20 || !defaultPage.HasMore || defaultPage.NextCursor == "" {
		t.Fatalf("default page=%+v", defaultPage)
	}
}

func TestChatSearchTimeWindowUsesHalfOpenInterval(t *testing.T) {
	h, _ := newChatHandler(t)
	for i, at := range []time.Duration{0, time.Hour, 2 * time.Hour} {
		seedChatMessage(t, h, Message{ID: fmt.Sprintf("window-%d", i), BotID: defaultBotID, SessionID: defaultSessionID,
			Content: fmt.Sprintf("窗口记录 %d", i), CreatedAt: searchStamp(at)})
	}
	from := searchStamp(time.Hour)
	to := searchStamp(2 * time.Hour)
	body := fmt.Sprintf(`{"query":"窗口","from":%q,"to":%q}`, from, to)
	page := decodeSearch(t, searchChat(t, h, body))
	if got := searchIDs(page); len(got) != 1 || got[0] != "window-1" {
		t.Fatalf("half-open window=%v", got)
	}
	page = decodeSearch(t, searchChat(t, h, fmt.Sprintf(`{"query":"窗口","from":%q}`, from)))
	if got := searchIDs(page); len(got) != 2 || got[0] != "window-2" || got[1] != "window-1" {
		t.Fatalf("from only=%v", got)
	}
	page = decodeSearch(t, searchChat(t, h, fmt.Sprintf(`{"query":"窗口","to":%q}`, to)))
	if got := searchIDs(page); len(got) != 2 || got[0] != "window-1" || got[1] != "window-0" {
		t.Fatalf("to only=%v", got)
	}
}

func TestChatSearchValidationAndScope(t *testing.T) {
	h, _ := newChatHandler(t)
	seedChatMessage(t, h, Message{ID: "one", BotID: defaultBotID, SessionID: defaultSessionID, Content: "普通消息", CreatedAt: searchStamp(0)})
	for _, testCase := range []struct {
		body string
		code string
	}{
		{`{}`, "invalid_search"},
		{`{"query":""}`, "invalid_search"},
		{`{"query":"   "}`, "invalid_search"},
		{`{"query":"` + strings.Repeat("长", 121) + `"}`, "invalid_search"},
		{`{"query":"bad\u0000query"}`, "invalid_search"},
		{`{"query":"a","query":"b"}`, "invalid_search"},
		{`{"query":"a","other":1}`, "invalid_search"},
		{`{"query":null}`, "invalid_search"},
		{`{"query":"a","limit":0}`, "invalid_search"},
		{`{"query":"a","limit":51}`, "invalid_search"},
		{`{"query":"a","limit":"x"}`, "invalid_search"},
		{`{"query":"a","from":"bad"}`, "invalid_search"},
		{`{"query":"a","from":"0001-01-01T00:00:00Z"}`, "invalid_search"},
		{`{"query":"a","to":"0001-01-01T00:00:00Z"}`, "invalid_search"},
		{`{"query":"a","from":"2026-01-02T00:00:00Z","to":"2026-01-01T00:00:00Z"}`, "invalid_search"},
		{`{"query":"a","from":"2026-01-01T00:00:00Z","to":"2026-01-01T00:00:00Z"}`, "invalid_search"},
		{`{"query":"a","cursor":"abc"}`, "invalid_cursor"},
		{`{"query":"a","cursor":"0"}`, "invalid_cursor"},
		{`{"query":"a","cursor":"-1"}`, "invalid_cursor"},
		{`{"query":"a","cursor":"01"}`, "invalid_cursor"},
		{`{"query":"a","cursor":""}`, "invalid_cursor"},
		{`{"query":"a","botId":"bad.id"}`, "invalid_bot_id"},
		{`{"query":"a","sessionId":"bad.id"}`, "invalid_session_id"},
		{`{"query":"a","sessionId":"missing"}`, "session_not_found"},
		{`{"query":"a","botId":"missing"}`, "bot_not_found"},
	} {
		w := searchChat(t, h, testCase.body)
		if w.Code < 400 || !strings.Contains(w.Body.String(), testCase.code) {
			t.Fatalf("body=%s status=%d body=%s", testCase.body, w.Code, w.Body.String())
		}
	}
	if w := chatRequest(h, "POST", "/api/chat/search?botId=abu", `{"query":"a"}`); w.Code != 400 {
		t.Fatalf("query string status=%d body=%s", w.Code, w.Body.String())
	}
	if w := searchChat(t, h, `{"query":"普通","cursor":"1"}`); w.Code != 200 || !strings.Contains(w.Body.String(), `"hits":[]`) {
		t.Fatalf("past cursor status=%d body=%s", w.Code, w.Body.String())
	}
	if w := searchChat(t, h, `{"query":"普通"}`); w.Code != 200 {
		t.Fatalf("valid search status=%d", w.Code)
	}
}

func TestChatSearchSkipsPrivateAndSourceDerivedRows(t *testing.T) {
	h, _ := newChatHandler(t)
	stamp := searchStamp(0)
	rows := []Message{
		{ID: "reply", BotID: defaultBotID, SessionID: defaultSessionID, Content: "问题正文", Reply: "已完成回复含海风", ReplyStatus: "completed", CreatedAt: stamp},
		{ID: "running", BotID: defaultBotID, SessionID: defaultSessionID, Content: "运行中问题", Reply: "运行回复含海风", ReplyStatus: "running", CreatedAt: stamp},
		{ID: "source", BotID: defaultBotID, SessionID: defaultSessionID, Content: "来源消息含海风", UsesSource: true, CreatedAt: stamp},
		{ID: "material", BotID: defaultBotID, SessionID: defaultSessionID, Content: "附件消息含海风", MaterialName: "a.txt", CreatedAt: stamp},
		{ID: "quote", BotID: defaultBotID, SessionID: defaultSessionID, Content: "引用消息含海风", QuoteID: "q1", CreatedAt: stamp},
		{ID: "reminder", BotID: defaultBotID, SessionID: defaultSessionID, Content: "提醒消息含海风", ReminderPlanID: "r1", CreatedAt: stamp},
		{ID: "delivery", BotID: defaultBotID, SessionID: defaultSessionID, Content: "投递消息含海风", TaskDeliveryID: "t1", CreatedAt: stamp},
		{ID: "memory", BotID: defaultBotID, SessionID: defaultSessionID, Content: "记住：海风密码", CreatedAt: stamp},
	}
	for _, row := range rows {
		seedChatMessage(t, h, row)
	}
	page := decodeSearch(t, searchChat(t, h, `{"query":"海风"}`))
	if got := searchIDs(page); len(got) != 1 || got[0] != "reply" || page.Hits[0].Match != "reply" || !strings.Contains(page.Hits[0].Excerpt, "海风") {
		t.Fatalf("private rows leaked=%v %+v", got, page.Hits)
	}

	// A reply that was cleared or failed is not searchable as a completed answer.
	seedChatMessage(t, h, Message{ID: "failed-reply", BotID: defaultBotID, SessionID: defaultSessionID, Content: "失败问题", Reply: "失败回复含浪花", ReplyStatus: "failed", CreatedAt: searchStamp(time.Second)})
	if page := decodeSearch(t, searchChat(t, h, `{"query":"浪花"}`)); len(page.Hits) != 0 {
		t.Fatalf("failed reply exposed=%+v", page.Hits)
	}
}

func TestChatMessageByExactScope(t *testing.T) {
	h := multiBotHandler(t, filepath.Join(t.TempDir(), "m.json"))
	if w := request(h, "POST", `{"id":"one","content":"abu only"}`, testToken); w.Code != 201 {
		t.Fatal(w.Body)
	}
	if w := request(h, "POST", `{"id":"leaf-one","botId":"leaf","content":"leaf only"}`, testToken); w.Code != 201 {
		t.Fatal(w.Body)
	}
	if w := chatRequest(h, "GET", "/api/chat/messages/one", ""); w.Code != 200 || !strings.Contains(w.Body.String(), "abu only") {
		t.Fatalf("exact get status=%d body=%s", w.Code, w.Body.String())
	}
	if got := searchIDs(decodeSearch(t, searchChat(t, h, `{"query":"only"}`))); len(got) != 1 || got[0] != "one" {
		t.Fatalf("default role search=%v", got)
	}
	if got := searchIDs(decodeSearch(t, searchChat(t, h, `{"query":"only","botId":"leaf"}`))); len(got) != 1 || got[0] != "leaf-one" {
		t.Fatalf("leaf role search=%v", got)
	}
	for _, target := range []string{
		"/api/chat/messages/missing",
		"/api/chat/messages/missing?sessionId=default",
		"/api/chat/messages/one?botId=leaf",
		"/api/chat/messages/leaf-one?botId=abu",
		"/api/chat/messages/one?sessionId=work",
	} {
		w := chatRequest(h, "GET", target, "")
		if w.Code != 404 {
			t.Fatalf("%s status=%d body=%s", target, w.Code, w.Body.String())
		}
	}
	for _, target := range []string{
		"/api/chat/messages/one?botId=bad.id",
		"/api/chat/messages/one?sessionId=bad.id",
		"/api/chat/messages/one?other=1",
		"/api/chat/messages/one?botId=abu&botId=leaf",
	} {
		w := chatRequest(h, "GET", target, "")
		if w.Code != 400 {
			t.Fatalf("%s status=%d body=%s", target, w.Code, w.Body.String())
		}
	}
	unauthorized := httptest.NewRequest("GET", "/api/chat/messages/one", nil)
	recorder := httptest.NewRecorder()
	h.ServeHTTP(recorder, unauthorized)
	if recorder.Code != 401 {
		t.Fatalf("unauthorized status=%d", recorder.Code)
	}
	if w := deleteRequest(h, "/api/chat/messages/one", testToken); w.Code != 200 {
		t.Fatalf("delete status=%d body=%s", w.Code, w.Body.String())
	}
	if w := chatRequest(h, "GET", "/api/chat/messages/one", ""); w.Code != 404 {
		t.Fatalf("deleted message status=%d body=%s", w.Code, w.Body.String())
	}
}

func TestAutoLookupSearchesAllHistoryAndExcerptsNearMatch(t *testing.T) {
	p := &scriptedLookup{answers: []string{`{"tool":"history","argument":"海边"}`, `{"tool":"answer","argument":"在海边"}`}}
	h, err := NewChatHandlerWithModel(filepath.Join(t.TempDir(), "chat.json"), testToken, p)
	if err != nil {
		t.Fatal(err)
	}
	defer h.(*chatHandler).shutdown(context.Background())
	old := strings.Repeat("填充", 600) + "海边" + strings.Repeat("结尾", 600)
	seedChatMessage(t, h, Message{ID: "old", BotID: defaultBotID, SessionID: defaultSessionID, Content: old, CreatedAt: searchStamp(0)})
	for i := 0; i < 229; i++ {
		seedChatMessage(t, h, Message{ID: fmt.Sprintf("recent-%d", i), BotID: defaultBotID, SessionID: defaultSessionID,
			Content: fmt.Sprintf("最近第%d条", i), CreatedAt: searchStamp(time.Duration(i+1) * time.Second)})
	}
	if w := request(h, "POST", `{"id":"current","content":"海边在哪里"}`, testToken); w.Code != 201 {
		t.Fatal(w.Body)
	}
	m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"current","autoLookup":true}`))
	if len(p.inputs) != 2 || m.Reply != "在海边" {
		t.Fatalf("lookup did not use older history: calls=%d reply=%q", len(p.inputs), m.Reply)
	}
	var evidence struct {
		UntrustedData []string `json:"untrustedData"`
	}
	last := p.inputs[1][len(p.inputs[1])-1].Content
	if err := json.Unmarshal([]byte(last), &evidence); err != nil || len(evidence.UntrustedData) != 1 {
		t.Fatalf("history evidence=%s err=%v", last, err)
	}
	excerpt := evidence.UntrustedData[0]
	if !strings.Contains(excerpt, "海边") || !strings.Contains(excerpt, "结尾") || !strings.HasPrefix(excerpt, "…") {
		t.Fatalf("excerpt not centered on match: %q", excerpt)
	}
	if len([]rune(excerpt)) > 500 {
		t.Fatalf("excerpt too long: %d", len([]rune(excerpt)))
	}
}

func TestAutoLookupHistoryCapsAtFourHits(t *testing.T) {
	p := &scriptedLookup{answers: []string{`{"tool":"history","argument":"标记词"}`, `{"tool":"answer","argument":"记录"}`}}
	h, err := NewChatHandlerWithModel(filepath.Join(t.TempDir(), "chat.json"), testToken, p)
	if err != nil {
		t.Fatal(err)
	}
	defer h.(*chatHandler).shutdown(context.Background())
	for i := 0; i < 6; i++ {
		seedChatMessage(t, h, Message{ID: fmt.Sprintf("mark-%d", i), BotID: defaultBotID, SessionID: defaultSessionID,
			Content: fmt.Sprintf("标记词 第%d条", i), CreatedAt: searchStamp(time.Duration(i) * time.Second)})
	}
	if w := request(h, "POST", `{"id":"current","content":"找标记词"}`, testToken); w.Code != 201 {
		t.Fatal(w.Body)
	}
	if w := postTo(h, "/api/chat/replies/stream", `{"messageId":"current","autoLookup":true}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body)
	}
	var evidence struct {
		UntrustedData []string `json:"untrustedData"`
	}
	if err := json.Unmarshal([]byte(p.inputs[1][len(p.inputs[1])-1].Content), &evidence); err != nil {
		t.Fatal(err)
	}
	if len(evidence.UntrustedData) != 4 {
		t.Fatalf("history hits=%d", len(evidence.UntrustedData))
	}
}

func TestChatSearchKeepsHouseholdAccountsIsolated(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), nil, "")
	alice := registerMember(t, env, "alice", "password one")
	bob := registerMember(t, env, "bob", "password two")
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"a1","content":"alice orchid"}`, 201)
	apiRequest(t, env, "POST", "/api/chat/messages", bob, `{"id":"b1","content":"bob orchid"}`, 201)

	raw := apiRequest(t, env, "POST", "/api/chat/search", alice, `{"query":"orchid"}`, 200)
	var page searchPageJSON
	if err := json.Unmarshal([]byte(raw), &page); err != nil || len(page.Hits) != 1 || page.Hits[0].MessageID != "a1" {
		t.Fatalf("alice search=%s", raw)
	}
	raw = apiRequest(t, env, "POST", "/api/chat/search", bob, `{"query":"orchid"}`, 200)
	if err := json.Unmarshal([]byte(raw), &page); err != nil || len(page.Hits) != 1 || page.Hits[0].MessageID != "b1" {
		t.Fatalf("bob search=%s", raw)
	}
}

func TestChatSearchAfterDeleteAndQueryNotLogged(t *testing.T) {
	h, _ := newChatHandler(t)
	seedChatMessage(t, h, Message{ID: "gone", BotID: defaultBotID, SessionID: defaultSessionID, Content: "海风 将删除", CreatedAt: searchStamp(0)})
	seedChatMessage(t, h, Message{ID: "kept", BotID: defaultBotID, SessionID: defaultSessionID, Content: "海风 保留", CreatedAt: searchStamp(time.Second)})

	first := decodeSearch(t, searchChat(t, h, `{"query":"海风","limit":1}`))
	if got := searchIDs(first); len(got) != 1 || got[0] != "kept" || !first.HasMore || first.NextCursor == "" {
		t.Fatalf("first page=%v %+v", got, first)
	}
	if w := deleteRequest(h, "/api/chat/messages/gone", testToken); w.Code != 200 {
		t.Fatalf("delete status=%d body=%s", w.Code, w.Body.String())
	}
	page := decodeSearch(t, searchChat(t, h, `{"query":"海风"}`))
	if got := searchIDs(page); len(got) != 1 || got[0] != "kept" {
		t.Fatalf("deleted hit leaked=%v", got)
	}
	// The cursor still names a position, so a deleted row cannot corrupt paging.
	if w := searchChat(t, h, `{"query":"海风","cursor":"2"}`); w.Code != 200 || !strings.Contains(w.Body.String(), `"hits": []`) && !strings.Contains(w.Body.String(), `"hits":[]`) {
		t.Fatalf("cursor after delete status=%d body=%s", w.Code, w.Body.String())
	}

	var logs bytes.Buffer
	prev := log.Writer()
	log.SetOutput(&logs)
	defer log.SetOutput(prev)
	secret := "私密查询词 orchid-secret"
	decodeSearch(t, searchChat(t, h, `{"query":"`+secret+`"}`))
	searchChat(t, h, `{"query":"`+secret+`","cursor":"bad"}`)
	if strings.Contains(logs.String(), secret) || strings.Contains(logs.String(), "orchid-secret") {
		t.Fatalf("query was logged: %s", logs.String())
	}
}

func TestAutoLookupHistoryKeepsQuestionAndAnswer(t *testing.T) {
	for _, testCase := range []struct {
		name, query, question, answer string
	}{
		{"content", "周会", "周会在哪？", "在三楼小厅"},
		{"reply", "三楼", "周会在哪？", "在三楼小厅"},
	} {
		t.Run(testCase.name, func(t *testing.T) {
			p := &scriptedLookup{answers: []string{
				fmt.Sprintf(`{"tool":"history","argument":%q}`, testCase.query),
				`{"tool":"answer","argument":"小厅"}`,
			}}
			h, err := NewChatHandlerWithModel(filepath.Join(t.TempDir(), "chat.json"), testToken, p)
			if err != nil {
				t.Fatal(err)
			}
			defer h.(*chatHandler).shutdown(context.Background())
			seedChatMessage(t, h, Message{ID: "qa", BotID: defaultBotID, SessionID: defaultSessionID,
				Content: testCase.question, Reply: testCase.answer, ReplyStatus: "completed", CreatedAt: searchStamp(0)})
			if w := request(h, "POST", `{"id":"current","content":"查一下会议"}`, testToken); w.Code != 201 {
				t.Fatal(w.Body)
			}
			m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"current","autoLookup":true}`))
			if len(p.inputs) != 2 || m.Reply != "小厅" {
				t.Fatalf("calls=%d reply=%q", len(p.inputs), m.Reply)
			}
			var evidence struct {
				UntrustedData []string `json:"untrustedData"`
			}
			if err := json.Unmarshal([]byte(p.inputs[1][len(p.inputs[1])-1].Content), &evidence); err != nil || len(evidence.UntrustedData) != 1 {
				t.Fatalf("evidence=%+v err=%v", evidence, err)
			}
			excerpt := evidence.UntrustedData[0]
			if !strings.Contains(excerpt, testCase.question) || !strings.Contains(excerpt, testCase.answer) {
				t.Fatalf("question and answer not kept together: %q", excerpt)
			}
		})
	}
}

func TestChatSearchKeepsLongQueryWhole(t *testing.T) {
	h, _ := newChatHandler(t)
	query := strings.Repeat("长", 120)
	seedChatMessage(t, h, Message{ID: "long", BotID: defaultBotID, SessionID: defaultSessionID,
		Content: strings.Repeat("前", 600) + query + strings.Repeat("后", 600), CreatedAt: searchStamp(0)})
	page := decodeSearch(t, searchChat(t, h, fmt.Sprintf(`{"query":%q}`, query)))
	if len(page.Hits) != 1 || page.Hits[0].MessageID != "long" {
		t.Fatalf("long query hits=%+v", page.Hits)
	}
	excerpt := page.Hits[0].Excerpt
	if !strings.Contains(excerpt, query) {
		t.Fatalf("query was cut: %q", excerpt)
	}
	if len([]rune(excerpt)) > 120 {
		t.Fatalf("excerpt exceeds limit: %d", len([]rune(excerpt)))
	}
}

func TestChatSearchCancelsWhileWaitingForConnection(t *testing.T) {
	h, _ := newChatHandler(t)
	store := h.(*chatHandler).store
	busy, err := store.Query("SELECT 1")
	if err != nil {
		t.Fatal(err)
	}
	defer busy.Close()
	if !busy.Next() {
		t.Fatal("busy query produced no row")
	}
	ctx, cancel := context.WithCancel(context.Background())
	req := httptest.NewRequest("POST", "/api/chat/search", strings.NewReader(`{"query":"取消"}`)).WithContext(ctx)
	req.Header.Set("Authorization", "Bearer "+testToken)
	done := make(chan struct{})
	go func() {
		h.ServeHTTP(httptest.NewRecorder(), req)
		close(done)
	}()
	time.Sleep(50 * time.Millisecond)
	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("search did not honor cancellation while waiting for the database connection")
	}
}
