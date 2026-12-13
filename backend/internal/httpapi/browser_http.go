package httpapi

import (
	"bytes"
	"context"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	xhtml "golang.org/x/net/html"
)

const publicDocumentLimit = 1 << 20

// Use the same resolve/check/dial-by-IP boundary as Chromium. Transport still
// authenticates the original DNS name. No default client, proxy, jar or redirects.
func (b *Browser) publicTransport() http.RoundTripper {
	if b.publicHTTP != nil {
		return b.publicHTTP
	}
	proxy := browserProxy{rules: b.cfg.rules, allowFakeIP: b.cfg.AllowFakeIP,
		resolver: b.cfg.resolver, dialer: (&net.Dialer{Timeout: 8 * time.Second}).DialContext}
	if proxy.resolver == nil {
		proxy.resolver = func(ctx context.Context, host string) ([]net.IP, error) {
			return net.DefaultResolver.LookupIP(ctx, "ip", host)
		}
	}
	return &http.Transport{
		DisableKeepAlives: true, DisableCompression: true, MaxResponseHeaderBytes: 32 << 10,
		TLSHandshakeTimeout: 6 * time.Second, ResponseHeaderTimeout: 8 * time.Second,
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, port, err := net.SplitHostPort(addr)
			if err != nil || port != "443" {
				return nil, errors.New("invalid public destination")
			}
			return proxy.dialTarget(ctx, host, port, "https")
		}}
}

var unsafeReadPart = regexp.MustCompile(`(?i)(?:^|[^a-z0-9])(?:signout|logout|delete|remove|unsubscribe|checkout|cart|purchase|buy|order|pay|payment|transfer|submit|confirm|reset|activate|redeem|oauth|password|passwd|sessionid|access_token|token|secret|signature|credential|action)(?:[^a-z0-9]|$)`)

func safeReadParts(u *url.URL) bool {
	// Reject ambiguous double decoding and common state-changing endpoints.
	query, err := url.QueryUnescape(u.RawQuery)
	if err != nil {
		return false
	}
	for _, value := range []string{u.Path, query} {
		if !utf8.ValidString(value) || strings.ContainsAny(value, "%\\") || strings.IndexFunc(value, unicode.IsControl) >= 0 || unsafeReadPart.MatchString(value) {
			return false
		}
	}
	return true
}

func (b *Browser) hybridRead(ctx context.Context, id, target string) (publicPage, string) {
	ctx, cancel := context.WithTimeout(ctx, min(b.cfg.Timeout, publicPageReadTimeout))
	defer cancel()
	page, code := b.fetchDocument(ctx, target)
	page.route = "http"
	if code == "render" && ctx.Err() == nil {
		page, code = b.readAnonymous(ctx, id, page.URL, "", true)
		page.route = "render"
	}
	if ctx.Err() != nil {
		return publicPage{route: page.route}, "public_page_unavailable"
	}
	return page, code
}

func (b *Browser) fetchDocument(ctx context.Context, target string) (publicPage, string) {
	return b.getDocument(ctx, target, 3, "")
}

// A confirmed retry authorizes exactly one document. Chromium could follow
// redirects or issue subrequests before we can inspect its current URL.
func (p *webPermit) readConfirmed(target, query string) (publicPage, string) {
	if !p.valid() || query != "" && p.b.searchTarget(query) != target {
		return publicPage{}, "public_page_source_rejected"
	}
	ctx, cancel := context.WithTimeout(p.ctx, min(p.b.cfg.Timeout, publicPageReadTimeout))
	defer cancel()
	page, code := p.b.getDocument(ctx, target, 0, query)
	page.route = "http"
	if ctx.Err() != nil || !p.valid() {
		return publicPage{route: "http"}, "public_page_unavailable"
	}
	if code == "" && page.URL != target {
		return publicPage{route: "http"}, "public_page_source_rejected"
	}
	return page, code
}

