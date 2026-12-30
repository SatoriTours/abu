package httpapi

import (
	"bytes"
	"context"
	"crypto/subtle"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

const (
	defaultSessionID    = "default"
	defaultSessionTitle = "默认对话"
	newSessionTitle     = "新对话"
	// maxSessionsPerBot bounds the sessions of one role, including the default session slot.
	maxSessionsPerBot = 50
	// These limits only validate legacy JSON during import, never new SQLite history.
	maxSessionMessages   = 500
	maxTotalMessages     = 5000
	maxChatSnapshotBytes = 32 * 1024 * 1024
	maxSessionTitleRunes = 60
	chatSnapshotVersion  = 2
	// defaultPageLimit is the history page size when the caller does not ask for one.
	defaultPageLimit = 200
	maxPageLimit     = 200
)

type Message struct {
	Document        *documentSelection `json:"document,omitempty"`
	DocumentSources []documentCitation `json:"documentSources,omitempty"`
	RunID           string             `json:"runId,omitempty"`
	Lookup          []lookupStep       `json:"lookup,omitempty"`
	UsesSource      bool               `json:"usesSource,omitempty"`
	MaterialName    string             `json:"materialName,omitempty"`
	QuoteID         string             `json:"quoteId,omitempty"`
	QuoteCreated    string             `json:"quoteCreated,omitempty"`
	ReminderPlanID  string             `json:"reminderPlanId,omitempty"`
	TaskDeliveryID  string             `json:"taskDeliveryId,omitempty"`
	ID              string             `json:"id"`
	BotID           string             `json:"botId"`
	SessionID       string             `json:"sessionId,omitempty"`
	Content         string             `json:"content"`
	CreatedAt       string             `json:"createdAt"`
	Reply           string             `json:"reply,omitempty"`
	ReplyStatus     string             `json:"replyStatus,omitempty"`
	ReplyModel      string             `json:"replyModel,omitempty"`
	FallbackRoute   string             `json:"fallbackRoute,omitempty"`
	FallbackAllowed bool               `json:"fallbackAllowed,omitempty"`
	FallbackFrom    string             `json:"fallbackFrom,omitempty"`
	AnswerID        string             `json:"answerId,omitempty"`
	Answers         []chatAnswer       `json:"answers,omitempty"`
	Bookmarked      bool               `json:"bookmarked,omitempty"`
	RoutingRevision string             `json:"routingRevision,omitempty"`
	Forwarded       bool               `json:"forwarded,omitempty"`
}

// Session is one named conversation of one role. A role's default session is implicit until it
// is renamed, so a snapshot may hold messages of a session that has no stored row.
type Session struct {
	ID        string `json:"id"`
	BotID     string `json:"botId"`
	Title     string `json:"title"`
	CreatedAt string `json:"createdAt"`
	UpdatedAt string `json:"updatedAt"`
	// Both model fields empty means a legacy session that follows the role model.
	ModelID         string `json:"modelId,omitempty"`
	ModelSource     string `json:"modelSource,omitempty"`
	RoutingRevision string `json:"routingRevision,omitempty"`
	Pinned          bool   `json:"pinned,omitempty"`
	Favorite        bool   `json:"favorite,omitempty"`
	Archived        bool   `json:"archived,omitempty"`
	AITitle         bool   `json:"aiTitle,omitempty"`
	ManualTitle     bool   `json:"manualTitle,omitempty"`
	TitleAttempted  bool   `json:"titleAttempted,omitempty"`
	BranchKey       string `json:"branchKey,omitempty"`
	Temporary       bool   `json:"temporary,omitempty"`
}

// chatSnapshot is the on-disk form. Sessions and messages share one file, so a session rename
// and a message write can never be split across two snapshots that disagree.
type chatSnapshot struct {
	Version  int         `json:"version"`
	Sessions []Session   `json:"sessions"`
	Messages []Message   `json:"messages"`
	Extras   *chatExtras `json:"extras,omitempty"`
}

// activeReply tracks the single in-flight generation of one (role, session) so that a client can
// cancel it without holding the store lock across the model call.
type activeReply struct {
	documentIDs []string
	messageID   string
	// runID is the caller-supplied round identifier. A cancel request that names a different
	// round must not stop this generation.
	runID     string
	cancel    context.CancelFunc
	cancelled bool
	partial   string
}

type chatStore struct {
	meterOwner  string
	comparisons int
	documentKey string
	syncWatches map[string]*chatWatch
	syncEpoch   string
	browser     *Browser
	*rowStore
	workers             map[runKey]context.CancelFunc
	workersDone         sync.WaitGroup
	autoArmed           map[[2]string]autoMemoryCandidate
	autoWork            *autoMemoryWork
	closing             bool
	titleRunning        bool
	cancelTitle         context.CancelFunc
	collabStorageFailed bool
	mu                  sync.Mutex

	sessions []Session

	// generating and active are keyed by (role, session), so two sessions of one role never
	// block each other's newest turn and a role delete sees every in-flight generation.
	generating map[[2]string]bool
	active     map[[2]string]*activeReply
	provider   model.Completer
	bots       *Bots
}

// NewChatHandler opens one space. Only one serving process may own its directory.
func NewChatHandler(path, token string) (http.Handler, error) {
	return NewChatHandlerWithModel(path, token, nil)
}

func NewChatHandlerWithModel(path, token string, provider model.Completer) (http.Handler, error) {
	return NewChatHandlerWithBots(path, token, provider, nil)
}

func NewChatHandlerWithBots(path, token string, provider model.Completer, bots *Bots) (http.Handler, error) {
	if token != "" && len(token) < 32 {
		return nil, errors.New("ABU_DEV_TOKEN must contain at least 32 bytes")
	}
	db, err := openRows(path, "abu-chat-v1", func(tx *sql.Tx) error {
		var x chatExtras
		sessions, messages, e := loadChatStore(path, bots, &x)
		if e != nil {
			return e
		}
		if e = insertRows(tx, "message", messages); e != nil {
			return e
		}
		if e = insertRows(tx, "session", sessions); e != nil {
			return e
		}
		if e = insertRows(tx, "memory", x.Memories); e != nil {
			return e
		}
		if e = insertRows(tx, "grant", x.Grants); e != nil {
			return e
		}
		return insertRows(tx, "run", x.Runs)
	})
	if err != nil {
		return nil, err
	}
	if err = db.checkOwners(bots); err != nil {
		db.Close()
		return nil, err
	}
	sessions, err := readRows[Session](db, "kind='session' ORDER BY seq")
	if err != nil {
		db.Close()
		return nil, err
	}
	for i := range sessions {
		row := &sessions[i]
		if !row.TitleAttempted && row.BranchKey == "" && row.Title != defaultSessionTitle && row.Title != newSessionTitle {
			row.ManualTitle = true
		}
	}
	var documentKey string
	if err = db.QueryRow("SELECT identity FROM meta").Scan(&documentKey); err != nil {
		db.Close()
		return nil, err
	}
	store := &chatStore{documentKey: documentKey, syncWatches: map[string]*chatWatch{}, syncEpoch: newSyncVersion(), rowStore: db, sessions: sessions, provider: provider, bots: bots, workers: map[runKey]context.CancelFunc{}, generating: map[[2]string]bool{}, active: map[[2]string]*activeReply{}}
	if err = transaction(db.DB, func(tx *sql.Tx) error {
		rows, e := readRows[Message](tx, "kind='message' AND state='running'")
		if e != nil {
			return e
		}
		for _, m := range rows {
			m.ReplyStatus = "interrupted"
			if e = putRow(tx, "message", m); e != nil {
				return e
			}
			if e = store.bumpTurn(tx, m.BotID, m.SessionID, false); e != nil {
				return e
			}
		}
		return nil
	}); err != nil {
		db.Close()
		return nil, err
	}
	if err = db.recoverRows("run", func(raw []byte) (any, error) {
		var v CollaborationRun
		e := json.Unmarshal(raw, &v)
		v.Status = "interrupted"
		return v, e
	}); err != nil {
		db.Close()
		return nil, err
	}
	if bots != nil {
		bots.provider = provider
		bots.RegisterDeleteHook(store)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /api/chat/replies", store.reply)
	mux.HandleFunc("POST /api/chat/replies/stream", store.replyStream)
	mux.HandleFunc("POST /api/chat/replies/fallback", func(w http.ResponseWriter, r *http.Request) { store.planReply(w, r) })
	mux.HandleFunc("POST /api/chat/replies/cancel", store.cancelReply)
	mux.HandleFunc("POST /api/chat/replies/handoff", store.lookupHandoff)
	mux.HandleFunc("GET /api/chat/sync", store.chatSync)
	mux.HandleFunc("POST /api/chat/read", store.chatRead)
	mux.HandleFunc("GET /api/chat/sessions", store.listSessions)
	mux.HandleFunc("POST /api/chat/sessions", store.createSession)
	mux.HandleFunc("PUT /api/chat/sessions/{id}", store.renameSession)
	mux.HandleFunc("PUT /api/chat/sessions/{id}/model", store.setSessionModel)
	mux.HandleFunc("PATCH /api/chat/sessions/{id}", store.updateSession)
	mux.HandleFunc("POST /api/chat/sessions/{id}/branch", store.branchChat)
	mux.HandleFunc("DELETE /api/chat/sessions/{id}", store.deleteSession)
	mux.HandleFunc("POST /api/chat/search", store.search)
	mux.HandleFunc("GET /api/chat/messages", store.history)
	mux.HandleFunc("GET /api/chat/messages/{id}", store.messageByID)
	mux.HandleFunc("PUT /api/chat/messages/{id}/bookmark", store.bookmarkMessage)
	mux.HandleFunc("PUT /api/chat/messages/{id}/answer", store.selectChatAnswer)
	mux.HandleFunc("POST /api/chat/forward", store.forwardChat)
	mux.HandleFunc("POST /api/chat/model-comparison", store.compareModels)
	mux.HandleFunc("POST /api/chat/messages", store.createMessage)
	mux.HandleFunc("PUT /api/chat/messages/{id}", store.editMessage)
	mux.HandleFunc("DELETE /api/chat/messages", store.clearMessages)
	mux.HandleFunc("DELETE /api/chat/messages/{id}", store.deleteMessage)
	mux.HandleFunc("POST /api/chat/reminder-draft", store.reminderDraft)
	mux.HandleFunc("GET /api/chat/summary", store.summary)
	store.registerExtras(mux)
	store.registerDocuments(mux)
	return &chatHandler{spaceGuard(token, mux), store}, nil
}

// loadChatStore reads the snapshot, if any. A damaged file is an error that keeps its bytes
// untouched: the service refuses to start instead of overwriting an unreadable history.
func loadChatStore(path string, bots *Bots, extras *chatExtras) ([]Session, []Message, error) {
	f, err := os.Open(path)
	if errors.Is(err, os.ErrNotExist) {
		return []Session{}, []Message{}, nil
	}
	if err != nil {
		return nil, nil, err
	}
	defer f.Close()
	raw, readErr := io.ReadAll(io.LimitReader(f, maxChatSnapshotBytes+1))
	if readErr != nil {
		return nil, nil, readErr
	}
	if len(raw) > maxChatSnapshotBytes {
		return nil, nil, errors.New("chat store too large")
	}
	return loadChatSnapshot(raw, bots, extras)
}

// loadChatSnapshot accepts both on-disk forms: the legacy bare message array and the version 2
// object that also carries the stored sessions.
func loadChatSnapshot(raw []byte, bots *Bots, extras *chatExtras) ([]Session, []Message, error) {
	trimmed := bytes.TrimSpace(raw)
	if !validRoleJSON(raw) || len(trimmed) == 0 {
		return nil, nil, errors.New("invalid chat snapshot")
	}
	if trimmed[0] != '{' {
		messages, err := loadLegacyMessages(trimmed, bots)
		return []Session{}, messages, err
	}
	return loadSessionSnapshot(trimmed, bots, extras)
}

// loadLegacyMessages reads the original array form: every message belongs to its role's default
// session, which has no stored row.
func loadLegacyMessages(raw []byte, bots *Bots) ([]Message, error) {
	var rows []json.RawMessage
	if json.Unmarshal(raw, &rows) != nil || rows == nil || len(rows) > maxTotalMessages {
		return nil, errors.New("invalid chat snapshot")
	}
	messages := make([]Message, 0, len(rows))
	seen := map[[2]string]bool{}
	for _, row := range rows {
		fields, ok := scopedBody(row, []string{"id", "content", "createdAt"}, []string{"reply", "replyStatus"})
		var m Message
		if !ok || json.Unmarshal(row, &m) != nil || m.ID == "" || len(m.ID) > 128 ||
			!validTaskText(m.Content) || m.CreatedAt == "" ||
			(m.Reply != "" && !validReplyText(m.Reply)) {
			return nil, errors.New("invalid chat record")
		}
		switch m.ReplyStatus {
		case "", "running", "interrupted", "completed", "failed":
		default:
			return nil, errors.New("invalid chat reply state")
		}
		m.BotID = bodyBotID(fields)
		m.SessionID = defaultSessionID
		key := [2]string{m.BotID, m.ID}
		if _, known := bots.lookup(m.BotID); !known || seen[key] {
			return nil, errors.New("invalid chat record scope")
		}
		seen[key] = true
		messages = append(messages, m)
	}
	return messages, nil
}

// loadSessionSnapshot reads the version 2 form and rejects anything it cannot represent exactly,
// including unknown fields, duplicate keys, null members and cross-scope references.
func loadSessionSnapshot(raw []byte, bots *Bots, extras *chatExtras) ([]Session, []Message, error) {
	fields := exactTodoObject(raw, "version", "sessions", "messages")
	if fields == nil {
		fields = exactTodoObject(raw, "version", "sessions", "messages", "extras")
	}
	if fields == nil {
		return nil, nil, errors.New("invalid chat snapshot")
	}
	var version int
	if json.Unmarshal(fields["version"], &version) != nil || version != chatSnapshotVersion {
		return nil, nil, errors.New("invalid chat snapshot version")
	}
	var sessionRows, messageRows []json.RawMessage
	if json.Unmarshal(fields["sessions"], &sessionRows) != nil || sessionRows == nil ||
		json.Unmarshal(fields["messages"], &messageRows) != nil || messageRows == nil {
		return nil, nil, errors.New("invalid chat snapshot")
	}

	sessions := make([]Session, 0, len(sessionRows))
	known := map[[2]string]bool{}
	perBot := map[string]int{}
	for _, row := range sessionRows {
		var session Session
		sessionFields := exactTodoObject(row, "id", "botId", "title", "createdAt", "updatedAt")
		if sessionFields == nil {
			sessionFields = exactTodoObject(row, "id", "botId", "title", "createdAt", "updatedAt", "modelSource")
		}
		if sessionFields == nil {
			sessionFields = exactTodoObject(row, "id", "botId", "title", "createdAt", "updatedAt", "modelSource", "modelId")
		}
		if sessionFields == nil ||
			json.Unmarshal(row, &session) != nil ||
			!taskIDPattern.MatchString(session.ID) || !taskIDPattern.MatchString(session.BotID) ||
			!validSessionTitle(session.Title) || session.CreatedAt == "" || session.UpdatedAt == "" ||
			!validSessionModelChoice(session.ModelSource, session.ModelID) {
			return nil, nil, errors.New("invalid chat session")
		}
		key := [2]string{session.BotID, session.ID}
		if _, ok := bots.lookup(session.BotID); !ok || known[key] || perBot[session.BotID] >= maxSessionsPerBot {
			return nil, nil, errors.New("invalid chat session scope")
		}
		known[key] = true
		perBot[session.BotID]++
		sessions = append(sessions, session)
	}

	if len(messageRows) > maxTotalMessages {
		return nil, nil, errors.New("invalid chat snapshot")
	}
	messages := make([]Message, 0, len(messageRows))
	seen := map[[2]string]bool{}
	perSession := map[[2]string]int{}
	for _, row := range messageRows {
		// Presence of botId and sessionId is enforced by the field lists, not by the decoder.
		_, ok := scopedBody(row, []string{"id", "content", "createdAt", "botId", "sessionId"},
			[]string{"reply", "replyStatus", "taskDeliveryId"})
		var m Message
		if !ok || json.Unmarshal(row, &m) != nil || m.ID == "" || len(m.ID) > 128 ||
			!validTaskText(m.Content) || m.CreatedAt == "" ||
			(m.Reply != "" && !validReplyText(m.Reply)) {
			return nil, nil, errors.New("invalid chat record")
		}
		switch m.ReplyStatus {
		case "", "running", "interrupted", "completed", "failed":
		default:
			return nil, nil, errors.New("invalid chat reply state")
		}
		key := [2]string{m.BotID, m.ID}
		if _, ok := bots.lookup(m.BotID); !ok || seen[key] {
			return nil, nil, errors.New("invalid chat record scope")
		}
		if !taskIDPattern.MatchString(m.SessionID) ||
			(m.SessionID != defaultSessionID && !known[[2]string{m.BotID, m.SessionID}]) {
			return nil, nil, errors.New("invalid chat record scope")
		}
		scope := [2]string{m.BotID, m.SessionID}
		if perSession[scope] >= maxSessionMessages {
			return nil, nil, errors.New("invalid chat record scope")
		}
		seen[key] = true
		perSession[scope]++
		messages = append(messages, m)
	}
	if data := fields["extras"]; data != nil {
		if !extras.load(data, bots, known) {
			return nil, nil, errors.New("invalid chat extension snapshot")
		}
	}
	return sessions, messages, nil
}

// touch and the associated message mutation commit together.
func (s *chatStore) writeTurn(bot, session, at string, fn func(*sql.Tx) error) error {
	return s.changeTurn(bot, session, at, false, fn)
}

func (s *chatStore) changeTurn(bot, session, at string, deleting bool, fn func(*sql.Tx) error) error {
	i := s.findSessionLocked(bot, session)
	err := transaction(s.DB, func(tx *sql.Tx) error {
		if err := fn(tx); err != nil {
			return err
		}
		if err := s.bumpTurn(tx, bot, session, deleting); err != nil {
			return err
		}
		if i < 0 || at == "" {
			return nil
		}
		row := s.sessions[i]
		row.UpdatedAt = at
		return putRow(tx, "session", row)
	})
	if err == nil {
		if i >= 0 && at != "" {
			s.sessions[i].UpdatedAt = at
		}
		s.wakeChat(bot, at != "")
	}
	return err
}
func (s *chatStore) message(w http.ResponseWriter, bot, session, id string) (Message, bool) {
	m, e := readOne[Message](s, "kind='message' AND bot=? AND id=? AND session=?", bot, id, session)
	if errors.Is(e, sql.ErrNoRows) {
		apiError(w, 404, "message_not_found")
	} else if e != nil {
		apiError(w, 500, "storage_failed")
	}
	return s.visibleMessage(m), e == nil
}

// validSessionTitle rejects a blank or oversized session title before it is stored.
func validSessionTitle(title string) bool {
	return utf8.ValidString(title) && strings.TrimSpace(title) != "" &&
		utf8.RuneCountInString(title) <= maxSessionTitleRunes
}

func nowStamp() string { return time.Now().UTC().Format(time.RFC3339Nano) }

// optionalSessionID accepts an omitted session and otherwise requires the shared short id shape.
func optionalSessionID(fields map[string]json.RawMessage) (string, bool) {
	if fields["sessionId"] == nil {
		return defaultSessionID, true
	}
	var id string
	if json.Unmarshal(fields["sessionId"], &id) != nil || !taskIDPattern.MatchString(id) {
		return "", false
	}
	return id, true
}

// queryScope parses the role and session query of one message route. Only these two keys are
// accepted, at most once each, and the session is validated like a body field.
func queryScope(r *http.Request) (string, string, int, string) {
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		return "", "", 400, "invalid_bot_id"
	}
	for key, values := range q {
		switch key {
		case "botId":
			if len(values) != 1 {
				return "", "", 400, "invalid_bot_id"
			}
		case "sessionId":
			if len(values) != 1 {
				return "", "", 400, "invalid_session_id"
			}
		default:
			return "", "", 400, "invalid_message"
		}
	}
	botID, sessionID := defaultBotID, defaultSessionID
	if values := q["botId"]; len(values) == 1 {
		botID = values[0]
	}
	if !taskIDPattern.MatchString(botID) {
		return "", "", 400, "invalid_bot_id"
	}
	if values := q["sessionId"]; len(values) == 1 {
		sessionID = values[0]
	}
	if !taskIDPattern.MatchString(sessionID) {
		return "", "", 400, "invalid_session_id"
	}
	return botID, sessionID, 0, ""
}

// historyQuery is the parsed pagination request of one history read.
type historyQuery struct {
	botID     string
	sessionID string
	before    string
	limit     int
}

func parseHistoryQuery(r *http.Request) (historyQuery, int, string) {
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		return historyQuery{}, 400, "invalid_message"
	}
	for key, values := range q {
		switch key {
		case "botId", "sessionId", "before", "limit":
			if len(values) != 1 {
				switch key {
				case "botId":
					return historyQuery{}, 400, "invalid_bot_id"
				case "sessionId":
					return historyQuery{}, 400, "invalid_session_id"
				default:
					return historyQuery{}, 400, "invalid_message"
				}
			}
		default:
			return historyQuery{}, 400, "invalid_message"
		}
	}
	out := historyQuery{botID: defaultBotID, sessionID: defaultSessionID, limit: defaultPageLimit}
	if values := q["botId"]; len(values) == 1 {
		out.botID = values[0]
	}
	if !taskIDPattern.MatchString(out.botID) {
		return historyQuery{}, 400, "invalid_bot_id"
	}
	if values := q["sessionId"]; len(values) == 1 {
		out.sessionID = values[0]
	}
	if !taskIDPattern.MatchString(out.sessionID) {
		return historyQuery{}, 400, "invalid_session_id"
	}
	if values := q["before"]; len(values) == 1 {
		if values[0] == "" || len(values[0]) > 128 {
			return historyQuery{}, 400, "invalid_message"
		}
		out.before = values[0]
	}
	if values := q["limit"]; len(values) == 1 {
		parsed, convErr := strconv.Atoi(values[0])
		if convErr != nil || parsed < 1 || parsed > maxPageLimit {
			return historyQuery{}, 400, "invalid_message"
		}
		out.limit = parsed
	}
	return out, 0, ""
}

