package httpapi

import (
	"context"
	"errors"
	"fmt"
	stdhtml "html"
	"net/url"
	"regexp"
	"strings"

	xhtml "golang.org/x/net/html"
)

const googleSearchEndpoint = "https://www.google.com/search"

const (
	googleStageSearchVerification  = "google_search_verification"
	googleStageLandingVerification = "google_landing_verification"
)

func validGoogleStage(stage string) bool {
	return stage == googleStageSearchVerification || stage == googleStageLandingVerification
}

var googleSpacePattern = regexp.MustCompile(`\s+`)

type browserFlowError struct{ code string }

func (e browserFlowError) Error() string { return e.code }

func browserFlowErrorCode(err error) string {
	var flow browserFlowError
	if errors.As(err, &flow) {
		return flow.code
	}
	return ""
}

// runGoogleFirstResultTask is a deterministic read-only flow. It does not use a model, eval, or
// arbitrary selectors from the caller: the query is user input, the result container and link
// order are fixed, and only the first non-ad external link is allowed.
func (b *Browser) runGoogleFirstResultTask(ctx context.Context, session *browserSession, taskID string, generation int64, task browserTask, onStep func(int)) (string, string, string, error) {
	query := strings.TrimSpace(task.Content)
	if query == "" {
		return "", "", "", browserFlowError{"google_empty_query"}
	}
	stage := task.Stage
	targetHost := task.TargetHost

	if stage == "" {
		if onStep != nil {
			onStep(1)
		}
		endpoint := googleSearchEndpoint
		if b.cfg.googleSearchURL != "" {
			endpoint = b.cfg.googleSearchURL
		}
		searchURL := endpoint + "?q=" + url.QueryEscape(query) + "&hl=en&num=10"
		if err := b.googleAction(ctx, session, taskID, generation, func() error {
			return session.runtime.Navigate(ctx, searchURL)
		}); err != nil {
			return "", "", "", googleFlowError(err, "google_navigation_failed")
		}
		state, err := b.googlePageState(ctx, session, taskID, generation)
		if err != nil {
			return "", "", "", googleFlowError(err, "google_navigation_failed")
		}
		if googleSearchVerification(state) {
			return "google_verification_required", googleStageSearchVerification, "", nil
		}
		stage = googleStageSearchVerification
	}

	if stage == googleStageSearchVerification {
		if onStep != nil {
			onStep(2)
		}
		state, err := b.googlePageState(ctx, session, taskID, generation)
		if err != nil {
			return "", "", "", googleFlowError(err, "google_navigation_failed")
		}
		if googleSearchVerification(state) {
			return "google_verification_required", googleStageSearchVerification, "", nil
		}
		if !b.googleSearchPageForQuery(state.url, query) {
			return "", "", "", browserFlowError{"google_source_changed"}
		}
		first, err := b.googleFirstLinkFromCurrent(ctx, session, taskID, generation, state.url)
		if err != nil {
			return "", "", "", err
		}
		if first == "" {
			return "", "", "", browserFlowError{"google_no_results"}
		}
		resolved, err := b.cfg.resolveBrowserURL(first)
		if err != nil {
			return "", "", "", browserFlowError{"google_first_result_not_allowed"}
		}
		targetURL, _ := url.Parse(resolved)
		targetHost = strings.ToLower(targetURL.Hostname())
		if err := b.markGoogleStage(taskID, googleStageLandingVerification, targetHost); err != nil {
			return "", "", "", browserFlowError{"google_interrupted"}
		}
		b.rememberGoogleTarget(taskID, resolved)
		if onStep != nil {
			onStep(3)
		}
		if err := b.googleAction(ctx, session, taskID, generation, func() error {
			return session.runtime.Navigate(ctx, resolved)
		}); err != nil {
			return "", "", "", googleFlowError(err, "google_first_result_navigation_failed")
		}
		return b.googleReadLanding(ctx, session, taskID, generation, query, first, resolved, targetHost, "", onStep)
	}

	if stage == googleStageLandingVerification {
		if onStep != nil {
			onStep(3)
		}
		target, ok := b.googleTarget(taskID)
		if !ok || strings.TrimSpace(target) == "" {
			return "", "", "", browserFlowError{"google_source_changed"}
		}
		if task.TargetHost != "" && !strings.EqualFold(task.TargetHost, parseHost(target)) {
			return "", "", "", browserFlowError{"google_source_changed"}
		}
		return b.googleReadLanding(ctx, session, taskID, generation, query, target, target, task.TargetHost, target, onStep)
	}
	return "", "", "", browserFlowError{"google_layout_unrecognized"}
}

