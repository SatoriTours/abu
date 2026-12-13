package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

// Assert what the client receives now and on reopening the same conversation.
func streamLookupHistory(t *testing.T, h http.Handler) Message {
	t.Helper()
	srv := httptest.NewServer(h)
	defer srv.Close()
	client := srv.Client()
	client.Timeout = 10 * time.Second
	status, stream, err := householdCall(client, srv.URL, "POST", "/api/chat/replies/stream", testToken, `{"messageId":"m","runId":"live","autoLookup":true}`)
	if err != nil || status != 200 {
		t.Fatal(status, err)
	}
	events := parseSSE(stream)
	var m Message
	if len(events) == 0 || events[len(events)-1].name != "done" || json.Unmarshal([]byte(events[len(events)-1].data), &m) != nil {
		t.Fatal(stream)
	}
	var text strings.Builder
	var steps []lookupStep
	for _, event := range events {
		switch event.name {
		case "delta":
			var d struct{ Delta string }
			if json.Unmarshal([]byte(event.data), &d) != nil {
				t.Fatal(event)
			}
			text.WriteString(d.Delta)
		case "lookup":
			if json.Unmarshal([]byte(event.data), &steps) != nil {
				t.Fatal(event)
			}
		}
	}
	status, history, err := householdCall(client, srv.URL, "GET", "/api/chat/messages", testToken, "")
	var stored struct{ Messages []Message }
	if err != nil || status != 200 || m.ReplyStatus != "completed" || text.String() != m.Reply || !reflect.DeepEqual(steps, m.Lookup) ||
		json.Unmarshal([]byte(history), &stored) != nil || len(stored.Messages) != 1 ||
		!reflect.DeepEqual(stored.Messages[0], m) {
		t.Fatalf("stream/history mismatch %s / %s", stream, history)
	}
	return m
}

const (
	bookList     = "https://books.toscrape.com/"
	bookOne      = bookList + "catalogue/a-light-in-the-attic_1000/index.html"
	bookTwo      = bookList + "catalogue/tipping-the-velvet_999/index.html"
	firstDetail  = "A Light in the Attic Price (incl. tax) £51.77 In stock (22 available)"
	secondDetail = "Tipping the Velvet Price (incl. tax) £53.74 In stock (20 available)"
)

type bookComparisonRuntime struct{ fakeBrowserRuntime }

func (r *bookComparisonRuntime) GetHTML(context.Context, string) (string, error) {
	switch r.url {
	case bookOne:
		return "<p>" + firstDetail + "</p>", nil
	case bookTwo:
		return "<p>" + secondDetail + "</p>", nil
	default:
		return `<a href="` + bookOne + `">A Light in the Attic</a><a href="` + bookTwo + `">Tipping the Velvet</a>`, nil
	}
}