// history returns one page of one session, oldest message first. Older pages are requested with
// the nextBefore cursor of the previous response.
func (s *chatStore) history(w http.ResponseWriter, r *http.Request) {
	query, status, code := parseHistoryQuery(r)
	if code != "" {
		apiError(w, status, code)
		return
	}
	bot, ok := s.bots.resolve(w, query.botID)
	if !ok {
		return
	}
	scoped, status, code := s.historyPage(query)
	if code != "" {
		apiError(w, status, code)
		return
	}
	hasMore, nextBefore := false, ""
	if len(scoped) > query.limit {
		scoped = scoped[len(scoped)-query.limit:]
		hasMore, nextBefore = true, scoped[0].ID
	}
	s.mu.Lock()
	provider, _, _, _, _ := s.resolveSessionModelLocked(bot, query.sessionID)
	s.mu.Unlock()
	writeJSON(w, 200, struct {
		Messages        []Message `json:"messages"`
		ModelConfigured bool      `json:"modelConfigured"`
		SessionID       string    `json:"sessionId"`
		HasMore         bool      `json:"hasMore"`
		NextBefore      string    `json:"nextBefore,omitempty"`
	}{scoped, provider != nil, query.sessionID, hasMore, nextBefore})
}

// Never hold the write lock while sending a potentially large page to a slow client.
func (s *chatStore) historyPage(q historyQuery) ([]Message, int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.hasSessionLocked(q.botID, q.sessionID) {
		return nil, 404, "session_not_found"
	}
	rows, e := scopedPage[Message](s.rowStore, "message", q.botID, q.sessionID, q.before, q.limit+1)
	if errors.Is(e, sql.ErrNoRows) {
		return nil, 404, "message_not_found"
	}
	if e != nil {
		return nil, 500, "storage_failed"
	}
	for i := range rows {
		rows[i] = publicChatMessage(s.visibleMessage(rows[i]))
	}
	return rows, 200, ""
}