func (b *Browser) googlePageState(ctx context.Context, session *browserSession, taskID string, generation int64) (googlePage, error) {
	var state googlePage
	err := b.googleAction(ctx, session, taskID, generation, func() error {
		var err error
		state.url, err = session.runtime.CurrentURL(ctx)
		if err != nil {
			return err
		}
		state.title, err = session.runtime.GetTitle(ctx)
		if err != nil {
			return err
		}
		state.text, err = session.runtime.GetText(ctx, "body")
		return err
	})
	return state, err
}

type googlePage struct{ url, title, text string }

func googleSearchVerification(state googlePage) bool {
	lowerURL := strings.ToLower(state.url)
	lowerText := strings.ToLower(state.title + " " + state.text)
	parsed, _ := url.Parse(state.url)
	if strings.Contains(lowerURL, "consent.google.") || (parsed != nil && strings.HasPrefix(strings.ToLower(parsed.Path), "/sorry")) {
		return true
	}
	lowerTitle := strings.ToLower(state.title)
	return strings.Contains(lowerText, "our systems have detected unusual traffic from your computer network") ||
		strings.Contains(lowerTitle, "before you continue to google") ||
		strings.Contains(lowerTitle, "unusual traffic")
}

func googleLandingVerification(state googlePage) bool {
	title := strings.ToLower(strings.TrimSpace(state.title))
	text := strings.ToLower(state.text)
	for _, phrase := range []string{"just a moment", "attention required", "verify you are human", "checking your browser", "enable javascript and cookies to continue", "请验证您是人类", "人机验证", "请完成安全验证"} {
		if strings.Contains(title, phrase) {
			return true
		}
	}
	// These are challenge-page sentences, not a general mention of CAPTCHA in an article.
	return strings.Contains(text, "unusual traffic from your computer network") ||
		strings.Contains(text, "enable javascript and cookies to continue")
}

func (b *Browser) googleSearchPageForQuery(rawURL, query string) bool {
	parsed, err := url.Parse(rawURL)
	if err != nil || parsed.User != nil || parsed.Fragment != "" {
		return false
	}
	endpoint := googleSearchEndpoint
	if b.cfg.googleSearchURL != "" {
		endpoint = b.cfg.googleSearchURL
	}
	configured, err := url.Parse(endpoint)
	if err != nil || configured.Scheme != "https" || configured.Hostname() == "" || configured.Path == "" {
		return false
	}
	if parsed.Scheme != "https" || !strings.EqualFold(parsed.Hostname(), configured.Hostname()) || effectiveBrowserPort(parsed) != effectiveBrowserPort(configured) {
		return false
	}
	if parsed.EscapedPath() != configured.EscapedPath() {
		return false
	}
	values, ok := parsed.Query()["q"]
	return ok && len(values) == 1 && values[0] == query
}

func effectiveBrowserPort(u *url.URL) string {
	if port := u.Port(); port != "" {
		return port
	}
	switch strings.ToLower(u.Scheme) {
	case "https":
		return "443"
	case "http":
		return "80"
	default:
		return ""
	}
}

func sameBrowserResource(a, b string) bool {
	ca, okA := canonicalBrowserResource(a)
	cb, okB := canonicalBrowserResource(b)
	return okA && okB && ca == cb
}

func canonicalBrowserResource(raw string) (string, bool) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.User != nil || u.Scheme == "" || u.Hostname() == "" {
		return "", false
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return "", false
	}
	path := u.EscapedPath()
	if path == "" {
		path = "/"
	}
	return strings.ToLower(u.Scheme) + "://" + strings.ToLower(u.Hostname()) + ":" + effectiveBrowserPort(u) + path + "?" + u.Query().Encode() + "#" + u.EscapedFragment(), true
}

func (b *Browser) rememberGoogleTarget(taskID, target string) {
	b.mu.Lock()
	if b.googleTargets == nil {
		b.googleTargets = map[string]string{}
	}
	b.googleTargets[taskID] = target
	b.mu.Unlock()
}

func (b *Browser) googleTarget(taskID string) (string, bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	target, ok := b.googleTargets[taskID]
	return target, ok
}