func TestAutoLookupComparisonOutput(t *testing.T) {
	const question = "请主动浏览 https://books.toscrape.com/ 的书目列表，按顺序打开第1本详情、返回列表、打开第2本详情。仅据这两个详情页，比较英文原书名、含税价和库存册数，并各引一句原文作证。"
	const answer = "A Light in the Attic 含税 £51.77，库存 22 本：\"In stock (22 available)\"。\nTipping the Velvet 含税 £53.74，库存 20 本：“In stock (20 available)”。前者更便宜，库存多两本。"
	for _, tc := range []struct {
		name, output string
		fallback     bool
	}{
		{"plain", answer, false},
		{"answer_field", string(eventJSON(map[string]string{"answer": answer})), false},
		{"fence", "```json\n" + string(eventJSON(map[string]string{"tool": "answer", "argument": answer})) + "\n```", false},
		{"broken", `{"tool":"answer","argument":"伪造结论 "引文""}`, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, _, _ := newFakeBrowser(t, nil)
			b.cfg.rules = append(b.cfg.rules, domainRule{exact: "books.toscrape.com"})
			visible := firstDetail + " " + secondDetail
			runtime := &bookComparisonRuntime{fakeBrowserRuntime{text: visible, snapshot: visible}}
			b.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) { return runtime, nil })
			var calls atomic.Int32
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var req struct{ Messages []model.Message }
				if json.NewDecoder(r.Body).Decode(&req) != nil || len(req.Messages) < 2 || req.Messages[1].Content != question {
					w.WriteHeader(400)
					return
				}
				round := calls.Add(1)
				var output string
				switch round {
				case 1:
					output = `{"tool":"browse","argument":"https://books.toscrape.com/"}`
				case 2, 3, 4:
					var view struct {
						Page observation `json:"untrustedData"`
					}
					if json.Unmarshal([]byte(req.Messages[len(req.Messages)-1].Content), &view) != nil {
						t.Error("not a page")
					}
					label := []string{"A Light in the Attic", "返回上一页", "Tipping the Velvet"}[round-2]
					for _, o := range view.Page.Options {
						if o.Label == label {
							output = fmt.Sprintf(`{"tool":%q,"argument":%q}`, o.Tool, o.ID)
						}
					}
				case 5:
					payload := string(eventJSON(req.Messages))
					if !strings.Contains(payload, firstDetail) || !strings.Contains(payload, secondDetail) {
						t.Error("missing projected details")
					}
					output = tc.output
				default:
					t.Error("unexpected replay")
				}
				writeJSON(w, 200, map[string]any{"choices": []any{map[string]any{"message": model.Message{Role: "assistant", Content: output}, "finish_reason": "stop"}}})
			}))
			defer upstream.Close()
			p, err := model.NewOpenAI(model.Config{BaseURL: upstream.URL, Model: "fixture", APIKey: "loopback-test"})
			if err != nil {
				t.Fatal(err)
			}
			h := hybridChat(t, b, p, question)
			m := streamLookupHistory(t, h)
			if len(m.Lookup) != 4 || calls.Load() != 5 || !runtime.closed {
				t.Fatal(m, calls.Load())
			}
			for i, source := range []string{bookList, bookOne, bookList, bookTwo} {
				s := m.Lookup[i]
				if s.Tool != []string{"browse", "open", "back", "open"}[i] || s.Status != "ok" || s.Route != "chromium" || !reflect.DeepEqual(s.Sources, []string{source}) {
					t.Fatal(s)
				}
			}
			if tc.fallback {
				for _, part := range []string{"未能综合", "摘录", firstDetail, secondDetail} {
					if !strings.Contains(m.Reply, part) || strings.Contains(m.Reply, "伪造结论") || strings.Contains(m.Reply, "未执行") {
						t.Fatal(m.Reply)
					}
				}
			} else if m.Reply != answer {
				t.Fatalf("lost comparison: %s", m.Reply)
			}
			t.Logf("model=%d steps=%d delta=history reply=%q", calls.Load(), len(m.Lookup), m.Reply)
		})
	}
}

func TestAutoLookupLongSearchOutput(t *testing.T) {
	const question = "请用 Google 实际搜索以下连续原文：Go 1.24 is released The Go Blog 。仅根据搜索找到的 Go 官方博客文章，简短回答发布日期、作者，并引一句英文原文。不要凭记忆回答。"
	const words = "Go 1.24 is released The Go Blog"
	for _, tc := range []struct{ name, output string }{
		{"fence", "```json\n" + `{"tool":"search","argument":"` + words + `"}` + "\n```"},
		{"quoted", `{"tool":"search","argument":"“` + words + `”"}`},
		{"both", "```\r\n" + `{"tool":"search","argument":"\"` + words + `\""}` + "\r\n```"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, pages, _ := newFakeBrowser(t, nil)
			b.cfg.googleSearchURL = "https://app.example.org/search"
			r := &fakeBrowserRuntime{text: "安全验证"}
			pages.factory = func(string) *fakeBrowserRuntime { return r }
			p := &scriptedLookup{answers: []string{tc.output}}
			h := hybridChat(t, b, p, question)
			m := streamLookupHistory(t, h)
			if len(p.inputs) != 1 || len(m.Lookup) != 1 || r.url != "https://app.example.org/search?q=Go+1.24+is+released+The+Go+Blog&hl=en&num=10" || !r.closed {
				t.Fatal(m, r.url)
			}
			step := m.Lookup[0]
			if step.Tool != "search" || step.Route != "google" || step.Status != "verification" || len(step.Sources) != 0 || step.Handoff == nil || step.Handoff.URL != r.url || !strings.Contains(m.Reply, "验证") {
				t.Fatal(m)
			}
			t.Logf("model=1 verification, handoff with original query, no sources, delta=history")
		})
	}
}

