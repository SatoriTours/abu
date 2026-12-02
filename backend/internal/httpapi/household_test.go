package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
)

const householdTestInvite = "household-test-invite-code"

// householdProvider answers every task and reply with the text of the newest message, so two
// accounts using the same task id still get visibly different results.
type householdProvider struct{}

func (householdProvider) Complete(_ context.Context, messages []model.Message) (string, error) {
	if len(messages) == 0 {
		return "", nil
	}
	return "answer: " + messages[len(messages)-1].Content, nil
}

type householdEnv struct {
	household *Household
	server    *httptest.Server
	store     *auth.Store
	dir       string
	cleanup   func()
}

// newHouseholdEnv wires the same root mux the command builds: public healthz, the auth endpoints
// and the household private router.
func newHouseholdEnv(t *testing.T, dir string, provider model.Completer, devToken string) *householdEnv {
	t.Helper()
	return newHouseholdEnvOpts(t, dir, provider, devToken, auth.Options{Invite: householdTestInvite, Iterations: 1000})
}

func newHouseholdEnvOpts(t *testing.T, dir string, provider model.Completer, devToken string, opts auth.Options, gmail ...*GmailConfig) *householdEnv {
	t.Helper()
	if opts.Iterations == 0 {
		opts.Iterations = 1000
	}
	if opts.SpaceRoot == "" {
		opts.SpaceRoot = filepath.Join(dir, "household")
	}
	store, err := auth.Open(filepath.Join(dir, "household", "accounts.json"), opts)
	if err != nil {
		t.Fatalf("open accounts: %v", err)
	}
	var legacy http.Handler
	var legacyTasks *TaskAPI
	if devToken != "" {
		space, err := NewSpace(dir, devToken, provider)
		if err != nil {
			t.Fatalf("open legacy space: %v", err)
		}
		legacy, legacyTasks = space.Handler, space.Tasks
	}
	var gc *GmailConfig
	if len(gmail) > 0 {
		gc = gmail[0]
	}
	household, private, err := NewHousehold(HouseholdConfig{
		Gmail: gc, Dir: dir, Now: opts.Now, Accounts: store, Provider: provider, Legacy: legacy, DevToken: devToken,
	})
	if err != nil {
		t.Fatalf("household: %v", err)
	}
	root := http.NewServeMux()
	root.Handle("/", NewHandler())
	root.Handle("/api/auth/", household.AuthAPI())
	root.HandleFunc("GET /oauth/gmail/callback", household.GmailCallback)
	root.Handle("/api/", private)
	server := httptest.NewServer(root)
	server.Client().Timeout = 10 * time.Second
	env := &householdEnv{household: household, server: server, store: store, dir: dir}
	var once sync.Once
	env.cleanup = func() {
		once.Do(func() {
			server.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			if err := household.Shutdown(ctx); err != nil {
				t.Error(err)
			}
			if legacyTasks != nil {
				if err := legacyTasks.Shutdown(ctx); err != nil {
					t.Error(err)
				}
			}
		})
	}
	t.Cleanup(env.cleanup)
	return env
}

func apiRequest(t *testing.T, env *householdEnv, method, path, token, body string, want int) string {
	t.Helper()
	status, raw, err := householdCall(env.server.Client(), env.server.URL, method, path, token, body)
	if err != nil {
		t.Fatal(err)
	}
	if status != want {
		t.Fatalf("%s %s: got %d %s, want %d", method, path, status, raw, want)
	}
	return raw
}

