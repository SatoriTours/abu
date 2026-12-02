package httpapi

import (
	"abu.local/backend/internal/auth"
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestGmailUnconfiguredIsExplicitAndIsolated(t *testing.T) {
	dev := strings.Repeat("x", 32)
	env := newHouseholdEnv(t, t.TempDir(), nil, dev)
	alice := registerMember(t, env, "alice", "old pass")
	if raw := apiRequest(t, env, "GET", "/api/gmail/status", alice, "", 200); !strings.Contains(raw, `"state":"unconfigured"`) {
		t.Fatal(raw)
	}
	env.household.mu.Lock()
	opened := env.household.spaces["alice"] != nil
	env.household.mu.Unlock()
	if opened {
		t.Fatal("Gmail status initialized model-capable business space")
	}
	apiRequest(t, env, "POST", "/api/gmail/start", alice, `{"email":"alice@example.test"}`, 503)
	page := memberAppToken(t, env, alice)
	for _, token := range []string{"", dev, page} {
		apiRequest(t, env, "GET", "/api/gmail/status", token, "", 401)
	}
}

type testGoogleTransport struct{ target *url.URL }

func (x testGoogleTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	if r.URL.Scheme != "https" || (r.URL.Host != "oauth2.googleapis.com" && r.URL.Host != "gmail.googleapis.com") {
		return nil, fmt.Errorf("unexpected provider origin")
	}
	copy := r.Clone(r.Context())
	copy.URL.Scheme = x.target.Scheme
	copy.URL.Host = x.target.Host
	return http.DefaultTransport.RoundTrip(copy)
}

type fakeGoogle struct {
	tokens, profiles, refresh, revoke                    atomic.Int32
	email                                                string
	challenge                                            string
	block                                                chan struct{}
	expired, failRefresh, badRevoke, redirect, rateLimit atomic.Bool
	oversized, htmlOnly, extraScope, archived            atomic.Bool
	outsideFull                                          atomic.Int32
}

func (f *fakeGoogle) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if strings.Contains(r.URL.RawQuery, "synthetic-") {
		http.Error(w, "credential in URL", 400)
		return
	}
	switch r.URL.Path {
	case "/token":
		if r.Method != "POST" || r.ParseForm() != nil || r.PostForm.Get("client_secret") != "synthetic-secret" {
			http.Error(w, "bad exchange", 400)
			return
		}
		if r.Form.Get("grant_type") == "authorization_code" {
			f.tokens.Add(1)
			d := sha256.Sum256([]byte(r.Form.Get("code_verifier")))
			if base64.RawURLEncoding.EncodeToString(d[:]) != f.challenge || r.Form.Get("code") != "one-use-code" || r.Form.Get("redirect_uri") != "https://family.example.test/oauth/gmail/callback" {
				http.Error(w, "bad proof", 400)
				return
			}
		} else {
			f.refresh.Add(1)
			if r.PostForm.Get("refresh_token") != "synthetic-refresh" || f.failRefresh.Load() {
				w.WriteHeader(400)
				io.WriteString(w, `{"error":"invalid_grant"}`)
				return
			}
		}
		if f.extraScope.Load() {
			io.WriteString(w, `{"access_token":"synthetic-access","refresh_token":"synthetic-refresh","token_type":"Bearer","expires_in":3600,"scope":"https://www.googleapis.com/auth/gmail.modify"}`)
			return
		}
		io.WriteString(w, `{"access_token":"synthetic-access","refresh_token":"synthetic-refresh","token_type":"Bearer","expires_in":3600,"scope":"https://www.googleapis.com/auth/gmail.readonly"}`)
	case "/revoke":
		if r.Method != "POST" || r.ParseForm() != nil || r.PostForm.Get("token") != "synthetic-refresh" {
			http.Error(w, "bad revoke", 400)
			return
		}
		f.revoke.Add(1)
		if f.badRevoke.Load() {
			w.WriteHeader(503)
		} else {
			io.WriteString(w, "{}")
		}
	default:
		if r.Method != "GET" || r.Header.Get("Authorization") != "Bearer synthetic-access" {
			w.WriteHeader(401)
			return
		}
		if f.expired.CompareAndSwap(true, false) {
			w.WriteHeader(401)
			return
		}
		if f.redirect.Load() {
			http.Redirect(w, r, "https://untrusted.invalid/", 302)
			return
		}
		if f.rateLimit.Load() {
			w.WriteHeader(429)
			return
		}
		switch r.URL.Path {
		case "/gmail/v1/users/me/profile":
			f.profiles.Add(1)
			json.NewEncoder(w).Encode(map[string]string{"emailAddress": f.email})
		case "/gmail/v1/users/me/messages":
			if r.URL.Query().Get("labelIds") != "INBOX" || r.URL.Query().Get("maxResults") != "10" {
				http.Error(w, "unbounded", 400)
				return
			}
			if f.block != nil {
				select {
				case f.block <- struct{}{}:
				default:
				}
				<-r.Context().Done()
				return
			}
			if page := r.URL.Query().Get("pageToken"); page == "opaque-upstream" {
				io.WriteString(w, `{"messages":[]}`)
			} else if page != "" {
				w.WriteHeader(400)
			} else {
				io.WriteString(w, `{"messages":[{"id":"abc123"}],"nextPageToken":"opaque-upstream"}`)
			}
		case "/gmail/v1/users/me/messages/abc123":
			if f.archived.Load() {
				if r.URL.Query().Get("format") == "full" {
					f.outsideFull.Add(1)
				}
				io.WriteString(w, `{"id":"abc123","labelIds":["SENT"]}`)
				return
			}
			if f.oversized.Load() {
				io.WriteString(w, strings.Repeat("x", (2<<20)+1))
				return
			}
			if f.htmlOnly.Load() {
				io.WriteString(w, `{"id":"abc123","labelIds":["INBOX"],"internalDate":"1735689600000","payload":{"mimeType":"text/html","body":{"data":"PHNjcmlwdD5ib29tPC9zY3JpcHQ-"}}}`)
				return
			}
			io.WriteString(w, `{"id":"abc123","labelIds":["INBOX"],"internalDate":"1735689600000","snippet":"read only","payload":{"mimeType":"multipart/alternative","headers":[{"name":"From","value":"Sender <sender@example.test>"},{"name":"Subject","value":"plain display"}],"parts":[{"mimeType":"text/html","body":{"data":"PHNjcmlwdD5ib29tPC9zY3JpcHQ-"}},{"mimeType":"text/plain","body":{"data":"SGVsbG8gaW5ib3g"}},{"mimeType":"text/plain","filename":"skip.txt","body":{"attachmentId":"never-fetch"}}]}}`)
		default:
			w.WriteHeader(404)
		}
	}
}
func gmailEnv(t *testing.T, dir string, f *fakeGoogle, clock ...func() time.Time) *householdEnv {
	t.Helper()
	cfgPath := filepath.Join(t.TempDir(), "fake.json")
	bs := []byte(`{"clientId":"fake.apps.googleusercontent.com","clientSecret":"synthetic-secret","redirectUri":"https://family.example.test/oauth/gmail/callback","encryptionKey":"` + base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{5}, 32)) + `"}`)
	if e := os.WriteFile(cfgPath, bs, 0600); e != nil {
		t.Fatal(e)
	}
	cfg, e := LoadGmailConfig(cfgPath)
	if e != nil {
		t.Fatal(e)
	}
	var now func() time.Time
	if len(clock) > 0 {
		now = clock[0]
	}
	upstream := httptest.NewServer(f)
	t.Cleanup(upstream.Close)
	u, _ := url.Parse(upstream.URL)
	cfg.transport = testGoogleTransport{u}
	return newHouseholdEnvOpts(t, dir, nil, "", auth.Options{Invite: householdTestInvite, Now: now}, cfg)
}
func gmailStart(t *testing.T, env *householdEnv, tok string, f *fakeGoogle) (id, state string) {
	t.Helper()
	raw := apiRequest(t, env, "POST", "/api/gmail/start", tok, `{"email":"member@example.test"}`, 200)
	var a struct{ AttemptID, AuthorizationURL string }
	if json.Unmarshal([]byte(raw), &a) != nil || a.AttemptID == "" {
		t.Fatal("no attempt")
	}
	u, e := url.Parse(a.AuthorizationURL)
	if e != nil || u.Host != "accounts.google.com" || u.Path != "/o/oauth2/v2/auth" {
		t.Fatal("invalid auth origin")
	}
	q := u.Query()
	if q.Get("code_challenge_method") != "S256" || q.Get("scope") != "https://www.googleapis.com/auth/gmail.readonly" || q.Get("client_secret") != "" || q.Get("code_verifier") != "" || q.Get("state") == "" {
		t.Fatal("unsafe OAuth parameters")
	}
	f.challenge = q.Get("code_challenge")
	return a.AttemptID, q.Get("state")
}
func gmailCallback(t *testing.T, env *householdEnv, state, code string, want int) string {
	t.Helper()
	req, _ := http.NewRequest("GET", env.server.URL+"/oauth/gmail/callback?state="+url.QueryEscape(state)+"&code="+url.QueryEscape(code), nil)
	req.Host = "family.example.test"
	resp, e := env.server.Client().Do(req)
	if e != nil {
		t.Fatal(e)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != want || strings.Contains(string(raw), state) || resp.Header.Get("Referrer-Policy") != "no-referrer" {
		t.Fatalf("callback status/headers: %d %s", resp.StatusCode, raw)
	}
	if want == 200 {
		pin := regexp.MustCompile(`[0-9]{8}`).FindString(string(raw))
		if pin == "" {
			t.Fatal("missing browser proof")
		}
		return pin
	}
	return ""
}
func gmailConfirmBody(id, pin string) string {
	return `{"attemptId":"` + id + `","email":"member@example.test","browserCode":"` + pin + `"}`
}
func TestGmailOAuthConfirmationRotationPagingAndDisconnect(t *testing.T) {
	dir := t.TempDir()
	f := &fakeGoogle{email: "member@example.test"}
	env := gmailEnv(t, dir, f)
	alice := registerMember(t, env, "alice", "old pass")
	bob := registerMember(t, env, "bob", "old pass")
	second := loginSecurityMember(t, env, "old pass", 200)
	id, state := gmailStart(t, env, alice, f)
	pin := gmailCallback(t, env, state, "one-use-code", 200)
	gmailCallback(t, env, state, "one-use-code", 400)
	for _, tok := range []string{bob, second} {
		apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, pin), 409)
	}
	if f.tokens.Load() != 0 {
		t.Fatal("unconfirmed or wrong identity exchanged code")
	}
	if raw := apiRequest(t, env, "GET", "/api/gmail/status", alice, "", 200); !strings.Contains(raw, "awaiting_confirmation") {
		t.Fatal(raw)
	}
	raw := apiRequest(t, env, "POST", "/api/gmail/confirm", alice, gmailConfirmBody(id, pin), 200)
	if strings.Contains(raw, "synthetic-") || !strings.Contains(raw, `"state":"connected"`) {
		t.Fatal("unexpected confirmation payload")
	}
	apiRequest(t, env, "POST", "/api/gmail/confirm", alice, gmailConfirmBody(id, pin), 409)
	apiRequest(t, env, "GET", "/api/gmail/inbox", bob, "", 409)
	if f.tokens.Load() != 1 || f.profiles.Load() != 1 {
		t.Fatal("exchange replayed")
	}
	vault, e := os.ReadFile(filepath.Join(dir, "household", "alice", "gmail.enc"))
	if e != nil || bytes.Contains(vault, []byte("synthetic-")) || bytes.Contains(vault, []byte(f.email)) {
		t.Fatal("unsafe or missing vault")
	}
	env.cleanup()
	env = gmailEnv(t, dir, f)
	raw = apiRequest(t, env, "GET", "/api/gmail/inbox", alice, "", 200)
	var page struct {
		Messages      []struct{ ID, Subject string }
		NextPageToken string
	}
	if json.Unmarshal([]byte(raw), &page) != nil || len(page.Messages) != 1 || page.Messages[0].ID != "abc123" || page.Messages[0].Subject != "plain display" || page.NextPageToken == "" || strings.Contains(raw, "opaque-upstream") || strings.Contains(raw, "synthetic-") || f.refresh.Load() != 1 {
		t.Fatal("bad page or refresh")
	}
	apiRequest(t, env, "GET", "/api/gmail/inbox?pageToken="+url.QueryEscape(page.NextPageToken), alice, "", 200)
	detail := apiRequest(t, env, "GET", "/api/gmail/messages/abc123", alice, "", 200)
	if !strings.Contains(detail, "Hello inbox") || strings.Contains(detail, "<script") || strings.Contains(detail, "never-fetch") {
		t.Fatal(detail)
	}
	f.expired.Store(true)
	apiRequest(t, env, "GET", "/api/gmail/messages/abc123", alice, "", 200)
	if f.refresh.Load() != 2 {
		t.Fatal("early expiration not refreshed once")
	}
	f.badRevoke.Store(true)
	raw = apiRequest(t, env, "POST", "/api/gmail/disconnect", alice, "", 200)
	if !strings.Contains(raw, `"remoteRevocation":"unknown"`) {
		t.Fatal(raw)
	}
	apiRequest(t, env, "GET", "/api/gmail/inbox", alice, "", 409)
	env.cleanup()
	env = gmailEnv(t, dir, f)
	if raw := apiRequest(t, env, "GET", "/api/gmail/status", alice, "", 200); !strings.Contains(raw, `"state":"disconnected"`) {
		t.Fatal(raw)
	}
}

