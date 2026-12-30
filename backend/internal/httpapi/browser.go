package httpapi

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

var (
	browserHandoverTimeout = 12 * time.Second
	browserIdleTimeout     = 15 * time.Minute
	// browserHandoverTTL bounds how long a waiting page holds an identity before it is
	// conservatively interrupted and the queue may advance.
	browserHandoverTTL = 10 * time.Minute
)

const (
	browserBodyLimit       = 32 * 1024
	browserScreenLimit     = 4 << 20
	browserActionTimeout   = 30 * time.Second
	browserQueueLimit      = 16
	browserIdentityNameMax = 48
)

// Browser owns one account space's isolated browser identities. A session is bound to the
// account through the space, to one identity, one holder and one generation; every mobile
// request carries the generation it believes in, so a stale screen or action is refused.
type Browser struct {
	meterOwner  string
	publicHTTP  http.RoundTripper // test transport; production builds the pinned transport per read
	lookups     map[*webPermit]context.CancelFunc
	cfg         *BrowserConfig
	root        string
	profileRoot string
	store       *browserStore
	bots        *Bots
	provider    model.Completer
	runner      browserCommandRunner
	factory     browserRuntimeFactory
	ephemeral   bool
	tempRoot    string
	handler     http.Handler
	closeCh     chan struct{}
	// disabledReason is set once at construction. An unavailable browser never blocks chat.
	disabledReason string

	mu       sync.Mutex
	gateMu   sync.Mutex
	gates    map[string]*sync.Mutex
	sessions map[string]*browserSession
	workers  map[string]*browserWorker
	// googleTargets is task-private, in-memory only. It is deliberately never serialized.
	googleTargets map[string]string
	readCancels   map[string]context.CancelFunc
	readWG        sync.WaitGroup
	taskGates     [64]sync.Mutex
	deliveries    map[string]*browserDelivery
	proxy         *browserProxy
	sessionExists func(botID, sessionID string) bool
	resultSink    taskResultSink
	closed        bool
	now           func() time.Time
	generationSeq int64
	handoverTTL   time.Duration
	sandboxRoot   string
	proxySocket   string
}

type browserSession struct {
	identityID    string
	runtime       browserRuntime
	opMu          sync.Mutex
	generation    int64
	holder        string
	token         string
	url           string
	open          bool
	taskID        string
	taskCancel    context.CancelFunc
	taskDone      chan struct{}
	reservedTask  string
	reservedUntil time.Time
	handoverTimer *time.Timer
	idleTimer     *time.Timer
	pageTab       string
	pageTask      string
	pageError     string
	closing       bool
	done          chan struct{}
	lastUsed      time.Time
	temporary     bool
}

type browserDelivery struct {
	identityID string
	botID      string
	done       chan struct{}
}

type browserWorker struct {
	wake chan struct{}
	done chan struct{}
}

type browserSessionView struct {
	IdentityID string `json:"identityId"`
	Open       bool   `json:"open"`
	Generation int64  `json:"generation"`
	Holder     string `json:"holder"`
	URL        string `json:"url"`
	ActiveTask string `json:"activeTask,omitempty"`
	Queued     int    `json:"queued"`
	Temporary  bool   `json:"temporary"`
	PageError  string `json:"pageError,omitempty"`
	// Token is present only in the response that took control. It proves a single operator
	// and is never listed by the status endpoint.
	Token string `json:"token,omitempty"`
}

type browserIdentityView struct {
	ID         string              `json:"id"`
	Name       string              `json:"name"`
	CreatedAt  time.Time           `json:"createdAt"`
	Grants     []string            `json:"grants"`
	OwnerBotID string              `json:"ownerBotId,omitempty"`
	Revision   int64               `json:"revision"`
	Session    *browserSessionView `json:"session,omitempty"`
}

type browserStatusView struct {
	Enabled         bool                  `json:"enabled"`
	Reason          string                `json:"reason,omitempty"`
	MaxSteps        int                   `json:"maxSteps,omitempty"`
	TimeoutSeconds  int                   `json:"timeoutSeconds,omitempty"`
	ModelConfigured bool                  `json:"modelConfigured"`
	Identities      []browserIdentityView `json:"identities"`
}