// After a failed final write, a durable running marker with no active call is uncertain.
func (s *chatStore) visibleMessage(m Message) Message {
	if m.ReplyStatus == "running" {
		if a := s.active[[2]string{m.BotID, m.SessionID}]; a == nil || a.messageID != m.ID {
			m.ReplyStatus = "interrupted"
		} else if len(a.partial) > len(m.Reply) {
			m.Reply = a.partial
		}
	}
	return m
}

func (s *chatStore) createMessage(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 768<<10))
	fields, ok := scopedBody(raw, []string{"id", "content"}, []string{"sessionId", "material", "quoteId", "reminder", "document", "routingRevision"})
	var input struct {
		Message
		Material *chatMaterial `json:"material"`
		Reminder bool          `json:"reminder"`
	}
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		len(input.ID) == 0 || len(input.ID) > 128 || !validTaskText(input.Content) {
		apiError(w, 400, "invalid_message")
		return
	}
	sessionID, sessionOK := optionalSessionID(fields)
	if !sessionOK {
		apiError(w, 400, "invalid_session_id")
		return
	}
	if input.Material != nil && (exactTodoObject(fields["material"], "name", "mime", "data", "modelId", "destinationId") == nil || !input.Material.valid()) {
		apiError(w, 400, "invalid_material")
		return
	}
	if input.Document != nil {
		if !input.Document.valid(fields["document"]) {
			apiError(w, 400, "invalid_document_selection")
			return
		}
		if input.Material != nil || input.QuoteID != "" || input.Reminder {
			apiError(w, 400, "document_source_conflict")
			return
		}
	}
	if fields["quoteId"] != nil && (len(input.QuoteID) == 0 || len(input.QuoteID) > 128) {
		apiError(w, 400, "invalid_message")
		return
	}
	// The role read lock is held across the child write, so a concurrent role deletion cannot
	// remove this role between the existence check and the persisted message that names it.
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if !s.hasSessionLocked(bot.ID, sessionID) {
			apiError(w, 404, "session_not_found")
			return
		}
		m, e := readOne[Message](s, "kind='message' AND bot=? AND id=?", bot.ID, input.ID)
		if e == nil {
			if m.Content != input.Content || m.SessionID != sessionID || m.RoutingRevision != input.RoutingRevision || m.QuoteID != input.QuoteID || (m.ReminderPlanID != "") != input.Reminder || (m.MaterialName != "") != (input.Material != nil) || !sameDocumentSelection(m.Document, input.Document) {
				apiError(w, 409, "id_conflict")
				return
			}
			if input.Material != nil {
				old, e := s.material(bot.ID, sessionID, m.ID)
				if sourceError(w, e) {
					return
				}
				if old.chatMaterial != *input.Material {
					apiError(w, 409, "id_conflict")
					return
				}
			}
			writeJSON(w, 200, publicChatMessage(s.visibleMessage(m)))
			return
		}
		if !errors.Is(e, sql.ErrNoRows) {
			apiError(w, 500, "storage_failed")
			return
		}
		if s.generating[[2]string{bot.ID, sessionID}] {
			apiError(w, 409, "reply_in_progress")
			return
		}
		if !s.checkSessionSend(w, bot.ID, sessionID, input.RoutingRevision) {
			return
		}
		now := nowStamp()
		message := Message{ID: input.ID, BotID: bot.ID, SessionID: sessionID, Content: input.Content, CreatedAt: now, Document: input.Document, RoutingRevision: input.RoutingRevision}
		if input.Document != nil {
			p, _, dest, modelCode, modelStatus := s.resolveSessionModelLocked(bot, sessionID)
			if modelCode != "" {
				apiError(w, modelStatus, modelCode)
				return
			}
			if model.PreviewID(p, dest) != input.Document.DestinationID {
				apiError(w, 409, "material_model_changed")
				return
			}
			if _, ok := s.resolveDocumentSelection(w, message, s.sessionModelIDLocked(bot, sessionID), dest, input.Document.DestinationID, false); !ok {
				return
			}
			message.UsesSource = true
		}
		if input.QuoteID != "" {
			src, e := s.source(bot.ID, sessionID, input.QuoteID)
			if sourceError(w, e) {
				return
			}
			if src.Document != nil {
				apiError(w, 409, "document_source_conflict")
				return
			}
			message.QuoteID = input.QuoteID
			message.QuoteCreated = src.CreatedAt
		}
		if input.Reminder {
			message.ReminderPlanID = reminderID(bot.ID, sessionID, input.ID, now)
		}
		var stored savedMaterial
		if m := input.Material; m != nil {
			provider, vision, dest, modelCode, modelStatus := s.resolveSessionModelLocked(bot, sessionID)
			if modelCode != "" {
				apiError(w, modelStatus, modelCode)
				return
			}
			if m.ModelID != s.sessionModelIDLocked(bot, sessionID) {
				apiError(w, 409, "material_model_changed")
				return
			}
			if m.DestinationID == "" || m.DestinationID != model.PreviewID(provider, dest) {
				apiError(w, 409, "material_model_changed")
				return
			}
			if !vision && m.Mime != "text/plain" {
				apiError(w, 409, "vision_not_supported")
				return
			}
			var count int
			if e := s.QueryRow("SELECT count(*) FROM records WHERE kind='material'").Scan(&count); e != nil {
				apiError(w, 503, "storage_unavailable")
				return
			}
			if count >= maxAccountMaterials {
				apiError(w, 409, "material_limit")
				return
			}
			message.MaterialName = m.Name
			stored = savedMaterial{*m, bot.ID, sessionID, input.ID, dest, input.RoutingRevision}
		}
		status, code := 500, "storage_failed"
		temporary := s.isTemporarySession(bot.ID, sessionID)
		if _, command := rememberCommand(message.Content); temporary && command {
			apiError(w, 409, "long_term_memory_disabled")
			return
		}
		if e := s.writeTurn(bot.ID, sessionID, now, func(tx *sql.Tx) error {
			if input.Material != nil {
				if e := putRow(tx, "material", stored); e != nil {
					return e
				}
			}
			if text, ok := rememberCommand(message.Content); ok && input.Document == nil && input.Material == nil && input.QuoteID == "" && !input.Reminder {
				_, ms, mc := createMemoryEntry(tx, BotMemory{BotID: bot.ID, ID: commandMemoryID(message.ID), Text: text,
					SourceSession: sessionID, SourceMessage: message.ID, SourceCreated: message.CreatedAt})
				if mc != "" {
					status, code = ms, mc
					if ms >= 500 {
						status, code = 500, "storage_failed"
					}
					return errors.New(mc)
				}
			}
			return putRow(tx, "message", message)
		}); e != nil {
			apiError(w, status, code)
			return
		}
		if !temporary && input.Document == nil && input.Material == nil && input.QuoteID == "" && !input.Reminder {
			s.armAutoMemoryLocked(message)
		}
		writeJSON(w, 201, message)
	}); code != "" {
		apiError(w, status, code)
	}
}

