// Package auth stores household accounts and their opaque login sessions.
//
// Every account and every session lives in one atomic snapshot, so a login and a revocation can
// never disagree. Passwords are only kept as PBKDF2-HMAC-SHA256 records with a per-account random
// salt, and session tokens are random, expiring and stored only as their SHA-256 digest, so a
// copied snapshot alone cannot be replayed as a login.
package auth

import (
	"context"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	// MinPasswordBytes and MaxPasswordBytes bound the raw password. The bytes are hashed exactly
	// as sent: leading and trailing spaces are part of the password, never trimmed away.
	MinPasswordBytes = 8
	MaxPasswordBytes = 128

	// DefaultIterations is the PBKDF2 work factor for a new record.
	DefaultIterations = 600000
	// maxIterations bounds what a snapshot may ask the server to compute at login time.
	maxIterations = 4000000
	saltBytes     = 16
	keyBytes      = 32
	// tokenBytes makes a 43 character base64 session token.
	tokenBytes = 32
	// DefaultSessionTTL is how long one login stays valid without another one.
	DefaultSessionTTL = 30 * 24 * time.Hour
	// maxSessionsPerAccount bounds the sessions one account may keep; the oldest is dropped.
	maxSessionsPerAccount = 8

	DefaultMaxFailures   = 10
	DefaultFailureWindow = 5 * time.Minute
	// maxLimiterEntries bounds the rate-limit table so stranger traffic cannot grow it without end.
	maxLimiterEntries = 4096

	snapshotVersion  = 1
	maxSnapshotBytes = 4 << 20
	kdfLabel         = "pbkdf2-sha256"
)

// Errors a caller maps onto a response. They never carry the submitted credentials back.
var (
	ErrInvalidUsername    = errors.New("invalid username")
	ErrInvalidPassword    = errors.New("invalid password")
	ErrRegistrationClosed = errors.New("registration closed")
	ErrInviteRejected     = errors.New("invite code rejected")
	ErrUsernameTaken      = errors.New("username taken")
	ErrInvalidCredentials = errors.New("invalid credentials")
	ErrTooManyAttempts    = errors.New("too many attempts")
	ErrConfirmation       = errors.New("confirmation does not match")
	ErrSessionNotFound    = errors.New("session not found")
	ErrUnauthorized       = errors.New("unauthorized")
	ErrStorage            = errors.New("account storage failed")
	// ErrSpaceReserved reports a space directory that survives without an account: a lost or
	// older snapshot must never hand those files to a new registration of the same name.
	ErrSpaceReserved = errors.New("space directory exists without an account")
)

var usernamePattern = regexp.MustCompile(`^[a-z0-9_-]{3,32}$`)

// Session is the result of a successful registration or login.
type Session struct {
	Token    string
	Username string
}

// Options tunes one store. Zero values pick the production defaults; tests use a smaller work
// factor so they do not spend a second per password.
type Options struct {
	// Invite is the household invite code. An empty value closes registration but keeps existing
	// accounts usable.
	Invite string
	// Now overrides the clock in tests.
	Now func() time.Time
	// Iterations overrides the PBKDF2 work factor; 0 means DefaultIterations.
	Iterations int
	// SessionTTL overrides DefaultSessionTTL.
	SessionTTL time.Duration
	// MaxFailures and FailureWindow bound repeated failures per (account, client) pair.
	MaxFailures   int
	FailureWindow time.Duration
	// SpaceRoot is the directory that holds one subdirectory per account. When it is set, Open
	// refuses to start if any such directory has no account in the snapshot, and Register refuses
	// a name whose directory already exists, so a member's files can never be claimed by a new
	// registration of the same name after the snapshot was lost, truncated or restored older.
	SpaceRoot string
}

type accountRecord struct {
	Username   string    `json:"username"`
	KDF        string    `json:"kdf"`
	Iterations int       `json:"iterations"`
	Salt       string    `json:"salt"`
	Key        string    `json:"key"`
	CreatedAt  time.Time `json:"createdAt"`
}

type sessionRecord struct {
	TokenHash string    `json:"tokenHash"`
	Username  string    `json:"username"`
	CreatedAt time.Time `json:"createdAt"`
	ExpiresAt time.Time `json:"expiresAt"`
}

