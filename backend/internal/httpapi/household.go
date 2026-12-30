package httpapi

import (
	"bytes"
	"context"
	"crypto/subtle"
	"errors"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
)

// HouseholdConfig describes how the account spaces of one data root are routed.
type HouseholdConfig struct {
	Gmail *GmailConfig
	Now   func() time.Time // test clock for plan deadlines; production uses time.Now
	// Dir is the data root. The account snapshot lives in Dir/household and the private stores of
	// one account in Dir/household/<username>.
	Dir string
	// Accounts authenticates the bearer token of every private request.
	Accounts *auth.Store
	// Provider answers chat and task runs for every space. A nil provider keeps the model
	// endpoints reporting model_not_configured.
	Provider      model.Completer
	ModelSettings *ModelSettings
	LegacyTasks   *TaskAPI
	// Legacy is the pre-account development space. It is only reachable with DevToken, so old
	// data is never claimed by an account and a member never reaches it.
	Legacy http.Handler
	// LegacyRecoveryBlocked allows an authenticated but unavailable development entry.
	// With no handler there is also no signer to probe for application data tokens.
	LegacyRecoveryBlocked bool
	// DevToken is the development token. Empty disables the legacy space entirely.
	DevToken string
	// Browser enables the isolated browser feature for every member space. A nil or disabled
	// configuration leaves chat and tasks untouched and makes browser routes answer 503.
	Browser *BrowserConfig
}

// Household routes an authenticated request to the private space of its account. Each space is
// built once, on first use, from its own directory, so two accounts can share a resource id such
// as the default role "abu" or the session "default" without sharing one record.
type Household struct {
	gmail         *gmailService
	groups        *groupService
	mu            sync.Mutex
	retire        sync.RWMutex // serializes retirement with server shutdown; never held by unrelated requests
	dir           string
	accounts      *auth.Store
	provider      model.Completer
	modelSettings *ModelSettings
	legacyTasks   *TaskAPI
	legacy        http.Handler
	devToken      string
	browser       *BrowserConfig
	spaces        map[string]*spaceEntry
	closed        bool
	now           func() time.Time
}

type spaceEntry struct {
	ctx      context.Context
	cancel   context.CancelFunc
	requests int
	drained  chan struct{}
	space    *Space
	err      error
}

var errSpaceClosed = errors.New("household is shutting down")

// NewHousehold returns the household and the handler of its private API routes.
func NewHousehold(cfg HouseholdConfig) (*Household, http.Handler, error) {
	if strings.TrimSpace(cfg.Dir) == "" {
		return nil, nil, errors.New("household data directory is required")
	}
	if cfg.Accounts == nil {
		return nil, nil, errors.New("household account store is required")
	}
	if cfg.DevToken != "" {
		if len(cfg.DevToken) < 32 {
			return nil, nil, errors.New("ABU_DEV_TOKEN must contain at least 32 bytes")
		}
		if cfg.Legacy == nil && !cfg.LegacyRecoveryBlocked {
			return nil, nil, errors.New("development token requires the legacy space")
		}
	} else {
		// Without a token the legacy space is unreachable; drop it so a future change cannot
		// accidentally expose the pre-account data.
		cfg.Legacy = nil
	}
	h := &Household{
		dir: cfg.Dir, accounts: cfg.Accounts, provider: cfg.Provider,
		modelSettings: cfg.ModelSettings, legacyTasks: cfg.LegacyTasks,
		legacy: cfg.Legacy, devToken: cfg.DevToken, browser: cfg.Browser, spaces: map[string]*spaceEntry{},
	}
	h.gmail = newGmail(h, cfg.Gmail)
	h.groups = newGroupService(h)
	for _, name := range h.accounts.PendingDeletions() {
		if _, err := h.completeDeletion(name); err != nil {
			log.Print("pending household account deletion: cleanup requires recovery")
		}
	}
	h.now = cfg.Now
	if h.now == nil {
		h.now = time.Now
	}
	for _, name := range h.accounts.ActiveUsernames() {
		needed, e := hasBackgroundWork(filepath.Join(h.dir, "household", name))
		if e != nil {
			log.Printf("household %q background tasks unavailable", name)
			continue
		}
		if needed {
			h.openMemberLocked(name, false)
		}
	}
	return h, h.privateHandler(), nil
}