func (b *Browser) getDocument(ctx context.Context, target string, redirects int, query string) (publicPage, string) {
	transport := b.publicTransport()
	for hop := 0; hop <= redirects; hop++ {
		safe, err := b.validatePublicPageURL(target)
		if err != nil {
			return publicPage{}, "public_page_source_rejected"
		}
		page := publicPage{URL: safe}
		if block := publicPageBlockCode(safe, "", ""); block != "" {
			return page, block
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, safe, nil)
		if err != nil || ctx.Err() != nil {
			return page, "public_page_unavailable"
		}
		req.Header.Set("Accept", "text/html, text/plain")
		req.Header.Set("Accept-Encoding", "identity")
		req.Header.Set("User-Agent", browserUserAgent)
		resp, err := transport.RoundTrip(req)
		if err != nil {
			return page, "public_page_unavailable"
		}
		switch resp.StatusCode {
		case 301, 302, 303, 307, 308:
			resp.Body.Close()
			if hop == redirects {
				return page, "public_page_source_rejected"
			}
			next, e := req.URL.Parse(resp.Header.Get("Location"))
			if e != nil || resp.Header.Get("Location") == "" {
				return page, "public_page_source_rejected"
			}
			target = next.String()
			continue
		case 401, 403:
			resp.Body.Close()
			return page, "public_page_login_required"
		case 200:
		default:
			resp.Body.Close()
			return page, "public_page_unavailable"
		}
		defer resp.Body.Close()
		kind, params, e := mime.ParseMediaType(resp.Header.Get("Content-Type"))
		encoding := resp.Header.Get("Content-Encoding")
		if e != nil || (kind != "text/html" && kind != "text/plain") || (params["charset"] != "" && !strings.EqualFold(params["charset"], "utf-8")) ||
			(encoding != "" && !strings.EqualFold(encoding, "identity")) || resp.Uncompressed || resp.ContentLength > publicDocumentLimit || resp.Header.Get("Content-Disposition") != "" {
			return page, "public_page_unreadable"
		}
		body, e := io.ReadAll(io.LimitReader(resp.Body, publicDocumentLimit+1))
		if e != nil || len(body) > publicDocumentLimit || !utf8.Valid(body) || bytes.IndexByte(body, 0) >= 0 {
			return page, "public_page_unreadable"
		}
		view := pageProjection{text: string(body)}
		if kind == "text/html" {
			view, e = projectDocument(body, nil)
			if e != nil {
				return page, "public_page_unreadable"
			}
		}
		if query != "" && googleSearchVerification(googlePage{safe, view.title, view.text}) {
			return page, "public_page_consent_required"
		}
		if block := pageBlock(view.block, lookupBlock(safe, view.title, view.text)); block != "" {
			return page, block
		}
		text := strings.Join(strings.Fields(view.text), " ")
		shell := view.script && view.shell && (text == "" || strings.EqualFold(text, "Loading...") || text == "加载中…" || strings.Contains(strings.ToLower(text), "enable javascript"))
		if shell || view.layout && text != "" {
			return page, "render"
		}
		if text == "" {
			return page, "public_page_empty"
		}
		if query != "" {
			if kind != "text/html" || !b.googleSearchPageForQuery(safe, query) {
				return page, "public_page_source_rejected"
			}
			page.links = b.searchLinksIn(safe, string(body), true)
			if len(page.links) == 0 {
				return page, "public_page_empty"
			}
		}
		page.Text = truncateRunes(text, publicPageBodyLimit)
		page.Title = truncateRunes(strings.TrimSpace(view.title), publicPageTitleLimit)
		if page.Title == "" {
			page.Title = "(无标题)"
		}
		return page, ""
	}
	return publicPage{}, "public_page_source_rejected"
}

type pageProjection struct {
	title, text, block    string
	script, shell, layout bool
	links                 []publicPage
}

func pageAttr(n *xhtml.Node, key string) string {
	for _, a := range n.Attr {
		if a.Key == key {
			return a.Val
		}
	}
	return ""
}

func excludedNode(n *xhtml.Node) bool {
	if n.Type != xhtml.ElementNode {
		return false
	}
	switch n.Data {
	case "script", "style", "template", "noscript", "iframe", "object", "embed", "svg", "canvas", "form", "input", "select", "textarea", "button", "option", "label", "fieldset", "dialog", "details", "output", "datalist", "audio", "video":
		return true
	}
	for _, a := range n.Attr {
		v := strings.ToLower(strings.TrimSpace(a.Val))
		switch a.Key {
		case "hidden", "inert", "contenteditable":
			return true
		case "aria-hidden":
			if v == "true" {
				return true
			}
		case "role":
			switch v {
			case "form", "textbox", "button", "searchbox", "combobox":
				return true
			}
		case "style":
			// Never interpret inline CSS as a visibility guarantee.
			if v != "" {
				return true
			}
		case "class", "id":
			if strings.Contains(v, "hidden") || strings.Contains(v, "sr-only") || strings.Contains(v, "visuallyhide") || strings.Contains(v, "d-none") {
				return true
			}
		}
	}
	return false
}