// Pending is present only until this directory has been durably removed.
type reservedName struct {
	Digest  string `json:"digest"`
	Pending string `json:"pending,omitempty"`
}

type snapshot struct {
	Reserved []reservedName  `json:"reservedNames,omitempty"`
	Version  int             `json:"version"`
	Accounts []accountRecord `json:"accounts"`
	Sessions []sessionRecord `json:"sessions"`
}

type failureWindow struct {
	count   int
	expires time.Time
}

type limiter struct {
	max     int
	window  time.Duration
	entries map[string]failureWindow
}

func (l *limiter) allow(key string, now time.Time) bool {
	entry, ok := l.entries[key]
	if !ok || !now.Before(entry.expires) {
		return true
	}
	return entry.count < l.max
}

func (l *limiter) fail(key string, now time.Time) {
	entry, ok := l.entries[key]
	if !ok || !now.Before(entry.expires) {
		entry = failureWindow{expires: now.Add(l.window)}
	}
	entry.count++
	l.entries[key] = entry
	l.prune(now)
}

func (l *limiter) succeed(key string) {
	delete(l.entries, key)
}

// prune drops expired windows and, if stranger traffic filled the table anyway, drops arbitrary
// entries. The table stays bounded; a real account still regains access when its window closes.
func (l *limiter) prune(now time.Time) {
	if len(l.entries) <= maxLimiterEntries {
		return
	}
	for key, entry := range l.entries {
		if !now.Before(entry.expires) {
			delete(l.entries, key)
		}
	}
	for key := range l.entries {
		if len(l.entries) <= maxLimiterEntries {
			break
		}
		delete(l.entries, key)
	}
}

// Store is one snapshot file holding every account and session of a household.
type sessionWork struct {
	context.Context
	cancel context.CancelFunc
}

// SessionContext outlives a socket, never the login. No bearer token is retained.
func (s *Store) SessionContext(token, username string) (context.Context, bool) {
	digest, ok := tokenDigest(token)
	if !ok {
		return nil, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	record, ok := s.sessionLocked(digest)
	if !ok || record.Username != username {
		return nil, false
	}
	if work := s.work[digest]; work != nil {
		return work.Context, work.Err() == nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), record.ExpiresAt.Sub(s.now()))
	if s.work == nil {
		s.work = map[string]*sessionWork{}
	}
	s.work[digest] = &sessionWork{ctx, cancel}
	return ctx, true
}

type Store struct {
	work       map[string]*sessionWork
	mu         sync.Mutex
	path       string
	now        func() time.Time
	iterations int
	ttl        time.Duration
	limiter    *limiter
	invite     [32]byte
	open       bool
	spaceRoot  string
	accounts   []accountRecord
	sessions   []sessionRecord
	reserved   []reservedName
	// dummySalt and dummyKey keep an unknown username as expensive to probe as a known one.
	dummySalt []byte
	dummyKey  []byte
}

// Open loads the snapshot at path, creating it on the first write. A damaged snapshot is an error:
// guessing an account list would be worse than refusing to start.
func Open(path string, opts Options) (*Store, error) {
	if strings.TrimSpace(path) == "" {
		return nil, errors.New("account snapshot path is required")
	}
	iterations := opts.Iterations
	if iterations == 0 {
		iterations = DefaultIterations
	}
	if iterations < 1 || iterations > maxIterations {
		return nil, errors.New("invalid password work factor")
	}
	ttl := opts.SessionTTL
	if ttl <= 0 {
		ttl = DefaultSessionTTL
	}
	maxFailures := opts.MaxFailures
	if maxFailures <= 0 {
		maxFailures = DefaultMaxFailures
	}
	window := opts.FailureWindow
	if window <= 0 {
		window = DefaultFailureWindow
	}
	now := opts.Now
	if now == nil {
		now = time.Now
	}
	s := &Store{
		path: path, now: now, iterations: iterations, ttl: ttl,
		limiter:   &limiter{max: maxFailures, window: window, entries: map[string]failureWindow{}},
		open:      opts.Invite != "",
		invite:    sha256.Sum256([]byte(opts.Invite)),
		spaceRoot: strings.TrimSpace(opts.SpaceRoot),
	}
	salt := make([]byte, saltBytes)
	if _, err := rand.Read(salt); err != nil {
		return nil, ErrStorage
	}
	dummy, err := deriveKey("dummy password", salt, iterations)
	if err != nil {
		return nil, ErrStorage
	}
	s.dummySalt, s.dummyKey = salt, dummy
	accounts, sessions, pruned, err := s.load()
	if err != nil {
		return nil, err
	}
	if err := s.checkSpaceOwnership(accounts); err != nil {
		return nil, err
	}
	s.accounts, s.sessions = accounts, sessions
	if pruned {
		// Expired sessions are normal after downtime; drop them now instead of refusing to start.
		if err := s.commit(accounts, sessions); err != nil {
			return nil, err
		}
	}
	return s, nil
}