// privateHandler resolves the bearer token before touching any store. The development token only
// opens the legacy space; an account session only opens that account's space.
type replyLoginKey struct{}

func (h *Household) privateHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		token := bearerToken(r)
		if token == "" {
			apiError(w, 401, "unauthorized")
			return
		}
		if h.devToken != "" && subtle.ConstantTimeCompare([]byte(token), []byte(h.devToken)) == 1 {
			if strings.HasPrefix(r.URL.Path, "/api/gmail/") || isPlanPath(r.URL.Path) || r.URL.Path == "/api/task-events" || strings.HasPrefix(r.URL.Path, "/api/admin/") || r.URL.Path == usagePath || groupPath(r.URL.Path) {
				apiError(w, 401, "unauthorized")
				return
			}
			if h.legacy == nil {
				apiError(w, 503, "storage_unavailable")
				return
			}
			h.legacy.ServeHTTP(w, r)
			return
		}
		switch r.URL.Path {
		case modelConfigPath:
			h.serveModelConfig(w, r, token)
			return
		case modelConfigPath + "/probe":
			h.probeModel(w, r, token)
			return
		case financePath:
			h.modelFinance(w, r, token)
			return
		case financePath + "/usage", usagePath:
			if r.Method != http.MethodGet {
				apiError(w, 405, "method_not_allowed")
				return
			}
			var owner string
			if r.URL.Path == usagePath {
				name, birth := h.accounts.AuthenticatedAccount(token)
				if name == "" {
					apiError(w, 401, "unauthorized")
					return
				}
				owner = meterOwner(name, birth)
			} else if status := h.modelAdminStatus(token); status != http.StatusOK {
				writeModelAdminError(w, status)
				return
			}
			if h.modelSettings == nil || h.modelSettings.meter == nil {
				apiError(w, 404, "model_usage_unavailable")
				return
			}
			h.modelSettings.meter.report(w, r, owner)
			return
		}
		username, ok := h.accounts.Authenticate(token)
		if !ok {
			// A mini application page holds a short-lived application token, never the account
			// session, so its data route is the one place where the space is found by the token
			// that signed it.
			if appDataPath(r.URL.Path) && h.serveAppData(w, r) {
				return
			}
			apiError(w, 401, "unauthorized")
			return
		}
		if groupPath(r.URL.Path) {
			h.groups.handler.ServeHTTP(w, r)
			return
		}
		if strings.HasPrefix(r.URL.Path, "/api/gmail/") {
			h.gmail.serve(w, r, username)
			return
		}
		if r.URL.Path == "/api/task-events" {
			h.taskEvents(w, r, username)
			return
		}
		switch r.URL.Path {
		case "/api/chat/replies", "/api/chat/replies/stream", replyFallbackPath, "/api/chat/summary", "/api/chat/sync", "/api/chat/read", "/api/chat/model-comparison":
			login, ok := h.accounts.SessionContext(token, username)
			if !ok {
				apiError(w, 401, "unauthorized")
				return
			}
			r = r.WithContext(context.WithValue(r.Context(), replyLoginKey{}, login))
		}
		if r.URL.Path == "/api/chat/forward" {
			r = groupForwardContext(r, h.groups)
		}
		served, err := h.serveMember(username, w, r, false)
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if !served {
			apiError(w, 401, "unauthorized")
		}
	})
}