// newBrowser builds the feature. Every construction problem becomes a disabled feature with a
// stable reason, never a space startup failure.
func newBrowser(spaceDir, token string, bots *Bots, provider model.Completer, cfg *BrowserConfig, ephemeral bool) *Browser {
	b := &Browser{
		cfg: cfg, bots: bots, provider: provider, runner: execBrowserRunner{},
		ephemeral: ephemeral, closeCh: make(chan struct{}),
		sessions: map[string]*browserSession{}, gates: map[string]*sync.Mutex{}, workers: map[string]*browserWorker{},
		googleTargets: map[string]string{}, readCancels: map[string]context.CancelFunc{}, deliveries: map[string]*browserDelivery{},
		now:           time.Now,
		generationSeq: time.Now().UnixNano(),
		handoverTTL:   browserHandoverTTL,
	}
	if cfg == nil || !cfg.Enabled {
		b.disabledReason = "browser_not_configured"
		if cfg != nil && cfg.Reason != "" {
			b.disabledReason = cfg.Reason
		}
		b.handler = spaceGuard(token, b.disabledHandler())
		return b
	}
	if len(cfg.rules) == 0 {
		rules, err := parseDomainRules(cfg.AllowedDomains)
		if err != nil {
			b.cfg = &BrowserConfig{Enabled: false, Reason: "browser_domains_invalid"}
			b.disabledReason = "browser_domains_invalid"
			b.handler = spaceGuard(token, b.disabledHandler())
			return b
		}
		cfg.rules = rules
	}
	if cfg.MaxSteps < 1 {
		cfg.MaxSteps = browserMaxSteps
	}
	if cfg.MaxOutput < 1 {
		cfg.MaxOutput = browserMaxOutput
	}
	if cfg.Timeout <= 0 {
		cfg.Timeout = 90 * time.Second
	}
	root := filepath.Join(spaceDir, "browser")
	if ephemeral {
		temp, err := os.MkdirTemp("", "abu-browser-*")
		if err != nil {
			b.disabledReason = "browser_directory_unsafe"
			b.handler = spaceGuard(token, b.disabledHandler())
			return b
		}
		root, b.tempRoot = temp, temp
	}
	b.root = root
	if cfg.sandbox != nil {
		sandboxRoot, err := os.MkdirTemp("", "abu-bs-")
		if err != nil {
			b.disabledReason = "browser_sandbox_unavailable"
			b.handler = spaceGuard(token, b.disabledHandler())
			return b
		}
		b.sandboxRoot = sandboxRoot
	}
	profileRoot, err := browserProfileRoot()
	if err != nil {
		b.disabledReason = "browser_directory_unsafe"
		b.handler = spaceGuard(token, b.disabledHandler())
		return b
	}
	b.profileRoot = profileRoot
	store, err := openBrowserStore(browserStorePath(root, ephemeral))
	if err != nil {
		log.Print("browser disabled: browser storage could not be loaded")
		b.disabledReason = "browser_storage_unavailable"
		b.handler = spaceGuard(token, b.disabledHandler())
		return b
	}
	b.store = store
	if err := ensureOwnerDir(root); err != nil {
		b.disabledReason = "browser_directory_unsafe"
		b.handler = spaceGuard(token, b.disabledHandler())
		return b
	}
	if _, err := ensureBrowserPolicy(root); err != nil {
		b.disabledReason = "browser_directory_unsafe"
		b.handler = spaceGuard(token, b.disabledHandler())
		return b
	}
	if _, err := ensureBrowserInitScript(root); err != nil {
		b.disabledReason = "browser_directory_unsafe"
		b.handler = spaceGuard(token, b.disabledHandler())
		return b
	}
	b.factory = func(identityID, sessionName, profileDir, homeDir, tmpDir, keyHex, proxyURL, policyPath string) (browserRuntime, error) {
		if cfg.sandbox != nil {
			runner, err := newSandboxRunner(cfg.sandbox, sessionName, cfg.Binary, b.proxySocket, b.sandboxRoot)
			if err != nil {
				return nil, err
			}
			runtime := newCLIBrowserRuntimeWithRunner(cfg.Binary, sessionName, profileDir, homeDir, tmpDir, keyHex, proxyURL, policyPath, cfg.Chromium, runner, runner.Close)
			if cli, ok := runtime.(*cliBrowserRuntime); ok {
				cli.extraArgs = append([]string(nil), cfg.extraArgs...)
			}
			return runtime, nil
		}
		runtime := newCLIBrowserRuntime(cfg.Binary, sessionName, profileDir, homeDir, tmpDir, keyHex, proxyURL, policyPath, cfg.Chromium, b.runner)
		if cli, ok := runtime.(*cliBrowserRuntime); ok {
			cli.extraArgs = append([]string(nil), cfg.extraArgs...)
		}
		return runtime, nil
	}
	if !ephemeral {
		if err := store.interruptUnfinishedTasks(); err != nil {
			log.Print("browser disabled: browser task recovery failed")
			b.disabledReason = "browser_storage_unavailable"
			b.handler = spaceGuard(token, b.disabledHandler())
			return b
		}
	}
	b.handler = spaceGuard(token, b.routes())
	if bots != nil {
		bots.RegisterDeleteHook(b)
	}
	return b
}

func browserStorePath(root string, ephemeral bool) string {
	if ephemeral {
		return ""
	}
	return filepath.Join(root, "browser.json")
}

// SetRuntimeFactoryForTest replaces the CLI runtime. Production callers never use it.
func (b *Browser) setRuntimeFactoryForTest(factory browserRuntimeFactory) {
	b.factory = factory
}

func (b *Browser) setRunnerForTest(runner browserCommandRunner) {
	b.runner = runner
}

func (b *Browser) Handler() http.Handler { return b.handler }

// SetSessionLookup binds plan-style browser tasks to an existing conversation of the same space.
func (b *Browser) SetSessionLookup(exists func(botID, sessionID string) bool) {
	b.mu.Lock()
	b.sessionExists = exists
	b.mu.Unlock()
}

// SetResultSink delivers a finished browser task into the conversation that requested it.
func (b *Browser) SetResultSink(sink taskResultSink) {
	b.mu.Lock()
	b.resultSink = sink
	b.mu.Unlock()
}

func (b *Browser) disabledReasonCode() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.disabledReason
}

func (b *Browser) disabledHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{
			"error": "browser_disabled", "reason": b.disabledReason,
		})
	})
}

func (b *Browser) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/browser", b.status)
	mux.HandleFunc("POST /api/browser/identities", b.createIdentity)
	mux.HandleFunc("POST /api/browser/identities/ensure", b.ensureBotIdentity)
	mux.HandleFunc("POST /api/browser/identities/{id}/grants", b.setGrant)
	mux.HandleFunc("POST /api/browser/identities/{id}/sessions", b.openSession)
	mux.HandleFunc("POST /api/browser/identities/{id}/tasks", b.createBrowserTask)
	mux.HandleFunc("GET /api/browser/identities/{id}/tasks", b.listBrowserTasks)
	mux.HandleFunc("POST /api/browser/identities/{id}/claim", b.claimSession)
	mux.HandleFunc("POST /api/browser/identities/{id}/release", b.releaseSession)
	mux.HandleFunc("POST /api/browser/identities/{id}/close", b.closeSession)
	mux.HandleFunc("POST /api/browser/identities/{id}/input", b.handleInput)
	mux.HandleFunc("GET /api/browser/identities/{id}/screen", b.screen)
	mux.HandleFunc("POST /api/browser/identities/{id}/clear-login", b.clearLogin)
	mux.HandleFunc("GET /api/browser/tasks/{id}", b.getBrowserTask)
	mux.HandleFunc("POST /api/browser/tasks/{id}/cancel", b.cancelBrowserTask)
	mux.HandleFunc("POST /api/browser/tasks/{id}/resume", b.resumeBrowserTask)
	mux.HandleFunc("GET /api/browser/credentials", b.listCredentials)
	mux.HandleFunc("POST /api/browser/credentials", b.createCredential)
	mux.HandleFunc("DELETE /api/browser/credentials/{name}", b.deleteCredential)
	mux.HandleFunc("POST /api/browser/credentials/{name}/submit-login", b.submitCredentialLogin)
	return mux
}

