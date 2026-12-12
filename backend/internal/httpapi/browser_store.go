package httpapi

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"time"
)

// browserSnapshotVersion changes only with an incompatible on-disk shape. A damaged file is
// reported instead of rewritten, so a failed load never destroys the preserved snapshot.
const browserSnapshotVersion = 1

const (
	browserTaskLimit       = 200
	browserTaskContentMax  = 4000
	browserCredentialLimit = 32
	browserIdentityLimit   = 8
	browserGrantLimit      = 32
)

// Browser task states. waiting_handover means the executor stopped before an externally
// visible action and a person must finish it; the outcome is known and resumable.
const (
	browserTaskQueued      = "queued"
	browserTaskRunning     = "running"
	browserTaskWaiting     = "waiting_handover"
	browserTaskCompleted   = "completed"
	browserTaskFailed      = "failed"
	browserTaskInterrupted = "interrupted"
	browserTaskCancelled   = "cancelled"
)

type browserIdentity struct {
	ID        string    `json:"id"`
	Name      string    `json:"name"`
	CreatedAt time.Time `json:"createdAt"`
	// Grants lists the roles explicitly allowed to drive this identity's browser. A role
	// delete removes its grant through the normal store delete hook.
	Grants []string `json:"grants"`
	// OwnerBotID marks the bot whose dedicated identity this is. Empty means a manual or
	// legacy shared identity. Revision guards concurrent grant changes.
	OwnerBotID string `json:"ownerBotId,omitempty"`
	Revision   int64  `json:"revision"`
}

type browserTask struct {
	ID            string    `json:"id"`
	IdentityID    string    `json:"identityId"`
	BotID         string    `json:"botId"`
	Content       string    `json:"content"`
	Kind          string    `json:"kind,omitempty"`
	Stage         string    `json:"stage,omitempty"`
	TargetHost    string    `json:"targetHost,omitempty"`
	SessionID     string    `json:"sessionId,omitempty"`
	Status        string    `json:"status"`
	Result        string    `json:"result,omitempty"`
	Error         string    `json:"error,omitempty"`
	DeliveryState string    `json:"deliveryState,omitempty"`
	DeliveryError string    `json:"deliveryError,omitempty"`
	Steps         int       `json:"steps"`
	Generation    int64     `json:"generation"`
	CreatedAt     time.Time `json:"createdAt"`
	UpdatedAt     time.Time `json:"updatedAt"`
	// Seq orders queued work without relying on wall-clock resolution.
	Seq int64 `json:"seq"`
}

// browserCredential is metadata only. The password lives in the upstream auth vault, encrypted
// with a key kept outside the profile directory; it is never part of this snapshot.
type browserCredential struct {
	IdentityID string    `json:"identityId"`
	Name       string    `json:"name"`
	Origin     string    `json:"origin"`
	URL        string    `json:"url"`
	Username   string    `json:"username"`
	Bots       []string  `json:"bots"`
	CreatedAt  time.Time `json:"createdAt"`
}

type browserSnapshot struct {
	Version     int                 `json:"version"`
	Identities  []browserIdentity   `json:"identities"`
	Tasks       []browserTask       `json:"tasks"`
	Credentials []browserCredential `json:"credentials"`
	Seq         int64               `json:"seq"`
}

// browserStore serializes the browser metadata of one account space. An empty path keeps the
// snapshot in memory only, which is how an unauthenticated temporary identity stays isolated.
type browserStore struct {
	mu   sync.Mutex
	path string
	snap browserSnapshot
}

func openBrowserStore(path string) (*browserStore, error) {
	s := &browserStore{path: path, snap: browserSnapshot{Version: browserSnapshotVersion}}
	if path == "" {
		return s, nil
	}
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, errors.New("cannot read the browser snapshot")
	}
	var snap browserSnapshot
	if json.Unmarshal(raw, &snap) != nil || snap.Version != browserSnapshotVersion {
		return nil, errors.New("invalid browser snapshot")
	}
	if err := validateBrowserSnapshot(snap); err != nil {
		return nil, err
	}
	s.snap = snap
	return s, nil
}

