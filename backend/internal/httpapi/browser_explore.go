package httpapi

import (
	"context"
	"net/url"
	"regexp"
	"strings"
	"time"
)

// Only reviewed document routes may become model-selectable actions. These
// are links, never DOM refs, event handlers, forms, shopping carts or APIs.
var (
	blogPath = regexp.MustCompile(`^/blog/(?:[a-zA-Z0-9][a-zA-Z0-9._-]*)?$`)
	bookPath = regexp.MustCompile(`^/(?:index\.html|catalogue/(?:page-[1-9][0-9]*\.html|[a-z0-9_-]+_[1-9][0-9]*/index\.html))?$`)
)

func (b *Browser) explorable(target string) bool {
	safe, err := b.validatePublicPageURL(target)
	if err != nil || safe != target || publicPageBlockCode(safe, "", "") != "" {
		return false
	}
	u, _ := url.Parse(safe)
	if u.RawQuery != "" || u.ForceQuery || u.RawPath != "" || u.EscapedPath() != u.Path {
		return false
	}
	switch u.Host {
	case "go.dev":
		return blogPath.MatchString(u.Path)
	case "books.toscrape.com":
		return bookPath.MatchString(u.Path)
	}
	return false
}

type browseOption struct {
	ID     string `json:"id"`
	Tool   string `json:"tool"`
	Label  string `json:"label"`
	target string
}
type observation struct {
	publicPage
	Options []browseOption `json:"options,omitempty"`
}

// Lives only on one lookupReply stack: no reusable control route, profile,
// account/session cache or handle the next message could address.
type exploration struct {
	permit  *webPermit
	runtime browserRuntime
	paths   []string
	current observation
	back    []string
	expires time.Time
}

func (x *exploration) close() error {
	if x.runtime == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	defer removeAnonymousReadPaths(x.paths...)
	return x.runtime.Close(ctx)
}

func (x *exploration) choose(tool, id string) string {
	if !x.permit.valid() || !time.Now().Before(x.expires) {
		return ""
	}
	for _, o := range x.current.Options {
		if o.ID == id && o.Tool == tool {
			return o.target
		}
	}
	return ""
}

func (x *exploration) navigate(tool, target string) (observation, string) {
	p := x.permit
	b := p.b
	if !p.valid() || !b.explorable(target) {
		return observation{}, "public_page_source_rejected"
	}
	ctx, cancel := context.WithTimeout(p.ctx, min(b.cfg.Timeout, publicPageReadTimeout))
	defer cancel()
	if x.runtime == nil {
		if tool != "browse" {
			return observation{}, "public_page_source_rejected"
		}
		r, profile, home, tmp, e := b.newAnonymousReadRuntime(newBrowserRandomID("lookup-"))
		if e != nil {
			removeAnonymousReadPaths(profile, home, tmp)
			return observation{}, "public_page_unavailable"
		}
		x.runtime = r
		x.paths = []string{profile, home, tmp}
		if !p.valid() || r.Open(ctx, target) != nil {
			return observation{}, "public_page_unavailable"
		}
	} else {
		before, e := x.runtime.CurrentURL(ctx)
		if e != nil || before != x.current.URL || !b.explorable(before) || !p.valid() || !time.Now().Before(x.expires) {
			return observation{}, "public_page_source_rejected"
		}
		if tool == "back" {
			x.back = x.back[:len(x.back)-1]
		} else {
			x.back = append(x.back, before)
		}
		if x.runtime.Navigate(ctx, target) != nil {
			return observation{}, "public_page_unavailable"
		}
	}
	landed, e := x.runtime.CurrentURL(ctx)
	if e != nil {
		return observation{}, "public_page_unavailable"
	}
	if landed != target {
		if block := publicPageBlockCode(landed, "", ""); block != "" {
			return observation{}, block
		}
		return observation{}, "public_page_source_rejected"
	}
	page, code := renderedProjection(ctx, x.runtime, target)
	if code != "" {
		return observation{}, code
	}
	if !p.valid() || ctx.Err() != nil {
		return observation{}, "public_page_unavailable"
	}
	view := observation{publicPage: page}
	if len(x.back) > 0 {
		view.Options = append(view.Options, browseOption{newBrowserRandomID("o-"), "back", "返回上一页", x.back[len(x.back)-1]})
	}
	base, _ := url.Parse(target)
	seen := map[string]bool{target: true}
	for _, link := range page.links {
		next, err := base.Parse(link.URL)
		if err != nil || next.Host != base.Host || !b.explorable(next.String()) || seen[next.String()] {
			continue
		}
		seen[next.String()] = true
		view.Options = append(view.Options, browseOption{newBrowserRandomID("o-"), "open", link.Title, next.String()})
		if len(view.Options) >= 24 {
			break
		}
	}
	x.current = view
	x.expires = time.Now().Add(45 * time.Second)
	return view, ""
}

// Intersect a form-free DOM with accessibility-visible labels; never put the
// raw snapshot (which can contain input values and refs) into the prompt.
func renderedProjection(ctx context.Context, r browserRuntime, source string) (publicPage, string) {
	title, e := r.GetTitle(ctx)
	if e != nil {
		return publicPage{}, "public_page_unavailable"
	}
	text, e := r.GetText(ctx, "body")
	if e != nil {
		return publicPage{}, "public_page_unreadable"
	}
	observed := lookupBlock(source, title, text)
	if observed != "" && observed != "public_page_unavailable" {
		return publicPage{}, observed
	}
	markup, e := r.GetHTML(ctx, "body")
	if e != nil || len(markup) > publicDocumentLimit {
		return publicPage{}, "public_page_unreadable"
	}
	snapshot, e := r.Snapshot(ctx)
	if e != nil || len(snapshot) > publicDocumentLimit {
		return publicPage{}, "public_page_unreadable"
	}
	visible := strings.Join(strings.Fields(snapshot), " ")
	view, e := projectDocument([]byte(markup), &visible)
	if e != nil {
		return publicPage{}, "public_page_unreadable"
	}
	after, e := r.CurrentURL(ctx)
	if e != nil || after != source {
		return publicPage{}, "public_page_source_rejected"
	}
	if code := pageBlock(observed, view.block, lookupBlock(source, title, view.text)); code != "" {
		return publicPage{}, code
	}
	body := strings.Join(strings.Fields(view.text), " ")
	if body == "" {
		return publicPage{}, "public_page_empty"
	}
	if strings.TrimSpace(title) == "" {
		title = "(无标题)"
	}
	return publicPage{URL: source, Title: truncateRunes(strings.TrimSpace(title), publicPageTitleLimit), Text: truncateRunes(body, publicPageBodyLimit), links: view.links}, ""
}
