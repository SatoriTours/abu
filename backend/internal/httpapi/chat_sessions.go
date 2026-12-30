package httpapi

import (
	"database/sql"
	"encoding/json"
	"io"
	"net/http"
	"slices"
	"strings"
	"time"
)

// findSessionLocked returns the stored row of one session, or -1 when the session has no row
// (which is always the case for a default session that was never renamed). Callers hold s.mu.
func (s *chatStore) findSessionLocked(botID, sessionID string) int {
	return slices.IndexFunc(s.sessions, func(session Session) bool {
		return session.BotID == botID && session.ID == sessionID
	})
}

// hasSessionLocked reports whether one session exists: the default session always does, a custom
// session only once it was created. Callers hold s.mu.
func (s *chatStore) hasSessionLocked(botID, sessionID string) bool {
	return sessionID == defaultSessionID || s.findSessionLocked(botID, sessionID) >= 0
}

func (s *chatStore) isTemporarySession(bot, session string) bool {
	i := s.findSessionLocked(bot, session)
	return i >= 0 && s.sessions[i].Temporary
}

// sessionCountLocked counts the sessions of one role including the default session slot, so the
// capacity check never lets a role exceed maxSessionsPerBot conversations. Callers hold s.mu.
func (s *chatStore) sessionCountLocked(botID string) int {
	count := 1
	for _, session := range s.sessions {
		if session.BotID == botID && session.ID != defaultSessionID {
			count++
		}
	}
	return count
}

// defaultSessionLocked synthesizes the default session of one role from its messages, so a role
// that only ever used the default session still lists it. Callers hold s.mu.
func (s *chatStore) defaultSessionLocked(botID string) (Session, error) {
	var createdAt, updatedAt string
	if err := s.QueryRow(`SELECT coalesce((SELECT json_extract(data,'$.createdAt') FROM records WHERE kind='message' AND bot=? AND session='default' ORDER BY seq LIMIT 1),''),coalesce((SELECT json_extract(data,'$.createdAt') FROM records WHERE kind='message' AND bot=? AND session='default' ORDER BY seq DESC LIMIT 1),'')`, botID, botID).Scan(&createdAt, &updatedAt); err != nil {
		return Session{}, err
	}
	return Session{
		ID: defaultSessionID, BotID: botID, Title: defaultSessionTitle,
		CreatedAt: createdAt, UpdatedAt: updatedAt,
	}, nil
}

// sessionsForBotLocked lists the sessions of one role: the default session first, then the custom
// sessions by most recent activity. Callers hold s.mu.
func (s *chatStore) sessionsForBotLocked(botID string) ([]Session, error) {
	custom := make([]Session, 0, len(s.sessions))
	stored := -1
	for i, session := range s.sessions {
		if session.BotID != botID {
			continue
		}
		if session.ID == defaultSessionID {
			stored = i
			continue
		}
		custom = append(custom, session)
	}
	slices.SortStableFunc(custom, func(a, b Session) int {
		return compareSessionActivity(a.UpdatedAt, b.UpdatedAt)
	})
	result := make([]Session, 0, len(custom)+1)
	if stored >= 0 {
		result = append(result, s.sessions[stored])
	} else {
		v, e := s.defaultSessionLocked(botID)
		if e != nil {
			return nil, e
		}
		result = append(result, v)
	}
	result = append(result, custom...)
	slices.SortStableFunc(result, func(a, b Session) int {
		if a.Pinned == b.Pinned {
			return 0
		}
		if a.Pinned {
			return -1
		}
		return 1
	})
	return result, nil
}

// compareSessionActivity orders two sessions newest first. A stamp that is not a timestamp keeps
// its creation order behind every dated session.
func compareSessionActivity(a, b string) int {
	at, aErr := time.Parse(time.RFC3339Nano, a)
	bt, bErr := time.Parse(time.RFC3339Nano, b)
	switch {
	case aErr == nil && bErr == nil:
		return bt.Compare(at)
	case aErr == nil:
		return -1
	case bErr == nil:
		return 1
	default:
		return strings.Compare(b, a)
	}
}

func legacySessionClient(r *http.Request) bool {
	// Workflow v1 Android clients reject unrecognized fields in a session response.
	return r.Header.Get("Abu-Chat-Workflows") == "1" && r.Header.Get("Abu-Chat-Organization") != "1"
}

func sessionForClient(row Session, legacy bool) Session {
	if legacy {
		return Session{ID: row.ID, BotID: row.BotID, Title: row.Title, CreatedAt: row.CreatedAt,
			UpdatedAt: row.UpdatedAt, ModelSource: row.ModelSource, ModelID: row.ModelID}
	}
	return row
}

