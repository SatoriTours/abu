package httpapi

import (
	"context"
	"fmt"
	"net/http"
	"strings"
	"testing"
)

func TestHybridFormGate(t *testing.T) {
	const verify = `<h1>Welcome</h1><form><p>Verify you are human</p><input type="checkbox"></form>`
	const ordinary = `<h1>Welcome</h1><form><label>私密标签</label><input value="Verify you are human"><textarea>请输入验证码</textarea><script>captcha()</script><button>查找</button></form>`
	for _, tc := range []struct {
		name, html        string
		rendered, blocked bool
	}{
		{"challenge_in_form", verify, false, true},
		{"placeholder", `<p>Welcome</p><form><input placeholder="请输入验证码"></form>`, false, true},
		{"accessible_label", `<p>Welcome</p><div role="form"><input aria-label="Verify you are human"></div>`, false, true},
		{"challenge_in_form_with_css", "<style>h1{color:blue}</style>" + verify, false, true},
		{"challenge_in_form_shell", `<form><p>请输入验证码</p><input></form><div id="root"></div><script></script>`, false, true},
		{"nested", `<p>Welcome</p><form><label>VeRIFy <strong>you</strong> are&nbsp;human</label></form>`, false, true},
		{"split", `<p>Welcome</p><form><label>请输入验<span>证</span>码</label></form>`, false, true},
		{"rendered", verify, true, true},
		{"ordinary", ordinary, false, false}, {"ordinary_rendered", ordinary, true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, _, _ := newFakeBrowser(t, nil)
			starts := 0
			b.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) {
				starts++
				return &catalogRuntime{fakeBrowserRuntime: fakeBrowserRuntime{html: tc.html, text: "Welcome", snapshot: "Welcome 私密标签"}}, nil
			})
			if !tc.rendered {
				b.publicHTTP = pageTransport(func(*http.Request) (*http.Response, error) { return documentResponse(200, tc.html), nil })
			}
			p := &scriptedLookup{answers: []string{`{"tool":"read","argument":"https://example.com/start"}`, `{"tool":"answer","argument":"摘要"}`}}
			h := hybridChat(t, b, p, "读 https://example.com/start")
			m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
			if len(m.Lookup) != 1 {
				t.Fatal(m)
			}
			step := m.Lookup[0]
			t.Logf("route=%s status=%s sources=%v runtimes=%d modelCalls=%d", step.Route, step.Status, step.Sources, starts, len(p.inputs))
			if (tc.rendered && starts != 1) || (!tc.rendered && starts != 0) {
				t.Error("unexpected render count")
			}
			if tc.blocked {
				if step.Status != "verification" || step.Handoff == nil || len(step.Sources) > 0 || len(p.inputs) != 1 {
					t.Error("challenge treated as evidence")
				}
			} else {
				if step.Status != "ok" || m.Reply != "摘要" || len(p.inputs) != 2 {
					t.Fatal("ordinary form blocked")
				}
				payload := p.inputs[1][len(p.inputs[1])-1].Content
				if !strings.Contains(payload, "Welcome") || strings.Contains(payload, "私密") || strings.Contains(payload, "验证码") || strings.Contains(payload, "Verify") {
					t.Fatal(payload)
				}
			}
		})
	}
}

func resumeOnTurn(t *testing.T, h http.Handler, ticket *lookupHandoff) Message {
	t.Helper()
	if ticket == nil {
		t.Fatal("missing handoff")
	}
	if w := postTo(h, "/api/chat/replies/handoff", fmt.Sprintf(`{"messageId":"m","action":"open","ticket":%q}`, ticket.ID)); w.Code != 200 {
		t.Fatal(w.Code, w.Body)
	}
	return lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", fmt.Sprintf(`{"messageId":"m","runId":"next","autoLookup":true,"regenerate":true,"resumeLookup":%q}`, ticket.ID)))
}