func connectFakeGmail(t *testing.T, env *householdEnv, tok string, f *fakeGoogle) {
	t.Helper()
	id, state := gmailStart(t, env, tok, f)
	pin := gmailCallback(t, env, state, "one-use-code", 200)
	apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, pin), 200)
}
func TestGmailDisconnectAndDeletionSuppressInflightRead(t *testing.T) {
	for _, deleting := range []bool{false, true} {
		t.Run(fmt.Sprint(deleting), func(t *testing.T) {
			dir := t.TempDir()
			f := &fakeGoogle{email: "member@example.test", block: make(chan struct{}, 1)}
			env := gmailEnv(t, dir, f)
			tok := registerMember(t, env, "alice", "old pass")
			connectFakeGmail(t, env, tok, f)
			done := make(chan string, 1)
			go func() {
				status, body, _ := householdCall(env.server.Client(), env.server.URL, "GET", "/api/gmail/inbox", tok, "")
				done <- fmt.Sprint(status, body)
			}()
			taskSignal(t, f.block)
			if deleting {
				apiRequest(t, env, "POST", deleteAccountPath, tok, deleteAlice, 204)
			} else {
				raw := apiRequest(t, env, "POST", "/api/gmail/disconnect", tok, "", 200)
				if !strings.Contains(raw, `"remoteRevocation":"confirmed"`) {
					t.Fatal(raw)
				}
			}
			raw := taskSignal(t, done)
			if strings.HasPrefix(raw, "200") || strings.Contains(raw, "messages") || strings.Contains(raw, "synthetic-") {
				t.Fatal("stale mail escaped")
			}
			if _, e := os.Stat(filepath.Join(dir, "household", "alice", "gmail.enc")); !errors.Is(e, os.ErrNotExist) {
				t.Fatal("stale operation kept vault")
			}
			if f.revoke.Load() != 1 {
				t.Fatal("missing best effort revoke")
			}
		})
	}
}
func TestGmailAttemptsAreCancellableExpiringAndMailboxBound(t *testing.T) {
	now := time.Now().UTC()
	f := &fakeGoogle{email: "wrong@example.test"}
	env := gmailEnv(t, t.TempDir(), f, func() time.Time { return now })
	tok := registerMember(t, env, "alice", "old pass")
	id, state := gmailStart(t, env, tok, f)
	apiRequest(t, env, "POST", "/api/gmail/cancel", tok, `{"attemptId":"`+id+`"}`, 204)
	gmailCallback(t, env, state, "one-use-code", 400)
	_, state = gmailStart(t, env, tok, f)
	now = now.Add(11 * time.Minute)
	gmailCallback(t, env, state, "one-use-code", 400)
	id, state = gmailStart(t, env, tok, f)
	pin := gmailCallback(t, env, state, "one-use-code", 200)
	raw := apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, pin), 409)
	if !strings.Contains(raw, "mailbox_mismatch") || strings.Contains(raw, f.email) || f.revoke.Load() != 1 {
		t.Fatal("wrong mailbox bound or not revoked", raw)
	}
	if raw := apiRequest(t, env, "GET", "/api/gmail/status", tok, "", 200); !strings.Contains(raw, "disconnected") {
		t.Fatal(raw)
	}
	_, state = gmailStart(t, env, tok, f)
	apiRequest(t, env, "POST", "/api/auth/logout", tok, "", 204)
	// Expired/revoked initiating sessions must not reserve the account for the entire 10 minute window.
	fresh := loginSecurityMember(t, env, "old pass", 200)
	newID, _ := gmailStart(t, env, fresh, f)
	if newID == id {
		t.Fatal("old attempt survived logout")
	}
	gmailCallback(t, env, state, "one-use-code", 400)
}
func TestGmailControlledUpstreamErrorsAndInvalidGrant(t *testing.T) {
	var captured bytes.Buffer
	prev := log.Writer()
	log.SetOutput(&captured)
	defer log.SetOutput(prev)
	dir := t.TempDir()
	f := &fakeGoogle{email: "member@example.test"}
	env := gmailEnv(t, dir, f)
	tok := registerMember(t, env, "alice", "old pass")
	connectFakeGmail(t, env, tok, f)
	f.redirect.Store(true)
	apiRequest(t, env, "GET", "/api/gmail/inbox", tok, "", 502)
	f.redirect.Store(false)
	f.rateLimit.Store(true)
	apiRequest(t, env, "GET", "/api/gmail/inbox", tok, "", 429)
	f.rateLimit.Store(false)
	apiRequest(t, env, "GET", "/api/gmail/messages/missing", tok, "", 404)
	apiRequest(t, env, "GET", "/api/gmail/inbox?pageToken=invalid", tok, "", 400)
	f.expired.Store(true)
	f.failRefresh.Store(true)
	if raw := apiRequest(t, env, "GET", "/api/gmail/inbox", tok, "", 409); !strings.Contains(raw, "reconnect_required") {
		t.Fatal(raw)
	}
	env.cleanup()
	env = gmailEnv(t, dir, f)
	if raw := apiRequest(t, env, "GET", "/api/gmail/status", tok, "", 200); !strings.Contains(raw, "reconnect_required") {
		t.Fatal(raw)
	}
	for _, v := range []string{"synthetic-access", "synthetic-refresh", "synthetic-secret", "one-use-code", tok, f.email} {
		if strings.Contains(captured.String(), v) {
			t.Fatal("credential or mailbox logged")
		}
	}
}
func TestGmailConfigMustBePrivateAndCannotReplaceGoogleEndpoints(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "cfg")
	raw := `{"clientId":"fake.apps.googleusercontent.com","clientSecret":"synthetic-secret","redirectUri":"https://family.example.test/oauth/gmail/callback","encryptionKey":"` + base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{7}, 32)) + `"}`
	if e := os.WriteFile(p, []byte(raw), 0644); e != nil {
		t.Fatal(e)
	}
	if _, e := LoadGmailConfig(p); e == nil {
		t.Fatal("public config accepted")
	}
	if e := os.Chmod(p, 0600); e != nil {
		t.Fatal(e)
	}
	for _, bad := range []string{strings.Replace(raw, "https:", "http:", 1), strings.Replace(raw, "callback", "callback?target=x", 1), strings.Replace(raw, `"clientId":`, `"tokenEndpoint":"https://untrusted.invalid","clientId":`, 1)} {
		if e := os.WriteFile(p, []byte(bad), 0600); e != nil {
			t.Fatal(e)
		}
		if _, e := LoadGmailConfig(p); e == nil {
			t.Fatal("unsafe config")
		}
	}
}

