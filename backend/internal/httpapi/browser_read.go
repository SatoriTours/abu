package httpapi

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	browserTaskPublicPageRead = "public_page_read"
	publicPageReadTimeout     = 30 * time.Second
	publicPageBodyLimit       = 2000
	publicPageTitleLimit      = 240
)

var publicPageSecretQueryKeys = []string{
	"access_token", "auth", "authorization", "code", "credential", "id_token",
	"key", "password", "passwd", "secret", "session", "sessionid", "sig", "signature", "token",
}

func (b *Browser) validatePublicPageURL(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" || len(raw) > browserMaxURLLen || strings.ContainsAny(raw, "\x00\r\n") {
		return "", errors.New("invalid public page url")
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Opaque != "" || parsed.User != nil || parsed.Hostname() == "" {
		return "", errors.New("invalid public page url")
	}
	if parsed.Scheme != "https" {
		return "", errors.New("public page requires https")
	}
	if parsed.Port() != "" && parsed.Port() != "443" {
		return "", errors.New("public page port not allowed")
	}
	if !b.cfg.allowsHost(parsed.Hostname()) {
		return "", errors.New("public page host not allowed")
	}
	query, queryErr := parsePublicPageQuery(parsed.RawQuery)
	if queryErr != nil {
		return "", queryErr
	}
	for key := range query {
		lower := strings.ToLower(key)
		for _, secret := range publicPageSecretQueryKeys {
			if lower == secret || strings.Contains(lower, secret) {
				return "", errors.New("public page query may contain a secret")
			}
		}
	}
	// Fragments are not needed to identify the requested public resource and are commonly
	// used to carry OAuth tokens. Reject them before the task is persisted.
	if parsed.Fragment != "" || !safeReadParts(parsed) || len(parsed.String()) > browserMaxURLLen {
		return "", errors.New("public page fragment not allowed")
	}
	return parsed.String(), nil
}

func parsePublicPageQuery(raw string) (url.Values, error) {
	if raw == "" {
		return url.Values{}, nil
	}
	if strings.Contains(raw, ";") {
		return nil, errors.New("invalid public page query separator")
	}
	for _, part := range strings.Split(raw, "&") {
		if part == "" {
			return nil, errors.New("invalid public page query separator")
		}
	}
	values, err := url.ParseQuery(raw)
	if err != nil {
		return nil, errors.New("invalid public page query encoding")
	}
	for key, entries := range values {
		if key == "" || !utf8.ValidString(key) {
			return nil, errors.New("invalid public page query key")
		}
		for _, value := range entries {
			if !utf8.ValidString(value) {
				return nil, errors.New("invalid public page query value")
			}
		}
	}
	return values, nil
}

func (b *Browser) startPublicPageRead(task browserTask) {
	ctx, cancel := context.WithTimeout(context.Background(), publicPageReadTimeout)
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		cancel()
		return
	}
	b.readCancels[task.ID] = cancel
	b.readWG.Add(1)
	b.mu.Unlock()
	go b.runPublicPageReadTask(ctx, cancel, task)
}