func TestHybridResumeOnlyConfirmedTarget(t *testing.T) {
	const a = "https://example.com/a"
	const bURL = "https://other.example.org/b"
	const more = `{"tool":"read","argument":"https://other.example.org/b"}`
	const answer = `{"tool":"answer","argument":"只总结甲"}`
	for _, tc := range []struct{ name, initial, next string }{
		{"manual", "browse", more}, {"verification", "read", more},
		{"same_url", "read", `{"tool":"read","argument":"https://example.com/a"}`},
		{"open", "read", `{"tool":"open","argument":"o-1"}`},
		{"back", "read", `{"tool":"back","argument":"o-2"}`},
		{"search", "browse", `{"tool":"search","argument":"对比"}`},
		{"history", "read", `{"tool":"history","argument":"对比"}`},
		{"browse", "read", `{"tool":"browse","argument":"https://go.dev/blog/"}`},
		{"redirect", "browse", answer}, {"layout", "read", answer},
		{"ok", "read", answer}, {"manual_ok", "browse", answer},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, pages, _ := newFakeBrowser(t, nil)
			b.cfg.rules = append(b.cfg.rules, domainRule{exact: "go.dev"})
			b.cfg.googleSearchURL = "https://app.example.org/search"
			var requests []string
			first := tc.initial == "read"
			b.publicHTTP = pageTransport(func(r *http.Request) (*http.Response, error) {
				if first {
					first = false
					return documentResponse(403, "登录"), nil
				}
				requests = append(requests, r.URL.String())
				if r.URL.String() == a {
					if tc.name == "redirect" {
						res := documentResponse(302, "")
						res.Header.Set("Location", bURL)
						return res, nil
					}
					if tc.name == "layout" {
						return documentResponse(200, `<div id="root"></div><script src="/app.js"></script>`), nil
					}
					return documentResponse(200, "<main>甲正文</main>"), nil
				}
				return documentResponse(200, "<main>乙正文</main>"), nil
			})
			p := &scriptedLookup{answers: []string{fmt.Sprintf(`{"tool":%q,"argument":%q}`, tc.initial, a), tc.next, answer}}
			h := hybridChat(t, b, p, "对比 "+a+" "+bURL+" https://go.dev/blog/")
			m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
			if len(m.Lookup) != 1 {
				t.Fatal(m)
			}
			m = resumeOnTurn(t, h, m.Lookup[0].Handoff)
			t.Logf("requests=%v runtimes=%d steps=%d modelCalls=%d reply=%s", requests, pages.created, len(m.Lookup), len(p.inputs), m.Reply)
			if len(requests) != 1 || requests[0] != a || pages.created != 0 || len(m.Lookup) != 1 || strings.Contains(string(eventJSON(p.inputs)), "乙正文") {
				t.Fatal("retry escaped original URL")
			}
			if tc.name == "redirect" || tc.name == "layout" {
				if len(p.inputs) != 1 || len(m.Lookup[0].Sources) != 0 || m.Lookup[0].Status == "ok" {
					t.Fatal("unsafe source summarized")
				}
				return
			}
			if len(p.inputs) != 2 || !strings.Contains(p.inputs[1][0].Content, "仅") || strings.Contains(p.inputs[1][0].Content, "优先用 browse") {
				t.Fatal("not an answer-only call")
			}
			if tc.next == answer && m.Reply != "只总结甲" || tc.next != answer && !strings.Contains(m.Reply, "原网址") {
				t.Fatal(m.Reply)
			}
		})
	}
}

