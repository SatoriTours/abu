package httpapi

import (
	"encoding/json"
	"io"
	"net/http"
	"slices"

	"abu.local/backend/internal/model"
)

const (
	sessionModelSourceDefault  = "default"
	sessionModelSourceSelected = "selected"
	sessionModelMaxIDLength    = 128
)

// validSessionModelSource limits the persisted snapshot to the three representable states:
// unspecified legacy (""), follow the server default, or one explicit catalog entry.
func validSessionModelSource(source string) bool {
	return source == "" || source == sessionModelSourceDefault || source == sessionModelSourceSelected
}

// validSessionModelChoice rejects contradictory snapshots (for example selected without an id).
func validSessionModelChoice(source, modelID string) bool {
	if !validSessionModelSource(source) {
		return false
	}
	if source == sessionModelSourceSelected {
		return modelID != "" && len(modelID) <= sessionModelMaxIDLength
	}
	return modelID == ""
}

// sessionHasMessagesLocked reports whether a session already holds turns. Callers hold s.mu.
func (s *chatStore) sessionHasMessagesLocked(botID, sessionID string) bool {
	var exists bool
	if err := s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='message' AND bot=? AND session=?)",
		botID, sessionID).Scan(&exists); err != nil {
		// A failed lookup must fail closed, not allow a rewrite of unknown history.
		return true
	}
	return exists
}

// sessionModelChoiceLocked returns one stored snapshot. A missing row is a legacy session.
func (s *chatStore) sessionModelChoiceLocked(botID, sessionID string) (string, string) {
	if index := s.findSessionLocked(botID, sessionID); index >= 0 {
		return s.sessions[index].ModelSource, s.sessions[index].ModelID
	}
	return "", ""
}

// sessionModelIDLocked is the model id a material send must carry for this session.
func (s *chatStore) sessionModelIDLocked(bot Bot, sessionID string) string {
	source, modelID := s.sessionModelChoiceLocked(bot.ID, sessionID)
	switch source {
	case sessionModelSourceSelected:
		return modelID
	case sessionModelSourceDefault:
		return ""
	default:
		return bot.ModelID
	}
}

// resolveSessionModelLocked resolves the effective model of one session. It never substitutes a
// removed choice: legacy sessions keep the role model and explicit snapshots fail closed.
func (s *chatStore) resolveSessionModelLocked(bot Bot, sessionID string) (
	selected model.Completer, vision bool, dest, code string, status int,
) {
	source, modelID := s.sessionModelChoiceLocked(bot.ID, sessionID)
	switch source {
	case sessionModelSourceSelected:
		selected, vision, dest = model.Resolve(s.provider, modelID)
		if selected == nil {
			return nil, false, "", "session_model_unavailable", 409
		}
	case sessionModelSourceDefault:
		selected, vision, dest = model.Resolve(s.provider, "")
		if selected == nil {
			return nil, false, "", "model_not_configured", 503
		}
	default:
		selected, vision, dest = model.Resolve(s.provider, bot.ModelID)
		if selected == nil {
			if bot.ModelID != "" {
				return nil, false, "", "model_unavailable", 409
			}
			return nil, false, "", "model_not_configured", 503
		}
	}
	return selected, vision, dest, "", 0
}

// validateSessionModelChoice checks the requested snapshot against this server's live catalog, so
// a session never stores a model this server cannot route.
func (s *chatStore) validateSessionModelChoice(source, modelID string) (int, string) {
	if !validSessionModelChoice(source, modelID) {
		return 400, "invalid_session_model"
	}
	if source == sessionModelSourceSelected {
		if provider, _, _ := model.Resolve(s.provider, modelID); provider == nil {
			return 409, "model_unavailable"
		}
	}
	return 0, ""
}

// setSessionModel persists the routing snapshot of one session, including the implicit default
// session (whose row is created here the first time). Repeating the same request is idempotent.
func (s *chatStore) setSessionModel(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	id := r.PathValue("id")
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	fields, ok := scopedBody(raw, []string{"modelSource"}, []string{"modelId", "confirm", "routingRevision", "destinationId"})
	var input struct {
		ModelSource string `json:"modelSource"`
		ModelID     string `json:"modelId"`
		Confirm     bool   `json:"confirm"`
		Revision    string `json:"routingRevision"`
		Destination string `json:"destinationId"`
	}
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		!taskIDPattern.MatchString(id) || !validSessionModelChoice(input.ModelSource, input.ModelID) {
		apiError(w, 400, "invalid_session_model")
		return
	}
	if fields["confirm"] != nil || fields["routingRevision"] != nil || fields["destinationId"] != nil {
		if !input.Confirm || fields["routingRevision"] == nil || input.ModelSource == "" {
			apiError(w, 400, "model_switch_confirmation_required")
			return
		}
		s.switchSessionModel(w, bodyBotID(fields), id, input.Revision, input.ModelSource, input.ModelID, input.Destination)
		return
	}
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if !s.hasSessionLocked(bot.ID, id) {
			apiError(w, 404, "session_not_found")
			return
		}
		sessions := slices.Clone(s.sessions)
		var session Session
		if index := s.findSessionLocked(bot.ID, id); index >= 0 {
			session = sessions[index]
			if session.ModelSource == input.ModelSource && session.ModelID == input.ModelID {
				writeJSON(w, 200, sessionForClient(session, legacySessionClient(r)))
				return
			}
			if status, code := s.validateSessionModelChoice(input.ModelSource, input.ModelID); code != "" {
				apiError(w, status, code)
				return
			}
			// A stored snapshot is immutable: later requests must never rewrite routing for
			// messages that were already answered under the old choice.
			if session.ModelSource != "" {
				apiError(w, 409, "session_model_locked")
				return
			}
			if s.sessionHasMessagesLocked(bot.ID, id) {
				apiError(w, 409, "session_model_locked")
				return
			}
			session.ModelSource = input.ModelSource
			session.ModelID = input.ModelID
			sessions[index] = session
		} else {
			if status, code := s.validateSessionModelChoice(input.ModelSource, input.ModelID); code != "" {
				apiError(w, status, code)
				return
			}
			if s.sessionHasMessagesLocked(bot.ID, id) {
				apiError(w, 409, "session_model_locked")
				return
			}
			var e error
			session, e = s.defaultSessionLocked(bot.ID)
			if e != nil {
				apiError(w, 500, "storage_failed")
				return
			}
			if session.CreatedAt == "" {
				session.CreatedAt = nowStamp()
			}
			session.ModelSource = input.ModelSource
			session.ModelID = input.ModelID
			sessions = append(sessions, session)
		}
		if err := putRow(s, "session", session); err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		s.sessions = sessions
		s.wakeChat(bot.ID, true)
		writeJSON(w, 200, sessionForClient(session, legacySessionClient(r)))
	}); code != "" {
		apiError(w, status, code)
	}
}