// CheckBotDeletable refuses to delete a role that is still producing a reply in any session.
func (s *chatStore) CheckBotDeletable(botID string) (int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.workers) > 0 {
		return 409, "bot_busy"
	}
	for key := range s.generating {
		if key[0] == botID {
			return 409, "bot_busy"
		}
	}
	return 0, ""
}

// PurgeBot removes every session and message of one role in a single atomic snapshot write and
// returns a rollback that restores those rows.
func (s *chatStore) PurgeBot(botID string) (func() error, int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rollback, status, code := s.rowStore.purge(botID)
	if code != "" {
		return nil, status, code
	}
	for key := range s.autoArmed {
		if key[0] == botID {
			delete(s.autoArmed, key)
		}
	}
	s.cancelAutoMemoryLocked(botID, "", "", "")
	s.dropWatch(botID)
	old := s.sessions
	s.sessions = slices.DeleteFunc(slices.Clone(old), func(v Session) bool { return v.BotID == botID })
	return func() error {
		s.mu.Lock()
		defer s.mu.Unlock()
		if err := rollback(); err != nil {
			return err
		}
		for _, v := range old {
			if v.BotID == botID {
				s.sessions = append(s.sessions, v)
			}
		}
		return nil
	}, 0, ""
}

// editMessage rewrites the text of the newest turn of one session and drops its stored reply, so
// the caller can ask for a fresh answer to the edited question.
func (s *chatStore) editMessage(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	fields, ok := scopedBody(raw, []string{"content"}, []string{"sessionId"})
	var input struct {
		Content string `json:"content"`
	}
	id := r.PathValue("id")
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		len(id) == 0 || len(id) > 128 || !validTaskText(input.Content) {
		apiError(w, 400, "invalid_message")
		return
	}
	sessionID, sessionOK := optionalSessionID(fields)
	if !sessionOK {
		apiError(w, 400, "invalid_session_id")
		return
	}
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.generating[[2]string{bot.ID, sessionID}] {
			apiError(w, 409, "reply_in_progress")
			return
		}
		m, ok := s.message(w, bot.ID, sessionID, id)
		if !ok {
			return
		}
		if m.Forwarded || !s.checkSessionSend(w, bot.ID, sessionID, m.RoutingRevision) {
			if m.Forwarded {
				apiError(w, 409, "forwarded_message_has_no_reply")
			}
			return
		}
		latest, e := scopedPage[Message](s.rowStore, "message", bot.ID, sessionID, "", 1)
		if e != nil || len(latest) != 1 {
			apiError(w, 500, "storage_failed")
			return
		}
		if latest[0].ID != id {
			apiError(w, 409, "not_latest_message")
			return
		}
		if m.Document != nil {
			apiError(w, 409, "document_repreview_required")
			return
		}
		m.Content, m.Reply, m.ReplyStatus = input.Content, "", ""
		m.RunID, m.Lookup = "", nil
		m.Answers, m.AnswerID, m.ReplyModel = nil, "", ""
		m.FallbackRoute, m.FallbackFrom = "", ""
		if e = s.writeTurn(bot.ID, sessionID, nowStamp(), func(tx *sql.Tx) error { return putRow(tx, "message", m) }); e != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		s.invalidateAutoMemoryLocked(bot.ID, sessionID, id)
		writeJSON(w, 200, m)
	}); code != "" {
		apiError(w, status, code)
	}
}