func (h *Household) wakeModelWorkers() {
	if h.legacyTasks != nil {
		h.legacyTasks.notify()
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, entry := range h.spaces {
		if entry.space != nil && entry.space.Tasks != nil {
			entry.space.Tasks.notify()
		}
	}
}

// appDataPath reports the private routes an application page calls with its own short-lived
// token instead of the account session: the built-in applications and the generated ones.
func appDataPath(path string) bool {
	for _, prefix := range []string{"/api/apps/", "/api/generated-apps/"} {
		if tail, ok := strings.CutPrefix(path, prefix); ok {
			parts := strings.Split(tail, "/")
			return len(parts) == 2 && parts[0] != "" && parts[1] == "data"
		}
	}
	return false
}

// serveAppData finds the space that signed the presented application token. Every space signs with
// its own random key, so a token of one account is refused by every other space and the scan
// reveals nothing. The legacy space is included so the pre-account mini applications keep working;
// an application token is useless outside its own data route.
func (h *Household) serveAppData(w http.ResponseWriter, r *http.Request) bool {
	h.mu.Lock()
	names := make([]string, 0, len(h.spaces))
	for name, entry := range h.spaces {
		if entry.space != nil {
			names = append(names, name)
		}
	}
	legacy := h.legacy
	h.mu.Unlock()
	for _, name := range names {
		buffered := &bufferedResponse{header: http.Header{}}
		served, _ := h.serveMember(name, buffered, r, true)
		if served && !buffered.invalidAppToken() {
			buffered.flush(w)
			return true
		}
	}
	if legacy != nil {
		buffered := &bufferedResponse{header: http.Header{}}
		legacy.ServeHTTP(buffered, r)
		if !buffered.invalidAppToken() {
			buffered.flush(w)
			return true
		}
	}
	return false
}

func (b *bufferedResponse) invalidAppToken() bool {
	return b.status == 401 && strings.Contains(b.body.String(), "invalid_app_token")
}

// bufferedResponse lets the application data route be answered by the first space that accepts its
// token, without committing the headers of the spaces that refused it.
type bufferedResponse struct {
	header http.Header
	status int
	body   bytes.Buffer
}

func (b *bufferedResponse) Header() http.Header { return b.header }

func (b *bufferedResponse) WriteHeader(status int) {
	if b.status == 0 {
		b.status = status
	}
}

func (b *bufferedResponse) Write(p []byte) (int, error) {
	if b.status == 0 {
		b.status = 200
	}
	return b.body.Write(p)
}

func (b *bufferedResponse) flush(w http.ResponseWriter) {
	for key, values := range b.header {
		// Replace instead of appending: the private router already set Cache-Control, and a
		// repeated value would travel to the application page twice.
		w.Header().Del(key)
		for _, value := range values {
			w.Header().Add(key, value)
		}
	}
	status := b.status
	if status == 0 {
		status = 200
	}
	w.WriteHeader(status)
	_, _ = w.Write(b.body.Bytes())
}

// Admit requests under the same lock that retires the opened space. No stale copy of a
// page signer or a previously authenticated username can re-open a deleted member's directory.
func (h *Household) serveMember(name string, w http.ResponseWriter, r *http.Request, page bool) (bool, error) {
	h.mu.Lock()
	if h.closed {
		h.mu.Unlock()
		return false, errSpaceClosed
	}
	if !h.accounts.ActiveAccount(name) {
		h.mu.Unlock()
		return false, nil
	}
	entry := h.spaces[name]
	if entry == nil {
		if page {
			h.mu.Unlock()
			return false, nil
		}
		entry = h.openMemberLocked(name, !isPlanPath(r.URL.Path))
	} else if !page && !isPlanPath(r.URL.Path) && entry.space != nil && entry.space.Tasks != nil {
		if !entry.space.Tasks.plans.foreground.Swap(true) {
			entry.space.Tasks.notify()
		}
	}
	if entry.err != nil || entry.ctx.Err() != nil {
		h.mu.Unlock()
		return false, entry.err
	}
	entry.requests++
	h.mu.Unlock()
	ctx, cancel := context.WithCancel(r.Context())
	stop := context.AfterFunc(entry.ctx, cancel)
	defer func() {
		stop()
		cancel()
		h.mu.Lock()
		entry.requests--
		if entry.requests == 0 && entry.ctx.Err() != nil {
			close(entry.drained)
		}
		h.mu.Unlock()
	}()
	entry.space.Handler.ServeHTTP(w, r.WithContext(ctx))
	return true, nil
}

// Called before publication on boot, or under h.mu for a user request.
func (h *Household) openMemberLocked(name string, foreground bool) *spaceEntry {
	entry := &spaceEntry{drained: make(chan struct{})}
	entry.ctx, entry.cancel = context.WithCancel(context.Background())
	_, birth := h.accounts.AccountBirth(name)
	runtime := &planRuntime{meterOwner: meterOwner(name, birth), now: h.now, active: func() bool { return h.accounts.ActiveAccount(name) }}
	runtime.foreground.Store(foreground)
	dir := filepath.Join(h.dir, "household", name)
	if info, e := os.Lstat(dir); e == nil && !info.IsDir() || e != nil && !os.IsNotExist(e) {
		entry.err = errors.New("invalid account directory")
	} else {
		entry.space, entry.err = newSpaceWithBrowser(dir, "", h.provider, runtime, h.browser, false)
	}
	if entry.err != nil {
		log.Printf("household space %q unavailable: %v", name, entry.err)
	}
	h.spaces[name] = entry
	return entry
}

// stopSpace is called with retire held. Request cancellation and worker cancellation are
// separate: collaboration and queued tasks can outlive the HTTP request that started them.
func (h *Household) stopSpace(ctx context.Context, name string) error {
	h.mu.Lock()
	entry := h.spaces[name]
	if entry == nil {
		h.mu.Unlock()
		return nil
	}
	if entry.ctx.Err() == nil {
		entry.cancel()
		if entry.requests == 0 {
			close(entry.drained)
		}
	}
	h.mu.Unlock()
	if entry.space != nil {
		if entry.space.Tasks != nil {
			entry.space.Tasks.stop()
		}
		if entry.space.chat != nil {
			entry.space.chat.cancelWorkers()
		}
	}
	select {
	case <-entry.drained:
	case <-ctx.Done():
		return ctx.Err()
	}
	if entry.space != nil {
		if err := entry.space.Shutdown(ctx); err != nil {
			return err
		}
	}
	h.mu.Lock()
	delete(h.spaces, name)
	h.mu.Unlock()
	return nil
}

// completeDeletion returns accepted only once the intent is durable. A 202 leaves it in the
// snapshot for the next start, without holding up other accounts or starting a polling worker.
func (h *Household) completeDeletion(name string) (accepted bool, err error) {
	gmailDone := h.gmail.cancelMember(name)
	h.retire.Lock()
	defer h.retire.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	stopErr := h.stopSpace(ctx, name)
	if err := h.accounts.SyncDeletionIntent(); err != nil {
		return false, err
	}
	if stopErr != nil {
		return true, stopErr
	}
	if err := waitGmail(ctx, gmailDone); err != nil {
		return true, err
	}
	h.gmail.retire(name)
	if err := h.groups.eraseAccount(name); err != nil {
		return true, err
	}
	if err := RemoveBrowserAccountState(filepath.Join(h.dir, "household", name)); err != nil {
		return true, err
	}
	if err := removePrivateDirectory(h.dir, name); err != nil {
		return true, err
	}
	return true, h.accounts.FinishDeletion(name)
}

func (h *Household) Shutdown(ctx context.Context) error {
	gmailErr := h.gmail.shutdown(ctx)
	groupErr := h.groups.shutdown(ctx)
	h.retire.Lock()
	defer h.retire.Unlock()
	h.mu.Lock()
	h.closed = true
	names := make([]string, 0, len(h.spaces))
	for name := range h.spaces {
		names = append(names, name)
	}
	h.mu.Unlock()
	errs := []error{gmailErr, groupErr}
	for _, name := range names {
		errs = append(errs, h.stopSpace(ctx, name))
	}
	err := errors.Join(errs...)
	if err == nil && h.modelSettings != nil && h.modelSettings.meter != nil && h.legacy == nil {
		return h.modelSettings.meter.db.Close()
	}
	return err
}

// bearerToken extracts the credential of an Authorization header. Anything that is not a bearer
// credential yields an empty token, which no store accepts.
func bearerToken(r *http.Request) string {
	const prefix = "Bearer "
	value := r.Header.Get("Authorization")
	if !strings.HasPrefix(value, prefix) {
		return ""
	}
	return strings.TrimSpace(strings.TrimPrefix(value, prefix))
}
