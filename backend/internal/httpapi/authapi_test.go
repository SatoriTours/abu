package httpapi

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/auth"
)

type authSession struct {
	Token    string
	Username string
}

func decodeAuthSession(t *testing.T, raw string) authSession {
	t.Helper()
	var session authSession
	if err := json.Unmarshal([]byte(raw), &session); err != nil || session.Token == "" || session.Username == "" {
		t.Fatalf("session response %q: %v", raw, err)
	}
	return session
}

func authBody(username, password, invite string) string {
	return fmt.Sprintf(`{"username":%q,"password":%q,"inviteCode":%q}`, username, password, invite)
}

// loginBody builds the login request used across these tests.
func loginBody(username, password string) string {
	return fmt.Sprintf(`{"username":%q,"password":%q}`, username, password)
}

func TestAuthEndpointsRegisterLoginMeLogout(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), nil, "")
	raw := apiRequest(t, env, "POST", "/api/auth/register", "", authBody(" Alice ", "correct horse", householdTestInvite), 201)
	session := decodeAuthSession(t, raw)
	if session.Username != "alice" {
		t.Fatalf("username = %q, want alice", session.Username)
	}
	for _, secret := range []string{"correct horse", householdTestInvite} {
		if strings.Contains(raw, secret) {
			t.Fatalf("response echoed %q", secret)
		}
	}
	// The fresh session reaches the private API of this account only.
	apiRequest(t, env, "GET", "/api/bots", session.Token, "", 200)
	me := apiRequest(t, env, "GET", "/api/auth/me", session.Token, "", 200)
	var current struct{ Username string }
	if err := json.Unmarshal([]byte(me), &current); err != nil || current.Username != "alice" {
		t.Fatalf("me = %q (%v)", me, err)
	}

	// A second registration of the same name conflicts, in any case or spacing.
	apiRequest(t, env, "POST", "/api/auth/register", "", authBody("ALICE", "different password", householdTestInvite), 409)

	login := decodeAuthSession(t, apiRequest(t, env, "POST", "/api/auth/login", "", loginBody(" Alice", "correct horse"), 200))
	if login.Token == session.Token {
		t.Fatal("login reused the registration session")
	}
	for _, path := range []string{"/api/auth/me", "/api/chat/messages", "/api/bots"} {
		apiRequest(t, env, "GET", path, login.Token, "", 200)
	}

	// Logout revokes exactly that session with an empty 204 body.
	if got := apiRequest(t, env, "POST", "/api/auth/logout", login.Token, "", 204); got != "" {
		t.Fatalf("logout body = %q", got)
	}
	apiRequest(t, env, "GET", "/api/auth/me", login.Token, "", 401)
	apiRequest(t, env, "GET", "/api/chat/messages", login.Token, "", 401)
	apiRequest(t, env, "GET", "/api/auth/me", session.Token, "", 200)
	apiRequest(t, env, "POST", "/api/auth/logout", login.Token, "", 401)

	// Anything else is rejected before an account is touched.
	apiRequest(t, env, "POST", "/api/auth/logout", "not-a-session", "", 401)
	apiRequest(t, env, "GET", "/api/auth/me", "not-a-session", "", 401)
	apiRequest(t, env, "GET", "/api/auth/me", "", "", 401)
	for _, body := range []string{
		"",
		"[]",
		`{"username":"alice","password":"correct horse","admin":true}`,
		`{"username":"alice","password":"correct horse"} trailing`,
	} {
		apiRequest(t, env, "POST", "/api/auth/login", "", body, 400)
	}
	apiRequest(t, env, "POST", "/api/auth/register", "", `{"username":"alice"}`, 400)
	apiRequest(t, env, "POST", "/api/auth/register", "", authBody("ab", "correct horse", householdTestInvite), 400)
	apiRequest(t, env, "POST", "/api/auth/register", "", authBody("bob", "short", householdTestInvite), 400)
	apiRequest(t, env, "POST", "/api/auth/register", "", authBody("bob", "correct horse", "wrong invite"), 403)
	apiRequest(t, env, "POST", "/api/auth/register", "", authBody("bob", strings.Repeat("x", 5000), householdTestInvite), 413)
	apiRequest(t, env, "GET", "/api/auth/register", "", "", 405)
	// A wrong password is one uniform rejection, whether or not the account exists.
	for _, body := range []string{
		loginBody("alice", "wrong password"),
		loginBody("nobody", "correct horse"),
	} {
		if got := apiRequest(t, env, "POST", "/api/auth/login", "", body, 401); !strings.Contains(got, "invalid_credentials") {
			t.Fatalf("login rejection = %q", got)
		}
	}
	// The rejected attempts left the account working.
	apiRequest(t, env, "POST", "/api/auth/login", "", loginBody("alice", "correct horse"), 200)
}

