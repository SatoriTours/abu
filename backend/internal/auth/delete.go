package auth

import (
	"crypto/sha256"
	"encoding/base64"
	"os"
	"path/filepath"
	"slices"
)

func nameDigest(name string) string {
	digest := sha256.Sum256([]byte("abu:reserved-username:v1:" + name))
	return base64.StdEncoding.EncodeToString(digest[:])
}

// nameReserved is called under the store lock, or while loading an unpublished store.
func (s *Store) nameReserved(name string) bool {
	digest := nameDigest(name)
	return slices.ContainsFunc(s.reserved, func(r reservedName) bool { return r.Digest == digest })
}

// ActiveAccount is used by the page-token router, whose caller doesn't hold a login session.
func (s *Store) ActiveAccount(name string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.findAccount(name) >= 0
}

func (s *Store) PendingDeletions() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	var names []string
	for _, r := range s.reserved {
		if r.Pending != "" {
			names = append(names, r.Pending)
		}
	}
	return names
}

// BeginDeletion removes authentication material and records who owns the remaining files in
// the same atomic snapshot. An in-flight login/rotation checks its old record before committing.
func (s *Store) BeginDeletion(token, password, confirm, clientKey string) (string, error) {
	name, ok := s.Authenticate(token)
	if !ok {
		return "", ErrUnauthorized
	}
	if name != confirm {
		return "", ErrConfirmation
	}
	record, key, err := s.verifyPassword(name, password, clientKey)
	if err != nil {
		return "", err
	}
	digest, _ := tokenDigest(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	self, ok := s.sessionLocked(digest)
	index := s.findAccount(name)
	if !ok || self.Username != name || index < 0 || record != s.accounts[index] {
		return "", ErrUnauthorized
	}
	accounts := slices.Delete(slices.Clone(s.accounts), index, index+1)
	sessions := slices.DeleteFunc(slices.Clone(s.sessions), func(r sessionRecord) bool { return r.Username == name })
	reserved := append(slices.Clone(s.reserved), reservedName{Digest: nameDigest(name), Pending: name})
	if err := s.commitWithReserved(accounts, sessions, reserved); err != nil {
		return "", err
	}
	s.accounts, s.sessions, s.reserved = accounts, sessions, reserved
	s.limiter.succeed(key)
	return name, nil
}

// SyncDeletionIntent is a filesystem durability barrier before any private file is removed.
// A failed sync after rename is ambiguous: keep the member revoked and do not unlink files.
func (s *Store) SyncDeletionIntent() error {
	f, err := os.Open(filepath.Dir(s.path))
	if err != nil {
		return ErrStorage
	}
	defer f.Close()
	if f.Sync() != nil {
		return ErrStorage
	}
	return nil
}

func (s *Store) FinishDeletion(name string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	index := slices.IndexFunc(s.reserved, func(r reservedName) bool { return name != "" && r.Pending == name })
	if index < 0 {
		return ErrStorage
	}
	reserved := slices.Clone(s.reserved)
	reserved[index].Pending = ""
	if err := s.commitWithReserved(s.accounts, s.sessions, reserved); err != nil {
		return err
	}
	s.reserved = reserved
	return s.SyncDeletionIntent()
}
