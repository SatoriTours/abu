package auth

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const testInvite = "household-test-invite-code"

// testIterations keeps the suite fast; the production default is 600000.
const testIterations = 1000

type testClock struct {
	mu  sync.Mutex
	now time.Time
}

func newClock() *testClock {
	return &testClock{now: time.Date(2026, 3, 1, 12, 0, 0, 0, time.UTC)}
}

func (c *testClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *testClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

func openStore(t *testing.T, path string, opts Options, clock *testClock) *Store {
	t.Helper()
	if opts.Iterations == 0 {
		opts.Iterations = testIterations
	}
	if opts.Now == nil && clock != nil {
		opts.Now = clock.Now
	}
	store, err := Open(path, opts)
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	return store
}

func mustRegister(t *testing.T, store *Store, username, password string) Session {
	t.Helper()
	session, err := store.Register(username, password, testInvite, "127.0.0.1")
	if err != nil {
		t.Fatalf("register %q: %v", username, err)
	}
	return session
}

func TestRegisterNormalizesUsernameAndValidatesInput(t *testing.T) {
	store := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite}, newClock())
	session := mustRegister(t, store, "  Alice_1  ", "correct horse")
	if session.Username != "alice_1" {
		t.Fatalf("username = %q, want alice_1", session.Username)
	}
	if session.Token == "" {
		t.Fatal("no session token")
	}
	if _, err := store.Register("ALICE_1", "another password", testInvite, "127.0.0.1"); !errors.Is(err, ErrUsernameTaken) {
		t.Fatalf("case-insensitive duplicate: %v", err)
	}
	for _, username := range []string{"", "ab", "a b", "alice!", "Älice", "alice!", strings.Repeat("a", 33), "al ice"} {
		if _, err := store.Register(username, "correct horse", testInvite, "127.0.0.1"); !errors.Is(err, ErrInvalidUsername) {
			t.Fatalf("username %q accepted: %v", username, err)
		}
	}
	for _, password := range []string{"", "short", strings.Repeat("x", 129)} {
		if _, err := store.Register("bob_2", password, testInvite, "127.0.0.1"); !errors.Is(err, ErrInvalidPassword) {
			t.Fatalf("password of %d bytes accepted: %v", len(password), err)
		}
	}
	// The password is hashed exactly as sent, so padding spaces make a different, valid password.
	for i, password := range []string{" 1234567", "1234567 ", strings.Repeat("x", 128)} {
		if _, err := store.Register(fmt.Sprintf("user_%d", i), password, testInvite, "127.0.0.2"); err != nil {
			t.Fatalf("password %q rejected: %v", password, err)
		}
	}
	if _, err := store.Login("alice_1", "correct horse ", "127.0.0.1"); !errors.Is(err, ErrInvalidCredentials) {
		t.Fatalf("trimmed password matched: %v", err)
	}
}

func TestRegisterRequiresConfiguredInvite(t *testing.T) {
	closed := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{}, newClock())
	if _, err := closed.Register("alice", "correct horse", "", "127.0.0.1"); !errors.Is(err, ErrRegistrationClosed) {
		t.Fatalf("registration with no invite configured: %v", err)
	}
	if closed.RegistrationOpen() {
		t.Fatal("registration reported open without an invite")
	}

	open := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite}, newClock())
	for _, invite := range []string{"", "wrong", testInvite + " "} {
		if _, err := open.Register("alice", "correct horse", invite, "127.0.0.1"); !errors.Is(err, ErrInviteRejected) {
			t.Fatalf("invite %q accepted: %v", invite, err)
		}
	}
	mustRegister(t, open, "alice", "correct horse")
}

func TestLoginSessionsAndLogout(t *testing.T) {
	store := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite}, newClock())
	registered := mustRegister(t, store, "alice", "correct horse")
	first, err := store.Login(" Alice ", "correct horse", "10.0.0.2")
	if err != nil {
		t.Fatalf("login: %v", err)
	}
	if first.Token == registered.Token {
		t.Fatal("login reused an existing session token")
	}
	for _, token := range []string{registered.Token, first.Token} {
		if username, ok := store.Authenticate(token); !ok || username != "alice" {
			t.Fatalf("token from this account did not authenticate: %q %v", username, ok)
		}
	}
	if _, ok := store.Authenticate("not a token"); ok {
		t.Fatal("junk token authenticated")
	}
	if _, err := store.Login("alice", "wrong password", "10.0.0.2"); !errors.Is(err, ErrInvalidCredentials) {
		t.Fatalf("wrong password: %v", err)
	}
	if _, err := store.Login("nobody", "correct horse", "10.0.0.2"); !errors.Is(err, ErrInvalidCredentials) {
		t.Fatalf("unknown account: %v", err)
	}
	if err := store.Logout(first.Token); err != nil {
		t.Fatalf("logout: %v", err)
	}
	if _, ok := store.Authenticate(first.Token); ok {
		t.Fatal("revoked session still authenticates")
	}
	if _, ok := store.Authenticate(registered.Token); !ok {
		t.Fatal("logout revoked another session")
	}
	if err := store.Logout(first.Token); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("second logout: %v", err)
	}
	if err := store.Logout("garbage"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("logout of junk token: %v", err)
	}
}

