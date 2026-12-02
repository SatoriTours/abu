package httpapi

import (
	"abu.local/backend/internal/auth"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

const passwordChange = `{"currentPassword":"old pass","newPassword":" new pass "}`

func loginSecurityMember(t *testing.T, env *householdEnv, password string, want int) string {
	t.Helper()
	raw := apiRequest(t, env, "POST", "/api/auth/login", "", `{"username":"alice","password":"`+password+`"}`, want)
	if want != 200 {
		return ""
	}
	var result struct{ Token string }
	if json.Unmarshal([]byte(raw), &result) != nil || result.Token == "" {
		t.Fatal("no login token")
	}
	return result.Token
}
func TestAccountPasswordRotation(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "old pass")
	second := loginSecurityMember(t, env, "old pass", 200)
	bob := registerMember(t, env, "bob", "old pass")
	for _, tc := range []struct {
		body   string
		status int
		code   string
	}{
		{`{"currentPassword":"bad pass","newPassword":"new pass"}`, 401, "invalid_credentials"},
		{`{"currentPassword":"old pass","newPassword":"short"}`, 400, "invalid_password"},
		{`{"currentPassword":"old pass","newPassword":"new pass","username":"bob"}`, 400, "invalid_request"},
	} {
		if raw := apiRequest(t, env, "POST", "/api/auth/password", alice, tc.body, tc.status); !strings.Contains(raw, tc.code) {
			t.Fatal(raw)
		}
	}
	apiRequest(t, env, "POST", "/api/auth/password", alice, passwordChange, 204)
	apiRequest(t, env, "GET", "/api/auth/me", second, "", 401)
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	for _, token := range []string{alice, second} {
		apiRequest(t, env, "GET", "/api/auth/me", token, "", 401)
	}
	apiRequest(t, env, "GET", "/api/auth/me", bob, "", 200)
	loginSecurityMember(t, env, "old pass", 401)
	loginSecurityMember(t, env, " new pass ", 200)
}
func TestAccountSecurityRejectsOtherCredentialsAndLimitsPasswords(t *testing.T) {
	dev := strings.Repeat("d", 32)
	env := newHouseholdEnvOpts(t, t.TempDir(), nil, dev, auth.Options{Invite: householdTestInvite, MaxFailures: 1})
	alice := registerMember(t, env, "alice", "old pass")
	for _, token := range []string{"", dev, memberAppToken(t, env, alice)} {
		for _, route := range []struct{ method, path, body string }{{"GET", "/api/auth/sessions", ""}, {"DELETE", "/api/auth/sessions/unknown", ""}, {"POST", "/api/auth/password", passwordChange}} {
			apiRequest(t, env, route.method, route.path, token, route.body, 401)
		}
	}
	apiRequest(t, env, "POST", "/api/auth/password", alice, strings.Replace(passwordChange, "old pass", "bad pass", 1), 401)
	apiRequest(t, env, "POST", "/api/auth/password", alice, passwordChange, 429)
}
func TestAccountSessionRevocation(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "old pass")
	second := loginSecurityMember(t, env, "old pass", 200)
	bob := registerMember(t, env, "bob", "old pass")
	list := func(token string, want int) (current, other string) {
		t.Helper()
		raw := apiRequest(t, env, "GET", "/api/auth/sessions", token, "", 200)
		var body struct {
			Sessions []struct {
				ID                   string
				Current              bool
				CreatedAt, ExpiresAt time.Time
			}
		}
		dec := json.NewDecoder(strings.NewReader(raw))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&body); err != nil || len(body.Sessions) != want {
			t.Fatalf("session list: %v, count %d", err, len(body.Sessions))
		}
		for _, s := range body.Sessions {
			if s.ID == "" || s.CreatedAt.IsZero() || !s.ExpiresAt.After(s.CreatedAt) {
				t.Fatal("invalid session metadata")
			}
			apiRequest(t, env, "GET", "/api/auth/me", s.ID, "", 401)
			if s.Current {
				current = s.ID
			} else {
				other = s.ID
			}
		}
		if current == "" {
			t.Fatal("missing current session")
		}
		return
	}
	current, other := list(alice, 2)
	if other == "" || current == other {
		t.Fatal("missing other session")
	}
	bid, _ := list(bob, 1)
	if raw := apiRequest(t, env, "DELETE", "/api/auth/sessions/"+bid, alice, "", 404); !strings.Contains(raw, "session_not_found") {
		t.Fatal(raw)
	}
	apiRequest(t, env, "DELETE", "/api/auth/sessions/"+other, alice, "", 204)
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	if after, _ := list(alice, 1); after != current {
		t.Fatal("session id changed on reopen")
	}
	apiRequest(t, env, "GET", "/api/auth/me", second, "", 401)
	apiRequest(t, env, "GET", "/api/auth/me", bob, "", 200)
	apiRequest(t, env, "DELETE", "/api/auth/sessions/"+current, alice, "", 204)
	apiRequest(t, env, "GET", "/api/auth/me", alice, "", 401)
}