func validateBrowserSnapshot(snap browserSnapshot) error {
	if len(snap.Identities) > browserIdentityLimit || len(snap.Tasks) > browserTaskLimit ||
		len(snap.Credentials) > browserCredentialLimit {
		return errors.New("browser snapshot exceeds its bounds")
	}
	seen := map[string]bool{}
	for _, identity := range snap.Identities {
		if !validBrowserIdentityID(identity.ID) || seen[identity.ID] || len(identity.Grants) > browserGrantLimit ||
			identity.Revision < 0 || (identity.OwnerBotID != "" && !taskIDPattern.MatchString(identity.OwnerBotID)) {
			return errors.New("invalid browser identity")
		}
		for _, grant := range identity.Grants {
			if !taskIDPattern.MatchString(grant) {
				return errors.New("invalid browser grant")
			}
		}
		seen[identity.ID] = true
	}
	tasks := map[string]bool{}
	for _, task := range snap.Tasks {
		if !taskIDPattern.MatchString(task.ID) || tasks[task.ID] || !seen[task.IdentityID] ||
			!taskIDPattern.MatchString(task.BotID) || !validTaskText(task.Content) || !validBrowserTaskStatus(task.Status) ||
			(task.SessionID != "" && !taskIDPattern.MatchString(task.SessionID)) ||
			(task.Kind != "" && task.Kind != browserTaskGoogleFirstResult && task.Kind != browserTaskPublicPageRead) ||
			(task.Stage != "" && !validGoogleStage(task.Stage)) ||
			(task.TargetHost != "" && !validBrowserHost(task.TargetHost)) {
			return errors.New("invalid browser task")
		}
		tasks[task.ID] = true
	}
	creds := map[string]bool{}
	for _, cred := range snap.Credentials {
		key := cred.IdentityID + "/" + cred.Name
		if !validBrowserIdentityID(cred.IdentityID) || !validBrowserCredentialName(cred.Name) || creds[key] || len(cred.Bots) > browserGrantLimit {
			return errors.New("invalid browser credential")
		}
		origin, _, err := normalizeBrowserLoginURL(cred.URL)
		if err != nil || origin != cred.Origin {
			return errors.New("invalid browser credential origin")
		}
		creds[key] = true
	}
	return nil
}

func validBrowserTaskStatus(status string) bool {
	switch status {
	case browserTaskQueued, browserTaskRunning, browserTaskWaiting, browserTaskCompleted,
		browserTaskFailed, browserTaskInterrupted, browserTaskCancelled:
		return true
	}
	return false
}

func validBrowserIdentityID(id string) bool {
	return taskIDPattern.MatchString(id) && len(id) <= 32
}

func validBrowserCredentialName(name string) bool {
	if len(name) < 1 || len(name) > 48 {
		return false
	}
	for _, r := range name {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '_' || r == '-' {
			continue
		}
		return false
	}
	return true
}

func (s *browserStore) saveLocked() error {
	if s.path == "" {
		return nil
	}
	raw, err := json.Marshal(s.snap)
	if err != nil {
		return err
	}
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".browser-*")
	if err != nil {
		return err
	}
	name := f.Name()
	defer os.Remove(name)
	if err = f.Chmod(0600); err == nil {
		_, err = f.Write(raw)
	}
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	if err := os.Rename(name, s.path); err != nil {
		return err
	}
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
	return nil
}

func (s *browserStore) identities() []browserIdentity {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.snap.Identities)
}

func (s *browserStore) identity(id string) (browserIdentity, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, identity := range s.snap.Identities {
		if identity.ID == id {
			return identity, true
		}
	}
	return browserIdentity{}, false
}

func (s *browserStore) createIdentity(id, name, ownerBotID string, now time.Time) (browserIdentity, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, identity := range s.snap.Identities {
		if identity.ID == id {
			return identity, nil
		}
	}
	if len(s.snap.Identities) >= browserIdentityLimit {
		return browserIdentity{}, errBrowserLimit
	}
	grants := []string{}
	if ownerBotID != "" {
		grants = append(grants, ownerBotID)
	}
	identity := browserIdentity{ID: id, Name: name, CreatedAt: now.UTC(), Grants: grants, OwnerBotID: ownerBotID, Revision: 1}
	s.snap.Identities = append(s.snap.Identities, identity)
	if err := s.saveLocked(); err != nil {
		s.snap.Identities = s.snap.Identities[:len(s.snap.Identities)-1]
		return browserIdentity{}, err
	}
	return identity, nil
}