func TestAuthLoginIsRateLimited(t *testing.T) {
	env := newHouseholdEnvOpts(t, t.TempDir(), nil, "", auth.Options{
		Invite: householdTestInvite, Iterations: 1000, MaxFailures: 3, FailureWindow: time.Minute,
	})
	registerMember(t, env, "alice", "correct horse")
	registerMember(t, env, "bob", "battery staple")
	wrong := loginBody("alice", "wrong password")
	for i := 0; i < 3; i++ {
		status, raw, err := householdCall(env.server.Client(), env.server.URL, "POST", "/api/auth/login", "", wrong)
		if err != nil || status != 401 {
			t.Fatalf("failure %d: %d %s (%v)", i, status, raw, err)
		}
	}
	status, raw, err := householdCall(env.server.Client(), env.server.URL, "POST", "/api/auth/login", "", loginBody("alice", "correct horse"))
	if err != nil || status != 429 || !strings.Contains(raw, "too_many_attempts") {
		t.Fatalf("rate limit did not engage: %d %s (%v)", status, raw, err)
	}
	// Another account is unaffected.
	apiRequest(t, env, "POST", "/api/auth/login", "", loginBody("bob", "battery staple"), 200)
}

func TestAuthRegistrationClosedStillAllowsLogin(t *testing.T) {
	dir := t.TempDir()
	first := newHouseholdEnv(t, dir, nil, "")
	token := registerMember(t, first, "alice", "correct horse")
	first.cleanup()

	// The same directory, served with no invite code configured.
	closed := newHouseholdEnvOpts(t, dir, nil, "", auth.Options{Iterations: 1000})
	apiRequest(t, closed, "POST", "/api/auth/register", "", authBody("bob", "battery staple", householdTestInvite), 403)
	login := decodeAuthSession(t, apiRequest(t, closed, "POST", "/api/auth/login", "", loginBody("alice", "correct horse"), 200))
	apiRequest(t, closed, "GET", "/api/bots", login.Token, "", 200)
	// The session minted before the restart still opens the same space.
	apiRequest(t, closed, "GET", "/api/bots", token, "", 200)
}

func TestHouseholdSessionsSurviveRestart(t *testing.T) {
	dir := t.TempDir()
	first := newHouseholdEnv(t, dir, nil, "")
	token := registerMember(t, first, "alice", "correct horse")
	apiRequest(t, first, "POST", "/api/chat/messages", token, `{"id":"kept","content":"survives"}`, 201)
	first.cleanup()

	restarted := newHouseholdEnv(t, dir, nil, "")
	if got := apiRequest(t, restarted, "GET", "/api/auth/me", token, "", 200); !strings.Contains(got, "alice") {
		t.Fatalf("session lost on restart: %s", got)
	}
	if got := apiRequest(t, restarted, "GET", "/api/chat/messages", token, "", 200); !strings.Contains(got, "survives") {
		t.Fatalf("chat lost on restart: %s", got)
	}
	// A password login after the restart opens the same space.
	login := decodeAuthSession(t, apiRequest(t, restarted, "POST", "/api/auth/login", "", loginBody("alice", "correct horse"), 200))
	if got := apiRequest(t, restarted, "GET", "/api/chat/messages", login.Token, "", 200); !strings.Contains(got, "survives") {
		t.Fatalf("login opened a different space: %s", got)
	}
	apiRequest(t, restarted, "POST", "/api/auth/logout", token, "", 204)
	apiRequest(t, restarted, "GET", "/api/chat/messages", token, "", 401)
}

func TestHouseholdHealthStaysPublic(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), nil, "")
	status, raw, err := householdCall(env.server.Client(), env.server.URL, "GET", "/healthz", "", "")
	if err != nil || status != 200 || !strings.Contains(raw, "ok") {
		t.Fatalf("healthz: %d %s (%v)", status, raw, err)
	}
}