func (b *Browser) forgetGoogleTarget(taskID string) {
	b.mu.Lock()
	delete(b.googleTargets, taskID)
	b.mu.Unlock()
}

func (b *Browser) googleFirstLinkFromCurrent(ctx context.Context, session *browserSession, taskID string, generation int64, currentURL string) (string, error) {
	var resultsHTML string
	if err := b.googleAction(ctx, session, taskID, generation, func() error {
		var err error
		resultsHTML, err = session.runtime.GetHTML(ctx, "#rso")
		return err
	}); err != nil {
		return "", googleFlowError(err, "google_layout_unrecognized")
	}
	if strings.TrimSpace(resultsHTML) == "" {
		return "", browserFlowError{"google_layout_unrecognized"}
	}
	first, err := b.firstGoogleExternalLink(currentURL, resultsHTML)
	if err != nil {
		return "", err
	}
	if first == "" && (strings.Contains(resultsHTML, "class=\"g\"") || strings.Contains(resultsHTML, "class='g'")) {
		return "", browserFlowError{"google_layout_unrecognized"}
	}
	return first, nil
}

func (b *Browser) markGoogleStage(taskID, stage, targetHost string) error {
	updated, err := b.store.updateTask(taskID, func(t *browserTask) {
		if t.Status != browserTaskRunning {
			return
		}
		t.Stage = stage
		t.TargetHost = targetHost
	})
	if err != nil || updated.Status != browserTaskRunning {
		return errors.New("task stopped")
	}
	return nil
}

func (b *Browser) googleReadLanding(ctx context.Context, session *browserSession, taskID string, generation int64, query, first, resolved, targetHost, exactResource string, onStep func(int)) (string, string, string, error) {
	state, err := b.googlePageState(ctx, session, taskID, generation)
	if err != nil {
		return "", "", "", googleFlowError(err, "google_result_read_failed")
	}
	if googleLandingVerification(state) {
		return "google_verification_required", googleStageLandingVerification, targetHost, nil
	}
	if exactResource != "" && !sameBrowserResource(state.url, exactResource) {
		return "", "", "", browserFlowError{"google_source_changed"}
	}
	if first == "" {
		first = state.url
		resolved = state.url
	}
	var finalURL string
	if err := b.googleAction(ctx, session, taskID, generation, func() error {
		var err error
		finalURL, err = session.runtime.CurrentURL(ctx)
		return err
	}); err != nil {
		return "", "", "", googleFlowError(err, "google_result_read_failed")
	}
	if !sameBrowserResource(finalURL, state.url) {
		return "", "", "", browserFlowError{"google_source_changed"}
	}
	excerpt := truncateRunes(googleSpacePattern.ReplaceAllString(state.text, " "), 2000)
	if strings.TrimSpace(excerpt) == "" {
		excerpt = "(页面没有可见正文)"
	}
	result := fmt.Sprintf("Google 查询：%s\n首条链接：%s\n解析目标：%s\n标题：%s\n最终 URL：%s\n正文摘要：%s",
		query, first, resolved, strings.TrimSpace(state.title), finalURL, excerpt)
	return truncateRunes(result, browserTaskContentMax), "", "", nil
}

func parseHost(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil {
		return ""
	}
	return parsed.Hostname()
}

func googleFlowError(err error, fallback string) error {
	if code := browserFlowErrorCode(err); code == "google_interrupted" {
		return err
	}
	return browserFlowError{fallback}
}

// googleAction is the single session action gate for this flow. It checks cancellation and the
// task/page ownership before touching the browser, and again after a blocking operation returns.
func (b *Browser) googleAction(ctx context.Context, session *browserSession, taskID string, generation int64, action func() error) error {
	if ctx.Err() != nil {
		return browserFlowError{"google_interrupted"}
	}
	session.opMu.Lock()
	defer session.opMu.Unlock()
	if ctx.Err() != nil {
		return browserFlowError{"google_interrupted"}
	}
	b.mu.Lock()
	valid := b.sessions[session.identityID] == session && session.taskID == taskID &&
		session.generation == generation && session.holder == "bot" && session.pageError == ""
	b.mu.Unlock()
	if !valid {
		return browserFlowError{"google_interrupted"}
	}
	if err := action(); err != nil {
		return err
	}
	if ctx.Err() != nil {
		return browserFlowError{"google_interrupted"}
	}
	return nil
}

