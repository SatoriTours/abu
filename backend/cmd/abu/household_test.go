package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

const householdInviteFixture = "household-fixture-invite"

func startHouseholdServer(t *testing.T, cfg serverConfig) (*server, *httptest.Server) {
	t.Helper()
	srv, err := newServer(cfg)
	if err != nil {
		t.Fatalf("new server: %v", err)
	}
	web := httptest.NewServer(srv.handler)
	web.Client().Timeout = 5 * time.Second
	t.Cleanup(func() {
		web.Close()
		if err := shutdownStores(srv); err != nil {
			t.Error(err)
		}
	})
	return srv, web
}

// callStatus sends one request and reports the status; a 204 response carries no body to decode.
func callStatus(t *testing.T, web *httptest.Server, method, path, token, body string) int {
	t.Helper()
	req, err := http.NewRequest(method, web.URL+path, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := web.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	return resp.StatusCode
}

func registerMemberViaServer(t *testing.T, web *httptest.Server, username, password string) string {
	t.Helper()
	body := fmt.Sprintf(`{"username":%q,"password":%q,"inviteCode":%q}`, username, password, householdInviteFixture)
	raw := devRequest(t, web, "POST", "/api/auth/register", "", body, 201)
	var session struct {
		Token    string
		Username string
	}
	if err := json.Unmarshal([]byte(raw), &session); err != nil || session.Token == "" {
		t.Fatalf("register response %q: %v", raw, err)
	}
	return session.Token
}

func TestHouseholdServerStartsEmptyAndTwoMembersChat(t *testing.T) {
	dir := t.TempDir()
	_, web := startHouseholdServer(t, serverConfig{dataDir: dir, invite: householdInviteFixture})

	devRequest(t, web, "GET", "/healthz", "", "", 200)
	alice := registerMemberViaServer(t, web, "Alice", "correct horse")
	bob := registerMemberViaServer(t, web, "bob", "battery staple")
	devRequest(t, web, "POST", "/api/chat/messages", alice, `{"id":"m1","content":"hi from alice"}`, 201)
	devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"m1","content":"hi from bob"}`, 201)

	for _, tc := range []struct{ token, own, other string }{{alice, "hi from alice", "hi from bob"}, {bob, "hi from bob", "hi from alice"}} {
		got := devRequest(t, web, "GET", "/api/chat/messages", tc.token, "", 200)
		if !strings.Contains(got, tc.own) || strings.Contains(got, tc.other) {
			t.Fatalf("history crossed members: %s", got)
		}
	}
	// Each member owns a directory; the pre-account root stays empty.
	for _, path := range []string{
		filepath.Join(dir, "household", "alice", "messages.json.sqlite"),
		filepath.Join(dir, "household", "bob", "messages.json.sqlite"),
	} {
		if _, err := os.Stat(path); err != nil {
			t.Fatalf("missing member snapshot %s: %v", path, err)
		}
	}
	if _, err := os.Stat(filepath.Join(dir, "messages.json.sqlite")); err == nil {
		t.Fatal("member data was written into the pre-account root")
	}
}

func TestHouseholdServerRestartKeepsDataAndLogout(t *testing.T) {
	dir := t.TempDir()
	first, firstWeb := startHouseholdServer(t, serverConfig{dataDir: dir, invite: householdInviteFixture})
	alice := registerMemberViaServer(t, firstWeb, "alice", "correct horse")
	devRequest(t, firstWeb, "POST", "/api/chat/messages", alice, `{"id":"m1","content":"kept across restart"}`, 201)
	second, secondWeb := startHouseholdServer(t, serverConfig{dataDir: dir, invite: ""})

	// The old session and the stored chat survive the restart; registration is closed now.
	devRequest(t, secondWeb, "GET", "/api/auth/me", alice, "", 200)
	if got := devRequest(t, secondWeb, "GET", "/api/chat/messages", alice, "", 200); !strings.Contains(got, "kept across restart") {
		t.Fatalf("chat lost on restart: %s", got)
	}
	devRequest(t, secondWeb, "POST", "/api/auth/register", "",
		fmt.Sprintf(`{"username":"bob","password":"battery staple","inviteCode":%q}`, householdInviteFixture), 403)
	if status := callStatus(t, secondWeb, "POST", "/api/auth/logout", alice, ""); status != 204 {
		t.Fatalf("logout status = %d", status)
	}
	devRequest(t, secondWeb, "GET", "/api/chat/messages", alice, "", 401)
	// A password login reopens the same space, and the first server instance no longer matters.
	raw := devRequest(t, secondWeb, "POST", "/api/auth/login", "", `{"username":"alice","password":"correct horse"}`, 200)
	var session struct{ Token string }
	if err := json.Unmarshal([]byte(raw), &session); err != nil || session.Token == "" {
		t.Fatalf("login response %q: %v", raw, err)
	}
	if got := devRequest(t, secondWeb, "GET", "/api/chat/messages", session.Token, "", 200); !strings.Contains(got, "kept across restart") {
		t.Fatalf("login opened a different space: %s", got)
	}
	_ = first
	_ = second
}

func TestHouseholdServerRefusesSpaceWithoutAccountSnapshot(t *testing.T) {
	dir := t.TempDir()
	space := filepath.Join(dir, "household", "bob")
	if err := os.MkdirAll(space, 0700); err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(space, "messages.json")
	const content = `[{"id":"old","content":"old member data"}]`
	if err := os.WriteFile(marker, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := newServer(serverConfig{dataDir: dir, invite: householdInviteFixture}); err == nil {
		t.Fatal("server started although a space directory has no account")
	}
	if raw, err := os.ReadFile(marker); err != nil || string(raw) != content {
		t.Fatalf("leftover space was modified: %q (%v)", raw, err)
	}
	if _, err := os.Stat(filepath.Join(dir, "household", "accounts.json")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a fresh account snapshot was written over the leftover space")
	}
}

func TestHouseholdServerRefusesSpaceMissingFromSnapshot(t *testing.T) {
	dir := t.TempDir()
	_, web := startHouseholdServer(t, serverConfig{dataDir: dir, invite: householdInviteFixture})
	alice := registerMemberViaServer(t, web, "alice", "correct horse")
	devRequest(t, web, "POST", "/api/chat/messages", alice, `{"id":"m1","content":"alice keeps this"}`, 201)
	aliceDir := filepath.Join(dir, "household", "alice")
	aliceChat, err := os.ReadFile(filepath.Join(aliceDir, "messages.json.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	accountsPath := filepath.Join(dir, "household", "accounts.json")
	accounts, err := os.ReadFile(accountsPath)
	if err != nil {
		t.Fatal(err)
	}
	// An older snapshot (or a restore from before bob joined) plus bob's leftover space.
	bobDir := filepath.Join(dir, "household", "bob")
	if err := os.MkdirAll(bobDir, 0700); err != nil {
		t.Fatal(err)
	}
	bobMarker := filepath.Join(bobDir, "tasks.json")
	const bobData = `[{"id":"t1","content":"bob keeps this"}]`
	if err := os.WriteFile(bobMarker, []byte(bobData), 0600); err != nil {
		t.Fatal(err)
	}

	if _, err := newServer(serverConfig{dataDir: dir, invite: householdInviteFixture}); err == nil {
		t.Fatal("server started although a space directory is missing from the snapshot")
	}
	for path, want := range map[string]string{
		filepath.Join(aliceDir, "messages.json.sqlite"): string(aliceChat),
		bobMarker:    bobData,
		accountsPath: string(accounts),
	} {
		raw, err := os.ReadFile(path)
		if err != nil || string(raw) != want {
			t.Fatalf("leftover data changed: %s (%v)", path, err)
		}
	}
}

func TestHouseholdServerKeepsDevelopmentSpaceSeparate(t *testing.T) {
	dir := t.TempDir()
	_, web := startHouseholdServer(t, serverConfig{
		dataDir: dir, invite: householdInviteFixture, devToken: fixtureToken,
	})
	// The pre-account developer routes keep working exactly as before.
	devRequest(t, web, "GET", "/api/bots", fixtureToken, "", 200)
	devRequest(t, web, "GET", "/api/apps", fixtureToken, "", 200)
	devRequest(t, web, "POST", "/api/chat/messages", fixtureToken, `{"id":"legacy","content":"legacy data"}`, 201)

	alice := registerMemberViaServer(t, web, "alice", "correct horse")
	if got := devRequest(t, web, "GET", "/api/chat/messages", alice, "", 200); strings.Contains(got, "legacy data") {
		t.Fatalf("member read the development space: %s", got)
	}
	devRequest(t, web, "POST", "/api/chat/messages", alice, `{"id":"member","content":"member data"}`, 201)
	if got := devRequest(t, web, "GET", "/api/chat/messages", fixtureToken, "", 200); strings.Contains(got, "member data") {
		t.Fatalf("development token read a member space: %s", got)
	}
	devRequest(t, web, "GET", "/api/auth/me", fixtureToken, "", 401)
}

func TestHouseholdServerUsesConfiguredModelPerMember(t *testing.T) {
	provider := fixtureModel(func(_ context.Context, messages []model.Message) (string, error) {
		if len(messages) == 0 {
			return "", nil
		}
		return "answer: " + messages[len(messages)-1].Content, nil
	})
	_, web := startHouseholdServer(t, serverConfig{
		dataDir: t.TempDir(), invite: householdInviteFixture, provider: provider,
	})
	alice := registerMemberViaServer(t, web, "alice", "correct horse")
	bob := registerMemberViaServer(t, web, "bob", "battery staple")
	devRequest(t, web, "POST", "/api/tasks", alice, `{"id":"t1","content":"alice task"}`, 201)
	devRequest(t, web, "POST", "/api/tasks", bob, `{"id":"t1","content":"bob task"}`, 201)
	for _, tc := range []struct{ token, own, other string }{{alice, "alice task", "bob task"}, {bob, "bob task", "alice task"}} {
		deadline := time.Now().Add(5 * time.Second)
		settled := false
		for time.Now().Before(deadline) {
			var view struct {
				Task struct {
					Status string
					Result string
				}
			}
			raw := devRequest(t, web, "GET", "/api/tasks/t1", tc.token, "", 200)
			if err := json.Unmarshal([]byte(raw), &view); err != nil {
				t.Fatalf("task view %q: %v", raw, err)
			}
			if view.Task.Status == "completed" {
				if strings.Contains(view.Task.Result, tc.own) == false || strings.Contains(view.Task.Result, tc.other) {
					t.Fatalf("task result crossed members: %s", raw)
				}
				settled = true
				break
			}
			time.Sleep(10 * time.Millisecond)
		}
		if !settled {
			t.Fatal("task did not settle")
		}
	}
}

func TestHouseholdServerRefusesUnsafeConfiguration(t *testing.T) {
	dir := t.TempDir()
	if _, err := newServer(serverConfig{dataDir: dir, invite: "short"}); err == nil {
		t.Fatal("a short invite code was accepted")
	}
	if _, err := tlsFiles("only-cert.pem", ""); err == nil {
		t.Fatal("half a TLS pair was accepted")
	}
	if pair, err := tlsFiles("", ""); err != nil || pair != nil {
		t.Fatalf("no TLS pair: %v %v", pair, err)
	}
	// A damaged account snapshot stops the start instead of guessing accounts.
	if err := os.MkdirAll(filepath.Join(dir, "household"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "household", "accounts.json"), []byte("{broken"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := newServer(serverConfig{dataDir: dir, invite: householdInviteFixture}); err == nil {
		t.Fatal("a damaged account snapshot was accepted")
	}
	if raw, err := os.ReadFile(filepath.Join(dir, "household", "accounts.json")); err != nil || string(raw) != "{broken" {
		t.Fatal("the damaged snapshot was rewritten")
	}
}

func TestLegacyRecoveryBlocksOnlyTheDevelopmentToken(t *testing.T) {
	dir := t.TempDir()
	cfg := serverConfig{devToken: fixtureToken, invite: householdInviteFixture, dataDir: dir}
	const writer = `{"id":"writer","name":"Writer","instructions":"","avatar":"leaf"}`
	const password = "local synthetic password"
	// Each phase starts and shuts down the actual production combination before the next.
	t.Run("healthy", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		registerMemberViaServer(t, web, "alice", password)
		devRequest(t, web, "POST", "/api/bots", fixtureToken, writer, 201)
	})
	intent := filepath.Join(dir, ".bot-delete.pending")
	const pending = `{"botId":"writer"}`
	if err := os.WriteFile(intent, []byte(pending), 0600); err != nil {
		t.Fatal(err)
	}
	db := filepath.Join(dir, "tasks.json.sqlite")
	if err := os.Rename(db, db+".held"); err != nil {
		t.Fatal(err)
	}
	t.Run("legacy-blocked", func(t *testing.T) {
		srv, web := startHouseholdServer(t, cfg)
		if srv.legacySpace != nil {
			t.Fatal("unopened legacy space registered for shutdown")
		}
		if got := callStatus(t, web, "GET", "/healthz", "", ""); got != 200 {
			t.Fatal("health", got)
		}
		raw := devRequest(t, web, "POST", "/api/auth/login", "", fmt.Sprintf(`{"username":"alice","password":%q}`, password), 200)
		var member struct{ Token string }
		if err := json.Unmarshal([]byte(raw), &member); err != nil || member.Token == "" {
			t.Fatal("login", err)
		}
		devRequest(t, web, "POST", "/api/chat/messages", member.Token, `{"id":"ack","content":"member only"}`, 201)
		if got := devRequest(t, web, "GET", "/api/chat/messages", member.Token, "", 200); !strings.Contains(got, "member only") {
			t.Fatal("member write unreachable")
		}
		const app = "/api/apps/personal-todo"
		const data = app + "/data"
		const asset = app + "/versions/v1/assets/index.html"
		raw = devRequest(t, web, "POST", app+"/session", member.Token, "", 200)
		var session struct{ AppToken string }
		if err := json.Unmarshal([]byte(raw), &session); err != nil || session.AppToken == "" {
			t.Fatal("app session", err)
		}
		devRequest(t, web, "PUT", data, session.AppToken, `{"mutationId":"save","baseRevision":0,"items":[{"id":"m","text":"member todo","done":false}]}`, 200)
		if got := devRequest(t, web, "GET", data, session.AppToken, "", 200); !strings.Contains(got, "member todo") {
			t.Fatal("scoped data missing")
		}
		if got := callStatus(t, web, "GET", asset, member.Token, ""); got != 200 {
			t.Fatal("member asset", got)
		}
		devRequest(t, web, "GET", "/api/chat/messages", session.AppToken, "", 401)
		for _, path := range []string{"/api/chat/messages", data, asset, "/api/generated-apps/gen-sample/data"} {
			if got := devRequest(t, web, "GET", path, fixtureToken, "", 503); !strings.Contains(got, "storage_unavailable") || strings.Contains(got, "member") {
				t.Fatal("wrong legacy failure", got)
			}
			devRequest(t, web, "GET", path, "bad-token", "", 401)
			devRequest(t, web, "GET", path, "", "", 401)
		}
		if got, err := os.ReadFile(intent); err != nil || string(got) != pending {
			t.Fatal("pending intent changed", err)
		}
	})
	if err := os.Rename(db+".held", db); err != nil {
		t.Fatal(err)
	}
	t.Run("recovered", func(t *testing.T) {
		srv, web := startHouseholdServer(t, cfg)
		if srv.legacySpace == nil {
			t.Fatal("healthy space still refused")
		}
		devRequest(t, web, "GET", "/api/tasks", fixtureToken, "", 200)
		devRequest(t, web, "GET", "/api/chat/messages?botId=writer", fixtureToken, "", 404)
		if _, err := os.Stat(intent); !os.IsNotExist(err) {
			t.Fatal("intent not settled", err)
		}
	})
}
