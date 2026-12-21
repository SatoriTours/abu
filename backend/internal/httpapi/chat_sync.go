package httpapi

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"time"
)

// One revision per conversation, not an append-only log. Missing rows (including
// pre-upgrade history) are read. A new process invalidates even a running reply
// recovered in place at startup.
type turnRevision struct {
	BotID     string `json:"botId"`
	SessionID string `json:"sessionId"`
	Version   string `json:"version"`
	Unread    bool   `json:"unread"`
}

// The indexed sequence is only a lower bound for deletion reconciliation;
// it never serves as a version, and never leaves the database.
type savedRevision struct {
	turnRevision
	FirstUnread int64 `json:"firstUnread,omitempty"`
}

type chatSnapshotSync struct {
	Cursor    string         `json:"cursor"`
	Directory string         `json:"directory"`
	Sessions  []turnRevision `json:"sessions"`
}

type chatWatch struct {
	cursor, directory string
	changed           chan struct{}
}

func newSyncVersion() string { return rand.Text() }

// Call only after commit, under s.mu. Capturing cursor and channel under the
// same lock as the snapshot closes the race between snapshot and subscription.
func (s *chatStore) wakeChat(bot string, directory bool) {
	if w := s.syncWatches[bot]; w != nil {
		close(w.changed)
		w.changed = make(chan struct{})
		w.cursor = newSyncVersion()
		if directory {
			w.directory = newSyncVersion()
		}
	}
}

func (s *chatStore) dropWatch(bot string) {
	if w := s.syncWatches[bot]; w != nil {
		close(w.changed)
		delete(s.syncWatches, bot)
	}
}

func (s *chatStore) revision(db sqlReader, bot, session string) (savedRevision, error) {
	rev, err := readOne[savedRevision](db, "kind='chat_sync' AND bot=? AND session=? AND id=''", bot, session)
	if errors.Is(err, sql.ErrNoRows) {
		return savedRevision{turnRevision: turnRevision{BotID: bot, SessionID: session}}, nil
	}
	return rev, err
}

func (s *chatStore) bumpTurn(tx *sql.Tx, bot, session string, deleting bool) error {
	row, err := s.revision(tx, bot, session)
	if err != nil {
		return err
	}
	row.Version = newSyncVersion()
	if deleting && row.Unread {
		err = tx.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='message' AND bot=? AND session=? AND seq>=?)", bot, session, row.FirstUnread).Scan(&row.Unread)
	} else if !deleting && !row.Unread {
		err = tx.QueryRow("SELECT seq FROM records WHERE kind='message' AND bot=? AND session=? ORDER BY seq DESC LIMIT 1", bot, session).Scan(&row.FirstUnread)
		row.Unread = true
	}
	if err != nil {
		return err
	}
	return putRow(tx, "chat_sync", row)
}

func (s *chatStore) saveReply(m Message) error {
	return s.changeTurn(m.BotID, m.SessionID, "", false, func(tx *sql.Tx) error { return putRow(tx, "message", m) })
}

func (s *chatStore) syncSnapshot(bot string, w *chatWatch) (chatSnapshotSync, error) {
	result := chatSnapshotSync{Cursor: w.cursor, Directory: w.directory}
	rows, err := readRows[turnRevision](s, "kind='chat_sync' AND bot=?", bot)
	if err != nil {
		return result, err
	}
	byID := map[string]turnRevision{}
	for _, row := range rows {
		byID[row.SessionID] = row
	}
	add := func(id string) {
		row := byID[id]
		row.BotID, row.SessionID = bot, id
		row.Version = s.syncEpoch + row.Version
		result.Sessions = append(result.Sessions, row)
	}
	add(defaultSessionID)
	for _, session := range s.sessions {
		if session.BotID == bot && session.ID != defaultSessionID {
			add(session.ID)
		}
	}
	return result, nil
}

func syncLogin(r *http.Request) context.Context {
	if login, ok := r.Context().Value(replyLoginKey{}).(context.Context); ok {
		return login
	}
	return context.Background()
}

func (s *chatStore) chatSync(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil || len(q["botId"]) != 1 || len(q["cursor"]) > 1 || len(q) != 1+len(q["cursor"]) || len(q.Get("cursor")) > 128 {
		apiError(w, 400, "invalid_sync")
		return
	}
	bot, cursor := q.Get("botId"), q.Get("cursor")
	login := syncLogin(r)
	for {
		var wait <-chan struct{}
		var snapshot chatSnapshotSync
		status, code := s.bots.withBotReadLock(bot, func(Bot) {
			s.mu.Lock()
			defer s.mu.Unlock()
			if s.closing {
				return
			}
			watch := s.syncWatches[bot]
			if watch == nil {
				watch = &chatWatch{newSyncVersion(), newSyncVersion(), make(chan struct{})}
				s.syncWatches[bot] = watch
			}
			if watch.cursor == cursor {
				wait = watch.changed
				return
			}
			snapshot, err = s.syncSnapshot(bot, watch)
		})
		if login.Err() != nil {
			apiError(w, 401, "unauthorized")
			return
		}
		if code != "" {
			apiError(w, status, code)
			return
		}
		if wait == nil {
			if err != nil {
				apiError(w, 500, "storage_failed")
				return
			}
			if snapshot.Cursor == "" {
				apiError(w, 503, "closing")
				return
			}
			writeJSON(w, 200, snapshot)
			return
		}
		select {
		case <-r.Context().Done():
			return
		case <-login.Done():
			apiError(w, 401, "unauthorized")
			return
		case <-wait:
		case <-time.After(10 * time.Second):
		}
		cursor = ""
	}
}

func (s *chatStore) chatRead(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	_, ok := scopedBody(raw, []string{"botId", "sessionId", "version"}, nil)
	var input struct{ BotID, SessionID, Version string }
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil || !taskIDPattern.MatchString(input.SessionID) || input.Version == "" || len(input.Version) > 128 {
		apiError(w, 400, "invalid_read")
		return
	}
	result := 200
	failure := ""
	status, code := s.bots.withBotReadLock(input.BotID, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if syncLogin(r).Err() != nil {
			result, failure = 401, "unauthorized"
			return
		}
		if !s.hasSessionLocked(bot.ID, input.SessionID) {
			result, failure = 404, "session_not_found"
			return
		}
		row, e := s.revision(s, bot.ID, input.SessionID)
		if e != nil {
			result, failure = 500, "storage_failed"
			return
		}
		if input.Version != s.syncEpoch+row.Version {
			result, failure = 409, "stale_version"
			return
		}
		if row.Unread {
			row.Unread = false
			row.FirstUnread = 0
			if putRow(s, "chat_sync", row) != nil {
				result, failure = 500, "storage_failed"
				return
			}
			s.wakeChat(bot.ID, false)
		}
	})
	if code != "" {
		apiError(w, status, code)
		return
	}
	if failure != "" {
		apiError(w, result, failure)
		return
	}
	writeJSON(w, 200, map[string]bool{"read": true})
}