func (s *browserStore) setGrant(identityID, botID string, granted bool, confirmShare bool, expectedRevision *int64) (browserIdentity, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.snap.Identities {
		identity := &s.snap.Identities[i]
		if identity.ID != identityID {
			continue
		}
		index := slices.Index(identity.Grants, botID)
		if granted {
			if index >= 0 {
				return *identity, nil
			}
			if !confirmShare {
				return browserIdentity{}, errBrowserShareConfirmation
			}
			if expectedRevision == nil {
				return browserIdentity{}, errBrowserRevisionRequired
			}
			if *expectedRevision != identity.Revision {
				return browserIdentity{}, errBrowserRevision
			}
			if len(identity.Grants) >= browserGrantLimit {
				return browserIdentity{}, errBrowserLimit
			}
			before := *identity
			before.Grants = slices.Clone(identity.Grants)
			identity.Grants = append(identity.Grants, botID)
			identity.Revision++
			if err := s.saveLocked(); err != nil {
				*identity = before
				return browserIdentity{}, err
			}
			return *identity, nil
		}
		if index < 0 {
			return *identity, nil
		}
		before := *identity
		before.Grants = slices.Clone(identity.Grants)
		identity.Grants = slices.Delete(identity.Grants, index, index+1)
		identity.Revision++
		if err := s.saveLocked(); err != nil {
			*identity = before
			return browserIdentity{}, err
		}
		return *identity, nil
	}
	return browserIdentity{}, errBrowserNotFound
}

// ensureBotIdentity atomically creates the bot's dedicated identity and its owner grant. An
// existing dedicated identity is returned without re-granting after an explicit revocation.
func (s *browserStore) ensureBotIdentity(id, name, botID string, now time.Time) (browserIdentity, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, identity := range s.snap.Identities {
		if identity.ID != id {
			continue
		}
		if identity.OwnerBotID != botID {
			return browserIdentity{}, errBrowserNotFound
		}
		return identity, nil
	}
	if len(s.snap.Identities) >= browserIdentityLimit {
		return browserIdentity{}, errBrowserLimit
	}
	identity := browserIdentity{ID: id, Name: name, CreatedAt: now.UTC(), Grants: []string{botID}, OwnerBotID: botID, Revision: 1}
	s.snap.Identities = append(s.snap.Identities, identity)
	if err := s.saveLocked(); err != nil {
		s.snap.Identities = s.snap.Identities[:len(s.snap.Identities)-1]
		return browserIdentity{}, err
	}
	return identity, nil
}

func (s *browserStore) authorized(identityID, botID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, identity := range s.snap.Identities {
		if identity.ID == identityID {
			return slices.Contains(identity.Grants, botID)
		}
	}
	return false
}

func (s *browserStore) tasksFor(identityID string) []browserTask {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]browserTask, 0)
	for _, task := range s.snap.Tasks {
		if task.IdentityID == identityID {
			out = append(out, task)
		}
	}
	slices.SortFunc(out, func(a, b browserTask) int { return int(a.Seq - b.Seq) })
	return out
}

func (s *browserStore) task(id string) (browserTask, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, task := range s.snap.Tasks {
		if task.ID == id {
			return task, true
		}
	}
	return browserTask{}, false
}

func (s *browserStore) addTask(task browserTask) (browserTask, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, existing := range s.snap.Tasks {
		if existing.ID == task.ID {
			return existing, nil
		}
	}
	if len(s.snap.Tasks) >= browserTaskLimit {
		// Prune the oldest finished task; active work is never dropped.
		index := -1
		for i, existing := range s.snap.Tasks {
			if existing.Status == browserTaskQueued || existing.Status == browserTaskRunning || existing.Status == browserTaskWaiting {
				continue
			}
			index = i
			break
		}
		if index < 0 {
			return browserTask{}, errBrowserLimit
		}
		s.snap.Tasks = slices.Delete(s.snap.Tasks, index, index+1)
	}
	s.snap.Seq++
	task.Seq = s.snap.Seq
	if task.CreatedAt.IsZero() {
		task.CreatedAt = time.Now().UTC()
	}
	task.UpdatedAt = task.CreatedAt
	s.snap.Tasks = append(s.snap.Tasks, task)
	if err := s.saveLocked(); err != nil {
		s.snap.Tasks = s.snap.Tasks[:len(s.snap.Tasks)-1]
		return browserTask{}, err
	}
	return task, nil
}

