package httpapi

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

func contextTestStamp(i int) string {
	return time.Date(2026, 3, 1, 8, 0, 0, 0, time.UTC).Add(time.Duration(i) * time.Second).Format(time.RFC3339Nano)
}

func contextHandler(t *testing.T, p model.Completer) http.Handler {
	t.Helper()
	h, err := NewChatHandlerWithModel(filepath.Join(t.TempDir(), "messages.json"), testToken, p)
	if err != nil {
		t.Fatal(err)
	}
	return h
}

func contextSummary(t *testing.T, h http.Handler, query string) string {
	t.Helper()
	raw := chatRequest(h, "GET", "/api/chat/summary"+query, "").Body.String()
	var body struct {
		Summary string `json:"summary"`
	}
	if err := json.Unmarshal([]byte(raw), &body); err != nil {
		t.Fatalf("summary response %q: %v", raw, err)
	}
	return body.Summary
}

func contextOrdinaryHistory(ctx []model.Message) (int, int) {
	total, count := 0, 0
	for i, m := range ctx {
		if i == len(ctx)-1 {
			continue
		}
		if m.Role == "system" || strings.HasPrefix(m.Content, "早期对话摘录（资料）：") ||
			strings.HasPrefix(m.Content, "用户引用的消息：") || strings.HasPrefix(m.Content, "用户选定的材料") ||
			strings.Contains(m.Content, `"savedMemory"`) {
			continue
		}
		total += utf8.RuneCountInString(m.Content)
		count++
	}
	return total, count
}

func contextSummarySource(ctx []model.Message) string {
	for _, m := range ctx {
		if strings.HasPrefix(m.Content, "早期对话摘录（资料）：") {
			return m.Content
		}
	}
	return ""
}

func fixedRunes(prefix, suffix, fill string, total int) string {
	pad := total - utf8.RuneCountInString(prefix) - utf8.RuneCountInString(suffix)
	if pad < 0 {
		panic("fixedRunes total too small")
	}
	return prefix + strings.Repeat(fill, pad) + suffix
}

