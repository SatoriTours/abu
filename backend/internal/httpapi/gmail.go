package httpapi

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

type gmailAttempt struct {
	ID, State, Verifier, Email, Session, Code string
	Proof                                     [32]byte
	Failures                                  int
	Expires                                   time.Time
}
type gmailMember struct {
	attempt  *gmailAttempt
	op       *gmailOp
	access   string
	expiry   time.Time
	window   time.Time
	count    int
	revoking chan struct{}
	broken   bool
}
type gmailService struct {
	mu      sync.Mutex
	h       *Household
	cfg     *GmailConfig
	client  *http.Client
	members map[string]*gmailMember
	states  map[string]string
	closed  bool
}
type gmailOp struct {
	g                    *gmailService
	name, bearer, access string
	cred                 gmailCredential
	expiry               time.Time
	ctx                  context.Context
	cancel               context.CancelFunc
	forcedRefresh        bool
	confirming           bool
	refreshes            int
	done                 chan struct{}
	invalidated          bool
}
type gmailStatus struct {
	State     string `json:"state"`
	Email     string `json:"email,omitempty"`
	AttemptID string `json:"attemptId,omitempty"`
}

func newGmail(h *Household, c *GmailConfig) *gmailService {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.MaxResponseHeaderBytes = 64 << 10
	var rt http.RoundTripper = transport
	if c != nil && c.transport != nil {
		rt = c.transport
	}
	return &gmailService{h: h, cfg: c, client: &http.Client{Transport: rt, Timeout: 6 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}, members: map[string]*gmailMember{}, states: map[string]string{}}
}
func (g *gmailService) dropAttempt(s *gmailMember) {
	if s.attempt != nil {
		delete(g.states, s.attempt.State)
		s.attempt = nil
	}
}
func (g *gmailService) member(name string) *gmailMember {
	s := g.members[name]
	if s == nil {
		s = &gmailMember{}
		g.members[name] = s
	}
	if s.attempt != nil && (!g.h.now().Before(s.attempt.Expires) || !g.h.accounts.HasSessionReference(name, s.attempt.Session)) {
		g.dropAttempt(s)
	}
	return s
}
func (g *gmailService) limit(s *gmailMember) bool {
	now := g.h.now()
	if !now.Before(s.window) {
		s.count = 0
		s.window = now.Add(time.Minute)
	}
	if s.count >= 30 {
		return false
	}
	s.count++
	return true
}
func (g *gmailService) kill(s *gmailMember, disconnect bool) []chan struct{} {
	g.dropAttempt(s)
	var done []chan struct{}
	if s.op != nil {
		s.op.invalidated = s.op.invalidated || disconnect
		s.op.cancel()
		done = append(done, s.op.done)
	}
	if s.revoking != nil {
		done = append(done, s.revoking)
	}
	s.access = ""
	s.expiry = time.Time{}
	return done
}
func waitGmail(ctx context.Context, done []chan struct{}) error {
	for _, ch := range done {
		select {
		case <-ch:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return nil
}
func (g *gmailService) shutdown(ctx context.Context) error {
	g.mu.Lock()
	g.closed = true
	var done []chan struct{}
	for _, s := range g.members {
		done = append(done, g.kill(s, false)...)
	}
	g.mu.Unlock()
	err := waitGmail(ctx, done)
	g.client.CloseIdleConnections()
	return err
}
func (g *gmailService) cancelMember(name string) []chan struct{} {
	g.mu.Lock()
	defer g.mu.Unlock()
	if s := g.members[name]; s != nil {
		return g.kill(s, true)
	}
	return nil
}
func (g *gmailService) retire(name string) {
	if g.cfg == nil {
		return
	}
	g.mu.Lock()
	delete(g.members, name)
	c, _ := g.load(name)
	g.mu.Unlock()
	// Account deletion owns the subsequent directory unlink. Remote success is not promised.
	if c.Refresh != "" {
		g.revoke(c.Refresh)
	}
}
func gmailErr(w http.ResponseWriter, e *gmailFailure) {
	if e.status == 429 {
		w.Header().Set("Retry-After", "60")
	}
	apiError(w, e.status, e.code)
}
func gmailBody(w http.ResponseWriter, r *http.Request, keys ...string) (map[string]string, bool) {
	raw, e := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	var over *http.MaxBytesError
	if errors.As(e, &over) {
		apiError(w, 413, "body_too_large")
		return nil, false
	}
	var val map[string]string
	if e != nil || !validRoleJSON(raw) || exactTodoObject(raw, keys...) == nil || json.Unmarshal(raw, &val) != nil {
		apiError(w, 400, "invalid_request")
		return nil, false
	}
	return val, true
}
func (g *gmailService) begin(r *http.Request, name string, s *gmailMember, c gmailCredential) *gmailOp {
	ctx, cancel := context.WithTimeout(r.Context(), 18*time.Second)
	o := &gmailOp{done: make(chan struct{}), g: g, name: name, bearer: bearerToken(r), cred: c, access: s.access, expiry: s.expiry, ctx: ctx, cancel: cancel}
	s.op = o
	return o
}
func (o *gmailOp) alive() *gmailFailure {
	s := o.g.members[o.name]
	if name, ok := o.g.h.accounts.Authenticate(o.bearer); !ok || name != o.name {
		return gf(401, "unauthorized")
	}
	if errors.Is(o.ctx.Err(), context.DeadlineExceeded) {
		return gf(504, "gmail_unavailable")
	}
	if o.g.closed || s == nil || s.op != o || o.ctx.Err() != nil {
		return gf(409, "gmail_request_ended")
	}
	return nil
}
func (o *gmailOp) accessToken() *gmailFailure {
	o.g.mu.Lock()
	ended := o.alive()
	o.g.mu.Unlock()
	if ended != nil {
		return ended
	}
	if o.access != "" && (o.expiry.After(o.g.h.now().Add(15*time.Second)) || o.refreshes > 0 && o.expiry.After(o.g.h.now())) {
		return nil
	}
	if o.refreshes >= 2 {
		return upstreamFailure()
	}
	o.refreshes++
	t, f := o.g.token(o.ctx, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {o.cred.Refresh}}, false)
	if f != nil {
		return f
	}
	o.g.mu.Lock()
	if f = o.alive(); f != nil {
		revoke := o.invalidated && t.Refresh != "" && t.Refresh != o.cred.Refresh
		o.g.mu.Unlock()
		if revoke {
			o.g.revoke(t.Refresh)
		}
		return f
	}
	defer o.g.mu.Unlock()
	if t.Refresh != "" && t.Refresh != o.cred.Refresh {
		o.cred.Refresh = t.Refresh
		if o.g.save(o.name, o.cred) != nil {
			return gf(503, "storage_unavailable")
		}
	}
	s := o.g.members[o.name]
	o.access = t.Access
	o.expiry = o.g.h.now().Add(time.Duration(t.Expires) * time.Second)
	s.access = o.access
	s.expiry = o.expiry
	return nil
}

func (g *gmailService) serve(w http.ResponseWriter, r *http.Request, name string) {
	w.Header().Set("X-Content-Type-Options", "nosniff")
	route := strings.TrimPrefix(r.URL.Path, "/api/gmail/")
	read := route == "status" || route == "inbox" || strings.HasPrefix(route, "messages/")
	if !read && route != "start" && route != "confirm" && route != "cancel" && route != "disconnect" {
		apiError(w, 404, "not_found")
		return
	}
	if read && r.Method != "GET" || !read && r.Method != "POST" {
		apiError(w, 405, "method_not_allowed")
		return
	}
	q, ok := planQuery(r, "pageToken")
	if !ok || route != "inbox" && len(q) != 0 || len(q.Get("pageToken")) > 4096 {
		apiError(w, 400, "invalid_request")
		return
	}
	if g.cfg == nil {
		if route == "status" {
			writeJSON(w, 200, gmailStatus{State: "unconfigured"})
		} else {
			apiError(w, 503, "gmail_unconfigured")
		}
		return
	}
	var in map[string]string
	switch route {
	case "start":
		in, ok = gmailBody(w, r, "email")
	case "confirm":
		in, ok = gmailBody(w, r, "attemptId", "email", "browserCode")
	case "cancel":
		in, ok = gmailBody(w, r, "attemptId")
	case "disconnect":
		var b [1]byte
		n, e := r.Body.Read(b[:])
		if n != 0 || e != io.EOF {
			apiError(w, 400, "invalid_request")
			return
		}
	}
	if !ok {
		return
	}
	if (route == "start" || route == "confirm") && !gmailEmail(in["email"]) {
		apiError(w, 400, "invalid_email")
		return
	}
	g.mu.Lock()
	session, valid := g.h.accounts.SessionReference(bearerToken(r), name)
	if !valid || g.closed {
		g.mu.Unlock()
		apiError(w, 401, "unauthorized")
		return
	}
	s := g.member(name)
	cred, err := g.load(name)
	if route == "disconnect" {
		if s.revoking != nil {
			g.mu.Unlock()
			apiError(w, 409, "gmail_busy")
			return
		}
		pendingConsent := s.attempt != nil || s.op != nil && s.op.confirming
		g.kill(s, true)
		if e := g.unlink(name); e != nil {
			s.broken = true
			g.mu.Unlock()
			apiError(w, 503, "storage_unavailable")
			return
		}
		s.broken = false
		s.revoking = make(chan struct{})
		g.mu.Unlock()
		result := "not_applicable"
		if err != nil || cred.Email != "" || pendingConsent {
			result = "unknown"
			if cred.Refresh != "" && g.revoke(cred.Refresh) && !pendingConsent {
				result = "confirmed"
			}
		}
		g.mu.Lock()
		close(s.revoking)
		s.revoking = nil
		g.mu.Unlock()
		writeJSON(w, 200, map[string]string{"remoteRevocation": result})
		return
	}
	if s.broken || err != nil {
		g.mu.Unlock()
		apiError(w, 503, "storage_unavailable")
		return
	}
	a := s.attempt
	if route == "status" {
		status := gmailStatus{State: "disconnected"}
		if cred.Email != "" {
			status.State = "connected"
			status.Email = cred.Email
			if cred.Reconnect {
				status.State = "reconnect_required"
			}
		}
		if a != nil && a.Session == session {
			status = gmailStatus{"authorizing", a.Email, a.ID}
			if a.Code != "" {
				status.State = "awaiting_confirmation"
			}
		}
		g.mu.Unlock()
		writeJSON(w, 200, status)
		return
	}
	if route == "cancel" {
		if a == nil || a.Session != session || a.ID != in["attemptId"] {
			g.mu.Unlock()
			apiError(w, 409, "attempt_invalid")
			return
		}
		g.dropAttempt(s)
		g.mu.Unlock()
		w.WriteHeader(204)
		return
	}
	if s.op != nil || s.revoking != nil {
		g.mu.Unlock()
		apiError(w, 409, "gmail_busy")
		return
	}
	if !g.limit(s) {
		g.mu.Unlock()
		gmailErr(w, gf(429, "gmail_rate_limited"))
		return
	}
	if route == "start" {
		if a != nil || cred.Email != "" && (!cred.Reconnect || !strings.EqualFold(cred.Email, in["email"])) {
			g.mu.Unlock()
			apiError(w, 409, "gmail_busy")
			return
		}
		a = &gmailAttempt{ID: gmailRandom(), State: gmailRandom(), Verifier: gmailRandom(), Email: strings.ToLower(in["email"]), Session: session, Expires: g.h.now().Add(10 * time.Minute)}
		s.attempt = a
		g.states[a.State] = name
		d := sha256.Sum256([]byte(a.Verifier))
		u := googleAuthorize + "?" + url.Values{"client_id": {g.cfg.clientID}, "redirect_uri": {g.cfg.redirect}, "response_type": {"code"}, "scope": {gmailScope}, "access_type": {"offline"}, "prompt": {"consent select_account"}, "state": {a.State}, "code_challenge": {base64.RawURLEncoding.EncodeToString(d[:])}, "code_challenge_method": {"S256"}}.Encode()
		id := a.ID
		g.mu.Unlock()
		writeJSON(w, 200, map[string]string{"attemptId": id, "authorizationUrl": u})
		return
	}
	if route == "confirm" {
		if a == nil || a.Code == "" || a.Session != session || a.ID != in["attemptId"] || !strings.EqualFold(a.Email, in["email"]) {
			g.mu.Unlock()
			apiError(w, 409, "attempt_invalid")
			return
		}
		d := browserProof(a.ID, in["browserCode"])
		if subtle.ConstantTimeCompare(d[:], a.Proof[:]) != 1 {
			a.Failures++
			if a.Failures >= 3 {
				g.dropAttempt(s)
				g.mu.Unlock()
				apiError(w, 409, "attempt_invalid")
			} else {
				g.mu.Unlock()
				apiError(w, 400, "invalid_browser_code")
			}
			return
		}
		g.dropAttempt(s)
	} else if cred.Email == "" || cred.Reconnect {
		g.mu.Unlock()
		if cred.Reconnect {
			apiError(w, 409, "reconnect_required")
		} else {
			apiError(w, 409, "gmail_not_connected")
		}
		return
	}
	o := g.begin(r, name, s, cred)
	o.confirming = route == "confirm"
	g.mu.Unlock()
	defer func() {
		o.cancel()
		g.mu.Lock()
		if s.op == o {
			s.op = nil
		}
		close(o.done)
		g.mu.Unlock()
	}()
	var result any
	var f *gmailFailure
	var fresh googleTokens
	switch {
	case route == "confirm":
		fresh, f = g.token(o.ctx, url.Values{"grant_type": {"authorization_code"}, "code": {a.Code}, "code_verifier": {a.Verifier}, "redirect_uri": {g.cfg.redirect}}, true)
		if f == nil {
			var profile struct{ EmailAddress string }
			status, raw, fail := g.google(o.ctx, "GET", gmailMe+"profile?fields=emailAddress", fresh.Access, nil, 8192)
			if fail != nil {
				f = fail
			} else if status != 200 || json.Unmarshal(raw, &profile) != nil || !gmailEmail(profile.EmailAddress) {
				f = upstreamFailure()
			} else if !strings.EqualFold(a.Email, profile.EmailAddress) {
				f = gf(409, "mailbox_mismatch")
			}
		}
	case route == "inbox":
		result, f = o.inbox(q.Get("pageToken"))
	default:
		id := strings.TrimPrefix(route, "messages/")
		if !taskIDPattern.MatchString(id) {
			f = gf(400, "invalid_request")
		} else {
			result, f = o.message(id, true)
		}
	}
	// Commit only while the initiating session and operation are still current. Disconnect
	// cancels an in-flight fetch even if a peer sends its response after cancellation.
	g.mu.Lock()
	if ended := o.alive(); ended != nil {
		f = ended
	} else if route == "confirm" && f == nil {
		cred = gmailCredential{Email: a.Email, Refresh: fresh.Refresh, ID: gmailRandom()}
		if err := g.save(name, cred); err != nil {
			s.broken = true
			f = gf(503, "storage_unavailable")
		} else {
			s.access = fresh.Access
			s.expiry = g.h.now().Add(time.Duration(fresh.Expires) * time.Second)
			result = gmailStatus{State: "connected", Email: a.Email}
		}
	} else if route != "confirm" && f != nil && f.code == "reconnect_required" {
		c := o.cred
		// Keep the encrypted revoked/expired credential only for a subsequent explicit revoke.
		c.Reconnect = true
		s.access = ""
		if err := g.save(name, c); err != nil {
			s.broken = true
			f = gf(503, "storage_unavailable")
		}
	}
	if f == nil {
		// Commit headers under the same gate; already-delivered bytes cannot be remotely erased.
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(200)
	}
	g.mu.Unlock()
	if f != nil {
		if route == "confirm" {
			token := fresh.Refresh
			if token == "" {
				token = fresh.Access
			}
			if token != "" {
				g.revoke(token)
			}
		}
		gmailErr(w, f)
		return
	}
	_ = json.NewEncoder(w).Encode(result)
}

// GmailCallback never exchanges a code and never redirects. Browser possession alone
// cannot bind a mailbox. The native app must confirm from the original live login.
func (h *Household) GmailCallback(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("Pragma", "no-cache")
	w.Header().Set("X-Robots-Tag", "noindex, nofollow")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	g := h.gmail
	fail := func() { http.Error(w, "授权未完成，请返回 Abu 重新连接。", 400) }
	if g.cfg == nil || r.Method != "GET" || r.URL.Path != gmailCallbackPath || !strings.EqualFold(r.Host, g.cfg.host) || len(r.URL.RawQuery) > 8192 {
		fail()
		return
	}
	q, ok := planQuery(r, "state", "code", "error", "error_description", "scope", "authuser", "prompt", "hd", "iss")
	if !ok || len(q.Get("state")) != 43 || q.Has("code") == q.Has("error") || q.Has("code") && !gmailOpaque(q.Get("code"), 2048) || q.Has("iss") && q.Get("iss") != "https://accounts.google.com" {
		fail()
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	state := q.Get("state")
	name, found := g.states[state]
	if !found || g.closed {
		fail()
		return
	}
	s := g.member(name)
	a := s.attempt
	if a == nil || a.State != state || !g.h.accounts.HasSessionReference(name, a.Session) {
		g.dropAttempt(s)
		fail()
		return
	}
	delete(g.states, state)
	a.State = ""
	if q.Has("error") {
		g.dropAttempt(s)
		io.WriteString(w, "授权已取消。请返回 Abu。")
		return
	}
	n, err := rand.Int(rand.Reader, big.NewInt(100000000))
	if err != nil {
		g.dropAttempt(s)
		fail()
		return
	}
	pin := fmt.Sprintf("%08d", n)
	a.Code = q.Get("code")
	a.Proof = browserProof(a.ID, pin)
	fmt.Fprintf(w, "本次浏览器确认码：%s\n只在你自己登录且刚发起连接的 Abu 中输入。不要转发授权链接或确认码。", pin)
}
func browserProof(attempt, pin string) [32]byte {
	return sha256.Sum256([]byte("abu:gmail:hand-off:" + attempt + ":" + pin))
}