// completeTaskIfRunning is the linearization point for a successful browser run. A cancel or
// takeover that already changed the durable status wins; a late result cannot overwrite it.
func (s *browserStore) completeTaskIfRunning(id, result string) (browserTask, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.snap.Tasks {
		task := &s.snap.Tasks[i]
		if task.ID != id {
			continue
		}
		if task.Status != browserTaskRunning {
			return *task, false, nil
		}
		before := *task
		task.Status = browserTaskCompleted
		task.Result = truncateBrowserText(result)
		task.Error = ""
		task.Stage = ""
		task.TargetHost = ""
		task.UpdatedAt = time.Now().UTC()
		if err := s.saveLocked(); err != nil {
			*task = before
			return browserTask{}, false, err
		}
		return *task, true, nil
	}
	return browserTask{}, false, errBrowserNotFound
}

// cancelTask atomically decides and applies cancellation against the current durable status.
// It returns the actual status before the transition so the caller can release only the
// resources that belonged to that state. Terminal states are never rewritten.
func (s *browserStore) cancelTask(id, errorCode string) (browserTask, string, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.snap.Tasks {
		task := &s.snap.Tasks[i]
		if task.ID != id {
			continue
		}
		previous := task.Status
		switch previous {
		case browserTaskQueued, browserTaskRunning, browserTaskWaiting:
		default:
			return *task, previous, false, nil
		}
		before := *task
		task.Status = browserTaskCancelled
		task.Error = errorCode
		task.UpdatedAt = time.Now().UTC()
		if err := s.saveLocked(); err != nil {
			*task = before
			return browserTask{}, previous, false, err
		}
		return *task, previous, true, nil
	}
	return browserTask{}, "", false, errBrowserNotFound
}

// cancelTasksForBot transitions every current cancellable task of this bot in one pass. The
// returned pre-state is the durable status at the instant of each transition.
func (s *browserStore) cancelTasksForBot(identityID, botID, errorCode string) (map[string]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	previous := map[string]string{}
	for i := range s.snap.Tasks {
		task := &s.snap.Tasks[i]
		if task.IdentityID != identityID || task.BotID != botID {
			continue
		}
		switch task.Status {
		case browserTaskQueued, browserTaskRunning, browserTaskWaiting:
		default:
			continue
		}
		before := *task
		task.Status = browserTaskCancelled
		task.Error = errorCode
		task.UpdatedAt = time.Now().UTC()
		if err := s.saveLocked(); err != nil {
			*task = before
			return nil, err
		}
		previous[task.ID] = before.Status
	}
	return previous, nil
}

// finishTasks transitions current active tasks for one identity in one durable pass.
func (s *browserStore) finishTasks(identityID, reason string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.snap.Tasks {
		task := &s.snap.Tasks[i]
		if task.IdentityID != identityID {
			continue
		}
		switch task.Status {
		case browserTaskQueued, browserTaskRunning, browserTaskWaiting:
		default:
			continue
		}
		before := *task
		task.Status = browserTaskInterrupted
		task.Error = reason
		task.UpdatedAt = time.Now().UTC()
		if err := s.saveLocked(); err != nil {
			*task = before
			return err
		}
	}
	return nil
}

func (s *browserStore) updateTask(id string, mutate func(*browserTask)) (browserTask, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.snap.Tasks {
		if s.snap.Tasks[i].ID != id {
			continue
		}
		before := s.snap.Tasks[i]
		mutate(&s.snap.Tasks[i])
		s.snap.Tasks[i].UpdatedAt = time.Now().UTC()
		if err := s.saveLocked(); err != nil {
			s.snap.Tasks[i] = before
			return browserTask{}, err
		}
		return s.snap.Tasks[i], nil
	}
	return browserTask{}, errBrowserNotFound
}

