package httpapi

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"

	"abu.local/backend/internal/auth"
)

// authBodyLimit bounds the credential body; a password may be at most 128 bytes.
const authBodyLimit = 4 * 1024

// authAPI serves the household account endpoints. They are the only routes reachable without a
// session, so every rejection is a fixed code and never echoes what was submitted.
type authAPI struct {
	store *auth.Store
}

// NewAuthAPI exposes POST /api/auth/register, POST /api/auth/login, GET /api/auth/me and
// POST /api/auth/logout.
func NewAuthAPI(store *auth.Store) http.Handler {
	api := &authAPI{store: store}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /api/auth/register", api.register)
	mux.HandleFunc("POST /api/auth/login", api.login)
	mux.HandleFunc("GET /api/auth/me", api.me)
	mux.HandleFunc("POST /api/auth/logout", api.logout)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		mux.ServeHTTP(w, r)
	})
}

func (a *authAPI) register(w http.ResponseWriter, r *http.Request) {
	var input struct {
		Username   string `json:"username"`
		Password   string `json:"password"`
		InviteCode string `json:"inviteCode"`
	}
	if a.store == nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if !decodeAuthBody(w, r, &input) {
		return
	}
	session, err := a.store.Register(input.Username, input.Password, input.InviteCode, authClientKey(r))
	if err != nil {
		writeAuthError(w, err)
		return
	}
	writeAuthSession(w, 201, session)
}

func (a *authAPI) login(w http.ResponseWriter, r *http.Request) {
	var input struct {
		Username string `json:"username"`
		Password string `json:"password"`
	}
	if a.store == nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if !decodeAuthBody(w, r, &input) {
		return
	}
	session, err := a.store.Login(input.Username, input.Password, authClientKey(r))
	if err != nil {
		writeAuthError(w, err)
		return
	}
	writeAuthSession(w, 200, session)
}

func (a *authAPI) me(w http.ResponseWriter, r *http.Request) {
	if a.store == nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	username, ok := a.store.Authenticate(bearerToken(r))
	if !ok {
		apiError(w, 401, "unauthorized")
		return
	}
	writeJSON(w, 200, map[string]string{"username": username})
}

func (a *authAPI) logout(w http.ResponseWriter, r *http.Request) {
	if a.store == nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if err := a.store.Logout(bearerToken(r)); err != nil {
		writeAuthError(w, err)
		return
	}
	w.WriteHeader(204)
}

// decodeAuthBody accepts one strict JSON object and nothing else.
func decodeAuthBody(w http.ResponseWriter, r *http.Request, value any) bool {
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, authBodyLimit))
	var excess *http.MaxBytesError
	if errors.As(err, &excess) {
		apiError(w, 413, "body_too_large")
		return false
	}
	if err != nil {
		apiError(w, 400, "invalid_request")
		return false
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if dec.Decode(value) != nil {
		apiError(w, 400, "invalid_request")
		return false
	}
	if dec.Decode(&struct{}{}) != io.EOF {
		apiError(w, 400, "invalid_request")
		return false
	}
	return true
}

func writeAuthSession(w http.ResponseWriter, status int, session auth.Session) {
	writeJSON(w, status, struct {
		Token    string `json:"token"`
		Username string `json:"username"`
	}{session.Token, session.Username})
}

func writeAuthError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, auth.ErrInvalidUsername):
		apiError(w, 400, "invalid_username")
	case errors.Is(err, auth.ErrInvalidPassword):
		apiError(w, 400, "invalid_password")
	case errors.Is(err, auth.ErrRegistrationClosed):
		apiError(w, 403, "registration_closed")
	case errors.Is(err, auth.ErrInviteRejected):
		apiError(w, 403, "invalid_invite")
	case errors.Is(err, auth.ErrUsernameTaken):
		apiError(w, 409, "username_taken")
	case errors.Is(err, auth.ErrSpaceReserved):
		// A data directory survives without an account: the name must not be re-registered onto
		// someone else's records.
		apiError(w, 409, "space_reserved")
	case errors.Is(err, auth.ErrInvalidCredentials):
		apiError(w, 401, "invalid_credentials")
	case errors.Is(err, auth.ErrTooManyAttempts):
		w.Header().Set("Retry-After", "60")
		apiError(w, 429, "too_many_attempts")
	case errors.Is(err, auth.ErrUnauthorized):
		apiError(w, 401, "unauthorized")
	default:
		apiError(w, 503, "storage_unavailable")
	}
}

// authClientKey scopes login failures to one account and one peer address. The address comes from
// the connection, never from a header a stranger can set.
func authClientKey(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}
