package auth

import (
	"crypto/sha256"
	"encoding/base64"
	"slices"
	"time"
)

// SessionInfo contains only display metadata, not the bearer secret or its stored verifier.
type SessionInfo struct {
	ID        string    `json:"id"`
	Current   bool      `json:"current"`
	CreatedAt time.Time `json:"createdAt"`
	ExpiresAt time.Time `json:"expiresAt"`
}

// Hash the verifier in a separate domain: stable across restarts and existing snapshots,
// without publishing the verifier itself. The prefix also makes the ID invalid as a bearer.
func (r sessionRecord) publicID() string {
	sum := sha256.Sum256([]byte("abu:public-session-id:v1:" + r.TokenHash))
	return "s_" + base64.RawURLEncoding.EncodeToString(sum[:])
}

func (s *Store) Sessions(token string) ([]SessionInfo, error) {
	digest, _ := tokenDigest(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	self, ok := s.sessionLocked(digest)
	if !ok {
		return nil, ErrUnauthorized
	}
	list := []SessionInfo{}
	now := s.now()
	for _, r := range s.sessions {
		if r.Username == self.Username && now.Before(r.ExpiresAt) {
			list = append(list, SessionInfo{r.publicID(), r.TokenHash == digest, r.CreatedAt, r.ExpiresAt})
		}
	}
	return list, nil
}

func (s *Store) RevokeSession(token, id string) error {
	digest, _ := tokenDigest(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	self, ok := s.sessionLocked(digest)
	if !ok {
		return ErrUnauthorized
	}
	now := s.now()
	index := slices.IndexFunc(s.sessions, func(r sessionRecord) bool {
		return r.Username == self.Username && now.Before(r.ExpiresAt) && r.publicID() == id
	})
	if index < 0 {
		return ErrSessionNotFound
	}
	return s.removeSessionLocked(index)
}

func (s *Store) ChangePassword(token, current, next, clientKey string) error {
	name, ok := s.Authenticate(token)
	if !ok {
		return ErrUnauthorized
	}
	if !validPassword(next) {
		return ErrInvalidPassword
	}
	record, key, err := s.verifyPassword(name, current, clientKey)
	if err != nil {
		return err
	}
	replacement, err := s.newPasswordRecord(name, next, record.CreatedAt)
	if err != nil {
		return err
	}
	digest, _ := tokenDigest(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	self, ok := s.sessionLocked(digest)
	index := s.findAccount(name)
	if !ok || self.Username != name || index < 0 || s.accounts[index] != record {
		return ErrUnauthorized
	}
	accounts := slices.Clone(s.accounts)
	accounts[index] = replacement
	sessions := slices.DeleteFunc(slices.Clone(s.sessions), func(r sessionRecord) bool { return r.Username == name })
	if err := s.commit(accounts, sessions); err != nil {
		return err
	}
	s.accounts, s.sessions = accounts, sessions
	s.limiter.succeed(key)
	return nil
}

// SessionReference binds a short-lived native consent operation to an individual login.
// Its public ID can never authenticate a request.
func (s *Store) SessionReference(token, name string) (string, bool) {
	digest, _ := tokenDigest(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	r, ok := s.sessionLocked(digest)
	if !ok || r.Username != name {
		return "", false
	}
	return r.publicID(), true
}
func (s *Store) HasSessionReference(name, id string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	return slices.ContainsFunc(s.sessions, func(r sessionRecord) bool { return r.Username == name && now.Before(r.ExpiresAt) && r.publicID() == id })
}