func (b *Browser) status(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	b.mu.Lock()
	identities := b.store.identities()
	views := make([]browserIdentityView, 0, len(identities))
	for _, identity := range identities {
		view := browserIdentityView{ID: identity.ID, Name: identity.Name, CreatedAt: identity.CreatedAt, Grants: identity.Grants, OwnerBotID: identity.OwnerBotID, Revision: identity.Revision}
		view.Session = b.sessionViewLocked(identity.ID)
		views = append(views, view)
	}
	if b.ephemeral {
		view := browserIdentityView{ID: browserTemporaryIdentity, Name: "临时浏览器", Grants: []string{}}
		view.Session = b.sessionViewLocked(browserTemporaryIdentity)
		views = append(views, view)
	}
	response := browserStatusView{Enabled: true, MaxSteps: b.cfg.MaxSteps, TimeoutSeconds: int(b.cfg.Timeout.Seconds()), ModelConfigured: model.Snapshot(b.provider) != nil, Identities: views}
	b.mu.Unlock()
	writeJSON(w, http.StatusOK, response)
}

const browserTemporaryIdentity = "temp"

func (b *Browser) createIdentity(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	if b.ephemeral {
		apiError(w, http.StatusForbidden, "browser_temporary_identity")
		return
	}
	var input struct {
		ID   string `json:"id"`
		Name string `json:"name"`
	}
	if !readBrowserJSON(w, r, &input) || !validBrowserIdentityID(input.ID) || input.ID == browserTemporaryIdentity {
		apiError(w, http.StatusBadRequest, "invalid_browser_identity")
		return
	}
	name := strings.TrimSpace(input.Name)
	if name == "" || len(name) > browserIdentityNameMax || strings.ContainsAny(name, "\x00\r\n") {
		apiError(w, http.StatusBadRequest, "invalid_browser_identity")
		return
	}
	identity, err := b.store.createIdentity(input.ID, name, "", b.now())
	if errors.Is(err, errBrowserLimit) {
		apiError(w, http.StatusConflict, "browser_identity_limit")
		return
	}
	if err != nil {
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	writeJSON(w, http.StatusCreated, browserIdentityView{ID: identity.ID, Name: identity.Name, CreatedAt: identity.CreatedAt, Grants: identity.Grants, OwnerBotID: identity.OwnerBotID, Revision: identity.Revision})
}

func browserBotIdentityID(botID string) string {
	sum := sha256.Sum256([]byte("bot|" + botID))
	return "bot-" + hex.EncodeToString(sum[:12])
}

// ensureBotIdentity lazily creates the bot's dedicated browser identity. It never opens a
// browser, calls a model or creates a task.
func (b *Browser) ensureBotIdentity(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	var input struct {
		BotID string `json:"botId"`
	}
	if !readBrowserJSON(w, r, &input) || !taskIDPattern.MatchString(input.BotID) {
		apiError(w, http.StatusBadRequest, "invalid_bot_id")
		return
	}
	if b.ephemeral {
		identity, status, code := b.ensureIdentity(browserTemporaryIdentity)
		if code != "" {
			apiError(w, status, code)
			return
		}
		b.mu.Lock()
		view := browserIdentityView{ID: identity.ID, Name: identity.Name, CreatedAt: identity.CreatedAt, Grants: identity.Grants, OwnerBotID: identity.OwnerBotID, Revision: identity.Revision}
		view.Session = b.sessionViewLocked(identity.ID)
		b.mu.Unlock()
		writeJSON(w, http.StatusOK, view)
		return
	}
	bot, ok := b.bots.lookup(input.BotID)
	if !ok {
		apiError(w, http.StatusNotFound, "bot_not_found")
		return
	}
	name := strings.TrimSpace(bot.Name) + " 专属浏览器"
	if strings.TrimSpace(bot.Name) == "" {
		name = "Bot 专属浏览器"
	}
	if runes := []rune(name); len(runes) > browserIdentityNameMax {
		name = string(runes[:browserIdentityNameMax])
	}
	identity, err := b.store.ensureBotIdentity(browserBotIdentityID(input.BotID), name, input.BotID, b.now())
	if errors.Is(err, errBrowserLimit) {
		apiError(w, http.StatusConflict, "browser_identity_limit")
		return
	}
	if errors.Is(err, errBrowserNotFound) {
		apiError(w, http.StatusConflict, "browser_identity_conflict")
		return
	}
	if err != nil {
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	b.mu.Lock()
	view := browserIdentityView{
		ID: identity.ID, Name: identity.Name, CreatedAt: identity.CreatedAt, Grants: identity.Grants,
		OwnerBotID: identity.OwnerBotID, Revision: identity.Revision,
	}
	view.Session = b.sessionViewLocked(identity.ID)
	b.mu.Unlock()
	writeJSON(w, http.StatusOK, view)
}

func (b *Browser) setGrant(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	identityID := r.PathValue("id")
	var input struct {
		BotID            string `json:"botId"`
		Granted          bool   `json:"granted"`
		ConfirmShare     bool   `json:"confirmShare"`
		ExpectedRevision *int64 `json:"expectedRevision"`
	}
	if !readBrowserJSON(w, r, &input) || !taskIDPattern.MatchString(input.BotID) {
		apiError(w, http.StatusBadRequest, "invalid_bot_id")
		return
	}
	if _, ok := b.bots.lookup(input.BotID); !ok {
		apiError(w, http.StatusNotFound, "bot_not_found")
		return
	}
	gate := b.identityGate(identityID)
	gate.Lock()
	defer gate.Unlock()
	identity, err := b.store.setGrant(identityID, input.BotID, input.Granted, input.ConfirmShare, input.ExpectedRevision)
	switch {
	case errors.Is(err, errBrowserNotFound):
		apiError(w, http.StatusNotFound, "browser_identity_not_found")
		return
	case errors.Is(err, errBrowserLimit):
		apiError(w, http.StatusConflict, "browser_grant_limit")
		return
	case errors.Is(err, errBrowserShareConfirmation):
		apiError(w, http.StatusBadRequest, "share_confirmation_required")
		return
	case errors.Is(err, errBrowserRevisionRequired):
		apiError(w, http.StatusBadRequest, "identity_revision_required")
		return
	case errors.Is(err, errBrowserRevision):
		apiError(w, http.StatusConflict, "stale_identity")
		return
	case err != nil:
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	if !input.Granted {
		b.mu.Lock()
		for permit, cancel := range b.lookups {
			if permit.bot == input.BotID && identityID == browserBotIdentityID(permit.bot) {
				cancel()
			}
		}
		b.mu.Unlock()
		if cancelErr := b.cancelTasksForBot(identityID, input.BotID); cancelErr != nil {
			apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
			return
		}
	}
	writeJSON(w, http.StatusOK, browserIdentityView{ID: identity.ID, Name: identity.Name, CreatedAt: identity.CreatedAt, Grants: identity.Grants, OwnerBotID: identity.OwnerBotID, Revision: identity.Revision})
}

func (b *Browser) available() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return !b.closed && b.disabledReason == ""
}

func (b *Browser) disabledResponse(w http.ResponseWriter) {
	b.mu.Lock()
	reason := b.disabledReason
	b.mu.Unlock()
	writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "browser_disabled", "reason": reason})
}