func (s *chatStore) deleteMessage(w http.ResponseWriter, r *http.Request) {
	botID, sessionID, status, code := queryScope(r)
	if code != "" {
		apiError(w, status, code)
		return
	}
	id := r.PathValue("id")
	if id == "" || len(id) > 128 {
		apiError(w, 400, "invalid_message")
		return
	}
	if status, code := s.bots.withBotReadLock(botID, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.generating[[2]string{bot.ID, sessionID}] {
			apiError(w, 409, "reply_in_progress")
			return
		}
		if _, ok := s.message(w, bot.ID, sessionID, id); !ok {
			return
		}
		if e := s.changeTurn(bot.ID, sessionID, nowStamp(), true, func(tx *sql.Tx) error {
			_, e := tx.Exec("DELETE FROM records WHERE kind IN ('message','material') AND bot=? AND session=? AND id=?", bot.ID, sessionID, id)
			return e
		}); e != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		s.invalidateAutoMemoryLocked(bot.ID, sessionID, id)
		writeJSON(w, 200, map[string]any{"deleted": true, "id": id, "botId": bot.ID, "sessionId": sessionID})
	}); code != "" {
		apiError(w, status, code)
	}
}

// clearMessages removes the messages of one session only, never those of the role's other
// sessions.
func (s *chatStore) clearMessages(w http.ResponseWriter, r *http.Request) {
	botID, sessionID, status, code := queryScope(r)
	if code != "" {
		apiError(w, status, code)
		return
	}
	if status, code := s.bots.withBotReadLock(botID, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.generating[[2]string{bot.ID, sessionID}] {
			apiError(w, 409, "reply_in_progress")
			return
		}
		var anyRows bool
		if e := s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind IN ('message','document','document_epoch') AND bot=? AND session=?)", bot.ID, sessionID).Scan(&anyRows); e != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		var count int64
		if anyRows {
			if e := s.changeTurn(bot.ID, sessionID, nowStamp(), true, func(tx *sql.Tx) error {
				if _, e := tx.Exec("DELETE FROM records WHERE kind IN ('material','document','document_epoch') AND bot=? AND session=?", bot.ID, sessionID); e != nil {
					return e
				}
				r, e := tx.Exec("DELETE FROM records WHERE kind='message' AND bot=? AND session=?", bot.ID, sessionID)
				if e == nil {
					count, e = r.RowsAffected()
				}
				return e
			}); e != nil {
				apiError(w, 500, "storage_failed")
				return
			}
		}
		s.invalidateAutoMemoryLocked(bot.ID, sessionID, "")
		writeJSON(w, 200, map[string]any{"deletedCount": count, "botId": bot.ID, "sessionId": sessionID})
	}); code != "" {
		apiError(w, status, code)
	}
}

// spaceGuard gates a store's routes with the development token. An empty token marks a space
// whose caller authenticated the request already (a household account), so those routes are served
// as they are; every entry point outside a space still goes through requireDevToken.
func spaceGuard(token string, next http.Handler) http.Handler {
	if token == "" {
		return next
	}
	return requireDevToken(token, next)
}

func requireDevToken(token string, next http.Handler) http.Handler {
	expected := []byte("Bearer " + token)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), expected) != 1 {
			writeJSON(w, 401, map[string]string{"error": "unauthorized"})
			return
		}
		next.ServeHTTP(w, r)
	})
}
func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func saveJSONSnapshot(path, tempPattern string, value any) error {
	return saveBoundedSnapshot(path, tempPattern, value, 0)
}
func saveBoundedSnapshot(path, tempPattern string, value any, limit int64) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, tempPattern)
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if err = json.NewEncoder(f).Encode(value); err != nil {
		f.Close()
		return err
	}
	if limit > 0 {
		info, err := f.Stat()
		if err != nil || info.Size() > limit {
			f.Close()
			return errors.New("snapshot exceeds read limit")
		}
	}
	if err = f.Sync(); err != nil {
		f.Close()
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}