// valid.
func (b *Browser) firstGoogleExternalLink(searchURL, resultsHTML string) (string, error) {
	anchors, err := organicAnchors(resultsHTML)
	if err != nil || len(anchors) == 0 {
		return "", err
	}
	return googleExternalLink(searchURL, anchors[0])
}

func organicAnchors(resultsHTML string) ([]*xhtml.Node, error) {
	document, err := xhtml.Parse(strings.NewReader(resultsHTML))
	if err != nil {
		return nil, browserFlowError{"google_layout_unrecognized"}
	}
	var anchors []*xhtml.Node
	structuralAd := map[*xhtml.Node]bool{}
	var walk func(*xhtml.Node, bool)
	walk = func(node *xhtml.Node, ad bool) {
		if node.Type == xhtml.ElementNode {
			ad = ad || googleResultAdMarker(node)
			if node.Data == "a" && googleAnchorHasHeading(node) && googleInResultContainer(node) {
				anchors = append(anchors, node)
				if ad {
					structuralAd[node] = true
				}
			}
		}
		for child := node.FirstChild; child != nil; child = child.NextSibling {
			walk(child, ad)
		}
	}
	walk(document, false)
	sponsored, err := googleSponsoredGroupAnchors(document, anchors)
	if err != nil {
		return nil, err
	}
	out := anchors[:0]
	for _, anchor := range anchors {
		if !structuralAd[anchor] && !sponsored[anchor] {
			out = append(out, anchor)
		}
	}
	return out, nil
}

func googleExternalLink(searchURL string, first *xhtml.Node) (string, error) {
	base, err := url.Parse(searchURL)
	if err != nil {
		return "", browserFlowError{"google_layout_unrecognized"}
	}
	href := ""
	for _, attr := range first.Attr {
		if strings.EqualFold(attr.Key, "href") {
			href = stdhtml.UnescapeString(strings.TrimSpace(attr.Val))
			break
		}
	}
	if href == "" {
		return "", browserFlowError{"google_redirect_unexpected"}
	}
	resolvedHref, err := base.Parse(href)
	if err != nil {
		return "", browserFlowError{"google_redirect_unexpected"}
	}
	target := resolvedHref
	if isGoogleHost(resolvedHref.Hostname()) && (resolvedHref.Path == "/url" || resolvedHref.Path == "/url/") {
		value := resolvedHref.Query().Get("q")
		if value == "" {
			value = resolvedHref.Query().Get("url")
		}
		if value == "" {
			return "", browserFlowError{"google_redirect_unexpected"}
		}
		target, err = url.Parse(value)
		if err != nil {
			return "", browserFlowError{"google_redirect_unexpected"}
		}
	}
	if target.Scheme != "http" && target.Scheme != "https" || target.User != nil {
		return "", browserFlowError{"google_redirect_unexpected"}
	}
	return target.String(), nil
}

// googleInResultContainer requires a known Google result container rather than any h3
// anchor. An unmarked promotional block is therefore not a natural result.
func googleInResultContainer(anchor *xhtml.Node) bool {
	for parent := anchor.Parent; parent != nil; parent = parent.Parent {
		if parent.Type != xhtml.ElementNode {
			continue
		}
		for _, attr := range parent.Attr {
			if !strings.EqualFold(attr.Key, "class") {
				continue
			}
			for _, token := range strings.Fields(attr.Val) {
				switch token {
				case "g", "MjjYud", "tF2Cxc", "yuRUbf":
					return true
				}
			}
		}
	}
	return false
}

func googleAnchorHasHeading(anchor *xhtml.Node) bool {
	var visit func(*xhtml.Node) bool
	visit = func(node *xhtml.Node) bool {
		if node.Type == xhtml.ElementNode && (node.Data == "h3" || node.Data == "h2") {
			return true
		}
		for child := node.FirstChild; child != nil; child = child.NextSibling {
			if visit(child) {
				return true
			}
		}
		return false
	}
	for child := anchor.FirstChild; child != nil; child = child.NextSibling {
		if visit(child) {
			return true
		}
	}
	return false
}