// Challenge labels may be inside an otherwise discarded form. Scan them
// before routing, independently of both the output and the rendered snapshot.
// Never inspect input values, script literals or editable control bodies here.
func formBlock(doc *xhtml.Node) string {
	var labels strings.Builder
	var visit func(*xhtml.Node, bool)
	visit = func(n *xhtml.Node, inForm bool) {
		if n.Type == xhtml.ElementNode {
			if n.Data == "form" || n.Data == "fieldset" || n.Data == "label" || strings.EqualFold(pageAttr(n, "role"), "form") {
				inForm = true
			}
			for _, a := range n.Attr {
				switch a.Key {
				case "contenteditable":
					return
				case "placeholder", "aria-label":
					if inForm {
						labels.WriteString(a.Val)
						labels.WriteByte(' ')
					}
				}
			}
			switch n.Data {
			case "script", "style", "template", "noscript", "input", "textarea", "select", "option", "output":
				return
			}
		}
		if inForm && n.Type == xhtml.TextNode {
			labels.WriteString(n.Data)
			labels.WriteByte(' ')
		}
		for child := n.FirstChild; child != nil; child = child.NextSibling {
			visit(child, inForm)
		}
	}
	visit(doc, false)
	if labels.Len() == 0 {
		return ""
	}
	fields := strings.Fields(labels.String())
	// Inline markup can split a word or a Chinese phrase between text nodes.
	compact := strings.ToLower(strings.Join(fields, ""))
	for _, marker := range []string{"verifyyouarehuman", "captcha", "人机验证", "安全验证", "验证码"} {
		if strings.Contains(compact, marker) {
			return "public_page_consent_required"
		}
	}
	return lookupBlock("", "", strings.Join(fields, " "))
}

// Parse HTML, never pass markup, control values or script text to the planner.
// When rendered, intersect DOM labels with the observed visible text.
func projectDocument(body []byte, visible *string) (pageProjection, error) {
	var view pageProjection
	doc, e := xhtml.Parse(bytes.NewReader(body))
	if e != nil {
		return view, e
	}
	view.block = formBlock(doc)
	// Look for blockers even inside discarded forms. A stylesheet can change
	// visibility outside the inline DOM; do not guess at the CSS cascade.
	for n := range doc.Descendants() {
		if n.Type != xhtml.ElementNode {
			continue
		}
		switch n.Data {
		case "input":
			if strings.EqualFold(strings.TrimSpace(pageAttr(n, "type")), "password") {
				view.block = pageBlock(view.block, "public_page_login_required")
			}
		case "style":
			view.layout = true
		case "link":
			if strings.Contains(strings.ToLower(pageAttr(n, "rel")), "stylesheet") {
				view.layout = true
			}
		case "meta":
			if strings.EqualFold(pageAttr(n, "http-equiv"), "refresh") {
				view.block = pageBlock(view.block, "public_page_consent_required")
			}
		}
		for _, attr := range n.Attr {
			if attr.Key == "src" || attr.Key == "id" || attr.Key == "class" {
				lower := strings.ToLower(attr.Val)
				if strings.Contains(lower, "captcha") || strings.Contains(lower, "cf-chl-") || strings.Contains(lower, "turnstile") {
					view.block = pageBlock(view.block, "public_page_consent_required")
				}
			}
		}
	}
	var content, heading strings.Builder
	var walk func(*xhtml.Node, *strings.Builder)
	walk = func(n *xhtml.Node, out *strings.Builder) {
		if n.Type == xhtml.ElementNode {
			switch n.Data {
			case "title":
				out = &heading
			case "script":
				view.script = true
			}
			if id := strings.ToLower(pageAttr(n, "id")); id == "app" || id == "root" || id == "__next" {
				view.shell = true
			}
			if excludedNode(n) {
				return
			}
		}
		if n.Type == xhtml.TextNode {
			text := strings.Join(strings.Fields(n.Data), " ")
			if text != "" && (visible == nil || strings.Contains(*visible, text)) {
				out.WriteString(text)
				out.WriteByte('\n')
			}
			return
		}
		start := out.Len()
		for c := n.FirstChild; c != nil; c = c.NextSibling {
			walk(c, out)
		}
		if visible != nil && n.Type == xhtml.ElementNode && n.Data == "a" && out.Len() > start && len(view.links) < 256 {
			view.links = append(view.links, publicPage{Title: truncateRunes(strings.TrimSpace(out.String()[start:]), 100), URL: pageAttr(n, "href")})
		}
	}
	walk(doc, &content)
	view.title = strings.TrimSpace(heading.String())
	view.text = content.String()
	return view, nil
}
