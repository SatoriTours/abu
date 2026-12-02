package httpapi

import (
	"abu.local/backend/internal/model"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const deleteAccountPath = "/api/auth/delete-account"
const deleteAlice = `{"currentPassword":"old pass","confirmUsername":"alice"}`

func TestAccountDeletionErasesOnlyOwnedSpace(t *testing.T) {
	dir := t.TempDir()
	dev := strings.Repeat("x", 32)
	env := newHouseholdEnv(t, dir, nil, dev)
	alice := registerMember(t, env, "alice", "old pass")
	second := loginSecurityMember(t, env, "old pass", 200)
	bob := registerMember(t, env, "bob", "old pass")
	page := memberAppToken(t, env, alice)
	bobPage := memberAppToken(t, env, bob)
	path := filepath.Join(dir, "household", "alice")
	// Also cover the retired JSON snapshots and external files reachable only through a symlink.
	sentinel := filepath.Join(dir, "external")
	if e := os.WriteFile(sentinel, []byte("untouched"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink(sentinel, filepath.Join(path, "external-link")); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(filepath.Join(path, "old.json"), []byte("private"), 0600); e != nil {
		t.Fatal(e)
	}
	for _, token := range []string{dev, page, ""} {
		apiRequest(t, env, "POST", deleteAccountPath, token, deleteAlice, 401)
	}
	for _, tc := range []struct {
		body   string
		status int
		code   string
	}{
		{strings.Replace(deleteAlice, "old pass", "bad pass", 1), 401, "invalid_credentials"},
		{strings.Replace(deleteAlice, "alice", "bob", 1), 400, "confirmation_mismatch"},
	} {
		if raw := apiRequest(t, env, "POST", deleteAccountPath, alice, tc.body, tc.status); !strings.Contains(raw, tc.code) {
			t.Fatal(raw)
		}
	}
	apiRequest(t, env, "POST", deleteAccountPath, alice, deleteAlice, 204)
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("private directory still present: %v", err)
	}
	if raw, err := os.ReadFile(sentinel); err != nil || string(raw) != "untouched" {
		t.Fatal("followed external link")
	}
	apiRequest(t, env, "GET", "/api/auth/me", second, "", 401)
	apiRequest(t, env, "GET", "/api/apps/personal-todo/data", page, "", 401)
	apiRequest(t, env, "GET", "/api/apps/personal-todo/data", bobPage, "", 200)
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	apiRequest(t, env, "GET", "/api/auth/me", alice, "", 401)
	apiRequest(t, env, "GET", "/api/bots", bob, "", 200)
	loginSecurityMember(t, env, "old pass", 401)
	apiRequest(t, env, "POST", "/api/auth/register", "", `{"username":"ALICE","password":"other pass","inviteCode":"`+householdTestInvite+`"}`, 409)
	raw, err := os.ReadFile(filepath.Join(dir, "household", "accounts.json"))
	if err != nil || strings.Contains(string(raw), "alice") {
		t.Fatal("unnecessary private identifier left in snapshot")
	}
}

func TestAccountDeletionPendingIsolatedAndResumedWithoutOpeningDamagedData(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "old pass")
	bob := registerMember(t, env, "bob", "old pass")
	path := filepath.Join(dir, "household", "alice")
	// A root symlink is an unexpected ownership boundary; never delete its target.
	outside := t.TempDir()
	if err := os.Symlink(outside, path); err != nil {
		t.Fatal(err)
	}
	apiRequest(t, env, "POST", deleteAccountPath, alice, deleteAlice, 202)
	apiRequest(t, env, "GET", "/api/bots", alice, "", 401)
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	apiRequest(t, env, "GET", "/api/bots", bob, "", 200)
	apiRequest(t, env, "POST", "/api/auth/register", "", `{"username":"alice","password":"another secret","inviteCode":"`+householdTestInvite+`"}`, 409)
	env.cleanup()
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(path, "bots.json"), []byte("{broken"), 0600); err != nil {
		t.Fatal(err)
	}
	env = newHouseholdEnv(t, dir, nil, "")
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("deletion not resumed: %v", err)
	}
	apiRequest(t, env, "GET", "/api/auth/me", bob, "", 200)
	raw, err := os.ReadFile(filepath.Join(dir, "household", "accounts.json"))
	if err != nil {
		t.Fatal(err)
	}
	var body struct {
		Accounts []struct{ Username string }
		Sessions []struct{ Username string }
	}
	if e := json.Unmarshal(raw, &body); e != nil || len(body.Accounts) != 1 || body.Accounts[0].Username != "bob" || len(body.Sessions) != 1 || body.Sessions[0].Username != "bob" {
		t.Fatal("unexpected retained credentials")
	}
}

func TestAccountDeletionDrainsPageRequestAndTaskBeforeErasure(t *testing.T) {
	started, cancelled, release := make(chan struct{}), make(chan struct{}), make(chan struct{})
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) {
		close(started)
		<-ctx.Done()
		close(cancelled)
		select {
		case <-release:
		case <-time.After(4 * time.Second):
		}
		return "", ctx.Err()
	}), "")
	alice := registerMember(t, env, "alice", "old pass")
	page := memberAppToken(t, env, alice)
	apiRequest(t, env, "POST", "/api/tasks", alice, `{"id":"busy","content":"waiting"}`, 201)
	taskSignal(t, started)
	reader, writer := io.Pipe()
	defer writer.Close()
	req, err := http.NewRequest("PUT", env.server.URL+"/api/apps/personal-todo/data", reader)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+page)
	pageDone := make(chan struct{})
	go func() {
		resp, _ := env.server.Client().Do(req)
		if resp != nil {
			resp.Body.Close()
		}
		close(pageDone)
	}()
	if _, err := io.WriteString(writer, "{"); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for {
		env.household.mu.Lock()
		leased := env.household.spaces["alice"].requests > 0
		env.household.mu.Unlock()
		if leased {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("page request never entered member space")
		}
		time.Sleep(time.Millisecond)
	}
	deleted := make(chan int, 1)
	go func() {
		status, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", deleteAccountPath, alice, deleteAlice)
		deleted <- status
	}()
	taskSignal(t, cancelled)
	apiRequest(t, env, "GET", "/api/apps/personal-todo/data", page, "", 401)
	apiRequest(t, env, "GET", "/api/bots", alice, "", 401)
	if _, err := os.Stat(filepath.Join(dir, "household", "alice")); err != nil {
		t.Fatal("directory removed with outstanding writes")
	}
	writer.Close()
	taskSignal(t, pageDone)
	select {
	case <-deleted:
		t.Fatal("acknowledged before worker settled")
	default:
	}
	close(release)
	if status := taskSignal(t, deleted); status != 204 {
		t.Fatalf("deletion returned %d", status)
	}
}

func TestAccountSecurityFailedSnapshotWritePreservesCredentialsAndData(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	alice := registerMember(t, env, "alice", "old pass")
	page := memberAppToken(t, env, alice)
	path := filepath.Join(dir, "household", "accounts.json")
	if err := os.Rename(path, path+".test-copy"); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ path, body string }{{deleteAccountPath, deleteAlice}, {"/api/auth/password", passwordChange}} {
		apiRequest(t, env, "POST", tc.path, alice, tc.body, 503)
		apiRequest(t, env, "GET", "/api/auth/me", alice, "", 200)
		apiRequest(t, env, "GET", "/api/apps/personal-todo/data", page, "", 200)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".test-copy", path); err != nil {
		t.Fatal(err)
	}
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	loginSecurityMember(t, env, "old pass", 200)
}