// listSessions reports every conversation of one role, including the implicit default session.
func (s *chatStore) listSessions(w http.ResponseWriter, r *http.Request) {
	botID, _, ok := queryBotID(r, false)
	if !ok {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	if _, ok := s.bots.resolve(w, botID); !ok {
		return
	}
	s.mu.Lock()
	sessions, e := s.sessionsForBotLocked(botID)
	s.mu.Unlock()
	if e != nil {
		apiError(w, 500, "storage_failed")
		return
	}
	if legacyKnowledgeClient(r) {
		sessions = slices.DeleteFunc(sessions, func(row Session) bool { return row.Temporary })
	}
	if legacySessionClient(r) {
		for i, row := range sessions {
			sessions[i] = sessionForClient(row, true)
		}
		slices.SortStableFunc(sessions, func(a, b Session) int {
			if a.ID == defaultSessionID {
				return -1
			}
			if b.ID == defaultSessionID {
				return 1
			}
			return compareSessionActivity(a.UpdatedAt, b.UpdatedAt)
		})
	}
	writeJSON(w, 200, map[string]any{"sessions": sessions})
}

// createSession stores one custom session. Repeating the same request is idempotent, so a client
// that lost the response can retry instead of inventing a new id.
func (s *chatStore) createSession(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	fields, ok := scopedBody(raw, []string{"id"}, []string{"title", "modelSource", "modelId", "temporary"})
	var input struct {
		ID          string `json:"id"`
		Title       string `json:"title"`
		ModelSource string `json:"modelSource"`
		ModelID     string `json:"modelId"`
		Temporary   bool   `json:"temporary"`
	}
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		!taskIDPattern.MatchString(input.ID) || input.ID == defaultSessionID ||
		!validSessionModelChoice(input.ModelSource, input.ModelID) {
		apiError(w, 400, "invalid_session")
		return
	}
	title := newSessionTitle
	if fields["title"] != nil && input.Title != "" {
		title = input.Title
		if !validSessionTitle(title) {
			apiError(w, 400, "invalid_session")
			return
		}
	}
	// The role read lock is held across the child write, so a concurrent role deletion cannot
	// remove this role between the existence check and the persisted session that names it.
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if index := s.findSessionLocked(bot.ID, input.ID); index >= 0 {
			existing := s.sessions[index]
			if existing.Title != title || existing.ModelSource != input.ModelSource || existing.ModelID != input.ModelID || existing.Temporary != input.Temporary {
				apiError(w, 409, "id_conflict")
				return
			}
			writeJSON(w, 200, sessionForClient(existing, legacySessionClient(r)))
			return
		}
		if status, code := s.validateSessionModelChoice(input.ModelSource, input.ModelID); code != "" {
			apiError(w, status, code)
			return
		}
		if s.sessionCountLocked(bot.ID) >= maxSessionsPerBot {
			apiError(w, 409, "session_limit")
			return
		}
		now := nowStamp()
		session := Session{ID: input.ID, BotID: bot.ID, Title: title, CreatedAt: now, UpdatedAt: now, ManualTitle: input.Title != "",
			ModelSource: input.ModelSource, ModelID: input.ModelID, Temporary: input.Temporary}
		sessions := append(slices.Clone(s.sessions), session)
		if err := putRow(s, "session", session); err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		s.sessions = sessions
		s.wakeChat(bot.ID, true)
		writeJSON(w, 201, sessionForClient(session, legacySessionClient(r)))
	}); code != "" {
		apiError(w, status, code)
	}
}

// renameSession retitles one session. Renaming the default session stores its row for the first
// time, so the new title survives a restart.
func (s *chatStore) renameSession(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	id := r.PathValue("id")
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	fields, ok := scopedBody(raw, []string{"title"}, nil)
	var input struct {
		Title string `json:"title"`
	}
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		!taskIDPattern.MatchString(id) || !validSessionTitle(input.Title) {
		apiError(w, 400, "invalid_session")
		return
	}
	s.changeSession(w, bodyBotID(fields), id, legacySessionClient(r), func(row *Session) bool {
		row.Title = input.Title
		row.UpdatedAt = nowStamp()
		row.ManualTitle = true
		row.AITitle = false
		return true
	})
}

const deleteSessionRowSQL = "DELETE FROM records WHERE kind='session' AND bot=? AND session='' AND id=?"
const deleteSessionChildrenSQL = "DELETE FROM records INDEXED BY scope_page WHERE kind=? AND bot=? AND session=?"

// deleteSession removes one session and every message it owns in a single atomic write.
func (s *chatStore) deleteSession(w http.ResponseWriter, r *http.Request) {
	botID, _, ok := queryBotID(r, false)
	if !ok {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	id := r.PathValue("id")
	if !taskIDPattern.MatchString(id) {
		apiError(w, 400, "invalid_session_id")
		return
	}
	// The default session is part of the role, not user data.
	if id == defaultSessionID {
		apiError(w, 409, "cannot_delete_default_session")
		return
	}
	if status, code := s.bots.withBotReadLock(botID, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		index := s.findSessionLocked(bot.ID, id)
		if index < 0 {
			apiError(w, 404, "session_not_found")
			return
		}
		if s.sessionWorker(bot.ID, id) || s.generating[[2]string{bot.ID, id}] {
			apiError(w, 409, "reply_in_progress")
			return
		}
		sessions := slices.Delete(slices.Clone(s.sessions), index, index+1)
		var removed int64
		if e := transaction(s.DB, func(tx *sql.Tx) error {
			r, e := tx.Exec(deleteSessionChildrenSQL, "message", bot.ID, id)
			if e != nil {
				return e
			}
			removed, e = r.RowsAffected()
			if e != nil {
				return e
			}
			for _, kind := range []string{"run", "grant", "material", "reply_receipt", "chat_sync", "document", "document_epoch", "model_comparison"} {
				if _, e = tx.Exec(deleteSessionChildrenSQL, kind, bot.ID, id); e != nil {
					return e
				}
			}
			_, e = tx.Exec(deleteSessionRowSQL, bot.ID, id)
			return e
		}); e != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		s.sessions = sessions
		s.wakeChat(bot.ID, true)
		s.invalidateAutoMemoryLocked(bot.ID, id, "")
		writeJSON(w, 200, map[string]any{
			"deleted": true, "id": id, "botId": bot.ID, "deletedMessages": removed,
		})
	}); code != "" {
		apiError(w, status, code)
	}
}