// RegistrationOpen reports whether the invite code is configured, so the operator can tell a
// closed door (403 registration_closed) from a wrong code (403 invalid_invite).
func (s *Store) RegistrationOpen() bool { return s.open }

// checkSpaceOwnership refuses to start when a space directory has no account in the snapshot. A
// missing, truncated or older snapshot would otherwise let a new registration of the same name
// read a member's files, so the operator has to restore a snapshot that covers every space, or
// move that directory aside on purpose. Files and entries that are not account names are ignored.
func (s *Store) checkSpaceOwnership(accounts []accountRecord) error {
	if s.spaceRoot == "" {
		return nil
	}
	entries, err := os.ReadDir(s.spaceRoot)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return errors.New("cannot inspect the household data directory")
	}
	owned := make(map[string]bool, len(accounts))
	for _, record := range accounts {
		owned[record.Username] = true
	}
	for _, entry := range entries {
		name := entry.Name()
		if !usernamePattern.MatchString(name) || owned[name] || s.nameReserved(name) {
			continue
		}
		info, infoErr := entry.Info()
		if infoErr != nil {
			return errors.New("cannot inspect the household data directory")
		}
		if info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("household space %q has no account; restore the account snapshot that covers it or move that directory aside: %w", name, ErrSpaceReserved)
		}
	}
	return nil
}

// spaceTaken reports an existing entry of one account name without an account behind it. Any stat
// error counts as taken, so an unreadable directory is never overwritten.
func (s *Store) spaceTaken(name string) bool {
	if s.spaceRoot == "" {
		return false
	}
	s.mu.Lock()
	existing := s.findAccount(name) >= 0
	s.mu.Unlock()
	if existing {
		// A real account keeps its space; the duplicate name is reported by Register itself.
		return false
	}
	_, err := os.Lstat(filepath.Join(s.spaceRoot, name))
	return !errors.Is(err, os.ErrNotExist)
}

func (s *Store) load() ([]accountRecord, []sessionRecord, bool, error) {
	info, err := os.Lstat(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil, false, nil
	}
	if err != nil {
		return nil, nil, false, errors.New("cannot open the account snapshot")
	}
	if !info.Mode().IsRegular() {
		return nil, nil, false, errors.New("invalid account snapshot")
	}
	f, err := os.Open(s.path)
	if err != nil {
		return nil, nil, false, errors.New("cannot open the account snapshot")
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, maxSnapshotBytes+1))
	if err != nil || len(raw) > maxSnapshotBytes {
		return nil, nil, false, errors.New("invalid account snapshot")
	}
	var stored snapshot
	dec := json.NewDecoder(strings.NewReader(string(raw)))
	dec.DisallowUnknownFields()
	if dec.Decode(&stored) != nil || dec.Decode(&struct{}{}) != io.EOF || stored.Version != snapshotVersion {
		return nil, nil, false, errors.New("invalid account snapshot")
	}
	seen := map[string]bool{}
	for _, record := range stored.Accounts {
		if !usernamePattern.MatchString(record.Username) || seen[record.Username] ||
			record.KDF != kdfLabel || record.Iterations < 1 || record.Iterations > maxIterations ||
			!validDigest(record.Salt, saltBytes) || !validDigest(record.Key, keyBytes) ||
			record.CreatedAt.IsZero() {
			return nil, nil, false, errors.New("invalid account record")
		}
		seen[record.Username] = true
	}
	used := map[string]bool{}
	for name := range seen {
		used[nameDigest(name)] = true
	}
	for _, entry := range stored.Reserved {
		if !validDigest(entry.Digest, sha256.Size) || used[entry.Digest] || (entry.Pending != "" && (!usernamePattern.MatchString(entry.Pending) || nameDigest(entry.Pending) != entry.Digest)) {
			return nil, nil, false, errors.New("invalid reserved account name")
		}
		used[entry.Digest] = true
	}
	s.reserved = stored.Reserved
	now := s.now()
	sessions := make([]sessionRecord, 0, len(stored.Sessions))
	digests := map[string]bool{}
	pruned := false
	for _, record := range stored.Sessions {
		if digests[record.TokenHash] || !validDigest(record.TokenHash, sha256.Size) || !seen[record.Username] ||
			record.CreatedAt.IsZero() || !record.ExpiresAt.After(record.CreatedAt) {
			return nil, nil, false, errors.New("invalid session record")
		}
		if !now.Before(record.ExpiresAt) {
			pruned = true
			continue
		}
		digests[record.TokenHash] = true
		sessions = append(sessions, record)
	}
	return stored.Accounts, sessions, pruned, nil
}