func (b *Browser) sessionViewLocked(identityID string) *browserSessionView {
	s := b.sessions[identityID]
	if s == nil {
		return nil
	}
	view := &browserSessionView{
		IdentityID: s.identityID, Open: s.open, Generation: s.generation, Holder: s.holder,
		URL: s.url, ActiveTask: s.taskID, Queued: b.queuedLocked(identityID), Temporary: s.temporary, PageError: s.pageError,
	}
	return view
}

func (b *Browser) queuedLocked(identityID string) int {
	tasks := b.store.tasksFor(identityID)
	count := 0
	for _, task := range tasks {
		if task.Status == browserTaskQueued {
			count++
		}
	}
	return count
}

func (b *Browser) sessionName(identityID string) string {
	sum := sha256.Sum256([]byte(b.root + "|" + identityID))
	return "abu-" + hex.EncodeToString(sum[:8])
}

func (b *Browser) nextGenerationLocked() int64 {
	b.generationSeq++
	if b.generationSeq < 1 {
		b.generationSeq = 1
	}
	return b.generationSeq
}

func (b *Browser) stopIdleTimerLocked(s *browserSession) {
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
}

func (b *Browser) touchSessionLocked(identityID string, s *browserSession) {
	s.lastUsed = b.now()
	b.stopIdleTimerLocked(s)
	if b.closed {
		return
	}
	s.idleTimer = time.AfterFunc(browserIdleTimeout, func() {
		b.expireIdle(identityID, s)
	})
}

func (b *Browser) expireIdle(identityID string, s *browserSession) {
	gate := b.identityGate(identityID)
	gate.Lock()
	defer gate.Unlock()
	b.mu.Lock()
	if b.closed || b.sessions[identityID] != s || s.taskID != "" || b.now().Sub(s.lastUsed) < browserIdleTimeout {
		b.mu.Unlock()
		return
	}
	b.mu.Unlock()
	s.opMu.Lock()
	b.mu.Lock()
	if b.closed || b.sessions[identityID] != s || s.taskID != "" || b.now().Sub(s.lastUsed) < browserIdleTimeout {
		b.mu.Unlock()
		s.opMu.Unlock()
		return
	}
	b.stopHandoverTimerLocked(s)
	b.stopIdleTimerLocked(s)
	b.generationLocked(s)
	s.token = ""
	s.holder = "closing"
	s.closing = true
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	closeErr := s.runtime.Close(ctx)
	cancel()
	if closeErr != nil {
		b.quarantineSession(s, "idle_close_failed")
		s.opMu.Unlock()
		return
	}
	removeBrowserTemp(b.profileRoot, b.root, identityID)
	s.opMu.Unlock()
	b.mu.Lock()
	if b.sessions[identityID] == s {
		delete(b.sessions, identityID)
	}
	b.mu.Unlock()
	_ = b.finishSessionTasks(identityID, "", "idle_timeout")
	b.notifyWorker(identityID)
}

func (b *Browser) generationLocked(s *browserSession) {
	s.generation++
}

func (b *Browser) stopHandoverTimerLocked(s *browserSession) {
	if s.handoverTimer != nil {
		s.handoverTimer.Stop()
		s.handoverTimer = nil
	}
	s.reservedTask = ""
	s.reservedUntil = time.Time{}
}

func (b *Browser) proxyURL() (string, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.proxy != nil {
		return b.proxy.url(), nil
	}
	proxy, err := newBrowserProxyWith(b.cfg.rules, b.cfg.resolver, nil)
	if err != nil {
		return "", err
	}
	b.proxy = proxy
	b.proxy.allowPrivate = b.cfg.allowPrivate
	b.proxy.allowFakeIP = b.cfg.AllowFakeIP
	b.proxy.testPort = b.cfg.proxyTestPort
	return proxy.url(), nil
}

func (b *Browser) ensureIdentity(identityID string) (browserIdentity, int, string) {
	if b.ephemeral {
		if identityID == "" {
			identityID = browserTemporaryIdentity
		}
		if identityID != browserTemporaryIdentity {
			return browserIdentity{}, http.StatusNotFound, "browser_identity_not_found"
		}
		if identity, ok := b.store.identity(identityID); ok {
			return identity, 0, ""
		}
		identity, err := b.store.createIdentity(identityID, "临时浏览器", "", b.now())
		if err != nil {
			return browserIdentity{}, http.StatusServiceUnavailable, "storage_unavailable"
		}
		return identity, 0, ""
	}
	identity, ok := b.store.identity(identityID)
	if !ok {
		return browserIdentity{}, http.StatusNotFound, "browser_identity_not_found"
	}
	return identity, 0, ""
}