// interruptUnfinishedTasks marks every recovered non-terminal run as interrupted. The process
// stopped without recording an outcome, so the work is never replayed automatically.
func (s *browserStore) interruptUnfinishedTasks() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	changed := false
	for i := range s.snap.Tasks {
		switch s.snap.Tasks[i].Status {
		case browserTaskQueued, browserTaskRunning, browserTaskWaiting:
			s.snap.Tasks[i].Status = browserTaskInterrupted
			s.snap.Tasks[i].Error = "interrupted"
			s.snap.Tasks[i].UpdatedAt = time.Now().UTC()
			changed = true
		}
	}
	if !changed {
		return nil
	}
	return s.saveLocked()
}

func (s *browserStore) credentials() []browserCredential {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.snap.Credentials)
}

func (s *browserStore) credentialsFor(identityID string) []browserCredential {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []browserCredential{}
	for _, cred := range s.snap.Credentials {
		if cred.IdentityID == identityID {
			out = append(out, cred)
		}
	}
	return out
}

func (s *browserStore) credential(identityID, name string) (browserCredential, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, cred := range s.snap.Credentials {
		if cred.IdentityID == identityID && cred.Name == name {
			return cred, true
		}
	}
	return browserCredential{}, false
}

func (s *browserStore) putCredential(cred browserCredential) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.snap.Credentials {
		if s.snap.Credentials[i].Name != cred.Name || s.snap.Credentials[i].IdentityID != cred.IdentityID {
			continue
		}
		before := s.snap.Credentials[i]
		s.snap.Credentials[i] = cred
		if err := s.saveLocked(); err != nil {
			s.snap.Credentials[i] = before
			return err
		}
		return nil
	}
	if len(s.snap.Credentials) >= browserCredentialLimit {
		return errBrowserLimit
	}
	s.snap.Credentials = append(s.snap.Credentials, cred)
	if err := s.saveLocked(); err != nil {
		s.snap.Credentials = s.snap.Credentials[:len(s.snap.Credentials)-1]
		return err
	}
	return nil
}

func (s *browserStore) deleteCredential(identityID, name string) (browserCredential, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, cred := range s.snap.Credentials {
		if cred.Name != name || cred.IdentityID != identityID {
			continue
		}
		s.snap.Credentials = slices.Delete(s.snap.Credentials, i, i+1)
		if err := s.saveLocked(); err != nil {
			s.snap.Credentials = append(s.snap.Credentials, cred)
			return browserCredential{}, err
		}
		return cred, nil
	}
	return browserCredential{}, errBrowserNotFound
}

// purgeBot removes every record that names a deleted role and returns a rollback that restores
// the previous snapshot if a later child purge fails.
func (s *browserStore) purgeBot(botID string) (func() error, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	before := s.snap
	after := browserSnapshot{Version: before.Version, Seq: before.Seq}
	after.Identities = make([]browserIdentity, 0, len(before.Identities))
	for _, identity := range before.Identities {
		clone := identity
		clone.Grants = slices.DeleteFunc(slices.Clone(identity.Grants), func(id string) bool { return id == botID })
		after.Identities = append(after.Identities, clone)
	}
	after.Credentials = make([]browserCredential, 0, len(before.Credentials))
	for _, cred := range before.Credentials {
		clone := cred
		clone.Bots = slices.DeleteFunc(slices.Clone(cred.Bots), func(id string) bool { return id == botID })
		after.Credentials = append(after.Credentials, clone)
	}
	after.Tasks = slices.DeleteFunc(slices.Clone(before.Tasks), func(task browserTask) bool { return task.BotID == botID })
	s.snap = after
	if err := s.saveLocked(); err != nil {
		s.snap = before
		return nil, err
	}
	return func() error {
		s.mu.Lock()
		defer s.mu.Unlock()
		s.snap = before
		return s.saveLocked()
	}, nil
}

var (
	errBrowserLimit             = errors.New("browser limit reached")
	errBrowserNotFound          = errors.New("browser record not found")
	errBrowserRevision          = errors.New("browser identity revision changed")
	errBrowserRevisionRequired  = errors.New("browser identity revision required")
	errBrowserShareConfirmation = errors.New("browser share confirmation required")
)

func newBrowserRandomID(prefix string) string {
	var raw [12]byte
	if _, err := rand.Read(raw[:]); err != nil {
		panic(fmt.Sprintf("browser random id: %v", err))
	}
	return prefix + hex.EncodeToString(raw[:])
}