func householdCall(client *http.Client, base, method, path, token, body string) (int, string, error) {
	req, err := http.NewRequest(method, base+path, strings.NewReader(body))
	if err != nil {
		return 0, "", err
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := client.Do(req)
	if err != nil {
		return 0, "", err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	return resp.StatusCode, string(raw), err
}

func registerMember(t *testing.T, env *householdEnv, username, password string) string {
	t.Helper()
	body := fmt.Sprintf(`{"username":%q,"password":%q,"inviteCode":%q}`, username, password, householdTestInvite)
	raw := apiRequest(t, env, "POST", "/api/auth/register", "", body, 201)
	var session struct {
		Token    string
		Username string
	}
	if err := json.Unmarshal([]byte(raw), &session); err != nil || session.Token == "" {
		t.Fatalf("register response %q: %v", raw, err)
	}
	return session.Token
}

func TestHouseholdMembersAreIsolated(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, householdProvider{}, "")
	alice := registerMember(t, env, " Alice ", "correct horse")
	bob := registerMember(t, env, "Bob", "battery staple")

	// Each member starts with their own default role.
	for _, token := range []string{alice, bob} {
		if got := apiRequest(t, env, "GET", "/api/bots", token, "", 200); !strings.Contains(got, `"id":"abu"`) {
			t.Fatalf("missing default role: %s", got)
		}
	}

	// The same explicit role id in two accounts stays two records.
	role := `{"id":"leaf","name":"叶子","instructions":"leaf system","avatar":"leaf"}`
	apiRequest(t, env, "POST", "/api/bots", alice, role, 201)
	apiRequest(t, env, "POST", "/api/bots", bob, role, 201)
	apiRequest(t, env, "PUT", "/api/bots/leaf", bob, `{"name":"鲍勃的叶子","instructions":"bob only","avatar":"leaf","revision":1}`, 200)
	if got := apiRequest(t, env, "GET", "/api/bots", alice, "", 200); !strings.Contains(got, `"name":"叶子"`) || strings.Contains(got, "鲍勃的叶子") {
		t.Fatalf("role edit crossed accounts: %s", got)
	}

	// The same message id inside the same default session stays two messages.
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"default","content":"alice only"}`, 201)
	apiRequest(t, env, "POST", "/api/chat/messages", bob, `{"id":"default","content":"bob only"}`, 201)
	for _, tc := range []struct{ token, own, other string }{{alice, "alice only", "bob only"}, {bob, "bob only", "alice only"}} {
		got := apiRequest(t, env, "GET", "/api/chat/messages", tc.token, "", 200)
		if !strings.Contains(got, tc.own) || strings.Contains(got, tc.other) {
			t.Fatalf("history crossed accounts: %s", got)
		}
	}

	// The same session id stays two conversations.
	apiRequest(t, env, "POST", "/api/chat/sessions", alice, `{"id":"trip","title":"旅行"}`, 201)
	apiRequest(t, env, "POST", "/api/chat/sessions", bob, `{"id":"trip","title":"旅行"}`, 201)
	// Deleting one member's session leaves the other member's session untouched.
	apiRequest(t, env, "DELETE", "/api/chat/sessions/trip", alice, "", 200)
	if got := apiRequest(t, env, "GET", "/api/chat/sessions", bob, "", 200); !strings.Contains(got, `"id":"trip"`) {
		t.Fatalf("session delete crossed accounts: %s", got)
	}

	// Application data needs an application session and stays inside its own space.
	aliceApp := memberAppToken(t, env, alice)
	bobApp := memberAppToken(t, env, bob)
	apiRequest(t, env, "PUT", "/api/apps/personal-todo/data", aliceApp,
		`{"mutationId":"m1","baseRevision":0,"items":[{"id":"a","text":"alice todo","done":false}]}`, 200)
	if got := apiRequest(t, env, "GET", "/api/apps/personal-todo/data", aliceApp, "", 200); !strings.Contains(got, "alice todo") {
		t.Fatalf("application data missing: %s", got)
	}
	if got := apiRequest(t, env, "GET", "/api/apps/personal-todo/data", bobApp, "", 200); strings.Contains(got, "alice todo") || !strings.Contains(got, `"items":[]`) {
		t.Fatalf("application data crossed accounts: %s", got)
	}

	// The same task id runs once per account and keeps its own content and result.
	apiRequest(t, env, "POST", "/api/tasks", alice, `{"id":"t1","content":"alice task"}`, 201)
	apiRequest(t, env, "POST", "/api/tasks", bob, `{"id":"t1","content":"bob task"}`, 201)
	for _, tc := range []struct{ token, own, other string }{{alice, "alice task", "bob task"}, {bob, "bob task", "alice task"}} {
		got := waitMemberTask(t, env, tc.token, "t1")
		if !strings.Contains(got, tc.own) || strings.Contains(got, tc.other) {
			t.Fatalf("task crossed accounts: %s", got)
		}
	}

	// The files prove where every record went; the pre-account root stays empty.
	for _, username := range []string{"alice", "bob"} {
		if _, err := os.Stat(filepath.Join(dir, "household", username, "messages.json.sqlite")); err != nil {
			t.Fatalf("member space %s missing: %v", username, err)
		}
	}
	for _, name := range []string{"messages.json", "messages.json.sqlite", "bots.json", "tasks.json", "tasks.json.sqlite"} {
		if _, err := os.Stat(filepath.Join(dir, name)); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("account data leaked into the legacy root: %s", name)
		}
	}
}

func memberAppToken(t *testing.T, env *householdEnv, token string) string {
	t.Helper()
	raw := apiRequest(t, env, "POST", "/api/apps/personal-todo/session", token, "", 200)
	var issued struct {
		AppToken string
	}
	if err := json.Unmarshal([]byte(raw), &issued); err != nil || issued.AppToken == "" {
		t.Fatalf("application session %q: %v", raw, err)
	}
	return issued.AppToken
}

// waitTask polls one task until the worker settles it and returns the task view.
func waitMemberTask(t *testing.T, env *householdEnv, token, id string) string {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		status, raw, err := householdCall(env.server.Client(), env.server.URL, "GET", "/api/tasks/"+id, token, "")
		if err != nil || status != 200 {
			t.Fatalf("task %s: %d %s (%v)", id, status, raw, err)
		}
		var view struct {
			Task struct {
				Status string
				Result string
			}
		}
		if err := json.Unmarshal([]byte(raw), &view); err != nil {
			t.Fatalf("task view %q: %v", raw, err)
		}
		if view.Task.Status == "completed" {
			return raw
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("task %s did not settle", id)
	return ""
}

func TestHouseholdConcurrentSameIdentifiersStayIsolated(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")
	role := `{"id":"leaf","name":"叶子","instructions":"leaf system","avatar":"leaf"}`
	apiRequest(t, env, "POST", "/api/bots", alice, role, 201)
	apiRequest(t, env, "POST", "/api/bots", bob, role, 201)

	const rounds = 12
	var wg sync.WaitGroup
	errs := make(chan error, rounds*2)
	for i := 0; i < rounds; i++ {
		for _, member := range []struct{ token, content string }{{alice, "alice " + fmt.Sprint(i)}, {bob, "bob " + fmt.Sprint(i)}} {
			wg.Add(1)
			go func(token, content string, round int) {
				defer wg.Done()
				body := fmt.Sprintf(`{"id":"m%d","content":%q}`, round, content)
				status, raw, err := householdCall(env.server.Client(), env.server.URL, "POST", "/api/chat/messages", token, body)
				if err != nil {
					errs <- err
					return
				}
				if status != 201 {
					errs <- fmt.Errorf("write %q: %d %s", content, status, raw)
				}
			}(member.token, member.content, i)
		}
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
	for _, tc := range []struct{ token, own, other string }{{alice, "alice 11", "bob 11"}, {bob, "bob 11", "alice 11"}} {
		got := apiRequest(t, env, "GET", "/api/chat/messages", tc.token, "", 200)
		if !strings.Contains(got, tc.own) || strings.Contains(got, tc.other) {
			t.Fatalf("concurrent write crossed accounts: %s", got)
		}
	}
	for _, username := range []string{"alice", "bob"} {
		raw, err := diskRecords(filepath.Join(dir, "household", username, "messages.json"))
		if err != nil {
			t.Fatal(err)
		}
		if username == "alice" {
			if !strings.Contains(string(raw), "alice 11") || strings.Contains(string(raw), "bob 11") {
				t.Fatal("alice snapshot mixed accounts")
			}
			continue
		}
		if !strings.Contains(string(raw), "bob 11") || strings.Contains(string(raw), "alice 11") {
			t.Fatal("bob snapshot mixed accounts")
		}
	}
}

func TestHouseholdStreamingReplyStaysInsideMember(t *testing.T) {
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(_ context.Context, messages []model.Message) (string, error) {
		return "stream answer: " + messages[len(messages)-1].Content, nil
	}), "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"m1","content":"alice question"}`, 201)
	apiRequest(t, env, "POST", "/api/chat/messages", bob, `{"id":"m1","content":"bob question"}`, 201)

	stream := apiRequest(t, env, "POST", "/api/chat/replies/stream", alice, `{"messageId":"m1"}`, 200)
	if !strings.Contains(stream, "stream answer: alice question") {
		t.Fatalf("stream did not answer the member's own turn: %s", stream)
	}
	if strings.Contains(stream, "bob question") {
		t.Fatalf("stream leaked another member's turn: %s", stream)
	}
	events := parseSSE(stream)
	if len(events) == 0 || events[len(events)-1].name != "done" {
		t.Fatalf("stream did not finish: %s", stream)
	}
	// The stored history of each member holds only its own reply.
	if got := apiRequest(t, env, "GET", "/api/chat/messages", bob, "", 200); strings.Contains(got, "alice question") || !strings.Contains(got, "bob question") {
		t.Fatalf("reply crossed members: %s", got)
	}
}