func TestGmailBrowserProofLocksAfterThreeWrongCodesAndConcurrentConfirmExchangesOnce(t *testing.T) {
	f := &fakeGoogle{email: "member@example.test"}
	env := gmailEnv(t, t.TempDir(), f)
	tok := registerMember(t, env, "alice", "password")
	bob := registerMember(t, env, "bob", "password")
	id, state := gmailStart(t, env, tok, f)
	pin := gmailCallback(t, env, state, "one-use-code", 200)
	if raw := apiRequest(t, env, "GET", "/api/gmail/status", tok, "", 200); strings.Contains(raw, pin) || strings.Contains(raw, "one-use-code") {
		t.Fatal("status carried proof")
	}
	other := "00000000"
	if other == pin {
		other = "00000001"
	}
	apiRequest(t, env, "POST", "/api/gmail/confirm", bob, gmailConfirmBody(id, other), 409)
	for i, want := range []int{400, 400, 409} {
		raw := apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, other), want)
		if i < 2 && !strings.Contains(raw, "invalid_browser_code") {
			t.Fatal(raw)
		}
	}
	apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, pin), 409)
	if f.tokens.Load() != 0 {
		t.Fatal("bad proof exchanged a code")
	}
	id, state = gmailStart(t, env, tok, f)
	pin = gmailCallback(t, env, state, "one-use-code", 200)
	start := make(chan struct{})
	done := make(chan int, 2)
	for range 2 {
		go func() {
			<-start
			status, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, pin))
			done <- status
		}()
	}
	close(start)
	a, b := taskSignal(t, done), taskSignal(t, done)
	if a+b != 609 || f.tokens.Load() != 1 {
		t.Fatal(a, b, f.tokens.Load())
	}
}