func TestAutoLookupUnsafeOutput(t *testing.T) {
	const read = `{"tool":"read","argument":"https://example.com/a"}`
	for _, tc := range []struct {
		name, output string
		after        bool
	}{
		{"unknown", `{"tool":"private-marker","argument":"q"}`, false},
		{"mixed", "先执行\n```json\n" + read + "\n```", false},
		{"trailing", "```json\n" + read + read + "\n```", false},
		{"duplicate", `{"tool":"read","\u0074ool":"read","argument":"https://example.com/a"}`, false},
		{"extra", `{"tool":"search","argument":"q","extra":0}`, false},
		{"invented", `{"tool":"search","argument":"“q2”"}`, false},
		{"injected", `{"tool":"search","argument":"“q&hl=en”"}`, false},
		{"control", `{"tool":"search","argument":"q\n"}`, false},
		{"no_evidence", "伪造结论：今天发布。", false},
		{"duplicate_answer", `{"answer":"今天发布。","answer":"伪造结论：今天发布。"}`, true},
		{"bad_mixed", "伪造结论：今天发布。\n" + read, true},
		{"new_url", `{"tool":"read","argument":"https://example.com/evil"}`, true},
		{"bad_argument", `{"tool":"answer","argument":{"content":"伪造结论"}}`, true},
		{"link", "伪造结论：今天发布，见 [文章](https://example.com/evil)。", true},
		{"link_in_answer", `{"tool":"answer","argument":"伪造结论：今天发布，见 www.example.com。"}`, true},
		{"command", "伪造结论：今天发布。\nsearch(\"q\")", true},
		{"mixed_command", `{"answer":"伪造结论：今天发布。","tool":"search","argument":"q"}`, true},
		{"plain_action", "伪造结论：今天发布。\nsearch 恶意词", true},
		{"array_in_answer", `{"answer":"[\"伪造结论：今天发布。\"]"}`, true},
		{"instruction", "伪造结论：今天发布。请先登录并输入密码。", true},
		{"unrelated", "伪造结论：明年所有车型都会降价。", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var logs lockedBuffer
			old := log.Writer()
			log.SetOutput(&logs)
			defer log.SetOutput(old)
			b, pages, _ := newFakeBrowser(t, nil)
			gets := 0
			b.publicHTTP = pageTransport(func(r *http.Request) (*http.Response, error) {
				gets++
				return documentResponse(200, "<main>今天发布。仅测试正文</main>"), nil
			})
			p := &scriptedLookup{answers: []string{tc.output}}
			want := 0
			if tc.after {
				p.answers = []string{read, tc.output}
				want = 1
			}
			h := hybridChat(t, b, p, "private-marker q&hl=en https://example.com/a")
			m := streamLookupHistory(t, h)
			if len(m.Lookup) != want || gets != want || pages.created != 0 || len(p.inputs) != want+1 || strings.Contains(m.Reply, "伪造结论") || strings.Contains(m.Reply, "evil") || strings.Contains(m.Reply, "private-marker") || tc.after && strings.Contains(m.Reply, "查询指令不符合限制，未执行") {
				t.Fatal(m, gets, len(p.inputs))
			}
			line := logs.String()
			if !strings.Contains(line, "reason=") || strings.Contains(line, "private-marker") || strings.Contains(line, "伪造") || strings.Contains(line, "example.com") || strings.Contains(line, "测试正文") {
				t.Fatalf("missing or unsafe rejection reason %q", line)
			}
		})
	}
}

func TestAutoLookupResumeProse(t *testing.T) {
	for _, tc := range []struct{ name, output string }{
		{"decimal", "公布的单价是 £39.25。"},
		{"short", "蓝色。"},
		{"tool", "```json\n" + `{"tool":"read","argument":"https://example.com/a"}` + "\n```"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, pages, _ := newFakeBrowser(t, nil)
			gets := 0
			b.publicHTTP = pageTransport(func(r *http.Request) (*http.Response, error) {
				gets++
				if r.URL.String() != "https://example.com/a" || r.Header.Get("Cookie") != "" || r.Header.Get("Authorization") != "" {
					t.Error("wrong retry")
				}
				return documentResponse(200, "<main>蓝色 £39.25</main>"), nil
			})
			p := &scriptedLookup{answers: []string{`{"tool":"browse","argument":"https://example.com/a"}`, tc.output}}
			h := hybridChat(t, b, p, "查颜色和价格 https://example.com/a")
			m := streamLookupHistory(t, h)
			if len(m.Lookup) != 1 {
				t.Fatal(m)
			}
			m = resumeOnTurn(t, h, m.Lookup[0].Handoff)
			if gets != 1 || pages.created != 0 || len(p.inputs) != 2 || len(p.inputs[1]) != 3 || p.inputs[1][2].Role != "user" || !strings.Contains(p.inputs[1][2].Content, "蓝色 £39.25") {
				t.Fatal(gets, len(p.inputs), m)
			}
			if tc.name == "tool" && !strings.Contains(m.Reply, "额外操作") || tc.name != "tool" && m.Reply != tc.output {
				t.Fatal(m)
			}
		})
	}
}