func TestLoginRateLimit(t *testing.T) {
	clock := newClock()
	store := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite, MaxFailures: 3}, clock)
	mustRegister(t, store, "alice", "correct horse")
	for i := 0; i < 3; i++ {
		if _, err := store.Login("alice", "wrong password", "10.0.0.9"); !errors.Is(err, ErrInvalidCredentials) {
			t.Fatalf("failure %d: %v", i, err)
		}
	}
	if _, err := store.Login("alice", "correct horse", "10.0.0.9"); !errors.Is(err, ErrTooManyAttempts) {
		t.Fatalf("rate limit did not stop the correct password: %v", err)
	}
	// Another client is unaffected, and a successful login clears the counter.
	if _, err := store.Login("alice", "correct horse", "10.0.0.10"); err != nil {
		t.Fatalf("other client blocked: %v", err)
	}
	clock.Advance(DefaultFailureWindow)
	if _, err := store.Login("alice", "correct horse", "10.0.0.9"); err != nil {
		t.Fatalf("window did not reopen: %v", err)
	}
}

func TestSessionExpiry(t *testing.T) {
	clock := newClock()
	store := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite, SessionTTL: time.Hour}, clock)
	session := mustRegister(t, store, "alice", "correct horse")
	clock.Advance(59 * time.Minute)
	if _, ok := store.Authenticate(session.Token); !ok {
		t.Fatal("session expired before its time")
	}
	clock.Advance(2 * time.Minute)
	if _, ok := store.Authenticate(session.Token); ok {
		t.Fatal("expired session still authenticates")
	}
	if _, err := store.Login("alice", "correct horse", "127.0.0.1"); err != nil {
		t.Fatalf("login after expiry: %v", err)
	}
}

func TestSnapshotPersistsWithoutSecrets(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "household", "accounts.json")
	clock := newClock()
	store := openStore(t, path, Options{Invite: testInvite}, clock)
	kept := mustRegister(t, store, "alice", "correct horse")
	revoked, err := store.Login("alice", "correct horse", "10.0.0.3")
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Logout(revoked.Token); err != nil {
		t.Fatal(err)
	}

	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{"correct horse", kept.Token, revoked.Token} {
		if strings.Contains(string(raw), secret) {
			t.Fatalf("snapshot leaked %q", secret)
		}
	}
	// Only the directory the store creates is ours; the temporary parent belongs to the test.
	if info, err := os.Stat(filepath.Dir(path)); err != nil || info.Mode().Perm() != 0700 {
		t.Fatalf("snapshot directory mode = %v (%v)", info.Mode().Perm(), err)
	}
	info, err := os.Stat(path)
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("snapshot mode = %v (%v)", info.Mode().Perm(), err)
	}

	reopened := openStore(t, path, Options{Invite: testInvite}, clock)
	if username, ok := reopened.Authenticate(kept.Token); !ok || username != "alice" {
		t.Fatalf("session lost on restart: %q %v", username, ok)
	}
	if _, ok := reopened.Authenticate(revoked.Token); ok {
		t.Fatal("revoked session returned after restart")
	}
	if _, err := reopened.Login("alice", "correct horse", "10.0.0.4"); err != nil {
		t.Fatalf("password lost on restart: %v", err)
	}
}

func TestCorruptSnapshotIsRefused(t *testing.T) {
	good := `{"version":1,"accounts":[],"sessions":[]}`
	for name, body := range map[string]string{
		"garbage":        `{"private-marker":`,
		"version":        `{"version":2,"accounts":[],"sessions":[]}`,
		"extra field":    `{"version":1,"accounts":[],"sessions":[],"nickname":"x"}`,
		"bad salt":       `{"version":1,"accounts":[{"username":"alice","kdf":"pbkdf2-sha256","iterations":1000,"salt":"zz","key":"zz","createdAt":"2026-03-01T12:00:00Z"}],"sessions":[]}`,
		"orphan session": `{"version":1,"accounts":[],"sessions":[{"tokenHash":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","username":"alice","createdAt":"2026-03-01T12:00:00Z","expiresAt":"2026-04-01T12:00:00Z"}]}`,
	} {
		t.Run(name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "accounts.json")
			if err := os.WriteFile(path, []byte(body), 0600); err != nil {
				t.Fatal(err)
			}
			if _, err := Open(path, Options{Invite: testInvite, Iterations: testIterations}); err == nil {
				t.Fatalf("corrupt snapshot %q was accepted", body)
			}
			if raw, err := os.ReadFile(path); err != nil || string(raw) != body {
				t.Fatal("corrupt snapshot was rewritten")
			}
		})
	}
	path := filepath.Join(t.TempDir(), "accounts.json")
	if err := os.WriteFile(path, []byte(good), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(path, Options{Invite: testInvite, Iterations: testIterations}); err != nil {
		t.Fatalf("empty snapshot rejected: %v", err)
	}
}