func TestGmailDetailStaysInInboxWithoutFetchingOtherBodyAndLimitsData(t *testing.T) {
	f := &fakeGoogle{email: "member@example.test"}
	env := gmailEnv(t, t.TempDir(), f)
	tok := registerMember(t, env, "alice", "password")
	connectFakeGmail(t, env, tok, f)
	f.archived.Store(true)
	apiRequest(t, env, "GET", "/api/gmail/messages/abc123", tok, "", 404)
	if f.outsideFull.Load() != 0 {
		t.Fatal("requested full body outside Inbox")
	}
	f.archived.Store(false)
	f.oversized.Store(true)
	apiRequest(t, env, "GET", "/api/gmail/messages/abc123", tok, "", 413)
	f.oversized.Store(false)
	f.htmlOnly.Store(true)
	raw := apiRequest(t, env, "GET", "/api/gmail/messages/abc123", tok, "", 200)
	if !strings.Contains(raw, `"text":""`) || strings.Contains(raw, "script") || strings.Contains(raw, "PHNj") {
		t.Fatal(raw)
	}
}
func TestGmailCiphertextCannotMoveBetweenAccountsAndScopeCannotExpand(t *testing.T) {
	dir := t.TempDir()
	f := &fakeGoogle{email: "member@example.test"}
	env := gmailEnv(t, dir, f)
	a := registerMember(t, env, "alice", "password")
	b := registerMember(t, env, "bob", "password")
	f.extraScope.Store(true)
	id, state := gmailStart(t, env, a, f)
	pin := gmailCallback(t, env, state, "one-use-code", 200)
	apiRequest(t, env, "POST", "/api/gmail/confirm", a, gmailConfirmBody(id, pin), 502)
	if f.profiles.Load() != 0 || f.revoke.Load() != 1 {
		t.Fatal("wider grant used")
	}
	f.extraScope.Store(false)
	connectFakeGmail(t, env, a, f)
	path := filepath.Join(dir, "household")
	raw, e := os.ReadFile(filepath.Join(path, "alice", "gmail.enc"))
	if e != nil {
		t.Fatal(e)
	}
	if e = os.Mkdir(filepath.Join(path, "bob"), 0700); e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(path, "bob", "gmail.enc"), raw, 0600); e != nil {
		t.Fatal(e)
	}
	apiRequest(t, env, "GET", "/api/gmail/inbox", b, "", 503)
	if raw := apiRequest(t, env, "POST", "/api/gmail/disconnect", b, "", 200); !strings.Contains(raw, "unknown") {
		t.Fatal(raw)
	}
	apiRequest(t, env, "GET", "/api/gmail/inbox", a, "", 200)
	if f.revoke.Load() != 1 {
		t.Fatal("other member revoked an unbound grant")
	}
}