func (b *Browser) openSession(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	identity, status, code := b.ensureIdentity(r.PathValue("id"))
	if code != "" {
		apiError(w, status, code)
		return
	}
	var input struct {
		URL string `json:"url"`
	}
	if !readBrowserJSON(w, r, &input) {
		return
	}
	target := ""
	if strings.TrimSpace(input.URL) != "" {
		resolved, err := b.cfg.resolveBrowserURL(input.URL)
		if err != nil {
			apiError(w, http.StatusBadRequest, "browser_url_not_allowed")
			return
		}
		target = resolved
	}
	view, status, code := b.open(identity.ID, target, "manual")
	if code != "" {
		apiError(w, status, code)
		return
	}
	writeJSON(w, http.StatusCreated, view)
}

func (b *Browser) open(identityID, target, holder string) (browserSessionView, int, string) {
	gate := b.identityGate(identityID)
	gate.Lock()
	defer gate.Unlock()
	return b.openWithGate(identityID, target, holder)
}

func (b *Browser) openWithGate(identityID, target, holder string) (browserSessionView, int, string) {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "shutting_down"
	}
	if s := b.sessions[identityID]; s != nil {
		if s.pageError != "" || s.closing {
			b.mu.Unlock()
			return browserSessionView{}, http.StatusConflict, "browser_quarantined"
		}
		view := b.sessionViewLocked(identityID)
		b.mu.Unlock()
		return *view, http.StatusOK, ""
	}
	if err := ensureBrowserDirs(b.root, identityID); err != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_directory_unsafe"
	}
	key, err := loadOrCreateBrowserKey(b.profileRoot, b.root, identityID)
	if err != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_key_unavailable"
	}
	proxyURL, err := b.proxyURLLocked()
	if err != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_proxy_unavailable"
	}
	s := &browserSession{
		identityID: identityID, generation: b.nextGenerationLocked(), holder: holder,
		temporary: b.ephemeral, lastUsed: b.now(),
	}
	if holder == "manual" {
		s.token = newBrowserRandomID("ct_")
	}
	profileActual, _, err := browserProfileLocation(b.profileRoot, b.root, identityID)
	if err != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_directory_unsafe"
	}
	tempActual, err := browserTempLocation(b.profileRoot, b.root, identityID)
	if err != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_directory_unsafe"
	}
	homeActual, err := browserHomeLocation(b.profileRoot, b.root, identityID)
	if err != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_directory_unsafe"
	}
	runtime, factoryErr := b.factory(identityID, b.sessionName(identityID), profileActual,
		homeActual, tempActual, key, proxyURL,
		filepath.Join(b.root, "policy.json"))
	if factoryErr != nil {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusServiceUnavailable, "browser_sandbox_unavailable"
	}
	s.runtime = runtime
	b.sessions[identityID] = s
	b.ensureWorkerLocked(identityID)
	b.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	s.opMu.Lock()
	openURL := "about:blank"
	if target != "" {
		openURL = target
	}
	err = s.runtime.Open(ctx, openURL)
	pageTarget := ""
	if err == nil {
		pageTarget, err = b.resetPage(ctx, s, openURL)
	}
	s.opMu.Unlock()
	if err != nil {
		log.Printf("browser open failed: %v", err)
		closeCtx, closeCancel := context.WithTimeout(context.Background(), 10*time.Second)
		closeErr := s.runtime.Close(closeCtx)
		closeCancel()
		if closeErr != nil {
			b.quarantineSession(s, "open_close_failed")
			return browserSessionView{}, http.StatusServiceUnavailable, "browser_close_failed"
		}
		b.mu.Lock()
		if b.sessions[identityID] == s {
			delete(b.sessions, identityID)
		}
		b.mu.Unlock()
		return browserSessionView{}, http.StatusBadGateway, "browser_open_failed"
	}
	b.mu.Lock()
	if b.sessions[identityID] != s {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusConflict, "browser_session_closed"
	}
	s.open = true
	s.url = openURL
	s.pageTab = pageTarget
	s.pageTask = "manual"
	s.pageError = ""
	b.touchSessionLocked(identityID, s)
	view := *b.sessionViewLocked(identityID)
	view.Token = s.token
	b.mu.Unlock()
	return view, http.StatusCreated, ""
}

// proxyURLLocked starts the shared loopback proxy while b.mu is held by open.
func (b *Browser) proxyURLLocked() (string, error) {
	if b.proxy != nil {
		if b.cfg.sandbox != nil {
			return "http://127.0.0.1:" + browserSandboxProxyPort, nil
		}
		return b.proxy.url(), nil
	}
	if b.cfg.sandbox != nil {
		if b.sandboxRoot == "" {
			return "", errors.New("browser sandbox is not configured")
		}
		socket := filepath.Join(b.sandboxRoot, "proxy.sock")
		proxy, err := newBrowserUnixProxy(socket, b.cfg.rules, b.cfg.resolver)
		if err != nil {
			return "", err
		}
		b.proxy = proxy
		b.proxy.allowPrivate = b.cfg.allowPrivate
		b.proxy.allowFakeIP = b.cfg.AllowFakeIP
		b.proxy.testPort = b.cfg.proxyTestPort
		b.proxySocket = socket
		return "http://127.0.0.1:" + browserSandboxProxyPort, nil
	}
	proxy, err := newBrowserProxyWith(b.cfg.rules, b.cfg.resolver, nil)
	if err != nil {
		return "", err
	}
	b.proxy = proxy
	b.proxy.allowPrivate = b.cfg.allowPrivate
	b.proxy.allowFakeIP = b.cfg.AllowFakeIP
	b.proxy.testPort = b.cfg.proxyTestPort
	return proxy.url(), nil
}

func (b *Browser) claimSession(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	var input struct {
		Generation int64  `json:"generation"`
		Token      string `json:"token"`
		Force      bool   `json:"force"`
	}
	if !readBrowserJSON(w, r, &input) {
		return
	}
	view, status, code := b.claim(r.PathValue("id"), input.Generation, input.Token, input.Force)
	if code != "" {
		apiError(w, status, code)
		return
	}
	writeJSON(w, http.StatusOK, view)
}