func (b *Browser) cancelPublicPageRead(taskID string) {
	b.mu.Lock()
	cancel := b.readCancels[taskID]
	b.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (b *Browser) runPublicPageReadTask(ctx context.Context, cancel context.CancelFunc, task browserTask) {
	defer func() {
		cancel()
		b.mu.Lock()
		delete(b.readCancels, task.ID)
		b.mu.Unlock()
		b.readWG.Done()
	}()
	defer b.failPublicPageTaskIfRunning(task.ID)
	updated, err := b.store.updateTask(task.ID, func(t *browserTask) {
		if t.Status == browserTaskQueued {
			t.Status = browserTaskRunning
			t.Generation = 0
			t.Steps = 1
			t.Error = ""
		}
	})
	if err != nil || updated.Status != browserTaskRunning {
		return
	}
	page, code := b.hybridRead(ctx, task.ID, task.Content)
	if code != "" {
		b.failPublicPageTask(task.ID, code)
		return
	}
	result := fmt.Sprintf("读取路线：%s\n网页标题：%s\n最终来源：%s\n可见正文摘录：\n%s", page.route, page.Title, page.URL, page.Text)
	b.completeAndDeliverBrowserTask(task, result)
}

type publicPage struct {
	URL   string `json:"url"`
	Title string `json:"title"`
	Text  string `json:"text,omitempty"`
	links []publicPage
	route string
}

func (b *Browser) readAnonymous(ctx context.Context, id, target, query string, render bool) (page publicPage, code string) {
	if ctx.Err() != nil {
		return page, "public_page_unavailable"
	}
	runtime, profile, home, tmp, err := b.newAnonymousReadRuntime(id)
	defer removeAnonymousReadPaths(profile, home, tmp)
	if err != nil {
		return page, "public_page_unavailable"
	}
	defer func() {
		closeCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if runtime.Close(closeCtx) != nil {
			code = "public_page_unavailable"
		}
	}()
	if err := runtime.Open(ctx, target); err != nil {
		if failedURL, e := runtime.CurrentURL(ctx); e == nil {
			if _, e = b.validatePublicPageURL(failedURL); e != nil {
				return page, "public_page_source_rejected"
			}
		}
		return page, "public_page_unavailable"
	}
	finalURL, err := runtime.CurrentURL(ctx)
	if err != nil {
		return page, "public_page_unavailable"
	}
	safe, err := b.validatePublicPageURL(finalURL)
	if err != nil {
		return page, "public_page_source_rejected"
	}
	if render {
		if safe != target {
			if block := publicPageBlockCode(safe, "", ""); block != "" {
				return page, block
			}
			return page, "public_page_source_rejected"
		}
		return renderedProjection(ctx, runtime, safe)
	}
	title, titleErr := runtime.GetTitle(ctx)
	if titleErr != nil {
		return page, "public_page_unavailable"
	}
	body, err := publicPageVisibleText(ctx, runtime)
	if err != nil {
		return page, "public_page_unreadable"
	}
	// Check the full search page before missing organic links can mask
	// a challenge as an empty result.
	if query != "" {
		if googleSearchVerification(googlePage{safe, title, body}) {
			return page, "public_page_consent_required"
		}
		if block := lookupBlock(safe, title, body); block != "" {
			return page, block
		}
	} else if block := publicPageBlockCode(safe, title, body); block != "" {
		return page, block
	}
	if strings.TrimSpace(body) == "" {
		return page, "public_page_empty"
	}
	page = publicPage{URL: safe, Title: truncateRunes(strings.TrimSpace(title), publicPageTitleLimit), Text: truncateRunes(strings.Join(strings.Fields(body), " "), publicPageBodyLimit)}
	if page.Title == "" {
		page.Title = "(无标题)"
	}
	if query != "" {
		if !b.googleSearchPageForQuery(safe, query) {
			return page, "public_page_source_rejected"
		}
		html, e := runtime.GetHTML(ctx, "#rso")
		if e != nil || len(html) > 1<<20 {
			return page, "public_page_unreadable"
		}
		page.links = b.searchLinks(safe, html)
		if len(page.links) == 0 {
			return page, "public_page_empty"
		}
	}
	after, e := runtime.CurrentURL(ctx)
	if e != nil {
		return page, "public_page_unavailable"
	}
	page.URL, err = b.validatePublicPageURL(after)
	if err != nil || !sameBrowserResource(safe, page.URL) {
		return page, "public_page_source_rejected"
	}
	return page, ""
}

func publicPageVisibleText(ctx context.Context, runtime browserRuntime) (string, error) {
	empty := false
	for _, selector := range []string{"main", "article", "body"} {
		text, err := runtime.GetText(ctx, selector)
		if err == nil {
			if strings.TrimSpace(text) != "" {
				return text, nil
			}
			empty = true
		}
	}
	if empty {
		return "", nil
	}
	return "", errors.New("no visible public page text")
}

func (b *Browser) failPublicPageTask(taskID, code string) {
	gate := b.taskGate(taskID)
	gate.Lock()
	defer gate.Unlock()
	_, _ = b.store.updateTask(taskID, func(t *browserTask) {
		if t.Status == browserTaskRunning {
			t.Status = browserTaskFailed
			t.Error = code
		}
	})
}

func (b *Browser) failPublicPageTaskIfRunning(taskID string) {
	b.failPublicPageTask(taskID, "public_page_unavailable")
}

func (b *Browser) newAnonymousReadRuntime(taskID string) (browserRuntime, string, string, string, error) {
	anonID := "read-" + taskID
	profile := filepath.Join(b.profileRoot, "p-"+browserIdentityHash("read|", b.root, anonID))
	if err := ensureOwnerDir(profile); err != nil {
		return nil, "", "", "", err
	}
	home, err := browserHomeLocation(b.profileRoot, b.root, anonID)
	if err != nil {
		return nil, profile, "", "", err
	}
	tmp, err := browserTempLocation(b.profileRoot, b.root, anonID)
	if err != nil {
		return nil, profile, home, "", err
	}
	b.mu.Lock()
	proxyURL, proxyErr := b.proxyURLLocked()
	b.mu.Unlock()
	if proxyErr != nil {
		return nil, profile, home, tmp, proxyErr
	}
	runtime, err := b.factory(anonID, b.sessionName(anonID), profile, home, tmp,
		newBrowserRandomID(""), proxyURL, filepath.Join(b.root, "policy.json"))
	if err != nil {
		return nil, profile, home, tmp, err
	}
	return runtime, profile, home, tmp, nil
}

func removeAnonymousReadPaths(paths ...string) {
	for _, path := range paths {
		if path != "" {
			_ = os.RemoveAll(path)
		}
	}
}

// Open reports browser command success, not the HTTP status. Match error
// headings at the start of the title or visible document, not references in
// an article (e.g. a troubleshooting guide listing HTTP status codes).
const (
	pageErrorPrefix = `^(?:http(?:/[0-9.]+)?\s+)?(?:error\s*:?\s*)?`
	pageCodeEnd     = `[ \t]*(?:$|\r?\n)`
	pageErrorEnd    = `(?:$|[ \t]*(?:[.:：。()!|–—-]|\r?\n)|\s+(?:nginx|apache)\b)`
)

var (
	pageAuthHeading = regexp.MustCompile(pageErrorPrefix +
		`(?:(?:401|403)` + pageCodeEnd + `|(?:40[13](?:\.[0-9]+)?[ \t:.–—-]+)?` +
		`(?:unauthori[sz]ed|forbidden|access denied|(?:authentication|authorization) (?:is )?required(?: to access[^\n]*)?)` +
		pageErrorEnd + `)`)
	pageFailureHeading = regexp.MustCompile(pageErrorPrefix +
		`(?:5[0-9]{2}` + pageCodeEnd + `|(?:(?:404|429|5[0-9]{2})[ \t:.–—-]+)?` +
		`(?:page not found|not found|too many requests|internal server error|not implemented|bad gateway|proxy error|` +
		`service (?:temporarily )?unavailable|gateway time-?out|http version not supported|server error)` +
		pageErrorEnd + `)`)
)

func publicPageBlockCode(finalURL, title, body string) string {
	parsed, _ := url.Parse(finalURL)
	path := ""
	if parsed != nil {
		path = strings.ToLower(parsed.Path)
	}
	lowerTitle := strings.ToLower(strings.TrimSpace(title))
	lowerBody := strings.ToLower(body)
	for _, marker := range []string{"/login", "/signin", "/sign-in", "/consent", "/captcha", "/sorry"} {
		if strings.Contains(path, marker) {
			if marker == "/consent" || marker == "/captcha" || marker == "/sorry" {
				return "public_page_consent_required"
			}
			return "public_page_login_required"
		}
	}
	var failure string
	for _, text := range []string{lowerTitle, strings.TrimSpace(lowerBody)} {
		if pageAuthHeading.MatchString(text) || strings.HasPrefix(text, "you don't have permission to access") {
			return "public_page_login_required"
		}
		if pageFailureHeading.MatchString(text) {
			failure = "public_page_unavailable"
		}
	}
	for _, marker := range []string{"sign in", "log in", "login", "consent", "captcha", "just a moment"} {
		if strings.Contains(lowerTitle, marker) {
			if marker == "consent" || marker == "captcha" || marker == "just a moment" {
				return "public_page_consent_required"
			}
			return "public_page_login_required"
		}
	}
	for _, marker := range []string{"before you continue", "enable javascript and cookies to continue", "verify you are human"} {
		if strings.Contains(lowerBody, marker) {
			return "public_page_consent_required"
		}
	}
	for _, marker := range []string{"please sign in", "sign in to continue", "log in to continue"} {
		if strings.Contains(lowerBody, marker) {
			return "public_page_login_required"
		}
	}
	return failure
}