func TestConcurrentRegistrationKeepsOneAccount(t *testing.T) {
	store := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite}, newClock())
	const attempts = 8
	var wg sync.WaitGroup
	results := make(chan error, attempts)
	for i := 0; i < attempts; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_, err := store.Register("alice", "correct horse", testInvite, "10.0.0.1")
			results <- err
		}(i)
	}
	wg.Wait()
	close(results)
	successes, conflicts := 0, 0
	for err := range results {
		switch {
		case err == nil:
			successes++
		case errors.Is(err, ErrUsernameTaken):
			conflicts++
		default:
			t.Fatalf("unexpected registration result: %v", err)
		}
	}
	if successes != 1 || conflicts != attempts-1 {
		t.Fatalf("successes = %d, conflicts = %d", successes, conflicts)
	}
}

func TestSessionCapDropsOldest(t *testing.T) {
	store := openStore(t, filepath.Join(t.TempDir(), "accounts.json"), Options{Invite: testInvite}, newClock())
	first := mustRegister(t, store, "alice", "correct horse")
	tokens := []string{first.Token}
	for i := 0; i < maxSessionsPerAccount; i++ {
		session, err := store.Login("alice", "correct horse", "10.0.0.5")
		if err != nil {
			t.Fatal(err)
		}
		tokens = append(tokens, session.Token)
	}
	if _, ok := store.Authenticate(tokens[0]); ok {
		t.Fatal("oldest session was kept past the cap")
	}
	for _, token := range tokens[1:] {
		if _, ok := store.Authenticate(token); !ok {
			t.Fatal("recent session was dropped")
		}
	}
}

func spaceOptions(root string) Options {
	return Options{Invite: testInvite, Iterations: testIterations, SpaceRoot: root}
}

func writeSpaceMarker(t *testing.T, root, username, name, content string) string {
	t.Helper()
	dir := filepath.Join(root, username)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, name)
	if err := os.WriteFile(path, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	return path
}

func assertFile(t *testing.T, path, want string) {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil || string(raw) != want {
		t.Fatalf("file %s = %q (%v), want %q", path, raw, err, want)
	}
}

// A lost snapshot with a surviving space must not start: a new registration of that name would
// otherwise read the old member's records.
func TestOpenRefusesSpaceWithoutAccount(t *testing.T) {
	root := filepath.Join(t.TempDir(), "household")
	marker := writeSpaceMarker(t, root, "bob", "messages.json", `[{"id":"old","content":"old member data"}]`)
	path := filepath.Join(root, "accounts.json")
	if _, err := Open(path, spaceOptions(root)); !errors.Is(err, ErrSpaceReserved) {
		t.Fatalf("missing snapshot with a surviving space: %v", err)
	}
	assertFile(t, marker, `[{"id":"old","content":"old member data"}]`)
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a new snapshot was written over the surviving space")
	}
}