func TestHouseholdGeneratedDraftsStayInsideMember(t *testing.T) {
	bundle, err := json.Marshal(map[string]string{
		"index.html": "<h1>draft</h1>", "app.css": "body{}", "app.js": "console.log(1)",
	})
	if err != nil {
		t.Fatal(err)
	}
	env := newHouseholdEnv(t, t.TempDir(), taskProviderFunc(func(context.Context, []model.Message) (string, error) {
		return string(bundle), nil
	}), "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")
	request := `{"id":"draft","botId":"abu","appId":"gen-counter","name":"Counter","request":"Build counter","baseVersion":0}`
	apiRequest(t, env, "POST", "/api/app-drafts", alice, request, 201)

	if got := apiRequest(t, env, "GET", "/api/app-drafts", bob, "", 200); !strings.Contains(got, `"jobs":[]`) {
		t.Fatalf("another member's draft was listed: %s", got)
	}
	apiRequest(t, env, "GET", "/api/app-drafts/draft", bob, "", 404)
	if got := apiRequest(t, env, "GET", "/api/app-drafts", alice, "", 200); !strings.Contains(got, `"id":"draft"`) {
		t.Fatalf("own draft missing: %s", got)
	}
}

func TestHouseholdBuildsOneSpacePerAccountUnderConcurrentFirstUse(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")

	const writers = 8
	var wg sync.WaitGroup
	errs := make(chan error, writers*2)
	// Every request below is the first use of its account's space, so a duplicate open would
	// lose records or read a half-written snapshot.
	for _, member := range []struct{ token, prefix string }{{alice, "alice"}, {bob, "bob"}} {
		for i := 0; i < writers; i++ {
			wg.Add(1)
			go func(token, prefix string, round int) {
				defer wg.Done()
				body := fmt.Sprintf(`{"id":"m%d","content":%q}`, round, prefix+" "+fmt.Sprint(round))
				status, raw, err := householdCall(env.server.Client(), env.server.URL, "POST", "/api/chat/messages", token, body)
				if err != nil {
					errs <- err
					return
				}
				if status != 201 {
					errs <- fmt.Errorf("%s write %d: %d %s", prefix, round, status, raw)
				}
			}(member.token, member.prefix, i)
		}
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
	for _, tc := range []struct{ token, own, other string }{{alice, "alice 7", "bob 7"}, {bob, "bob 7", "alice 7"}} {
		got := apiRequest(t, env, "GET", "/api/chat/messages?limit=200", tc.token, "", 200)
		if !strings.Contains(got, tc.own) || strings.Contains(got, tc.other) {
			t.Fatalf("concurrent first use crossed accounts: %s", got)
		}
	}
}

func TestHouseholdRegistrationRefusesLeftoverSpaceDirectory(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "correct horse")
	// A directory that survived a lost or older account snapshot.
	space := filepath.Join(dir, "household", "carol")
	if err := os.MkdirAll(space, 0700); err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(space, "app-personal-todo.json")
	const content = `{"note":"carol old data"}`
	if err := os.WriteFile(marker, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	apiRequest(t, env, "POST", "/api/auth/register", "", authBody("carol", "another password", householdTestInvite), 409)
	// The name was not registered, so it cannot log in either.
	apiRequest(t, env, "POST", "/api/auth/login", "", loginBody("carol", "another password"), 401)
	if raw, err := os.ReadFile(marker); err != nil || string(raw) != content {
		t.Fatalf("leftover space was modified: %q (%v)", raw, err)
	}
	// The healthy member is unaffected.
	apiRequest(t, env, "GET", "/api/bots", alice, "", 200)
}

func TestHouseholdDevelopmentTokenStaysOutOfMemberSpaces(t *testing.T) {
	dir := t.TempDir()
	const devToken = "01234567890123456789012345678901"
	env := newHouseholdEnv(t, dir, nil, devToken)
	alice := registerMember(t, env, "alice", "correct horse")

	// The legacy space still answers its own token and keeps its own records.
	apiRequest(t, env, "POST", "/api/chat/messages", devToken, `{"id":"legacy","content":"legacy only"}`, 201)
	if got := apiRequest(t, env, "GET", "/api/chat/messages", devToken, "", 200); !strings.Contains(got, "legacy only") {
		t.Fatalf("legacy space lost its data: %s", got)
	}
	// A member never sees the legacy record and the token never sees the member record.
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"member","content":"member only"}`, 201)
	if got := apiRequest(t, env, "GET", "/api/chat/messages", alice, "", 200); strings.Contains(got, "legacy only") {
		t.Fatalf("member read the legacy space: %s", got)
	}
	if got := apiRequest(t, env, "GET", "/api/chat/messages", devToken, "", 200); strings.Contains(got, "member only") {
		t.Fatalf("development token read a member space: %s", got)
	}
	// The development token is not an account session.
	apiRequest(t, env, "GET", "/api/auth/me", devToken, "", 401)
	// And nothing works without a token.
	for _, path := range []string{"/api/bots", "/api/chat/messages", "/api/tasks", "/api/apps"} {
		apiRequest(t, env, "GET", path, "", "", 401)
		apiRequest(t, env, "GET", path, "not-a-session", "", 401)
	}
}

func TestHouseholdMemberSpaceFailureDoesNotBlockOthers(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")
	// Damage only alice's store before her space is opened.
	if err := os.MkdirAll(filepath.Join(dir, "household", "alice"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "household", "alice", "bots.json"), []byte("{broken"), 0600); err != nil {
		t.Fatal(err)
	}
	apiRequest(t, env, "GET", "/api/bots", alice, "", 503)
	apiRequest(t, env, "POST", "/api/chat/messages", bob, `{"id":"ok","content":"bob works"}`, 201)
	if got := apiRequest(t, env, "GET", "/api/chat/messages", bob, "", 200); !strings.Contains(got, "bob works") {
		t.Fatalf("healthy member blocked: %s", got)
	}
	// The damaged snapshot is left exactly as found.
	if raw, err := os.ReadFile(filepath.Join(dir, "household", "alice", "bots.json")); err != nil || string(raw) != "{broken" {
		t.Fatalf("damaged snapshot was rewritten: %q (%v)", raw, err)
	}
}

func TestPendingDeleteAndMissingTaskDBRefuseOnlyAffectedMember(t *testing.T) {
	dir := t.TempDir()
	var calls atomic.Int32
	env := newHouseholdEnv(t, dir, taskProviderFunc(func(context.Context, []model.Message) (string, error) { calls.Add(1); return "unexpected", nil }), "")
	alice := registerMember(t, env, "alice", "correct horse")
	bob := registerMember(t, env, "bob", "battery staple")
	// Seed a closed space before the household first opens it.
	home := filepath.Join(dir, "household", "alice")
	seed, err := NewSpace(home, testToken, nil)
	if err != nil {
		t.Fatal(err)
	}
	generatedCall(t, seed.Handler, "POST", "/api/bots", testToken, `{"id":"writer","name":"Writer","instructions":"","avatar":"leaf"}`, 201)
	if err := seed.Shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
	intent := filepath.Join(home, botDeletePendingName)
	const pending = `{"botId":"writer"}`
	if err := os.WriteFile(intent, []byte(pending), 0600); err != nil {
		t.Fatal(err)
	}
	db := filepath.Join(home, "tasks.json.sqlite")
	if err := os.Rename(db, db+".saved"); err != nil {
		t.Fatal(err)
	}
	apiRequest(t, env, "POST", "/api/chat/messages", alice, `{"id":"ack","botId":"writer","content":"not accepted"}`, 503)
	apiRequest(t, env, "POST", "/api/chat/replies", alice, `{"messageId":"ack","botId":"writer"}`, 503)
	apiRequest(t, env, "POST", "/api/chat/messages", bob, `{"id":"ack","content":"accepted"}`, 201)
	if calls.Load() != 0 {
		t.Fatal("unexpected model dispatch")
	}
	assertNoSpaceFD(t, home)
	if raw, err := os.ReadFile(intent); err != nil || string(raw) != pending {
		t.Fatal("intent changed", err)
	}
	env.cleanup()
	if err := os.Rename(db+".saved", db); err != nil {
		t.Fatal(err)
	}
	s, err := NewSpace(home, testToken, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Shutdown(context.Background())
	generatedCall(t, s.Handler, "GET", "/api/chat/messages?botId=writer", testToken, "", 404)
	generatedCall(t, s.Handler, "GET", "/api/tasks", testToken, "", 200)
	if _, err := os.Stat(intent); !os.IsNotExist(err) {
		t.Fatal("intent not recovered", err)
	}
}