// The preceding blocked turn may have been a search, a list, a detail or
// back navigation. Exercise the same durable ticket and API for each.
func TestHybridResumeBrowserOrigins(t *testing.T) {
	for _, tool := range []string{"search", "browse", "open", "back"} {
		t.Run(tool, func(t *testing.T) {
			b, pages, _ := newFakeBrowser(t, nil)
			b.cfg.googleSearchURL = "https://app.example.org/search"
			b.cfg.rules = append(b.cfg.rules, domainRule{exact: "go.dev"})
			target := "https://go.dev/blog/"
			if tool == "search" {
				target = b.searchTarget("新闻")
			}
			if tool == "open" {
				target += "go1.25"
			}
			const dest = "https://go.dev/blog/go1.26"
			var requests []string
			b.publicHTTP = pageTransport(func(r *http.Request) (*http.Response, error) {
				requests = append(requests, r.URL.String())
				return documentResponse(200, `<div id="rso"><div class="g"><a href="https://go.dev/blog/go1.26"><h3>公开标题</h3></a></div></div>`), nil
			})
			p := &scriptedLookup{answers: []string{`{"tool":"answer","argument":"公开摘要"}`}}
			h := hybridChat(t, b, p, "新闻 "+dest)
			s := h.(*chatHandler).store
			m, err := readOne[Message](s, "kind='message' AND bot=? AND session=? AND id=?", defaultBotID, defaultSessionID, "m")
			if err != nil {
				t.Fatal(err)
			}
			permit, release := b.permitWeb(context.Background(), defaultBotID, b.webRevision(defaultBotID, true))
			if permit == nil {
				t.Fatal("no permit")
			}
			ticket := permit.handoff(target)
			release()
			m.ReplyStatus = "completed"
			m.Reply = "需要验证"
			m.UsesSource = true
			m.Lookup = []lookupStep{{Tool: tool, Status: "verification", Handoff: ticket}}
			if err := putRow(s, "message", m); err != nil {
				t.Fatal(err)
			}
			m = resumeOnTurn(t, h, ticket)
			t.Logf("%s resumed requests=%v runtimes=%d steps=%d", tool, requests, pages.created, len(m.Lookup))
			if pages.created != 0 || len(requests) != 1 || requests[0] != target || len(m.Lookup) != 1 || m.Reply != "公开摘要" || len(p.inputs) != 1 {
				t.Fatal(m)
			}
			payload := p.inputs[0][len(p.inputs[0])-1].Content
			if !strings.Contains(payload, "公开标题") || strings.Contains(payload, "options") {
				t.Fatal(payload)
			}
		})
	}
}
func TestHybridProjectionBlockPriority(t *testing.T) {
	const mixed = `<h1>Welcome</h1><form><p>请求失败，请输入验证码</p><input></form>`
	const style = `<style>h1{color:blue}</style>`
	const failure = `<h1>Welcome</h1><form><p>请求失败</p><input></form>`
	for _, tc := range []struct {
		name, html, renderText, want string
		retry                        bool
	}{
		{"mixed", mixed, "", "verification", false},
		{"mixed_css", style + mixed, "", "verification", false},
		{"pure_failure", failure, "", "unavailable", false},
		{"pure_failure_css", style + failure, "", "unavailable", false},
		{"failure_label_and_visible_gate", `<p>请输入验证码</p><form>请求失败</form>`, "", "verification", false},
		{"visible_failure_and_form_gate", `<p>请求失败</p><form>请输入验<span>证</span>码</form>`, "", "verification", false},
		{"mixed_rendered", mixed, "Welcome", "verification", false},
		{"render_error_with_form_gate", mixed, "请求失败", "verification", false},
		{"pure_failure_rendered", failure, "Welcome", "unavailable", false},
		{"mixed_retry", mixed, "", "verification", true},
		{"pure_failure_retry", failure, "", "unavailable", true},
		{"normal", `<h1>Welcome</h1><form><label>查找</label></form>`, "", "ok", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, _, _ := newFakeBrowser(t, nil)
			starts, requests := 0, 0
			b.publicHTTP = pageTransport(func(req *http.Request) (*http.Response, error) {
				requests++
				if tc.renderText != "" {
					return dynamicFixture.RoundTrip(req)
				}
				return documentResponse(200, tc.html), nil
			})
			b.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) {
				starts++
				return &catalogRuntime{fakeBrowserRuntime: fakeBrowserRuntime{html: tc.html, text: tc.renderText, snapshot: "Welcome"}}, nil
			})
			tool := "read"
			if tc.retry {
				tool = "browse"
			}
			p := &scriptedLookup{answers: []string{fmt.Sprintf(`{"tool":%q,"argument":"https://example.com/start"}`, tool), `{"tool":"answer","argument":"摘要"}`}}
			h := hybridChat(t, b, p, "读 https://example.com/start")
			m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
			if tc.retry {
				m = resumeOnTurn(t, h, m.Lookup[0].Handoff)
			}
			if len(m.Lookup) != 1 {
				t.Fatal(m)
			}
			step := m.Lookup[0]
			t.Logf("route=%s status=%s sources=%v GET=%d runtimes=%d modelCalls=%d", step.Route, step.Status, step.Sources, requests, starts, len(p.inputs))
			if step.Status != tc.want || requests != 1 || tc.renderText == "" && starts != 0 || tc.renderText != "" && starts != 1 {
				t.Errorf("want %s without switching channels", tc.want)
			}
			if tc.want == "ok" {
				if len(p.inputs) != 2 || len(step.Sources) != 1 || m.Reply != "摘要" {
					t.Fatal("ordinary form not summarized")
				}
			} else if len(p.inputs) != 1 || len(step.Sources) != 0 || (step.Handoff != nil) != (tc.want == "verification") {
				t.Error("blocked document leaked through the projection or wrong handoff")
			}
		})
	}
}
func TestHybridBlockCombination(t *testing.T) {
	const unknown = "public_page_future_block"
	if got := pageBlock("", unknown, ""); got != unknown {
		t.Fatal("lost new block code", got)
	}
	if got := lookupBlock("", "503 Service Unavailable", "Verify you are human"); got != "public_page_consent_required" {
		t.Fatal("failure masked verification", got)
	}
}