func (b *Browser) claim(identityID string, generation int64, controlToken string, force bool) (browserSessionView, int, string) {
	b.mu.Lock()
	s := b.sessions[identityID]
	if s == nil || !s.open {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusNotFound, "browser_session_not_found"
	}
	if s.holder == "manual" && generation == s.generation && browserTokenEqual(s.token, controlToken) {
		view := *b.sessionViewLocked(identityID)
		view.Token = s.token
		b.mu.Unlock()
		return view, http.StatusOK, ""
	}
	if !force && s.holder != "none" && s.holder != "handover" {
		b.mu.Unlock()
		return browserSessionView{}, http.StatusConflict, "stale_generation"
	}
	var done chan struct{}
	if s.holder == "bot" {
		if s.taskID != "" {
			_, _ = b.store.updateTask(s.taskID, func(t *browserTask) {
				if t.Status == browserTaskRunning {
					t.Status = browserTaskInterrupted
					t.Error = "interrupted"
				}
			})
		}
		if s.taskCancel != nil {
			s.taskCancel()
		}
		done = s.taskDone
	}
	b.mu.Unlock()
	if done != nil {
		select {
		case <-done:
		case <-time.After(browserHandoverTimeout):
			return browserSessionView{}, http.StatusServiceUnavailable, "browser_handover_timeout"
		case <-b.closeCh:
			return browserSessionView{}, http.StatusServiceUnavailable, "shutting_down"
		}
	}
	// Serialize the handover with any in-flight screenshot or input. Only after the old
	// operator has stopped do we rotate the generation.
	s.opMu.Lock()
	b.mu.Lock()
	if b.sessions[identityID] != s || s.identityID != identityID || !s.open {
		b.mu.Unlock()
		s.opMu.Unlock()
		return browserSessionView{}, http.StatusNotFound, "browser_session_not_found"
	}
	if s.pageError != "" {
		b.mu.Unlock()
		s.opMu.Unlock()
		return browserSessionView{}, http.StatusConflict, "browser_page_quarantined"
	}
	if s.closing {
		b.mu.Unlock()
		s.opMu.Unlock()
		return browserSessionView{}, http.StatusConflict, "browser_session_closing"
	}
	s.generation = b.nextGenerationLocked()
	s.holder = "manual"
	s.token = newBrowserRandomID("ct_")
	s.taskID = ""
	s.taskCancel = nil
	s.taskDone = nil
	if s.reservedTask != "" {
		// A person taking over a waiting page keeps that page's reservation; queued work
		// for the same identity still waits until release/cancel/expiry.
		s.reservedUntil = b.now().Add(b.handoverTTL)
		b.armHandoverLocked(identityID, s, s.reservedTask, s.reservedUntil)
	} else {
		s.pageTask = "manual"
	}
	b.touchSessionLocked(identityID, s)
	view := *b.sessionViewLocked(identityID)
	view.Token = s.token
	b.mu.Unlock()
	// Re-read the page after an explicit handover instead of pretending the last known
	// screenshot is still current.
	ctx, cancel := context.WithTimeout(context.Background(), browserActionTimeout)
	defer cancel()
	if s.pageTab != "" {
		if err := s.runtime.SelectTab(ctx, s.pageTab); err != nil {
			b.quarantineSession(s, "page_cleanup_failed")
			s.opMu.Unlock()
			return browserSessionView{}, http.StatusConflict, "browser_page_quarantined"
		}
	}
	if url, err := s.runtime.CurrentURL(ctx); err == nil && url != "" {
		b.mu.Lock()
		if b.sessions[identityID] == s {
			s.url = url
			view.URL = url
		}
		b.mu.Unlock()
	}
	s.opMu.Unlock()
	return view, http.StatusOK, ""
}

func (b *Browser) releaseSession(w http.ResponseWriter, r *http.Request) {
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
	b.mu.Lock()
	s := b.sessions[identityID]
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
	b.mu.Lock()
	if b.sessions[identityID] != s || s.holder != "manual" || s.generation != input.Generation || !browserTokenEqual(s.token, input.Token) {
		b.mu.Unlock()
		s.opMu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	if s.reservedTask != "" {
		task, ok := b.store.task(s.reservedTask)
		if ok && task.Status == browserTaskWaiting {
			updated, err := b.store.updateTask(s.reservedTask, func(t *browserTask) {
				t.Status = browserTaskQueued
				t.Error = ""
			})
			if err != nil {
				b.mu.Unlock()
				s.opMu.Unlock()
				apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
				return
			}
			_ = updated
			b.stopHandoverTimerLocked(s)
			s.generation++
			s.holder = "bot"
			s.token = ""
			b.touchSessionLocked(identityID, s)
			view := *b.sessionViewLocked(identityID)
			b.mu.Unlock()
			s.opMu.Unlock()
			b.notifyWorker(identityID)
			writeJSON(w, http.StatusOK, view)
			return
		}
	}
	b.stopHandoverTimerLocked(s)
	s.generation++
	s.holder = "none"
	s.token = ""
	b.touchSessionLocked(identityID, s)
	view := *b.sessionViewLocked(identityID)
	b.mu.Unlock()
	s.opMu.Unlock()
	b.notifyWorker(identityID)
	writeJSON(w, http.StatusOK, view)
}

func (b *Browser) closeSession(w http.ResponseWriter, r *http.Request) {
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
		if err := b.finishSessionTasks(identityID, "", "session_closed"); err != nil {
			apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
			return
		}
		writeJSON(w, http.StatusOK, map[string]bool{"closed": true})
		return
	}
	s.opMu.Lock()
	b.mu.Lock()
	if b.sessions[identityID] != s || s.identityID != identityID {
		b.mu.Unlock()
		s.opMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]bool{"closed": true})
		return
	}
	if s.generation != input.Generation ||
		(s.holder == "manual" && !browserTokenEqual(s.token, input.Token)) {
		b.mu.Unlock()
		s.opMu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	done := s.taskDone
	if s.taskID != "" {
		_, _ = b.store.updateTask(s.taskID, func(t *browserTask) {
			if t.Status == browserTaskRunning {
				t.Status = browserTaskInterrupted
				t.Error = "interrupted"
			}
		})
	}
	if s.taskCancel != nil {
		s.taskCancel()
	}
	// Invalidate every older request before waiting for the worker to stop.
	s.generation++
	s.token = ""
	s.holder = "closing"
	s.closing = true
	b.stopHandoverTimerLocked(s)
	b.stopIdleTimerLocked(s)
	b.mu.Unlock()
	s.opMu.Unlock()
	if done != nil {
		select {
		case <-done:
		case <-time.After(browserHandoverTimeout):
		case <-b.closeCh:
		}
	}
	s.opMu.Lock()
	b.mu.Lock()
	if b.sessions[identityID] != s {
		b.mu.Unlock()
		s.opMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]bool{"closed": true})
		return
	}
	b.stopHandoverTimerLocked(s)
	b.stopIdleTimerLocked(s)
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	closeErr := s.runtime.Close(ctx)
	cancel()
	if closeErr != nil {
		b.quarantineSession(s, "close_failed")
		s.opMu.Unlock()
		apiError(w, http.StatusServiceUnavailable, "browser_close_failed")
		return
	}
	s.opMu.Unlock()
	b.mu.Lock()
	if b.sessions[identityID] == s {
		delete(b.sessions, identityID)
	}
	b.mu.Unlock()
	if b.ephemeral {
		removeBrowserIdentityState(b.profileRoot, b.root, identityID)
	} else {
		removeBrowserTemp(b.profileRoot, b.root, identityID)
	}
	if err := b.finishSessionTasks(identityID, "", "session_closed"); err != nil {
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	b.notifyWorker(identityID)
	writeJSON(w, http.StatusOK, map[string]bool{"closed": true})
}

