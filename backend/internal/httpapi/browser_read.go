package httpapi

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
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
	if parsed.Fragment != "" {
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
	runtime, profile, home, tmp, runtimeErr := b.newAnonymousReadRuntime(task.ID)
	if runtimeErr != nil {
		removeAnonymousReadPaths(profile, home, tmp)
		b.failPublicPageTask(task.ID, "public_page_unavailable")
		return
	}
	defer func() {
		closeCtx, closeCancel := context.WithTimeout(context.Background(), 15*time.Second)
		_ = runtime.Close(closeCtx)
		closeCancel()
		_ = os.RemoveAll(profile)
		_ = os.RemoveAll(home)
		_ = os.RemoveAll(tmp)
	}()
	if err := runtime.Open(ctx, task.Content); err != nil {
		if ctx.Err() != nil {
			return
		}
		if failedURL, currentErr := runtime.CurrentURL(ctx); currentErr == nil {
			if _, validateErr := b.validatePublicPageURL(failedURL); validateErr != nil {
				b.failPublicPageTask(task.ID, "public_page_source_rejected")
				return
			}
		}
		b.failPublicPageTask(task.ID, "public_page_unavailable")
		return
	}
	finalURL, err := runtime.CurrentURL(ctx)
	if err != nil {
		b.failPublicPageTask(task.ID, "public_page_unavailable")
		return
	}
	safeFinal, err := b.validatePublicPageURL(finalURL)
	if err != nil {
		b.failPublicPageTask(task.ID, "public_page_source_rejected")
		return
	}
	title, _ := runtime.GetTitle(ctx)
	bodyText, textErr := publicPageVisibleText(ctx, runtime)
	if textErr != nil {
		b.failPublicPageTask(task.ID, "public_page_unreadable")
		return
	}
	afterURL, afterErr := runtime.CurrentURL(ctx)
	if afterErr != nil {
		b.failPublicPageTask(task.ID, "public_page_unavailable")
		return
	}
	safeAfter, afterValidateErr := b.validatePublicPageURL(afterURL)
	if afterValidateErr != nil || !sameBrowserResource(safeFinal, safeAfter) {
		b.failPublicPageTask(task.ID, "public_page_source_rejected")
		return
	}
	safeFinal = safeAfter
	body := truncateRunes(strings.Join(strings.Fields(bodyText), " "), publicPageBodyLimit)
	if block := publicPageBlockCode(safeFinal, title, body); block != "" {
		b.failPublicPageTask(task.ID, block)
		return
	}
	if strings.TrimSpace(body) == "" {
		b.failPublicPageTask(task.ID, "public_page_empty")
		return
	}
	title = truncateRunes(strings.TrimSpace(title), publicPageTitleLimit)
	if title == "" {
		title = "(无标题)"
	}
	result := fmt.Sprintf("网页标题：%s\n最终来源：%s\n可见正文摘录：\n%s", title, safeFinal, body)
	b.completeAndDeliverBrowserTask(task, result)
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
	for _, marker := range []string{"404 not found", "404 page not found", "internal server error", "service unavailable"} {
		if strings.Contains(lowerTitle, marker) || strings.Contains(lowerBody, marker) {
			return "public_page_unavailable"
		}
	}
	for _, marker := range []string{"sign in", "log in", "login", "consent", "captcha", "access denied", "just a moment"} {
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
	for _, marker := range []string{"please sign in", "sign in to continue", "log in to continue", "access denied"} {
		if strings.Contains(lowerBody, marker) {
			return "public_page_login_required"
		}
	}
	return ""
}
