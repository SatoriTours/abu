package httpapi

import (
	"context"
	"net/http"
	"os"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

type browserCredentialView struct {
	IdentityID string    `json:"identityId"`
	Name       string    `json:"name"`
	Origin     string    `json:"origin"`
	URL        string    `json:"url"`
	Username   string    `json:"username"`
	Bots       []string  `json:"bots"`
	CreatedAt  time.Time `json:"createdAt"`
}

func credentialView(cred browserCredential) browserCredentialView {
	return browserCredentialView{
		IdentityID: cred.IdentityID, Name: cred.Name, Origin: cred.Origin, URL: cred.URL,
		Username: cred.Username, Bots: cred.Bots, CreatedAt: cred.CreatedAt,
	}
}

func (b *Browser) listCredentials(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	identityID := r.URL.Query().Get("identityId")
	if identityID == "" {
		apiError(w, http.StatusBadRequest, "invalid_browser_identity")
		return
	}
	if _, status, code := b.ensureIdentity(identityID); code != "" {
		apiError(w, status, code)
		return
	}
	creds := b.store.credentialsFor(identityID)
	views := make([]browserCredentialView, 0, len(creds))
	for _, cred := range creds {
		views = append(views, credentialView(cred))
	}
	writeJSON(w, http.StatusOK, map[string]any{"credentials": views})
}

func (b *Browser) createCredential(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	var input struct {
		IdentityID string   `json:"identityId"`
		Name       string   `json:"name"`
		URL        string   `json:"url"`
		Username   string   `json:"username"`
		Password   string   `json:"password"`
		Bots       []string `json:"bots,omitempty"`
	}
	if !readBrowserJSON(w, r, &input) || !validBrowserCredentialName(input.Name) {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	identity, status, code := b.ensureIdentity(input.IdentityID)
	if code != "" {
		apiError(w, status, code)
		return
	}
	origin, loginURL, err := normalizeBrowserLoginURL(input.URL)
	if err != nil {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	host := strings.ToLower(strings.TrimPrefix(origin, "https://"))
	if strings.Contains(host, ":") || !b.cfg.allowsHost(host) {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	if !validBrowserUsername(input.Username) || !validBrowserPassword(input.Password) {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	bots := slices.Clone(input.Bots)
	slices.Sort(bots)
	bots = slices.Compact(bots)
	if len(bots) > browserGrantLimit {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	if b.bots != nil {
		for _, botID := range bots {
			if !taskIDPattern.MatchString(botID) {
				apiError(w, http.StatusBadRequest, "invalid_bot_id")
				return
			}
			if _, ok := b.bots.lookup(botID); !ok {
				apiError(w, http.StatusNotFound, "bot_not_found")
				return
			}
			if !b.store.authorized(identity.ID, botID) {
				apiError(w, http.StatusForbidden, "browser_bot_not_authorized")
				return
			}
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), browserActionTimeout)
	defer cancel()
	// The password goes to the upstream vault over stdin only. It never appears in argv,
	// responses, logs, task snapshots, screenshots or chat records.
	if err := b.saveUpstreamCredential(ctx, identity.ID, input.Name, loginURL, input.Username, input.Password); err != nil {
		apiError(w, http.StatusBadGateway, "browser_credential_save_failed")
		return
	}
	// The username and password stay in the upstream encrypted vault. Abu keeps only the
	// non-secret routing metadata needed to show, constrain and delete the entry.
	cred := browserCredential{
		IdentityID: identity.ID, Name: input.Name, Origin: origin, URL: loginURL,
		Bots: bots, CreatedAt: b.now().UTC(),
	}
	if err := b.store.putCredential(cred); err != nil {
		_ = b.deleteUpstreamCredential(ctx, identity.ID, input.Name)
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	writeJSON(w, http.StatusCreated, credentialView(cred))
}

func validBrowserUsername(username string) bool {
	if username == "" || len(username) > 320 || !utf8.ValidString(username) {
		return false
	}
	for _, r := range username {
		if r < 0x20 || r == 0x7f {
			return false
		}
	}
	return true
}

func validBrowserPassword(password string) bool {
	return password != "" && len(password) <= 1024 && utf8.ValidString(password) && !strings.ContainsRune(password, 0)
}

func (b *Browser) deleteCredential(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	name := r.PathValue("name")
	identityID := r.URL.Query().Get("identityId")
	if !validBrowserCredentialName(name) || identityID == "" {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	if _, status, code := b.ensureIdentity(identityID); code != "" {
		apiError(w, status, code)
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), browserActionTimeout)
	defer cancel()
	if err := b.deleteUpstreamCredential(ctx, identityID, name); err != nil {
		apiError(w, http.StatusBadGateway, "browser_credential_delete_failed")
		return
	}
	if _, err := b.store.deleteCredential(identityID, name); err != nil && err != errBrowserNotFound {
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"deleted": true})
}

// submitCredentialLogin is intentionally not a fill-only operation: the upstream 0.45.0
// auth vault always clicks submit. A caller must explicitly confirm that a login submission
// will happen, after the UI shows the exact origin.
func (b *Browser) submitCredentialLogin(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	name := r.PathValue("name")
	if !validBrowserCredentialName(name) {
		apiError(w, http.StatusBadRequest, "invalid_browser_credential")
		return
	}
	var input struct {
		IdentityID string `json:"identityId"`
		Generation int64  `json:"generation"`
		Token      string `json:"token"`
		Confirm    bool   `json:"confirm"`
	}
	if !readBrowserJSON(w, r, &input) {
		return
	}
	if !input.Confirm {
		apiError(w, http.StatusBadRequest, "confirmation_required")
		return
	}
	cred, ok := b.store.credential(input.IdentityID, name)
	if !ok {
		apiError(w, http.StatusNotFound, "browser_credential_not_found")
		return
	}
	if len(cred.Bots) > 0 {
		authorized := false
		for _, botID := range cred.Bots {
			if b.store.authorized(input.IdentityID, botID) {
				authorized = true
				break
			}
		}
		if !authorized {
			apiError(w, http.StatusForbidden, "browser_bot_not_authorized")
			return
		}
	}
	b.mu.Lock()
	s := b.sessions[input.IdentityID]
	if s == nil || !s.open {
		b.mu.Unlock()
		apiError(w, http.StatusNotFound, "browser_session_not_found")
		return
	}
	if s.holder != "manual" || s.generation != input.Generation || !browserTokenEqual(s.token, input.Token) {
		b.mu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	b.mu.Unlock()

	s.opMu.Lock()
	defer s.opMu.Unlock()
	b.mu.Lock()
	if b.sessions[input.IdentityID] != s || s.identityID != input.IdentityID || !s.open ||
		s.holder != "manual" || s.generation != input.Generation || !browserTokenEqual(s.token, input.Token) {
		b.mu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	b.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), browserActionTimeout)
	defer cancel()
	b.mu.Lock()
	pageTab := s.pageTab
	b.mu.Unlock()
	if pageTab != "" {
		if err := s.runtime.SelectTab(ctx, pageTab); err != nil {
			b.quarantineSession(s, "page_cleanup_failed")
			apiError(w, http.StatusConflict, "browser_page_quarantined")
			return
		}
	}
	current, err := s.runtime.CurrentURL(ctx)
	if err != nil {
		apiError(w, http.StatusBadGateway, "browser_login_failed")
		return
	}
	// The credential is bound to one exact HTTPS origin. The upstream fill also rechecks this
	// origin before each credential-bearing field, so a redirect cannot redirect the password.
	if browserOriginOf(current) != cred.Origin {
		apiError(w, http.StatusConflict, "browser_origin_mismatch")
		return
	}
	if err := s.runtime.Login(ctx, cred.Name, cred.Origin); err != nil {
		apiError(w, http.StatusBadGateway, "browser_login_failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"submitted": true})
}

// clearLogin removes cookies and site storage by deleting the profile. Saved passwords live in
// the upstream vault under HOME, so signing out never silently deletes a vault entry.
func (b *Browser) clearLogin(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	var input struct {
		Generation int64  `json:"generation"`
		Token      string `json:"token"`
	}
	if !readBrowserJSON(w, r, &input) {
		return
	}
	identityID := r.PathValue("id")
	gate := b.identityGate(identityID)
	gate.Lock()
	defer gate.Unlock()
	b.mu.Lock()
	s := b.sessions[identityID]
	b.mu.Unlock()
	if s == nil {
		apiError(w, http.StatusNotFound, "browser_session_not_found")
		return
	}
	s.opMu.Lock()
	b.mu.Lock()
	if b.sessions[identityID] != s || s.identityID != identityID || !s.open ||
		s.holder != "manual" || s.generation != input.Generation || !browserTokenEqual(s.token, input.Token) {
		b.mu.Unlock()
		s.opMu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	b.stopHandoverTimerLocked(s)
	b.stopIdleTimerLocked(s)
	s.generation++
	s.token = ""
	s.holder = "closing"
	s.closing = true
	b.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	closeErr := s.runtime.Close(ctx)
	cancel()
	if closeErr != nil {
		b.quarantineSession(s, "clear_login_failed")
		s.opMu.Unlock()
		apiError(w, http.StatusServiceUnavailable, "browser_close_failed")
		return
	}
	actual, _, err := browserProfileLocation(b.profileRoot, b.root, identityID)
	if err != nil || !strings.HasPrefix(actual, b.profileRoot+string(os.PathSeparator)) {
		b.quarantineSession(s, "profile_clear_failed")
		s.opMu.Unlock()
		apiError(w, http.StatusInternalServerError, "browser_profile_unsafe")
		return
	}
	if err := os.RemoveAll(actual); err != nil {
		b.quarantineSession(s, "profile_clear_failed")
		s.opMu.Unlock()
		apiError(w, http.StatusServiceUnavailable, "browser_profile_clear_failed")
		return
	}
	removeBrowserTemp(b.profileRoot, b.root, identityID)
	if _, _, err := browserProfileLocation(b.profileRoot, b.root, identityID); err != nil {
		b.quarantineSession(s, "profile_clear_failed")
		s.opMu.Unlock()
		apiError(w, http.StatusServiceUnavailable, "browser_directory_unsafe")
		return
	}
	s.opMu.Unlock()
	b.mu.Lock()
	if b.sessions[identityID] == s {
		delete(b.sessions, identityID)
	}
	b.mu.Unlock()
	view, status, code := b.openWithGate(identityID, "", "manual")
	if code != "" {
		apiError(w, status, code)
		return
	}
	writeJSON(w, http.StatusOK, view)
}