func TestGmailTimeoutAndMemberRequestBudget(t *testing.T) {
	f := &fakeGoogle{email: "member@example.test", block: make(chan struct{}, 1)}
	env := gmailEnv(t, t.TempDir(), f)
	tok := registerMember(t, env, "alice", "password")
	connectFakeGmail(t, env, tok, f)
	env.household.gmail.client.Timeout = 80 * time.Millisecond
	apiRequest(t, env, "GET", "/api/gmail/inbox", tok, "", 502)
	// Start, confirm, and the timed-out operation used three of this member's 30 slots.
	for i := 0; i < 27; i++ {
		apiRequest(t, env, "GET", "/api/gmail/messages/missing", tok, "", 404)
	}
	apiRequest(t, env, "GET", "/api/gmail/messages/missing", tok, "", 429)
}

func TestGmailCallbackOriginDenialRestartAndAbandonedConsent(t *testing.T) {
	dir := t.TempDir()
	f := &fakeGoogle{email: "member@example.test"}
	env := gmailEnv(t, dir, f)
	tok := registerMember(t, env, "alice", "password")
	id, state := gmailStart(t, env, tok, f)
	call := func(host, query string, want int) {
		req, _ := http.NewRequest("GET", env.server.URL+gmailCallbackPath+"?"+query, nil)
		req.Host = host
		resp, e := env.server.Client().Do(req)
		if e != nil {
			t.Fatal(e)
		}
		defer resp.Body.Close()
		if resp.StatusCode != want || resp.Header.Get("Location") != "" || resp.Header.Get("Cache-Control") != "no-store" {
			t.Fatal(resp.StatusCode, resp.Header)
		}
	}
	call("wrong.example.test", "state="+state+"&code=one-use-code", 400)
	call("family.example.test", "state="+state+"&error=access_denied", 200)
	apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, "00000000"), 409)
	id, state = gmailStart(t, env, tok, f)
	pin := gmailCallback(t, env, state, "one-use-code", 200)
	env.cleanup()
	env = gmailEnv(t, dir, f)
	apiRequest(t, env, "POST", "/api/gmail/confirm", tok, gmailConfirmBody(id, pin), 409)
	gmailCallback(t, env, state, "one-use-code", 400)
	_, state = gmailStart(t, env, tok, f)
	gmailCallback(t, env, state, "one-use-code", 200)
	if raw := apiRequest(t, env, "POST", "/api/gmail/disconnect", tok, "", 200); !strings.Contains(raw, `"remoteRevocation":"unknown"`) {
		t.Fatal("remote consent may exist without an exchanged credential", raw)
	}
	if f.tokens.Load() != 0 || f.revoke.Load() != 0 {
		t.Fatal("abandoned consent exchanged a token")
	}
}