func (b *Browser) handleInput(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	var input struct {
		Generation int64  `json:"generation"`
		Token      string `json:"token"`
		Action     string `json:"action"`
		X          *int   `json:"x,omitempty"`
		Y          *int   `json:"y,omitempty"`
		Text       string `json:"text,omitempty"`
		Key        string `json:"key,omitempty"`
		DY         *int   `json:"dy,omitempty"`
		URL        string `json:"url,omitempty"`
	}
	if !readBrowserJSON(w, r, &input) {
		return
	}
	identityID := r.PathValue("id")
	b.mu.Lock()
	s := b.sessions[identityID]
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

	ctx, cancel := context.WithTimeout(context.Background(), browserActionTimeout)
	defer cancel()
	s.opMu.Lock()
	defer s.opMu.Unlock()

	b.mu.Lock()
	if b.sessions[identityID] != s || !s.open || s.holder != "manual" || s.generation != input.Generation || !browserTokenEqual(s.token, input.Token) {
		b.mu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	b.mu.Unlock()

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

	var err error
	nextURL := ""
	switch input.Action {
	case "tap":
		if input.X == nil || input.Y == nil || *input.X < 0 || *input.Y < 0 || *input.X > browserViewportW || *input.Y > browserViewportH {
			apiError(w, http.StatusBadRequest, "invalid_browser_input")
			return
		}
		err = s.runtime.Tap(ctx, *input.X, *input.Y)
	case "type":
		if len(input.Text) == 0 || len(input.Text) > browserMaxText || !validBrowserText(input.Text) {
			apiError(w, http.StatusBadRequest, "invalid_browser_input")
			return
		}
		err = s.runtime.InsertText(ctx, input.Text)
	case "key":
		if !validBrowserKeyName(input.Key) {
			apiError(w, http.StatusBadRequest, "invalid_browser_input")
			return
		}
		err = s.runtime.Press(ctx, input.Key)
	case "scroll":
		if input.DY == nil || *input.DY == 0 || *input.DY < -3000 || *input.DY > 3000 {
			apiError(w, http.StatusBadRequest, "invalid_browser_input")
			return
		}
		err = s.runtime.Wheel(ctx, *input.DY)
	case "navigate":
		resolved, resolveErr := b.cfg.resolveBrowserURL(input.URL)
		if resolveErr != nil {
			apiError(w, http.StatusBadRequest, "browser_url_not_allowed")
			return
		}
		err = s.runtime.Navigate(ctx, resolved)
		nextURL = resolved
	case "back":
		err = s.runtime.Press(ctx, "Alt+Left")
	case "reload":
		err = s.runtime.Press(ctx, "F5")
	default:
		apiError(w, http.StatusBadRequest, "invalid_browser_input")
		return
	}
	if err != nil {
		apiError(w, http.StatusBadGateway, "browser_action_failed")
		return
	}
	if nextURL == "" {
		if url, e := s.runtime.CurrentURL(ctx); e == nil {
			nextURL = url
		}
	}
	b.mu.Lock()
	if b.sessions[identityID] == s {
		if nextURL != "" {
			s.url = nextURL
		}
		b.touchSessionLocked(identityID, s)
	}
	view := b.sessionViewLocked(identityID)
	b.mu.Unlock()
	if view == nil {
		apiError(w, http.StatusNotFound, "browser_session_not_found")
		return
	}
	writeJSON(w, http.StatusOK, *view)
}

func (b *Browser) screen(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	identityID := r.PathValue("id")
	generation, err := strconv.ParseInt(r.URL.Query().Get("generation"), 10, 64)
	if err != nil || generation < 1 {
		apiError(w, http.StatusBadRequest, "invalid_generation")
		return
	}
	controlToken := r.URL.Query().Get("token")
	b.mu.Lock()
	s := b.sessions[identityID]
	b.mu.Unlock()
	if s == nil {
		apiError(w, http.StatusNotFound, "browser_session_not_found")
		return
	}
	s.opMu.Lock()
	defer s.opMu.Unlock()
	b.mu.Lock()
	if b.sessions[identityID] != s || s.identityID != identityID || !s.open || s.closing || s.generation != generation {
		b.mu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	if s.holder != "bot" && !browserTokenEqual(s.token, controlToken) {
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
	path := filepath.Join(browserTmpDir(b.root, identityID), "screen-"+newBrowserRandomID("")+".jpg")
	defer os.Remove(path)
	if err := s.runtime.Screenshot(ctx, path); err != nil {
		apiError(w, http.StatusBadGateway, "browser_screen_failed")
		return
	}
	raw, err := readBoundedFile(path, browserScreenLimit)
	if err != nil || len(raw) == 0 {
		apiError(w, http.StatusBadGateway, "browser_screen_failed")
		return
	}
	b.mu.Lock()
	current := b.sessions[identityID] == s && s.open && s.generation == generation
	if s.holder != "bot" {
		current = current && browserTokenEqual(s.token, controlToken)
	}
	if current {
		b.touchSessionLocked(identityID, s)
	}
	b.mu.Unlock()
	if !current {
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(raw)
}

func validBrowserText(text string) bool {
	return utf8.ValidString(text) && !strings.ContainsRune(text, 0)
}

func browserTokenEqual(expected, given string) bool {
	return expected != "" && subtle.ConstantTimeCompare([]byte(expected), []byte(given)) == 1
}

// Shutdown cancels model-driven work, closes runtimes and the proxy. Unfinished tasks stay
// recorded; the next start marks them interrupted rather than replaying an unknown outcome.
func (b *Browser) Shutdown(ctx context.Context) error {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return nil
	}
	b.closed = true
	close(b.closeCh)
	sessions := make([]*browserSession, 0, len(b.sessions))
	cancels := make([]context.CancelFunc, 0, len(b.sessions))
	for _, s := range b.sessions {
		sessions = append(sessions, s)
		b.stopHandoverTimerLocked(s)
		b.stopIdleTimerLocked(s)
		if s.taskCancel != nil {
			cancels = append(cancels, s.taskCancel)
		}
	}
	for _, cancel := range b.lookups {
		cancel()
	}
	readCancels := make([]context.CancelFunc, 0, len(b.readCancels))
	for _, cancel := range b.readCancels {
		readCancels = append(readCancels, cancel)
	}
	b.readCancels = map[string]context.CancelFunc{}
	b.sessions = map[string]*browserSession{}
	workers := b.workers
	b.workers = map[string]*browserWorker{}
	proxy := b.proxy
	b.proxy = nil
	tempRoot := b.tempRoot
	sandboxRoot := b.sandboxRoot
	b.mu.Unlock()

	for _, cancel := range cancels {
		cancel()
	}
	for _, cancel := range readCancels {
		cancel()
	}
	for _, worker := range workers {
		select {
		case <-worker.done:
		case <-ctx.Done():
		}
	}
	readDone := make(chan struct{})
	go func() {
		b.readWG.Wait()
		close(readDone)
	}()
	select {
	case <-readDone:
	case <-ctx.Done():
	}
	for _, s := range sessions {
		closeCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		_ = s.runtime.Close(closeCtx)
		cancel()
		removeBrowserTemp(b.profileRoot, b.root, s.identityID)
	}
	if proxy != nil {
		proxy.close()
	}
	if b.ephemeral && b.store != nil {
		for _, identity := range b.store.identities() {
			removeBrowserIdentityState(b.profileRoot, b.root, identity.ID)
		}
	}
	if tempRoot != "" {
		_ = os.RemoveAll(tempRoot)
	}
	if sandboxRoot != "" {
		_ = os.RemoveAll(sandboxRoot)
	}
	return nil
}

// RemoveBrowserAccountState deletes the browser profiles, upstream vault HOMEs and temp
// directories of an account space before the account directory is removed. It is safe when
// the browser was never used; a damaged snapshot fails the deletion instead of leaving
// unowned browser state behind.
func RemoveBrowserAccountState(spaceDir string) error {
	root := filepath.Join(spaceDir, "browser")
	store, err := openBrowserStore(browserStorePath(root, false))
	if err != nil {
		return err
	}
	profileRoot, err := browserProfileRoot()
	if err != nil {
		return err
	}
	for _, identity := range store.identities() {
		removeBrowserIdentityState(profileRoot, root, identity.ID)
	}
	return nil
}

func (b *Browser) beginDelivery(task browserTask) chan struct{} {
	done := make(chan struct{})
	b.mu.Lock()
	b.deliveries[task.ID] = &browserDelivery{identityID: task.IdentityID, botID: task.BotID, done: done}
	b.mu.Unlock()
	return done
}

func (b *Browser) endDelivery(taskID string, done chan struct{}) {
	b.mu.Lock()
	if current := b.deliveries[taskID]; current != nil && current.done == done {
		delete(b.deliveries, taskID)
		close(done)
	}
	b.mu.Unlock()
}

func (b *Browser) deliveryWaits(identityID, botID string) []<-chan struct{} {
	b.mu.Lock()
	defer b.mu.Unlock()
	out := make([]<-chan struct{}, 0)
	for _, delivery := range b.deliveries {
		if delivery.identityID != identityID || (botID != "" && delivery.botID != botID) {
			continue
		}
		out = append(out, delivery.done)
	}
	return out
}

func waitDeliveries(waits []<-chan struct{}) {
	for _, done := range waits {
		<-done
	}
}

func (b *Browser) taskGate(taskID string) *sync.Mutex {
	var hash uint32
	for i := 0; i < len(taskID); i++ {
		hash = hash*31 + uint32(taskID[i])
	}
	return &b.taskGates[hash%uint32(len(b.taskGates))]
}

func (b *Browser) notifyWorker(identityID string) {
	b.mu.Lock()
	worker := b.workers[identityID]
	b.mu.Unlock()
	if worker != nil {
		select {
		case worker.wake <- struct{}{}:
		default:
		}
	}
}

func (b *Browser) ensureWorkerLocked(identityID string) {
	if _, ok := b.workers[identityID]; ok {
		return
	}
	worker := &browserWorker{wake: make(chan struct{}, 1), done: make(chan struct{})}
	b.workers[identityID] = worker
	go b.runBrowserWorker(identityID, worker)
}

// readBrowserJSON accepts exactly one bounded JSON object and rejects unknown fields.
func readBrowserJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, browserBodyLimit)
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(dst); err != nil {
		apiError(w, http.StatusBadRequest, "invalid_request")
		return false
	}
	if err := decoder.Decode(&struct{}{}); err != io.EOF {
		apiError(w, http.StatusBadRequest, "invalid_request")
		return false
	}
	return true
}