func validDigest(encoded string, size int) bool {
	raw, err := base64.StdEncoding.DecodeString(encoded)
	return err == nil && len(raw) == size && base64.StdEncoding.EncodeToString(raw) == encoded
}

func deriveKey(password string, salt []byte, iterations int) ([]byte, error) {
	key, err := pbkdf2.Key(sha256.New, password, salt, iterations, keyBytes)
	if err != nil {
		return nil, ErrStorage
	}
	return key, nil
}

func validPassword(password string) bool {
	return len(password) >= MinPasswordBytes && len(password) <= MaxPasswordBytes
}

// normalizeUsername trims surrounding spaces, lowercases ASCII names and rejects anything that is
// not a plain account handle.
func normalizeUsername(raw string) (string, bool) {
	name := strings.ToLower(strings.TrimSpace(raw))
	if !usernamePattern.MatchString(name) {
		return "", false
	}
	return name, true
}

// inviteMatches compares digests so the check neither leaks the code length nor exits early.
func (s *Store) inviteMatches(code string) bool {
	digest := sha256.Sum256([]byte(code))
	return subtle.ConstantTimeCompare(digest[:], s.invite[:]) == 1
}

func newToken() (string, error) {
	raw := make([]byte, tokenBytes)
	if _, err := rand.Read(raw); err != nil {
		return "", ErrStorage
	}
	return base64.RawURLEncoding.EncodeToString(raw), nil
}

func tokenDigest(token string) (string, bool) {
	raw, err := base64.RawURLEncoding.DecodeString(token)
	if err != nil || len(raw) != tokenBytes || base64.RawURLEncoding.EncodeToString(raw) != token {
		return "", false
	}
	sum := sha256.Sum256(raw)
	return base64.StdEncoding.EncodeToString(sum[:]), true
}

func (s *Store) findAccount(username string) int {
	return slices.IndexFunc(s.accounts, func(record accountRecord) bool { return record.Username == username })
}