// googleSponsoredGroupAnchors finds a bounded display/sponsored group around an exact
// Sponsored label and marks every title anchor inside that group. A label whose only
// anchor-containing ancestor is the whole result page is ambiguous and is reported instead of
// guessing.
func googleSponsoredGroupAnchors(document *xhtml.Node, candidates []*xhtml.Node) (map[*xhtml.Node]bool, error) {
	covered := map[*xhtml.Node]bool{}
	var visit func(*xhtml.Node) error
	visit = func(node *xhtml.Node) error {
		if node.Type == xhtml.TextNode && googleExactAdText(node.Data) {
			group, ambiguous := googleBoundedSponsoredGroup(node, candidates)
			if ambiguous {
				return browserFlowError{"google_layout_unrecognized"}
			}
			if group != nil {
				for _, candidate := range candidates {
					if googleNodeWithin(candidate, group) {
						covered[candidate] = true
					}
				}
			}
		}
		for child := node.FirstChild; child != nil; child = child.NextSibling {
			if err := visit(child); err != nil {
				return err
			}
		}
		return nil
	}
	if err := visit(document); err != nil {
		return nil, err
	}
	return covered, nil
}

func googleBoundedSponsoredGroup(label *xhtml.Node, candidates []*xhtml.Node) (*xhtml.Node, bool) {
	for node := label.Parent; node != nil; node = node.Parent {
		if node.Type != xhtml.ElementNode {
			continue
		}
		if googlePageContainer(node) {
			if node == label.Parent {
				return nil, true
			}
			for ancestor := label.Parent; ancestor != nil && ancestor != node; ancestor = ancestor.Parent {
				if ancestor.Type == xhtml.ElementNode && googleSubtreeHasAnchor(ancestor) {
					return nil, false
				}
			}
			return nil, true
		}
		count := 0
		for _, candidate := range candidates {
			if googleNodeWithin(candidate, node) {
				count++
			}
		}
		if count == 0 {
			continue
		}
		if count == len(candidates) && count > 1 && !googleResultAdMarker(node) {
			// A generic wrapper covering every result is not a bounded sponsored group.
			return nil, true
		}
		return node, false
	}
	return nil, false
}

func googlePageContainer(node *xhtml.Node) bool {
	switch node.Data {
	case "body", "html", "main":
		return true
	}
	for _, attr := range node.Attr {
		key := strings.ToLower(attr.Key)
		value := strings.ToLower(strings.TrimSpace(attr.Val))
		if key == "role" && value == "main" {
			return true
		}
		if key == "id" && (value == "rso" || value == "search" || value == "center_col" || value == "main") {
			return true
		}
	}
	return false
}

func googleSubtreeHasAnchor(node *xhtml.Node) bool {
	if node.Type == xhtml.ElementNode && node.Data == "a" {
		return true
	}
	for child := node.FirstChild; child != nil; child = child.NextSibling {
		if googleSubtreeHasAnchor(child) {
			return true
		}
	}
	return false
}

func googleNodeWithin(node, ancestor *xhtml.Node) bool {
	for current := node; current != nil; current = current.Parent {
		if current == ancestor {
			return true
		}
	}
	return false
}

func googleExactAdText(text string) bool {
	switch strings.ToLower(strings.TrimSpace(text)) {
	case "sponsored", "广告", "赞助":
		return true
	}
	return false
}

func googleResultAdMarker(node *xhtml.Node) bool {
	for _, attr := range node.Attr {
		key := strings.ToLower(attr.Key)
		value := strings.ToLower(strings.TrimSpace(attr.Val))
		if key == "data-text-ad" && value != "" && value != "0" && value != "false" {
			return true
		}
		if key == "aria-label" && (strings.Contains(value, "sponsored") || strings.Contains(value, "advertisement") ||
			strings.Contains(value, "广告") || strings.Contains(value, "赞助")) {
			return true
		}
		if key == "class" {
			for _, token := range strings.Fields(value) {
				switch token {
				case "ad", "ads", "ads-ad", "sponsored", "uEierd", "commercial-unit-desktop-top":
					return true
				}
				if strings.HasPrefix(token, "sponsored-") || strings.HasPrefix(token, "ads-") || strings.HasPrefix(token, "ad-") {
					return true
				}
			}
		}
	}
	return false
}

func isGoogleHost(host string) bool {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	return host == "google.com" || strings.HasSuffix(host, ".google.com") ||
		host == "googleusercontent.com" || strings.HasSuffix(host, ".googleusercontent.com") ||
		host == "gstatic.com" || strings.HasSuffix(host, ".gstatic.com") ||
		host == "youtube.com" || strings.HasSuffix(host, ".youtube.com")
}