// A snapshot restored from an older copy covers only some spaces; the missing member's directory
// must stop the start instead of being handed to whoever registers that name next.
func TestOpenRefusesSpaceMissingFromSnapshot(t *testing.T) {
	root := filepath.Join(t.TempDir(), "household")
	path := filepath.Join(root, "accounts.json")
	store := openStore(t, path, spaceOptions(root), newClock())
	mustRegister(t, store, "alice", "correct horse")
	older, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	// The complete snapshot knows both members; the older one only knew alice.
	mustRegister(t, store, "bob", "battery staple")
	complete, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	aliceMarker := writeSpaceMarker(t, root, "alice", "messages.json", `[{"id":"a","content":"alice keeps this"}]`)
	bobMarker := writeSpaceMarker(t, root, "bob", "tasks.json", `[{"id":"t","content":"bob keeps this"}]`)

	// Restoring the older snapshot must not start while bob's space survives without an account.
	if err := os.WriteFile(path, older, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(path, spaceOptions(root)); !errors.Is(err, ErrSpaceReserved) {
		t.Fatalf("older snapshot with an uncovered space: %v", err)
	}
	assertFile(t, aliceMarker, `[{"id":"a","content":"alice keeps this"}]`)
	assertFile(t, bobMarker, `[{"id":"t","content":"bob keeps this"}]`)
	assertFile(t, path, string(older))

	// Restoring the snapshot that covers every space starts normally and keeps both members' data.
	if err := os.WriteFile(path, complete, 0600); err != nil {
		t.Fatal(err)
	}
	reopened := openStore(t, path, spaceOptions(root), newClock())
	for username, password := range map[string]string{"alice": "correct horse", "bob": "battery staple"} {
		if _, err := reopened.Login(username, password, "127.0.0.1"); err != nil {
			t.Fatalf("login %s after a complete restore: %v", username, err)
		}
	}
	assertFile(t, aliceMarker, `[{"id":"a","content":"alice keeps this"}]`)
	assertFile(t, bobMarker, `[{"id":"t","content":"bob keeps this"}]`)
}

// Owned spaces open normally; files and entries that are not account names are not spaces.
func TestOpenAcceptsOwnedSpacesAndIgnoresOtherEntries(t *testing.T) {
	root := filepath.Join(t.TempDir(), "household")
	path := filepath.Join(root, "accounts.json")
	store := openStore(t, path, spaceOptions(root), newClock())
	mustRegister(t, store, "alice", "correct horse")
	marker := writeSpaceMarker(t, root, "alice", "bots.json", `[]`)
	for _, name := range []string{"notes.txt", ".accounts-123", "Alice", "ab"} {
		if strings.HasSuffix(name, "/") {
			continue
		}
		entry := filepath.Join(root, name)
		if name == "Alice" || name == "ab" {
			if err := os.MkdirAll(entry, 0700); err != nil {
				t.Fatal(err)
			}
			continue
		}
		if err := os.WriteFile(entry, []byte("x"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	reopened := openStore(t, path, spaceOptions(root), newClock())
	if _, err := reopened.Login("alice", "correct horse", "127.0.0.1"); err != nil {
		t.Fatalf("owned space refused the start: %v", err)
	}
	assertFile(t, marker, `[]`)
}

// A directory that appears without an account while the server runs must not be handed to a new
// registration of that name.
func TestRegisterRefusesExistingSpaceDirectory(t *testing.T) {
	root := filepath.Join(t.TempDir(), "household")
	path := filepath.Join(root, "accounts.json")
	store := openStore(t, path, spaceOptions(root), newClock())
	marker := writeSpaceMarker(t, root, "carol", "app-personal-todo.json", `{"note":"carol old data"}`)
	if _, err := store.Register("carol", "another password", testInvite, "127.0.0.1"); !errors.Is(err, ErrSpaceReserved) {
		t.Fatalf("registration claimed a leftover space: %v", err)
	}
	if _, err := store.Login("carol", "another password", "127.0.0.1"); !errors.Is(err, ErrInvalidCredentials) {
		t.Fatalf("a refused registration created an account: %v", err)
	}
	assertFile(t, marker, `{"note":"carol old data"}`)
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("a refused registration wrote an account snapshot")
	}
	// An account that already owns its space is reported as a duplicate name, not as a leftover.
	if _, err := store.Register("alice", "correct horse", testInvite, "127.0.0.1"); err != nil {
		t.Fatal(err)
	}
	owned := writeSpaceMarker(t, root, "alice", "messages.json", `[{"id":"a","content":"alice data"}]`)
	if _, err := store.Register("alice", "another password", testInvite, "127.0.0.1"); !errors.Is(err, ErrUsernameTaken) {
		t.Fatalf("owned space registration: %v", err)
	}
	assertFile(t, owned, `[{"id":"a","content":"alice data"}]`)
}

// No public ID is required on disk: existing v1 clients keep their bearer after upgrading.
func TestSessionInfoForExistingSnapshotNeverExposesVerifierOrExpiredLogins(t *testing.T) {
	clock := newClock()
	path := filepath.Join(t.TempDir(), "accounts.json")
	store := openStore(t, path, Options{Invite: testInvite, SessionTTL: time.Hour}, clock)
	old := mustRegister(t, store, "alice", "first password")
	clock.Advance(30 * time.Minute)
	current, err := store.Login("alice", "first password", "127.0.0.1")
	if err != nil {
		t.Fatal(err)
	}
	clock.Advance(31 * time.Minute)
	reopened := openStore(t, path, Options{}, clock)
	list, err := reopened.Sessions(current.Token)
	if err != nil || len(list) != 1 || !list[0].Current {
		t.Fatalf("active sessions: %v %v", len(list), err)
	}
	digest, _ := tokenDigest(current.Token)
	if strings.Contains(list[0].ID, digest) || strings.Contains(list[0].ID, current.Token) {
		t.Fatal("public id discloses authentication material")
	}
	if _, err := reopened.Sessions(old.Token); !errors.Is(err, ErrUnauthorized) {
		t.Fatal("expired caller considered active")
	}
}
