package httpapi

import (
	"context"
	"net/url"
	"strings"

	xhtml "golang.org/x/net/html"
)

// A grant permits anonymous reads only. Never attach the dedicated profile,
// credentials, cookies or the signed-in browser's control channel.
type webPermit struct {
	b        *Browser
	bot      string
	revision int64
	ctx      context.Context
}

func (b *Browser) webRevision(bot string, create bool) int64 {
	if b == nil || !b.available() || b.ephemeral {
		return 0
	}
	id := browserBotIdentityID(bot)
	identity, ok := b.store.identity(id)
	if !ok && create {
		var err error
		identity, err = b.store.ensureBotIdentity(id, "专属浏览器", bot, b.now())
		ok = err == nil
	}
	if !ok || identity.OwnerBotID != bot || !b.store.authorized(id, bot) {
		return 0
	}
	return identity.Revision
}

func (b *Browser) permitWeb(parent context.Context, bot string, revision int64) (*webPermit, func()) {
	if revision == 0 || parent.Err() != nil {
		return nil, nil
	}
	b.mu.Lock()
	if b.closed || len(b.lookups) >= 2 {
		b.mu.Unlock()
		return nil, nil
	}
	if b.lookups == nil {
		b.lookups = map[*webPermit]context.CancelFunc{}
	}
	ctx, cancel := context.WithCancel(parent)
	p := &webPermit{b, bot, revision, ctx}
	b.readWG.Add(1)
	b.lookups[p] = cancel
	b.mu.Unlock()
	release := func() {
		cancel()
		b.mu.Lock()
		delete(b.lookups, p)
		b.mu.Unlock()
		b.readWG.Done()
	}
	if !p.valid() {
		release()
		return nil, nil
	}
	return p, release
}
func (p *webPermit) valid() bool {
	return p.ctx.Err() == nil && p.b.webRevision(p.bot, false) == p.revision
}

func (b *Browser) searchTarget(query string) string {
	endpoint := googleSearchEndpoint
	if b.cfg.googleSearchURL != "" {
		endpoint = b.cfg.googleSearchURL
	}
	return endpoint + "?q=" + url.QueryEscape(query) + "&hl=en&num=10"
}
func (p *webPermit) read(target, query string, monitor bool) (publicPage, string) {
	b := p.b
	if query != "" {
		target = b.searchTarget(query)
	}
	safe, e := b.validatePublicPageURL(target)
	if e != nil || !p.valid() {
		return publicPage{}, "public_page_source_rejected"
	}
	ctx, cancel := context.WithTimeout(p.ctx, min(publicPageReadTimeout, b.cfg.Timeout))
	defer cancel()
	var page publicPage
	var code string
	id := newBrowserRandomID("lookup-")
	if query != "" || monitor {
		page, code = b.readAnonymous(ctx, id, safe, query, false)
		page.route = "google"
	} else {
		page, code = b.hybridRead(ctx, id, safe)
	}

	if !p.valid() || ctx.Err() != nil {
		return publicPage{}, "public_page_unavailable"
	}
	if code != "" {
		return page, code
	}
	return page, lookupBlock(page.URL, page.Title, page.Text)
}

// Keep every non-empty rejection, including unfamiliar codes. A verification
// prompt takes precedence over a generic failure in any other projection.
func pageBlock(codes ...string) string {
	var block string
	for _, code := range codes {
		if code == "public_page_consent_required" {
			return code
		}
		if block == "" || code == "public_page_login_required" {
			block = code
		}
	}
	return block
}

func lookupBlock(target, title, body string) string {
	visible := strings.ToLower(title + " " + body)
	if strings.Contains(visible, "人机验证") || strings.Contains(visible, "安全验证") || strings.Contains(visible, "验证码") || strings.Contains(visible, "captcha") || googleLandingVerification(googlePage{target, title, body}) {
		return "public_page_consent_required"
	}
	block := publicPageBlockCode(target, title, body)
	if strings.Contains(visible, "请先登录") || strings.Contains(visible, "登录后查看") {
		return pageBlock(block, "public_page_login_required")
	}
	for _, marker := range []string{"err_connection_", "页面不存在", "请求失败", "暂时无法访问"} {
		if strings.Contains(visible, marker) {
			return pageBlock(block, "public_page_unavailable")
		}
	}
	return block
}

func excludedSearchNode(n *xhtml.Node) bool {
	for ; n != nil; n = n.Parent {
		if excludedNode(n) {
			return true
		}
	}
	return false
}
func (b *Browser) searchLinks(source, html string) []publicPage {
	return b.searchLinksIn(source, html, false)
}

// Chromium already selected #rso; a single-GET retry receives the whole page.
func (b *Browser) searchLinksIn(source, html string, wholePage bool) []publicPage {
	anchors, err := organicAnchors(html)
	if err != nil {
		return nil
	}
	seen := map[string]bool{}
	var links []publicPage
	for _, a := range anchors {
		if wholePage {
			parent := a.Parent
			for parent != nil && pageAttr(parent, "id") != "rso" {
				parent = parent.Parent
			}
			if parent == nil {
				continue
			}
		}
		if excludedSearchNode(a) {
			continue
		}
		target, e := googleExternalLink(source, a)
		if e != nil {
			continue
		}
		safe, e := b.validatePublicPageURL(target)
		if e != nil || seen[safe] || isGoogleHost(parseHost(safe)) {
			continue
		}
		seen[safe] = true
		var title strings.Builder
		for node := range a.Descendants() {
			if node.Type == xhtml.TextNode && !excludedSearchNode(node) {
				title.WriteString(node.Data)
			}
		}
		label := strings.Join(strings.Fields(title.String()), " ")
		if label == "" {
			continue
		}
		links = append(links, publicPage{URL: safe, Title: truncateRunes(label, 120)})
		if len(links) == 4 {
			break
		}
	}
	return links
}
