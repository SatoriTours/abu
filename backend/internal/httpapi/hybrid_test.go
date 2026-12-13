package httpapi

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

type pageTransport func(*http.Request) (*http.Response, error)

func (f pageTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func documentResponse(code int, html string) *http.Response {
	return &http.Response{StatusCode: code, Header: http.Header{"Content-Type": {"text/html; charset=UTF-8"}}, Body: io.NopCloser(strings.NewReader(html))}
}

var dynamicFixture = pageTransport(func(*http.Request) (*http.Response, error) {
	return documentResponse(200, `<div id="root"></div><script src="/main.js"></script>`), nil
})

func hybridChat(t *testing.T, b *Browser, p model.Completer, question string) http.Handler {
	t.Helper()
	h, e := NewChatHandlerWithModel(filepath.Join(t.TempDir(), "messages.json"), testToken, p)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { h.(*chatHandler).shutdown(context.Background()); b.Shutdown(context.Background()) })
	h.(*chatHandler).store.browser = b
	request(h, "POST", string(eventJSON(map[string]string{"id": "m", "content": question})), testToken)
	return h
}
func TestHybridStaticViaChat(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	b.publicHTTP = pageTransport(func(req *http.Request) (*http.Response, error) {
		if req.URL.Path != "/news" || req.Method != "GET" {
			t.Errorf("unexpected GET %v", req)
		}
		return documentResponse(200, `<title>头条</title><form>私密表单</form><script>私密脚本</script><div hidden>私密信息</div><p style="display:none">私密</p><main>新闻正文</main>`), nil
	})
	p := &scriptedLookup{answers: []string{`{"tool":"read","argument":"https://example.com/news"}`, `{"tool":"answer","argument":"新闻"}`}}
	h := hybridChat(t, b, p, "阅读 https://example.com/news")
	w := postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`)
	m := lastDoneEvent(t, w)
	payload := string(eventJSON(p.inputs))
	if strings.Contains(payload, "私密") || !strings.Contains(payload, "新闻正文") {
		t.Fatal(payload)
	}
	if len(runtimes.runtimes) != 0 || !strings.Contains(w.Body.String(), `"route":"http"`) || m.Reply != "新闻" {
		t.Fatalf("静态阅读启动了 %d 个 Chromium: %s", len(runtimes.runtimes), w.Body)
	}
}

type blogRuntime struct{ fakeBrowserRuntime }

func (r *blogRuntime) GetHTML(ctx context.Context, selector string) (string, error) {
	switch r.url {
	case "https://go.dev/blog/":
		return `<a href="/blog/go1.25">第一篇</a><a href="go1.26">第二篇</a><a href="/blog/delete">危险删除</a><form><a href="/blog/login">私密表单</a></form><a href="//example.com/news">跨站</a><p hidden>隐形</p>`, nil
	default:
		return "<p>版本" + strings.TrimPrefix(r.url, "https://go.dev/blog/") + "</p>", nil
	}
}

type decisionModel func([]model.Message) string

func (f decisionModel) Complete(_ context.Context, in []model.Message) (string, error) {
	return f(in), nil
}

func TestHybridAgentNavigates(t *testing.T) {
	for _, stale := range []bool{false, true} {
		b, _, _ := newFakeBrowser(t, nil)
		b.cfg.rules = append(b.cfg.rules, domainRule{exact: "go.dev"})
		runtime := &blogRuntime{fakeBrowserRuntime: fakeBrowserRuntime{text: "第一篇 第二篇 危险删除 私密表单 跨站 隐形 版本go1.25 版本go1.26", snapshot: "第一篇 第二篇 危险删除 私密表单 跨站 隐形 版本go1.25 版本go1.26"}}
		created := 0
		b.setRuntimeFactoryForTest(func(id, _, _, _, _, _, _, _ string) (browserRuntime, error) {
			if !strings.HasPrefix(id, "read-lookup-") {
				t.Errorf("非匿名运行时: %s", id)
			}
			created++
			return runtime, nil
		})
		first := ""
		p := decisionModel(func(in []model.Message) string {
			if len(in) == 2 {
				return `{"tool":"browse","argument":"https://go.dev/blog/"}`
			}
			var data struct {
				Page struct {
					Text    string
					Options []struct{ ID, Tool, Label string }
				} `json:"untrustedData"`
			}
			payload := in[len(in)-1].Content
			if err := json.Unmarshal([]byte(payload), &data); err != nil || strings.Contains(payload, "私密表单") || strings.Contains(payload, "隐形") {
				t.Errorf("泄露或无观察 %s", payload)
				return ""
			}
			if data.Page.Text == "版本go1.26" {
				return `{"tool":"answer","argument":"两篇对比"}`
			}
			for _, option := range data.Page.Options {
				if option.Label == "危险删除" || option.Label == "跨站" {
					t.Errorf("越权: %s", payload)
				}
			}
			for _, option := range data.Page.Options {
				if first == "" && option.Label == "第一篇" {
					first = option.ID
				} else if data.Page.Text == "版本go1.25" && option.Tool == "back" {
					if stale {
						return fmt.Sprintf(`{"tool":"open","argument":%q}`, first)
					}
				} else if first == "" || option.Label != "第二篇" {
					continue
				}
				return fmt.Sprintf(`{"tool":%q,"argument":%q}`, option.Tool, option.ID)
			}
			t.Errorf("缺少选择: %s", payload)
			return ""
		})
		h := hybridChat(t, b, p, "比较 https://go.dev/blog/ 两篇文章")
		m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
		if !runtime.closed || created != 1 || len(runtime.clicked)+len(runtime.typed)+len(runtime.fills) != 0 {
			t.Fatalf("运行时未隔离或释放: %+v %v", m, runtime.calls)
		}
		if stale {
			if len(m.Lookup) != 2 || !strings.Contains(m.Reply, "未执行") || runtime.url != "https://go.dev/blog/go1.25" {
				t.Fatal(m, runtime.calls)
			}
		} else if len(m.Lookup) != 4 || m.Lookup[2].Tool != "back" || m.Lookup[3].Sources[0] != "https://go.dev/blog/go1.26" || m.Reply != "两篇对比" || strings.Join(runtime.calls, ";") != "open https://go.dev/blog/;snapshot;navigate https://go.dev/blog/go1.25;snapshot;navigate https://go.dev/blog/;snapshot;navigate https://go.dev/blog/go1.26;snapshot;close" {
			t.Fatal(m, runtime.calls)
		}
	}
}

func TestHybridHandoff(t *testing.T) {
	b, pages, _ := newFakeBrowser(t, nil)
	calls := 0
	b.publicHTTP = pageTransport(func(req *http.Request) (*http.Response, error) {
		calls++
		if req.URL.String() != "https://example.com/news" || req.Header.Get("Cookie") != "" {
			t.Errorf("错误接管: %v", req)
		}
		if calls == 1 {
			return documentResponse(403, "私密登录页面"), nil
		}
		return documentResponse(200, "<p>公开报道</p>"), nil
	})
	p := &scriptedLookup{answers: []string{`{"tool":"read","argument":"https://example.com/news"}`, `{"tool":"answer","argument":"新闻"}`}}
	h := hybridChat(t, b, p, "阅读 https://example.com/news")
	m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
	var info struct{ Handoff *struct{ ID, URL string } }
	json.Unmarshal(eventJSON(m.Lookup[0]), &info)
	if info.Handoff == nil || info.Handoff.URL != "https://example.com/news" || info.Handoff.ID == "" || len(p.inputs) != 1 {
		t.Fatalf("无可操作接管 %+v", m)
	}
	resume := func(id string) string {
		return fmt.Sprintf(`{"messageId":"m","runId":"next","autoLookup":true,"regenerate":true,"resumeLookup":%q}`, id)
	}
	if w := postTo(h, "/api/chat/replies/stream", resume("forged")); w.Code != 409 {
		t.Fatal(w.Body)
	}
	if w := postTo(h, "/api/chat/replies/stream", resume(info.Handoff.ID)); w.Code != 409 {
		t.Fatal("未接管却继续", w.Body)
	}
	if w := postTo(h, "/api/chat/replies/handoff", fmt.Sprintf(`{"messageId":"m","action":"open","ticket":%q}`, info.Handoff.ID)); w.Code != 200 {
		t.Fatal(w.Body)
	}
	m = lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", resume(info.Handoff.ID)))
	if m.Reply != "新闻" || calls != 2 || len(pages.runtimes) != 0 || strings.Contains(string(eventJSON(p.inputs)), "私密登录") || !strings.Contains(string(eventJSON(p.inputs)), "公开报道") {
		t.Fatal(m, p.inputs, calls)
	}
}
func TestHybridNoBypass(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	for _, c := range []struct {
		name                           string
		status                         int
		html, location, kind, encoding string
	}{
		{"auth", 401, "", "", "", ""}, {"deny", 403, "", "", "", ""}, {"rate", 429, "", "", "", ""}, {"failure", 503, "", "", "", ""},
		{"challenge", 200, `<title>Just a moment</title><div id="app"></div><script src="a.js"></script>`, "", "", ""},
		{"auth-form", 200, `<form><input type=password></form><div id="app"></div><script src="a.js"></script>`, "", "", ""},
		{"captcha", 200, `<div class="g-recaptcha"></div><script></script>`, "", "", ""},
		{"network", 0, "", "", "", ""}, {"empty", 200, "", "", "", ""}, {"script-only", 200, "<script>/* telemetry */</script>", "", "", ""},
		{"download", 200, "hello", "", "application/octet-stream", ""}, {"compress", 200, "hello", "", "", "gzip"},
		{"too large", 200, strings.Repeat("a", publicDocumentLimit+1), "", "", ""},
		{"loopback", 302, "", "https://127.0.0.1/", "", ""}, {"secret", 302, "", "/ok?%74oken=secret", "", ""},
		{"auth-redirect", 302, "", "/login", "", ""}, {"foreign", 302, "", "https://blocked.example/", "", ""},
		{"mutating", 302, "", "/delete?id=3", "", ""}, {"downgrade", 302, "", "http://example.com/a", "", ""},
	} {
		t.Run(c.name, func(t *testing.T) {
			calls := 0
			b.publicHTTP = pageTransport(func(*http.Request) (*http.Response, error) {
				calls++
				if c.status == 0 {
					return nil, context.DeadlineExceeded
				}
				r := documentResponse(c.status, c.html)
				if c.location != "" {
					r.Header.Set("Location", c.location)
				}
				if c.kind != "" {
					r.Header.Set("Content-Type", c.kind)
				}
				if c.encoding != "" {
					r.Header.Set("Content-Encoding", c.encoding)
				}
				return r, nil
			})
			page, code := b.hybridRead(context.Background(), "test", "https://example.com/news")
			if code == "" || calls != 1 || page.Text != "" || page.route != "http" {
				t.Errorf("拒绝后不应换通道 %s %s %d", code, page.route, calls)
			}
		})
	}
	if runtimes.created != 0 {
		t.Error("错误页不应启动浏览器", runtimes.created)
	}
}

func TestHybridManualRedirectAnonymousAndBounded(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	calls := 0
	b.publicHTTP = pageTransport(func(req *http.Request) (*http.Response, error) {
		calls++
		if req.Method != "GET" || len(req.Header) != 3 || req.Header.Get("Accept-Encoding") != "identity" || req.Header.Get("User-Agent") != browserUserAgent || req.Header.Get("Accept") == "" {
			t.Errorf("unexpected headers: %v", req.Header)
		}
		if calls == 1 {
			r := documentResponse(302, "")
			r.Header.Set("Location", "https://app.example.org/news")
			r.Header.Set("Set-Cookie", "test=demo")
			return r, nil
		}
		return documentResponse(200, "<article>公开资料</article>"), nil
	})
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/tasks", map[string]any{"id": "static", "botId": defaultBotID, "kind": browserTaskPublicPageRead, "content": "https://example.com/start"})
	if status != 201 {
		t.Fatal(status, string(body))
	}
	browserWait(t, "manual static", func() bool { task, ok := b.store.task("static"); return ok && task.Status == browserTaskCompleted })
	task, _ := b.store.task("static")
	if calls != 2 || !strings.Contains(task.Result, "https://app.example.org/news") || runtimes.created != 0 || !strings.Contains(task.Result, "公开资料") {
		t.Fatal(task, calls)
	}
}

func TestHybridPinnedResolverRejectsMixedLocal(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	b.publicHTTP = nil
	t.Setenv("HTTPS_PROXY", "http://127.0.0.1:1")
	resolved := make(chan string, 1)
	b.cfg.resolver = func(_ context.Context, host string) ([]net.IP, error) {
		resolved <- host
		return []net.IP{net.ParseIP("192.0.2.1"), net.ParseIP("127.0.0.1")}, nil
	}
	if _, code := b.hybridRead(context.Background(), "test", "https://example.com/news"); code == "" || runtimes.created != 0 || len(resolved) != 1 || <-resolved != "example.com" {
		t.Fatal("未经过受控 DNS 或私网未拒绝", code)
	}
}

func TestHybridStopsSession(t *testing.T) {
	for _, kind := range []string{"disconnect", "cancel", "revoke"} {
		t.Run(kind, func(t *testing.T) {
			b, _, _ := newFakeBrowser(t, nil)
			b.cfg.rules = append(b.cfg.rules, domainRule{exact: "go.dev"})
			r := &fakeBrowserRuntime{textGate: make(chan struct{}), text: "公开正文"}
			started := make(chan struct{})
			b.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) {
				close(started)
				return r, nil
			})
			p := &scriptedLookup{answers: []string{`{"tool":"browse","argument":"https://go.dev/blog/"}`}}
			h := hybridChat(t, b, p, "浏览 https://go.dev/blog/")
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			req := httptest.NewRequest("POST", "/api/chat/replies/stream", strings.NewReader(`{"messageId":"m","runId":"run","autoLookup":true}`)).WithContext(ctx)
			req.Header.Set("Authorization", "Bearer "+testToken)
			done := make(chan struct{})
			go func() {
				defer close(done)
				h.ServeHTTP(httptest.NewRecorder(), req)
				h.(*chatHandler).store.workersDone.Wait()
			}()
			select {
			case <-started:
			case <-time.After(3 * time.Second):
				t.Fatal("no runtime")
			}
			switch kind {
			case "disconnect":
				cancel()
			case "cancel":
				postTo(h, "/api/chat/replies/cancel", `{"messageId":"m","runId":"run"}`)
			case "revoke":
				browserGrant(t, b, browserBotIdentityID(defaultBotID), defaultBotID, false)
			}
			select {
			case <-done:
			case <-time.After(2 * time.Second):
				t.Fatal("运行未被终止")
			}
			if !r.closed || len(p.inputs) != 1 || len(b.lookups) != 0 {
				t.Fatalf("资源或模型泄漏 %v", r.calls)
			}
		})
	}
}

func TestHybridHandoffScopeCancelAndExpiry(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	b.publicHTTP = pageTransport(func(*http.Request) (*http.Response, error) { return documentResponse(401, ""), nil })
	p := &scriptedLookup{answers: []string{`{"tool":"read","argument":"https://example.com/news"}`}}
	h := hybridChat(t, b, p, "阅读 https://example.com/news")
	m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
	ticket := m.Lookup[0].Handoff
	if ticket == nil {
		t.Fatal(m)
	}
	for _, scope := range []string{`"botId":"writer",`, `"sessionId":"work",`, `"url":"https://example.com/changed",`} {
		if w := postTo(h, "/api/chat/replies/handoff", fmt.Sprintf(`{%s"messageId":"m","action":"open","ticket":%q}`, scope, ticket.ID)); w.Code < 400 {
			t.Fatal(w.Body)
		}
	}
	open := fmt.Sprintf(`{"messageId":"m","action":"open","ticket":%q}`, ticket.ID)
	now := b.now
	b.now = func() time.Time { return time.Unix(ticket.Expires, 0) }
	if w := postTo(h, "/api/chat/replies/handoff", open); w.Code != 409 {
		t.Fatal(w.Body)
	}
	b.now = now
	if w := postTo(h, "/api/chat/replies/handoff", strings.Replace(open, "open", "cancel", 1)); w.Code != 200 {
		t.Fatal(w.Body)
	}
	if w := postTo(h, "/api/chat/replies/handoff", open); w.Code != 409 {
		t.Fatal(w.Body)
	}
}

func TestHybridHiddenAndBlockedSources(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	b.publicHTTP = pageTransport(func(*http.Request) (*http.Response, error) {
		return documentResponse(200, `<style>.mask{display:none}</style><p class="mask">私密</p><p>正文</p>`), nil
	})
	if page, _ := b.fetchDocument(context.Background(), "https://example.com/"); strings.Contains(page.Text, "私密") {
		t.Error("CSS 隐藏内容进入正文")
	}
	links := b.searchLinks("https://www.google.com/search?q=test", `<div class="g"><a href="https://example.com/a"><h3>新闻<span hidden>私密</span><script>脚本</script></h3></a></div><div class="g" hidden><a href="https://example.com/b"><h3>隐藏</h3></a></div>`)
	if len(links) != 1 || links[0].Title != "新闻" {
		t.Errorf("搜索隐藏资料: %+v", links)
	}
}
func TestHybridUnknownAdapterAndNoEvidence(t *testing.T) {
	for _, tool := range []string{"browse", "answer"} {
		b, runtimes, _ := newFakeBrowser(t, nil)
		raw := `{"tool":"browse","argument":"https://example.com/news"}`
		if tool == "answer" {
			raw = `{"tool":"answer","argument":"已核实所有网页！"}`
		}
		p := &scriptedLookup{answers: []string{raw}}
		h := hybridChat(t, b, p, "比较 https://example.com/news")
		m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
		if runtimes.created != 0 || strings.Contains(m.Reply, "已核实") || tool == "browse" && (len(m.Lookup) != 1 || m.Lookup[0].Handoff == nil || m.Lookup[0].Status != "manual") {
			t.Errorf("未知站或无证据: %+v", m)
		}
	}
}

func TestHybridBookDetailsAndBudget(t *testing.T) {
	b, pages, _ := newFakeBrowser(t, nil)
	b.cfg.rules = append(b.cfg.rules, domainRule{exact: "books.toscrape.com"})
	b.cfg.MaxSteps = 1
	html := ""
	for i := 1; i <= 30; i++ {
		html += fmt.Sprintf(`<a href="catalogue/category/books/travel_%d/index.html">列表</a>`, i)
	}
	html += `<a href="catalogue/a-light-in-the-attic_1000/index.html">A Light</a><form><button>购买</button></form><a href="catalogue/page-2.html">next</a>`
	r := &catalogRuntime{fakeBrowserRuntime: fakeBrowserRuntime{html: html, text: "列表 A Light 购买 next", snapshot: "列表 A Light 购买 next"}}
	b.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) { return r, nil })
	p := decisionModel(func(in []model.Message) string {
		if len(in) == 2 {
			return `{"tool":"browse","argument":"https://books.toscrape.com/"}`
		}
		data := in[len(in)-1].Content
		if !strings.Contains(data, `"label":"A Light"`) || !strings.Contains(data, `"label":"next"`) || strings.Contains(data, "购买") {
			t.Errorf("缺书目详情或下一页: %s", data)
		}
		return `{"tool":"open","argument":"blocked"}`
	})
	h := hybridChat(t, b, p, "查书 https://books.toscrape.com/")
	m := lastDoneEvent(t, postTo(h, "/api/chat/replies/stream", `{"messageId":"m","autoLookup":true}`))
	if len(m.Lookup) != 1 || !strings.Contains(m.Reply, "次数限制") || !r.closed || pages.created != 0 {
		t.Fatal(m)
	}
}

type catalogRuntime struct{ fakeBrowserRuntime }

func (r *catalogRuntime) GetHTML(context.Context, string) (string, error) { return r.html, nil }

func TestHybridDynamicFiltersControlAndInvisibleDOM(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	r := &catalogRuntime{fakeBrowserRuntime: fakeBrowserRuntime{html: `<form>表单内容</form><p>实际渲染</p><p>隐藏字段</p>`, text: "表单内容 实际渲染 隐藏字段", snapshot: "表单内容 实际渲染"}}
	b.setRuntimeFactoryForTest(func(_, _, _, _, _, _, _, _ string) (browserRuntime, error) { return r, nil })
	page, code := b.hybridRead(context.Background(), "render", "https://example.com/app")
	if code != "" || page.Text != "实际渲染" || page.route != "render" || !r.closed {
		t.Fatal(code, page, r.calls)
	}
}
func TestHybridTLSUsesOriginalNameAndLimitsRedirects(t *testing.T) {
	b, runtimes, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != "example.com" || r.TLS.ServerName != "example.com" {
			t.Errorf("未保留原主机 %s %s", r.Host, r.TLS.ServerName)
		}
		w.Header().Set("Content-Type", "text/plain")
		fmt.Fprint(w, "新闻")
	}))
	defer server.Close()
	b.publicHTTP = nil
	transport := b.publicTransport().(*http.Transport)
	if transport.Proxy != nil || !transport.DisableCompression || transport.TLSClientConfig != nil {
		t.Fatal("unsafe transport defaults")
	}
	roots := x509.NewCertPool()
	roots.AddCert(server.Certificate())
	transport.TLSClientConfig = &tls.Config{RootCAs: roots}
	transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, network, server.Listener.Addr().String())
	}
	b.publicHTTP = transport
	if page, code := b.hybridRead(context.Background(), "tls", "https://example.com/a"); code != "" || page.Text != "新闻" {
		t.Fatal(code, page)
	}
	if _, code := b.hybridRead(context.Background(), "tls", "https://app.example.org/a"); code == "" {
		t.Fatal("wrong certificate name accepted")
	}
	calls := 0
	b.publicHTTP = pageTransport(func(*http.Request) (*http.Response, error) {
		calls++
		r := documentResponse(302, "")
		r.Header.Set("Location", "/loop")
		return r, nil
	})
	if _, code := b.hybridRead(context.Background(), "redirect", "https://example.com/start"); code == "" || calls != 4 || runtimes.created != 0 {
		t.Fatal(code, calls)
	}
}

func TestHybridTicketUsesCanonicalTarget(t *testing.T) {
	b, _, _ := newFakeBrowser(t, nil)
	defer b.Shutdown(context.Background())
	p, release := b.permitWeb(context.Background(), defaultBotID, b.webRevision(defaultBotID, true))
	if p == nil {
		t.Fatal("no permit")
	}
	defer release()
	ticket := p.handoff("https://example.com/新闻")
	if !ticket.valid(b, defaultBotID) {
		t.Fatal("非 ASCII 路径未规范化")
	}
	browserGrant(t, b, browserBotIdentityID(defaultBotID), defaultBotID, false)
	if ticket.valid(b, defaultBotID) {
		t.Fatal("撤权后接管仍有效")
	}
}