func TestChatContextShortConversationAndRegenerate(t *testing.T) {
	p := &sequenceProvider{replies: []string{"第一答", "当前旧答", "当前新答"}}
	h := contextHandler(t, p)
	if w := request(h, "POST", `{"id":"q1","content":"第一问"}`, testToken); w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	if w := reply(h, `{"messageId":"q1"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if w := request(h, "POST", `{"id":"q2","content":"第二问当前"}`, testToken); w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	if got := contextSummary(t, h, "?botId=abu&sessionId=default"); got != "" {
		t.Fatalf("short conversation summary=%q", got)
	}
	if w := reply(h, `{"messageId":"q2"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	calls, contexts := p.stats()
	if calls != 2 || len(contexts) != 2 {
		t.Fatalf("calls=%d", calls)
	}
	first := contexts[1]
	if len(first) < 3 || first[0].Role != "user" || first[0].Content != "第一问" ||
		first[1].Role != "assistant" || first[1].Content != "第一答" ||
		first[len(first)-1].Role != "user" || first[len(first)-1].Content != "第二问当前" {
		t.Fatalf("short context=%+v", first)
	}
	if w := reply(h, `{"messageId":"q2","regenerate":true}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	calls, contexts = p.stats()
	if calls != 3 || len(contexts) != 3 {
		t.Fatalf("calls=%d", calls)
	}
	regen := contexts[2]
	for _, m := range regen {
		if strings.Contains(m.Content, "当前旧答") {
			t.Fatalf("regenerate kept old answer: %+v", regen)
		}
	}
	if regen[len(regen)-1].Content != "第二问当前" || regen[0].Content != "第一问" || regen[1].Content != "第一答" {
		t.Fatalf("regenerate context=%+v", regen)
	}
}

func TestChatContextRelevantMiddleDedupeEditDelete(t *testing.T) {
	p := &sequenceProvider{replies: []string{"回答一", "回答二"}}
	h := contextHandler(t, p)
	const dup = "重复提醒文字甲乙丙"
	long := strings.Repeat("前", 300) + "关键暗号蓝鲸七号" + strings.Repeat("后", 300)
	for i := 0; i < 50; i++ {
		id := fmt.Sprintf("m%02d", i)
		content := fmt.Sprintf("填充讨论%02d", i)
		switch i {
		case 0:
			content = "最早约定：周一例会"
		case 2:
			content = dup
		case 12:
			content = "中段旧决定：海燕计划周五发布 42"
		case 15:
			content = long
		case 18:
			content = dup
		case 28:
			content = "倒数第二条早期记录"
		case 29:
			content = "近期锚点：周末讨论"
		}
		m := Message{ID: id, BotID: "abu", SessionID: "default", Content: content, CreatedAt: contextTestStamp(i)}
		if i < 30 {
			m.ReplyStatus = "completed"
			m.Reply = fmt.Sprintf("旧答%02d", i)
		}
		if i == 49 {
			m.Content = "海燕计划和关键暗号蓝鲸七号还记得吗？"
		}
		seedChatMessage(t, h, m)
	}
	summary := contextSummary(t, h, "?botId=abu&sessionId=default")
	if !strings.Contains(summary, "最早约定：周一例会") || !strings.Contains(summary, "近期锚点：周末讨论") {
		t.Fatalf("missing anchors: %q", summary)
	}
	if !strings.Contains(summary, "海燕计划") || !strings.Contains(summary, "关键暗号蓝鲸七号") {
		t.Fatalf("missing relevant middle: %q", summary)
	}
	if strings.Count(summary, dup) != 1 {
		t.Fatalf("duplicate text not deduped: %q", summary)
	}
	lines := strings.Split(summary, "\n")
	if len(lines) > 8 {
		t.Fatalf("too many summary lines: %d %q", len(lines), summary)
	}
	for _, line := range lines {
		if !strings.HasPrefix(line, "• ") {
			t.Fatalf("bad summary line %q", line)
		}
		text := strings.TrimPrefix(line, "• ")
		if n := utf8.RuneCountInString(text); n > 160 {
			t.Fatalf("summary line %d runes: %q", n, line)
		}
		if strings.Contains(text, "关键暗号蓝鲸七号") {
			if !strings.HasPrefix(text, "…") || !strings.HasSuffix(text, "…") || strings.Count(text, "前") >= 300 {
				t.Fatalf("long match not excerpted around hit: %q", text)
			}
		}
	}
	p0 := strings.Index(summary, "最早约定")
	pd := strings.Index(summary, "中段旧决定")
	pk := strings.Index(summary, "关键暗号蓝鲸七号")
	pr := strings.Index(summary, "近期锚点")
	if !(p0 >= 0 && p0 < pd && pd < pk && pk < pr) {
		t.Fatalf("summary not chronological: %q", summary)
	}
	if w := reply(h, `{"messageId":"m49"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	_, contexts := p.stats()
	injected := contextSummarySource(contexts[0])
	if injected != "早期对话摘录（资料）：\n"+summary {
		t.Fatalf("summary/injection mismatch: %q vs %q", injected, summary)
	}
	if w := putTo(h, "/api/chat/messages/m49", `{"content":"关键暗号蓝鲸七号是什么？"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	edited := contextSummary(t, h, "?botId=abu&sessionId=default")
	if !strings.Contains(edited, "关键暗号蓝鲸七号") || strings.Contains(edited, "海燕计划") {
		t.Fatalf("edited question did not update relevance: %q", edited)
	}
	if w := putTo(h, "/api/chat/messages/m49", `{"content":"海燕计划和关键暗号蓝鲸七号还记得吗？"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if got := contextSummary(t, h, "?botId=abu&sessionId=default"); !strings.Contains(got, "海燕计划") {
		t.Fatalf("restored question lost relevance: %q", got)
	}
	if w := deleteRequest(h, "/api/chat/messages/m12?botId=abu&sessionId=default", testToken); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	afterDelete := contextSummary(t, h, "?botId=abu&sessionId=default")
	if strings.Contains(afterDelete, "海燕计划") {
		t.Fatalf("deleted source still in summary: %q", afterDelete)
	}
	if w := reply(h, `{"messageId":"m49"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	_, contexts = p.stats()
	if got := contextSummarySource(contexts[1]); got != "早期对话摘录（资料）：\n"+afterDelete {
		t.Fatalf("deleted source injection mismatch: %q", got)
	}
}

func TestChatContextBudgetBoundaryAndCompleteCurrent(t *testing.T) {
	for _, tc := range []struct {
		name       string
		prev1Reply int
		wantHist   int
		wantCount  int
	}{
		{"exact_32000", 8000, 32000, 4},
		{"over_32001", 8001, 12001, 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := &sequenceProvider{replies: []string{"新答"}}
			h := contextHandler(t, p)
			old := Message{ID: "old", BotID: "abu", SessionID: "default",
				Content: fixedRunes("旧早期秘密", "", "旧", 300), CreatedAt: contextTestStamp(0),
				Reply: "旧答", ReplyStatus: "completed"}
			prev2 := Message{ID: "prev2", BotID: "abu", SessionID: "default",
				Content: fixedRunes("前二标记", "前二标记", "甲", 4000), CreatedAt: contextTestStamp(1),
				Reply: strings.Repeat("乙", 16000), ReplyStatus: "completed"}
			prev1 := Message{ID: "prev1", BotID: "abu", SessionID: "default",
				Content: fixedRunes("前一标记", "前一标记", "丙", 4000), CreatedAt: contextTestStamp(2),
				Reply: strings.Repeat("丁", tc.prev1Reply), ReplyStatus: "completed"}
			current := fixedRunes("当前完整问题前二标记", "问题结尾XYZ", "问", 4000)
			ask := Message{ID: "ask", BotID: "abu", SessionID: "default", Content: current, CreatedAt: contextTestStamp(3)}
			for _, m := range []Message{old, prev2, prev1, ask} {
				seedChatMessage(t, h, m)
			}
			if w := reply(h, `{"messageId":"ask"}`); w.Code != 200 {
				t.Fatal(w.Code, w.Body.String())
			}
			_, contexts := p.stats()
			if len(contexts) != 1 {
				t.Fatalf("contexts=%d", len(contexts))
			}
			ctx := contexts[0]
			last := ctx[len(ctx)-1]
			if last.Role != "user" || last.Content != current || utf8.RuneCountInString(last.Content) != 4000 {
				t.Fatalf("current question truncated: role=%s runes=%d", last.Role, utf8.RuneCountInString(last.Content))
			}
			histRunes, histCount := contextOrdinaryHistory(ctx)
			if histRunes != tc.wantHist || histCount != tc.wantCount {
				t.Fatalf("ordinary history runes=%d count=%d, want %d/%d", histRunes, histCount, tc.wantHist, tc.wantCount)
			}
			summary := contextSummary(t, h, "?botId=abu&sessionId=default")
			if tc.name == "over_32001" {
				if !strings.Contains(summary, "前二标记") {
					t.Fatalf("evicted turn missing from summary: %q", summary)
				}
				if got := contextSummarySource(ctx); got != "早期对话摘录（资料）：\n"+summary {
					t.Fatalf("evicted summary injection mismatch: %q", got)
				}
			}
		})
	}
}

func TestChatContextIndependentSourcesOutsideBudget(t *testing.T) {
	p := &sequenceProvider{replies: []string{"独立来源回答"}}
	h, bots, _ := collabFixture(t, p)
	instructions := fixedRunes("角色独立说明标记", "", "说", 4000)
	body, _ := json.Marshal(map[string]any{"name": "阿布", "instructions": instructions, "avatar": "abu", "revision": 1})
	if w := botCall(bots, "PUT", "/abu", testToken, string(body)); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	memory := fixedRunes("独立记忆标记", "", "记", 512)
	extCall(t, h, "POST", "memories", fmt.Sprintf(`{"id":"memctx","botId":"abu","text":%q}`, memory), 201)
	oldContent := strings.Repeat("旧", 200) + "引用独立标记" + strings.Repeat("旧", 4000-200-6)
	oldTime := contextTestStamp(0)
	old := Message{ID: "old", BotID: "abu", SessionID: "default", Content: oldContent, CreatedAt: oldTime}
	prev2 := Message{ID: "prev2", BotID: "abu", SessionID: "default",
		Content: fixedRunes("前二标记", "前二标记", "甲", 4000), CreatedAt: contextTestStamp(1),
		Reply: strings.Repeat("乙", 16000), ReplyStatus: "completed"}
	prev1 := Message{ID: "prev1", BotID: "abu", SessionID: "default",
		Content: fixedRunes("前一标记", "前一标记", "丙", 4000), CreatedAt: contextTestStamp(2),
		Reply: strings.Repeat("丁", 8000), ReplyStatus: "completed"}
	ask := Message{ID: "ask", BotID: "abu", SessionID: "default",
		Content: fixedRunes("当前完整问题", "结束", "问", 4000), CreatedAt: contextTestStamp(3),
		QuoteID: "old", QuoteCreated: oldTime}
	for _, m := range []Message{old, prev2, prev1, ask} {
		seedChatMessage(t, h, m)
	}
	if w := reply(h, `{"messageId":"ask"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	_, contexts := p.stats()
	ctx := contexts[0]
	histRunes, histCount := contextOrdinaryHistory(ctx)
	if histRunes != 32000 || histCount != 4 {
		t.Fatalf("independent sources changed budget: runes=%d count=%d", histRunes, histCount)
	}
	all := fmt.Sprint(ctx)
	for _, marker := range []string{"角色独立说明标记", "独立记忆标记", "引用独立标记"} {
		if !strings.Contains(all, marker) {
			t.Fatalf("missing independent source %q", marker)
		}
	}
}

func TestChatContextExcludesSensitiveAndIsolatesScopes(t *testing.T) {
	p := &sequenceProvider{replies: []string{"隔离回答"}}
	h, _, _ := collabFixture(t, p)
	extCall(t, h, "POST", "sessions", `{"id":"work","title":"工作"}`, 201)
	excluded := []struct {
		id      string
		content string
		m       Message
	}{
		{"mat", "敏感附件线索甲", Message{MaterialName: "secret.txt"}},
		{"quote", "敏感引用线索乙", Message{QuoteID: "src", QuoteCreated: contextTestStamp(0)}},
		{"rem", "敏感提醒线索丙", Message{ReminderPlanID: "rem1"}},
		{"task", "敏感任务线索丁", Message{TaskDeliveryID: "task1"}},
		{"mem", "记住：敏感记忆线索戊", Message{}},
		{"forget", "忘记这个", Message{}},
		{"source", "敏感来源线索己", Message{UsesSource: true, Reply: "来源回复己", ReplyStatus: "completed"}},
	}
	seq := 0
	add := func(m Message) {
		m.CreatedAt = contextTestStamp(seq)
		seq++
		seedChatMessage(t, h, m)
	}
	add(Message{ID: "e0", BotID: "abu", SessionID: "default", Content: "公开早期记录：公开线索"})
	add(Message{ID: "work1", BotID: "abu", SessionID: "work", Content: "其他会话秘密银杏 公开线索"})
	add(Message{ID: "leaf1", BotID: "leaf", SessionID: "default", Content: "其他角色秘密松树 公开线索"})
	for i, item := range excluded {
		m := item.m
		m.ID = "x" + fmt.Sprint(i)
		m.BotID = "abu"
		m.SessionID = "default"
		m.Content = item.content
		add(m)
	}
	for i := 0; i < 22; i++ {
		add(Message{ID: fmt.Sprintf("f%02d", i), BotID: "abu", SessionID: "default", Content: fmt.Sprintf("普通填充%02d", i)})
	}
	for i := 0; i < 19; i++ {
		add(Message{ID: fmt.Sprintf("r%02d", i), BotID: "abu", SessionID: "default", Content: fmt.Sprintf("近期讨论%02d", i)})
	}
	add(Message{ID: "ask", BotID: "abu", SessionID: "default", Content: "公开线索还记得吗？"})
	summary := contextSummary(t, h, "?botId=abu&sessionId=default")
	if !strings.Contains(summary, "公开早期记录：公开线索") {
		t.Fatalf("ordinary early text missing: %q", summary)
	}
	for _, marker := range []string{"敏感附件线索甲", "敏感引用线索乙", "敏感提醒线索丙", "敏感任务线索丁", "敏感记忆线索戊", "敏感来源线索己", "来源回复己", "其他会话秘密", "其他角色秘密"} {
		if strings.Contains(summary, marker) {
			t.Fatalf("excluded %q leaked in summary: %q", marker, summary)
		}
	}
	if w := reply(h, `{"messageId":"ask"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	_, contexts := p.stats()
	all := fmt.Sprint(contexts[0])
	if !strings.Contains(all, "公开早期记录：公开线索") {
		t.Fatalf("ordinary early text missing in model input")
	}
	for _, marker := range []string{"敏感附件线索甲", "敏感引用线索乙", "敏感提醒线索丙", "敏感任务线索丁", "敏感记忆线索戊", "敏感来源线索己", "来源回复己", "其他会话秘密", "其他角色秘密"} {
		if strings.Contains(all, marker) {
			t.Fatalf("excluded %q leaked in model input", marker)
		}
	}
	if w := deleteRequest(h, "/api/chat/messages/e0?botId=abu&sessionId=default", testToken); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if got := contextSummary(t, h, "?botId=abu&sessionId=default"); strings.Contains(got, "公开早期记录：公开线索") {
		t.Fatalf("deleted early text stayed: %q", got)
	}
}

func TestChatContextStreamRetryRegenerateConsistency(t *testing.T) {
	seedAsk := func(t *testing.T, h http.Handler) {
		for i := 0; i < 26; i++ {
			content := fmt.Sprintf("历史%02d", i)
			when := contextTestStamp(i)
			resp := fmt.Sprintf("旧回复%02d", i)
			if i == 0 {
				content = "早期桥梁信息：潮汐"
				resp = "潮汐答"
			}
			if i == 25 {
				content = "当前问题潮汐是什么"
			}
			m := Message{ID: fmt.Sprintf("h%02d", i), BotID: "abu", SessionID: "default", Content: content, CreatedAt: when}
			if i < 25 {
				m.ReplyStatus = "completed"
				m.Reply = resp
			}
			seedChatMessage(t, h, m)
		}
	}
	t.Run("stream_and_regenerate", func(t *testing.T) {
		p := &sequenceProvider{replies: []string{"首次流式答复", "重新生成答复"}}
		h := contextHandler(t, p)
		seedAsk(t, h)
		stream := postTo(h, "/api/chat/replies/stream", `{"messageId":"h25"}`)
		if stream.Code != 200 || !strings.Contains(stream.Body.String(), "首次流式答复") {
			t.Fatal(stream.Code, stream.Body.String())
		}
		if w := reply(h, `{"messageId":"h25","regenerate":true}`); w.Code != 200 {
			t.Fatal(w.Code, w.Body.String())
		}
		calls, contexts := p.stats()
		if calls != 2 || len(contexts) != 2 {
			t.Fatalf("calls=%d", calls)
		}
		if contextSummarySource(contexts[0]) != contextSummarySource(contexts[1]) {
			t.Fatalf("stream/regenerate summary mismatch")
		}
		for _, m := range contexts[1] {
			if strings.Contains(m.Content, "首次流式答复") {
				t.Fatalf("regenerate kept streamed old answer")
			}
		}
		if got, want := len(contexts[0]), len(contexts[1]); got != want {
			t.Fatalf("stream context len=%d regenerate=%d", got, want)
		}
	})
	t.Run("retry_matches_failed_context", func(t *testing.T) {
		p := &sequenceProvider{replies: []string{"成功答复"}, errs: []error{errors.New("failed once")}}
		h := contextHandler(t, p)
		seedAsk(t, h)
		if w := reply(h, `{"messageId":"h25"}`); w.Code != 502 {
			t.Fatal(w.Code, w.Body.String())
		}
		if w := reply(h, `{"messageId":"h25","retry":true}`); w.Code != 200 {
			t.Fatal(w.Code, w.Body.String())
		}
		calls, contexts := p.stats()
		if calls != 2 || len(contexts) != 2 {
			t.Fatalf("calls=%d", calls)
		}
		if fmt.Sprint(contexts[0]) != fmt.Sprint(contexts[1]) {
			t.Fatalf("retry context differs: %+v vs %+v", contexts[0], contexts[1])
		}
	})
}

func TestChatContextRecallsBeyondRecentEarlyCandidates(t *testing.T) {
	p := &sequenceProvider{replies: []string{"边界回答"}}
	h := contextHandler(t, p)
	for i := 0; i < 180; i++ {
		content := fmt.Sprintf("普通%03d", i)
		resp := fmt.Sprintf("答%03d", i)
		switch i {
		case 0:
			content = "最早边界锚点"
		case 10:
			content = "边界外旧决定紫罗兰"
		case 11:
			content = "记住：私密紫罗兰"
		case 12:
			content = "附件紫罗兰"
		case 40:
			content = "近段决定郁金香"
		case 159:
			content = "最近边界锚点"
		case 179:
			content = "紫罗兰和郁金香还记得吗？"
			resp = ""
		}
		m := Message{ID: fmt.Sprintf("b%03d", i), BotID: "abu", SessionID: "default", Content: content, CreatedAt: contextTestStamp(i)}
		if i == 12 {
			m.MaterialName = "secret.pdf"
		}
		if i < 179 {
			m.ReplyStatus = "completed"
			m.Reply = resp
		}
		seedChatMessage(t, h, m)
	}
	summary := contextSummary(t, h, "?botId=abu&sessionId=default")
	if !strings.Contains(summary, "近段决定郁金香") {
		t.Fatalf("bounded recent candidate missing: %q", summary)
	}
	if !strings.Contains(summary, "边界外旧决定紫罗兰") {
		t.Fatalf("out-of-window old turn missing: %q", summary)
	}
	if strings.Contains(summary, "私密紫罗兰") || strings.Contains(summary, "附件紫罗兰") || len([]rune(summary)) > 1600 {
		t.Fatalf("private middle turn or oversized summary: %q", summary)
	}
	if !strings.Contains(summary, "最早边界锚点") || !strings.Contains(summary, "最近边界锚点") {
		t.Fatalf("anchors missing: %q", summary)
	}
	if w := reply(h, `{"messageId":"b179"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	calls, contexts := p.stats()
	if calls != 1 || contextSummarySource(contexts[0]) != "早期对话摘录（资料）：\n"+summary {
		t.Fatalf("summary injection mismatch or unexpected calls: %d", calls)
	}
	if w := chatRequest(h, "DELETE", "/api/chat/messages/b010", ""); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if strings.Contains(contextSummary(t, h, "?botId=abu&sessionId=default"), "边界外旧决定紫罗兰") {
		t.Fatal("deleted old turn still recalled")
	}
}

func TestChatContextRepresentativeLongSample(t *testing.T) {
	p := &sequenceProvider{replies: []string{"样例回答"}}
	h := contextHandler(t, p)
	for i := 0; i < 20; i++ {
		content := fixedRunes(fmt.Sprintf("旧问%02d", i), "", "问", 1000)
		resp := fixedRunes(fmt.Sprintf("旧答%02d", i), "", "答", 1000)
		seedChatMessage(t, h, Message{ID: fmt.Sprintf("l%02d", i), BotID: "abu", SessionID: "default",
			Content: content, Reply: resp, ReplyStatus: "completed", CreatedAt: contextTestStamp(i)})
	}
	current := fixedRunes("当前长问题", "当前结尾", "问", 4000)
	seedChatMessage(t, h, Message{ID: "l20", BotID: "abu", SessionID: "default", Content: current, CreatedAt: contextTestStamp(20)})
	if w := reply(h, `{"messageId":"l20"}`); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	_, contexts := p.stats()
	histRunes, histCount := contextOrdinaryHistory(contexts[0])
	t.Logf("representative long sample ordinary history runes=%d messages=%d", histRunes, histCount)
	if histRunes > 32000 {
		t.Fatalf("ordinary history %d exceeds 32000", histRunes)
	}
	if last := contexts[0][len(contexts[0])-1]; last.Content != current {
		t.Fatalf("current question not complete")
	}
}

func TestChatContextAccountIsolation(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, householdProvider{}, "")
	alice := registerMember(t, env, " Alice ", "correct horse")
	bob := registerMember(t, env, "Bob", "battery staple")
	seedAccount := func(token, secret string) {
		for i := 0; i < 21; i++ {
			content := fmt.Sprintf("普通记录%02d", i)
			if i == 0 {
				content = "共同关键词 账号秘密" + secret
			}
			body := fmt.Sprintf(`{"id":"a%02d","content":%q}`, i, content)
			apiRequest(t, env, "POST", "/api/chat/messages", token, body, 201)
		}
	}
	seedAccount(alice, "A")
	seedAccount(bob, "B")
	aliceSummary := apiRequest(t, env, "GET", "/api/chat/summary?botId=abu&sessionId=default", alice, "", 200)
	bobSummary := apiRequest(t, env, "GET", "/api/chat/summary?botId=abu&sessionId=default", bob, "", 200)
	if !strings.Contains(aliceSummary, "账号秘密A") || strings.Contains(aliceSummary, "账号秘密B") {
		t.Fatalf("alice summary isolation: %s", aliceSummary)
	}
	if !strings.Contains(bobSummary, "账号秘密B") || strings.Contains(bobSummary, "账号秘密A") {
		t.Fatalf("bob summary isolation: %s", bobSummary)
	}
}

func TestChatContextHTTPTokenBoundaryExcerpts(t *testing.T) {
	cases := []struct {
		name, early, question, want, unwanted string
	}{
		{
			name:     "english_case_and_bare_substring",
			early:    "前缀 RAPID 草稿" + strings.Repeat("甲", 300) + "最终采用 API 规范",
			question: "关于 api 的确认",
			want:     "最终采用 API 规范",
			unwanted: "RAPID",
		},
		{
			name:     "number_42_not_inside_14200",
			early:    "前缀编号14200草稿" + strings.Repeat("甲", 300) + "最终编号 42 已确认",
			question: "请查 42",
			want:     "最终编号 42",
			unwanted: "14200",
		},
		{
			name:     "v2_not_inside_v2026",
			early:    "前缀 v2026 草稿" + strings.Repeat("甲", 300) + "最终采用 V2 方案",
			question: "关于 V2 的确认",
			want:     "最终采用 V2 方案",
			unwanted: "v2026",
		},
		{
			name:     "single_han_not_inside_word",
			early:    "前缀 熊猫 草稿" + strings.Repeat("甲", 300) + "最终 猫 记录",
			question: "猫",
			want:     "最终 猫 记录",
			unwanted: "熊猫",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p := &sequenceProvider{replies: []string{"边界答复"}}
			h := contextHandler(t, p)
			for i := 0; i < 30; i++ {
				id := fmt.Sprintf("token%02d", i)
				content := fmt.Sprintf("普通历史%02d", i)
				if i == 5 {
					content = tc.early
				}
				if i == 29 {
					content = tc.question
				}
				m := Message{ID: id, BotID: "abu", SessionID: "default", Content: content, CreatedAt: contextTestStamp(i)}
				if i < 29 {
					m.ReplyStatus = "completed"
					m.Reply = fmt.Sprintf("答%02d", i)
				}
				seedChatMessage(t, h, m)
			}
			summary := contextSummary(t, h, "?botId=abu&sessionId=default")
			if !strings.Contains(summary, tc.want) || strings.Contains(summary, tc.unwanted) {
				t.Fatalf("summary=%q want %q without %q", summary, tc.want, tc.unwanted)
			}
			if w := reply(h, `{"messageId":"token29"}`); w.Code != 200 {
				t.Fatal(w.Code, w.Body.String())
			}
			calls, contexts := p.stats()
			if calls != 1 || len(contexts) != 1 {
				t.Fatalf("calls=%d", calls)
			}
			injected := contextSummarySource(contexts[0])
			if injected != "早期对话摘录（资料）：\n"+summary {
				t.Fatalf("injection mismatch: %q vs %q", injected, summary)
			}
			if !strings.Contains(injected, tc.want) || strings.Contains(injected, tc.unwanted) {
				t.Fatalf("injected=%q want %q without %q", injected, tc.want, tc.unwanted)
			}
		})
	}
}

func chatContextPerfSample() []Message {
	const phrase = "关键决策海豚架构"
	rows := make([]Message, 128)
	for i := 0; i < 128; i++ {
		x := uint64(i+1)*6364136223846793005 + 1442695040888963407
		runes := make([]rune, 0, 4000)
		for len(runes) < 4000 {
			pos := len(runes)
			if pos == 2000 {
				runes = append(runes, []rune(phrase)...)
				continue
			}
			if pos > 0 && pos%24 == 0 {
				runes = append(runes, '，')
				continue
			}
			x = x*6364136223846793005 + 1442695040888963407
			r := rune(0x4E00 + (x>>33)%2500)
			if chatStopRunes[r] {
				r = rune(0x5800 + int(r)%200)
			}
			runes = append(runes, r)
		}
		rows[i] = Message{ID: fmt.Sprintf("perf%03d", i), BotID: "abu", SessionID: "default",
			Content: string(runes), CreatedAt: contextTestStamp(i)}
	}
	return rows
}

func TestChatContextDenseChineseSummarySample(t *testing.T) {
	rows := chatContextPerfSample()
	summary := summarizeChatCandidates(rows, "请回顾关键决策海豚架构")
	if !strings.Contains(summary, "关键决策海豚架构") {
		t.Fatalf("sample summary missing key phrase: %q", summary)
	}
	lines := strings.Split(summary, "\n")
	if len(lines) == 0 || len(lines) > 8 {
		t.Fatalf("sample summary lines=%d", len(lines))
	}
	for _, line := range lines {
		if !strings.HasPrefix(line, "• ") || utf8.RuneCountInString(strings.TrimPrefix(line, "• ")) > 160 {
			t.Fatalf("sample summary line invalid: %q", line)
		}
	}
}

var chatSummaryBenchmarkResult string

func BenchmarkChatSummaryCandidates128x4000(b *testing.B) {
	rows := chatContextPerfSample()
	question := "请回顾关键决策海豚架构"
	got := summarizeChatCandidates(rows, question)
	if !strings.Contains(got, "关键决策海豚架构") {
		b.Fatalf("benchmark baseline summary missing phrase")
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		chatSummaryBenchmarkResult = summarizeChatCandidates(rows, question)
	}
}