func TestAutoLookupStopBeforeFinal(t *testing.T) {
	for _, action := range []string{"cancel", "revoke", "provider_error"} {
		t.Run(action, func(t *testing.T) {
			b, _, _ := newFakeBrowser(t, nil)
			b.publicHTTP = pageTransport(func(r *http.Request) (*http.Response, error) {
				return documentResponse(200, "<main>不能交付的资料</main>"), nil
			})
			const read = `{"tool":"read","argument":"https://example.com/a"}`
			started := make(chan struct{})
			release := make(chan struct{})
			var p model.Completer = decisionModel(func(in []model.Message) string {
				if len(in) == 2 {
					return read
				}
				close(started)
				<-release
				return "不能交付的资料。"
			})
			if action == "provider_error" {
				p = &scriptedLookup{answers: []string{read}}
			}
			h := hybridChat(t, b, p, "查 https://example.com/a")
			done := make(chan *httptest.ResponseRecorder, 1)
			go func() {
				done <- postTo(h, "/api/chat/replies/stream", `{"messageId":"m","runId":"late","autoLookup":true}`)
			}()
			if action != "provider_error" {
				select {
				case <-started:
				case <-time.After(3 * time.Second):
					close(release)
					t.Fatal("missing summary call")
				}
				if action == "cancel" {
					postTo(h, "/api/chat/replies/cancel", `{"messageId":"m","runId":"late"}`)
				} else {
					browserGrant(t, b, browserBotIdentityID(defaultBotID), defaultBotID, false)
				}
				close(release)
			}
			select {
			case w := <-done:
				history := request(h, "GET", "", testToken).Body.String()
				if strings.Contains(w.Body.String()+history, "不能交付") || strings.Contains(w.Body.String(), "event: delta") || !strings.Contains(history, `"status":"ok"`) || strings.Contains(history, `"replyStatus":"completed"`) {
					t.Fatal(w.Body, history)
				}
			case <-time.After(3 * time.Second):
				t.Fatal("late summary did not stop")
			}
		})
	}
}

func TestAutoLookupSearchOutcomes(t *testing.T) {
	const target = "https://go.dev/blog/go1.24"
	for _, tc := range []struct{ status, body, html string }{
		{"ok", "搜索结果", `<div class="g"><a href="https://go.dev/blog/go1.24"><h3>Go release</h3></a></div>`},
		{"empty", "未找到资料", ""},
		{"verification", "Our systems have detected unusual traffic from your computer network", ""},
		{"unavailable", "请求失败", ""},
	} {
		t.Run(tc.status, func(t *testing.T) {
			b, pages, _ := newFakeBrowser(t, nil)
			b.cfg.googleSearchURL = "https://app.example.org/search"
			b.cfg.rules = append(b.cfg.rules, domainRule{exact: "go.dev"})
			pages.factory = func(string) *fakeBrowserRuntime { return &fakeBrowserRuntime{text: tc.body, html: tc.html} }
			gets := 0
			b.publicHTTP = pageTransport(func(r *http.Request) (*http.Response, error) {
				gets++
				if r.URL.String() != target {
					t.Error(r.URL)
				}
				return documentResponse(200, "<article>Junyang Shao, on behalf of the Go team 11 February 2025</article>"), nil
			})
			const answer = "作者 Junyang Shao，发布日期为 2025 年 2 月 11 日。"
			p := &scriptedLookup{answers: []string{`{"tool":"search","argument":"“Go 1.24 is released The Go Blog”"}`, `{"tool":"read","argument":"https://go.dev/blog/go1.24"}`, answer}}
			h := hybridChat(t, b, p, "请用 Google 搜索以下原文：Go 1.24 is released The Go Blog 。仅查官方文章，简答发布日期与作者。")
			m := streamLookupHistory(t, h)
			if len(m.Lookup) == 0 || m.Lookup[0].Status != tc.status || pages.created != 1 {
				t.Fatal(m)
			}
			if tc.status == "ok" {
				if gets != 1 || len(p.inputs) != 3 || len(m.Lookup) != 2 || m.Reply != answer || !reflect.DeepEqual(m.Lookup[1].Sources, []string{target}) {
					t.Fatal(m)
				}
			} else if gets != 0 || len(p.inputs) != 1 || len(m.Lookup) != 1 || len(m.Lookup[0].Sources) != 0 || m.Reply == answer {
				t.Fatal(m)
			}
		})
	}
}