// Register creates one account and signs it in. The caller supplies the invite code and the
// client address so a stolen invite cannot be guessed without limit.
func (s *Store) Register(username, password, invite, clientKey string) (Session, error) {
	name, ok := normalizeUsername(username)
	if !ok {
		return Session{}, ErrInvalidUsername
	}
	if !validPassword(password) {
		return Session{}, ErrInvalidPassword
	}
	if !s.open {
		return Session{}, ErrRegistrationClosed
	}
	now := s.now()
	key := "register|" + clientKey
	s.mu.Lock()
	allowed := s.limiter.allow(key, now)
	s.mu.Unlock()
	if !allowed {
		return Session{}, ErrTooManyAttempts
	}
	if !s.inviteMatches(invite) {
		s.mu.Lock()
		s.limiter.fail(key, now)
		s.mu.Unlock()
		return Session{}, ErrInviteRejected
	}
	// A leftover directory means the snapshot no longer covers this name; registering it would
	// hand the old files to a different person.
	if s.spaceTaken(name) {
		return Session{}, ErrSpaceReserved
	}
	record, err := s.newPasswordRecord(name, password, now)
	if err != nil {
		return Session{}, err
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	if s.findAccount(name) >= 0 {
		return Session{}, ErrUsernameTaken
	}
	if s.nameReserved(name) {
		return Session{}, ErrSpaceReserved
	}
	accounts := append(slices.Clone(s.accounts), record)
	sessions, token, err := s.withSessionLocked(name, now)
	if err != nil {
		return Session{}, err
	}
	if err := s.commit(accounts, sessions); err != nil {
		return Session{}, err
	}
	s.accounts, s.sessions = accounts, sessions
	s.limiter.succeed(key)
	return Session{Token: token, Username: name}, nil
}

func (s *Store) newPasswordRecord(name, password string, created time.Time) (accountRecord, error) {
	salt := make([]byte, saltBytes)
	if _, err := rand.Read(salt); err != nil {
		return accountRecord{}, ErrStorage
	}
	key, err := deriveKey(password, salt, s.iterations)
	if err != nil {
		return accountRecord{}, err
	}
	return accountRecord{Username: name, KDF: kdfLabel, Iterations: s.iterations, Salt: base64.StdEncoding.EncodeToString(salt), Key: base64.StdEncoding.EncodeToString(key), CreatedAt: created}, nil
}

// Login verifies the password outside the store lock, so one slow hash never delays another
// account's request, then records the outcome under the lock.
func (s *Store) Login(username, password, clientKey string) (Session, error) {
	name, ok := normalizeUsername(username)
	if !ok || !validPassword(password) {
		return Session{}, ErrInvalidCredentials
	}
	record, key, err := s.verifyPassword(name, password, clientKey)
	if err != nil {
		return Session{}, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if index := s.findAccount(name); index < 0 || s.accounts[index] != record {
		// A simultaneous password change invalidates an old in-flight login as well.
		return Session{}, ErrInvalidCredentials
	}
	now := s.now()
	sessions, token, err := s.withSessionLocked(name, now)
	if err != nil {
		return Session{}, err
	}
	if err := s.commit(s.accounts, sessions); err != nil {
		return Session{}, err
	}
	s.sessions = sessions
	s.limiter.succeed(key)
	return Session{Token: token, Username: name}, nil
}

// verifyPassword checks the limiter under the lock but does expensive derivation outside it.
// Callers must recheck the returned record at commit time.
func (s *Store) verifyPassword(name, password, clientKey string) (accountRecord, string, error) {
	key := "login|" + name + "|" + clientKey
	s.mu.Lock()
	if !s.limiter.allow(key, s.now()) {
		s.mu.Unlock()
		return accountRecord{}, key, ErrTooManyAttempts
	}
	var record accountRecord
	if index := s.findAccount(name); index >= 0 {
		record = s.accounts[index]
	}
	s.mu.Unlock()
	salt, expected := s.dummySalt, s.dummyKey
	if record.Username != "" {
		salt, _ = base64.StdEncoding.DecodeString(record.Salt)
		expected, _ = base64.StdEncoding.DecodeString(record.Key)
	}
	derived, err := deriveKey(password, salt, record.iterationsOr(s.iterations))
	if err != nil {
		return accountRecord{}, key, err
	}
	if subtle.ConstantTimeCompare(derived, expected) != 1 || record.Username == "" {
		s.mu.Lock()
		s.limiter.fail(key, s.now())
		s.mu.Unlock()
		return accountRecord{}, key, ErrInvalidCredentials
	}
	return record, key, nil
}

func (r accountRecord) iterationsOr(fallback int) int {
	if r.Iterations >= 1 && r.Iterations <= maxIterations {
		return r.Iterations
	}
	return fallback
}

// withSessionLocked returns the session snapshot to persist with one new login. Callers hold
// s.mu. The returned slice is a copy, so a failed write leaves the store unchanged.
func (s *Store) withSessionLocked(username string, now time.Time) ([]sessionRecord, string, error) {
	token, err := newToken()
	if err != nil {
		return nil, "", err
	}
	digest, ok := tokenDigest(token)
	if !ok {
		return nil, "", ErrStorage
	}
	kept := make([]sessionRecord, 0, len(s.sessions)+1)
	owned := 0
	for _, record := range s.sessions {
		if !now.Before(record.ExpiresAt) {
			continue
		}
		if record.Username == username {
			owned++
		}
		kept = append(kept, record)
	}
	for owned >= maxSessionsPerAccount {
		oldest := slices.IndexFunc(kept, func(record sessionRecord) bool { return record.Username == username })
		if oldest < 0 {
			break
		}
		kept = slices.Delete(kept, oldest, oldest+1)
		owned--
	}
	kept = append(kept, sessionRecord{
		TokenHash: digest, Username: username, CreatedAt: now, ExpiresAt: now.Add(s.ttl),
	})
	return kept, token, nil
}

// Authenticate resolves a bearer token to its account. An expired session, an unknown token or an
// account removed from the snapshot is reported as unauthenticated.
func (s *Store) Authenticate(token string) (string, bool) {
	digest, ok := tokenDigest(token)
	if !ok {
		return "", false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	record, ok := s.sessionLocked(digest)
	return record.Username, ok
}

// AccountBirth resolves the configured name to the stable identity of an existing account.
func (s *Store) AccountBirth(username string) (string, time.Time) {
	name, ok := normalizeUsername(username)
	if !ok {
		return "", time.Time{}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if index := s.findAccount(name); index >= 0 {
		return name, s.accounts[index].CreatedAt
	}
	return name, time.Time{}
}

// AuthenticatedAccount reads the session and its account identity from the same snapshot.
func (s *Store) AuthenticatedAccount(token string) (string, time.Time) {
	digest, ok := tokenDigest(token)
	if !ok {
		return "", time.Time{}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if session, ok := s.sessionLocked(digest); ok {
		if index := s.findAccount(session.Username); index >= 0 {
			return session.Username, s.accounts[index].CreatedAt
		}
	}
	return "", time.Time{}
}

func (s *Store) sessionLocked(digest string) (sessionRecord, bool) {
	index := slices.IndexFunc(s.sessions, func(record sessionRecord) bool { return record.TokenHash == digest })
	if index >= 0 && s.now().Before(s.sessions[index].ExpiresAt) {
		return s.sessions[index], true
	}
	return sessionRecord{}, false
}

// Logout revokes exactly one session. An already revoked or unknown token is unauthorized, so a
// client can tell a stale session from a successful one.
func (s *Store) Logout(token string) error {
	digest, ok := tokenDigest(token)
	if !ok {
		return ErrUnauthorized
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	index := slices.IndexFunc(s.sessions, func(record sessionRecord) bool { return record.TokenHash == digest })
	if index < 0 {
		return ErrUnauthorized
	}
	return s.removeSessionLocked(index)
}

func (s *Store) removeSessionLocked(index int) error {
	sessions := slices.Delete(slices.Clone(s.sessions), index, index+1)
	if err := s.commit(s.accounts, sessions); err != nil {
		return err
	}
	s.sessions = sessions
	return nil
}

// commit writes both lists as one snapshot. Callers hold s.mu.
func (s *Store) commit(accounts []accountRecord, sessions []sessionRecord) error {
	return s.commitWithReserved(accounts, sessions, s.reserved)
}

func (s *Store) commitWithReserved(accounts []accountRecord, sessions []sessionRecord, reserved []reservedName) error {
	value := snapshot{Version: snapshotVersion, Accounts: accounts, Sessions: sessions, Reserved: reserved}
	if value.Accounts == nil {
		value.Accounts = []accountRecord{}
	}
	if value.Sessions == nil {
		value.Sessions = []sessionRecord{}
	}
	raw, err := json.Marshal(value)
	if err != nil || len(raw)+1 > maxSnapshotBytes {
		return ErrStorage
	}
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return ErrStorage
	}
	f, err := os.CreateTemp(dir, ".accounts-*")
	if err != nil {
		return ErrStorage
	}
	temp := f.Name()
	defer os.Remove(temp)
	if err := f.Chmod(0600); err != nil {
		f.Close()
		return ErrStorage
	}
	if _, err := f.Write(append(raw, '\n')); err != nil {
		f.Close()
		return ErrStorage
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return ErrStorage
	}
	if err := f.Close(); err != nil {
		return ErrStorage
	}
	if err := os.Rename(temp, s.path); err != nil {
		return ErrStorage
	}
	for hash, work := range s.work {
		if !slices.ContainsFunc(sessions, func(r sessionRecord) bool { return r.TokenHash == hash }) {
			work.cancel()
			delete(s.work, hash)
		}
	}
	return nil
}

// ActiveUsernames lists only live accounts for one startup probe; no credential is exported.
func (s *Store) ActiveUsernames() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	names := make([]string, len(s.accounts))
	for i, r := range s.accounts {
		names[i] = r.Username
	}
	return names
}
