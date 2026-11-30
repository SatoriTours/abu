package httpapi

import (
	"bytes"
	"context"
	"crypto/subtle"
	"errors"
	"log"
	"net/http"
	"path/filepath"
	"strings"
	"sync"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
)

// HouseholdConfig describes how the account spaces of one data root are routed.
type HouseholdConfig struct {
	// Dir is the data root. The account snapshot lives in Dir/household and the private stores of
	// one account in Dir/household/<username>.
	Dir string
	// Accounts authenticates the bearer token of every private request.
	Accounts *auth.Store
	// Provider answers chat and task runs for every space. A nil provider keeps the model
	// endpoints reporting model_not_configured.
	Provider model.Completer
	// Legacy is the pre-account development space. It is only reachable with DevToken, so old
	// data is never claimed by an account and a member never reaches it.
	Legacy http.Handler
	// DevToken is the development token. Empty disables the legacy space entirely.
	DevToken string
}

// Household routes an authenticated request to the private space of its account. Each space is
// built once, on first use, from its own directory, so two accounts can share a resource id such
// as the default role "abu" or the session "default" without sharing one record.
type Household struct {
	mu       sync.Mutex
	dir      string
	accounts *auth.Store
	provider model.Completer
	legacy   http.Handler
	devToken string
	spaces   map[string]*spaceEntry
	closed   bool
}

type spaceEntry struct {
	space *Space
	err   error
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
		if cfg.Legacy == nil {
			return nil, nil, errors.New("development token requires the legacy space")
		}
	} else {
		// Without a token the legacy space is unreachable; drop it so a future change cannot
		// accidentally expose the pre-account data.
		cfg.Legacy = nil
	}
	h := &Household{
		dir: cfg.Dir, accounts: cfg.Accounts, provider: cfg.Provider,
		legacy: cfg.Legacy, devToken: cfg.DevToken, spaces: map[string]*spaceEntry{},
	}
	return h, h.privateHandler(), nil
}

// privateHandler resolves the bearer token before touching any store. The development token only
// opens the legacy space; an account session only opens that account's space.
func (h *Household) privateHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		token := bearerToken(r)
		if token == "" {
			apiError(w, 401, "unauthorized")
			return
		}
		if h.devToken != "" && subtle.ConstantTimeCompare([]byte(token), []byte(h.devToken)) == 1 {
			h.legacy.ServeHTTP(w, r)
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
		space, err := h.space(username)
		if err != nil || space == nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		space.Handler.ServeHTTP(w, r)
	})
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
	spaces := make([]*Space, 0, len(h.spaces)+1)
	for _, entry := range h.spaces {
		if entry.space != nil {
			spaces = append(spaces, entry.space)
		}
	}
	legacy := h.legacy
	h.mu.Unlock()
	if legacy != nil {
		spaces = append(spaces, &Space{Handler: legacy})
	}
	for _, space := range spaces {
		buffered := &bufferedResponse{header: http.Header{}}
		space.Handler.ServeHTTP(buffered, r)
		// A space that did not sign the token refuses before reading the body, so the next
		// candidate still sees the original request.
		if buffered.status == 401 && strings.Contains(buffered.body.String(), "invalid_app_token") {
			continue
		}
		buffered.flush(w)
		return true
	}
	return false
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

// space returns one account's space, building it on first use. The build happens under the
// household lock so two simultaneous requests of a new account cannot open the same files twice.
func (h *Household) space(username string) (*Space, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		return nil, errSpaceClosed
	}
	if entry, ok := h.spaces[username]; ok {
		return entry.space, entry.err
	}
	entry := &spaceEntry{}
	space, err := NewSpace(filepath.Join(h.dir, "household", username), "", h.provider)
	if err != nil {
		// The reason stays in the server log; the member only sees storage_unavailable.
		log.Printf("household space %q unavailable: %v", username, err)
		entry.err = err
	} else {
		entry.space = space
	}
	h.spaces[username] = entry
	return entry.space, entry.err
}

// Shutdown stops the task workers of every opened space and refuses to open new ones.
func (h *Household) Shutdown(ctx context.Context) error {
	h.mu.Lock()
	h.closed = true
	spaces := make([]*Space, 0, len(h.spaces))
	for _, entry := range h.spaces {
		if entry.space != nil {
			spaces = append(spaces, entry.space)
		}
	}
	h.mu.Unlock()
	var errs []error
	for _, space := range spaces {
		if space.Tasks != nil {
			errs = append(errs, space.Tasks.Shutdown(ctx))
		}
	}
	return errors.Join(errs...)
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
