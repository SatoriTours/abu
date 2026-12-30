package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"

	"abu.local/backend/internal/model"
)

func (s *chatStore) sessionLocked(bot, id string) (Session, error) {
	if i := s.findSessionLocked(bot, id); i >= 0 {
		return s.sessions[i], nil
	}
	if id != defaultSessionID {
		return Session{}, sql.ErrNoRows
	}
	return s.defaultSessionLocked(bot)
}

func (s *chatStore) saveSessionLocked(session Session) error {
	if err := putRow(s, "session", session); err != nil {
		return err
	}
	if i := s.findSessionLocked(session.BotID, session.ID); i >= 0 {
		s.sessions[i] = session
	} else {
		s.sessions = append(s.sessions, session)
	}
	s.wakeChat(session.BotID, true)
	return nil
}

func (s *chatStore) changeSession(w http.ResponseWriter, bot, id string, legacy bool, update func(*Session) bool) {
	if status, code := s.bots.withBotReadLock(bot, func(b Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		session, err := s.sessionLocked(b.ID, id)
		if errors.Is(err, sql.ErrNoRows) {
			apiError(w, 404, "session_not_found")
			return
		}
		if err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		if update(&session) {
			if session.CreatedAt == "" {
				session.CreatedAt = nowStamp()
			}
			if s.saveSessionLocked(session) != nil {
				apiError(w, 500, "storage_failed")
				return
			}
			writeJSON(w, 200, sessionForClient(session, legacy))
		}
	}); code != "" {
		apiError(w, status, code)
	}
}

func (s *chatStore) updateSession(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	fields, ok := scopedBody(raw, nil, []string{"pinned", "favorite", "archived", "aiTitle"})
	var input struct {
		Pinned, Favorite, Archived, AITitle *bool
	}
	id := r.PathValue("id")
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil || !taskIDPattern.MatchString(id) ||
		(input.Pinned == nil && input.Favorite == nil && input.Archived == nil && input.AITitle == nil) {
		apiError(w, 400, "invalid_session")
		return
	}
	s.changeSession(w, bodyBotID(fields), id, false, func(row *Session) bool {
		if input.Archived != nil {
			if s.generating[[2]string{row.BotID, row.ID}] || s.sessionWorker(row.BotID, row.ID) {
				apiError(w, 409, "reply_in_progress")
				return false
			}
			row.Archived = *input.Archived
		}
		if input.Pinned != nil {
			row.Pinned = *input.Pinned
		}
		if input.Favorite != nil {
			row.Favorite = *input.Favorite
		}
		if input.AITitle != nil {
			if *input.AITitle && row.ManualTitle {
				apiError(w, 409, "manual_title_in_use")
				return false
			}
			row.AITitle = *input.AITitle
		}
		return true
	})
}

func (s *chatStore) switchSessionModel(w http.ResponseWriter, bot, id, revision, source, modelID, destination string) {
	s.changeSession(w, bot, id, false, func(row *Session) bool {
		if destination != "" {
			p, _, resolved := model.Resolve(s.provider, modelID)
			if model.PreviewID(p, resolved) != destination {
				apiError(w, 409, "session_model_changed")
				return false
			}
		}
		if row.ModelSource == source && row.ModelID == modelID {
			writeJSON(w, 200, row)
			return false
		}
		if row.RoutingRevision != revision {
			apiError(w, 409, "session_model_changed")
			return false
		}
		if row.Archived {
			apiError(w, 409, "session_archived")
			return false
		}
		if s.generating[[2]string{bot, id}] || s.sessionWorker(bot, id) {
			apiError(w, 409, "reply_in_progress")
			return false
		}
		if status, code := s.validateSessionModelChoice(source, modelID); code != "" {
			apiError(w, status, code)
			return false
		}
		row.ModelSource, row.ModelID, row.RoutingRevision = source, modelID, newSyncVersion()
		return true
	})
}

func (s *chatStore) checkSessionSend(w http.ResponseWriter, bot, id, revision string) bool {
	if i := s.findSessionLocked(bot, id); i >= 0 {
		row := s.sessions[i]
		if row.Archived {
			apiError(w, 409, "session_archived")
			return false
		}
		if row.RoutingRevision != revision {
			apiError(w, 409, "session_model_changed")
			return false
		}
	} else if revision != "" {
		apiError(w, 409, "session_model_changed")
		return false
	}
	return true
}

func (s *chatStore) bookmarkMessage(w http.ResponseWriter, r *http.Request) {
	s.changeStoredMessage(w, r, "bookmarked", func(m *Message, value json.RawMessage) bool {
		var flag *bool
		if json.Unmarshal(value, &flag) != nil || flag == nil || *flag && !shareableChat(*m) {
			apiError(w, 400, "message_cannot_be_bookmarked")
			return false
		}
		m.Bookmarked = *flag
		return true
	})
}

func (s *chatStore) changeStoredMessage(w http.ResponseWriter, r *http.Request, field string, change func(*Message, json.RawMessage) bool) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	fields, ok := scopedBody(raw, []string{field}, []string{"sessionId"})
	id := r.PathValue("id")
	if err != nil || !ok || id == "" || len(id) > 128 {
		apiError(w, 400, "invalid_message")
		return
	}
	session, ok := optionalSessionID(fields)
	if !ok {
		apiError(w, 400, "invalid_session_id")
		return
	}
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.generating[[2]string{bot.ID, session}] || s.sessionWorker(bot.ID, session) {
			apiError(w, 409, "reply_in_progress")
			return
		}
		m, ok := s.message(w, bot.ID, session, id)
		if !ok || !change(&m, fields[field]) {
			return
		}
		if s.saveReply(m) != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		if field == "answerId" {
			s.invalidateAutoMemoryLocked(bot.ID, session, id)
		}
		writeJSON(w, 200, publicChatMessage(m))
	}); code != "" {
		apiError(w, status, code)
	}
}

func shareableChat(m Message) bool {
	return m.lookupTextAllowed() && !m.UsesSource && m.ReplyStatus != "running" && len(m.Lookup) == 0
}

func (s *chatStore) branchChat(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	fields, ok := scopedBody(raw, []string{"id", "messageId", "part"}, []string{"answerId"})
	var input struct {
		ID, MessageID, Part, AnswerID string
	}
	source := r.PathValue("id")
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		!taskIDPattern.MatchString(source) || !taskIDPattern.MatchString(input.ID) || input.ID == defaultSessionID ||
		input.MessageID == "" || len(input.MessageID) > 128 || input.Part != "question" && input.Part != "answer" {
		apiError(w, 400, "invalid_branch")
		return
	}
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		key := documentFingerprint(source, input.MessageID, input.Part, input.AnswerID)
		if i := s.findSessionLocked(bot.ID, input.ID); i >= 0 {
			if s.sessions[i].BranchKey == key {
				writeJSON(w, 200, s.sessions[i])
			} else {
				apiError(w, 409, "id_conflict")
			}
			return
		}
		parent, err := s.sessionLocked(bot.ID, source)
		if errors.Is(err, sql.ErrNoRows) {
			apiError(w, 404, "session_not_found")
			return
		}
		if err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		target, ok := s.message(w, bot.ID, source, input.MessageID)
		if !ok {
			return
		}
		if input.Part == "answer" && (target.ReplyStatus != "completed" || strings.TrimSpace(target.Reply) == "" || target.AnswerID != input.AnswerID) {
			apiError(w, 409, "answer_not_available")
			return
		}
		if s.sessionCountLocked(bot.ID) >= maxSessionsPerBot {
			apiError(w, 409, "session_limit")
			return
		}
		now := nowStamp()
		row := Session{ID: input.ID, BotID: bot.ID, Title: clipped(parent.Title+" · 分支", maxSessionTitleRunes),
			CreatedAt: now, UpdatedAt: now, ModelSource: parent.ModelSource, ModelID: parent.ModelID, BranchKey: key, Temporary: parent.Temporary}
		var spent bool
		if err = s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='branch_receipt' AND bot=? AND id=?)", bot.ID, row.ID).Scan(&spent); err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		if spent {
			apiError(w, 409, "id_conflict")
			return
		}
		if err = transaction(s.DB, func(tx *sql.Tx) error {
			if err := copyChatBranch(r.Context(), tx, row, source, input.MessageID, input.Part); err != nil {
				return err
			}
			if err := putRow(tx, "branch_receipt", map[string]string{"botId": bot.ID, "id": row.ID}); err != nil {
				return err
			}
			if err := s.bumpTurn(tx, bot.ID, row.ID, false); err != nil {
				return err
			}
			return putRow(tx, "session", row)
		}); err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		s.sessions = append(s.sessions, row)
		s.wakeChat(bot.ID, true)
		writeJSON(w, 201, row)
	}); code != "" {
		apiError(w, status, code)
	}
}

func copyChatBranch(ctx context.Context, tx *sql.Tx, dest Session, source, id, part string) error {
	var high int64
	if err := tx.QueryRow("SELECT seq FROM records WHERE kind='message' AND bot=? AND session=? AND id=?",
		dest.BotID, source, id).Scan(&high); err != nil {
		return err
	}
	for after := int64(0); after < high; {
		if err := ctx.Err(); err != nil {
			return err
		}
		rows, err := queryRows[struct {
			Seq  int64
			Turn Message
		}](tx, "SELECT json_object('seq',seq,'turn',json_remove(data,'$.answers','$.documentSources')) FROM records WHERE kind='message' AND bot=? AND session=? AND seq>? AND seq<=? ORDER BY seq LIMIT 32",
			dest.BotID, source, after, high)
		if err != nil {
			return err
		}
		for _, item := range rows {
			m := item.Turn
			copy := Message{ID: documentFingerprint(dest.ID, m.ID), BotID: dest.BotID, SessionID: dest.ID,
				Content: m.Content, CreatedAt: m.CreatedAt, Forwarded: m.Forwarded}
			if !shareableChat(m) {
				// Source grants are session-bound. Preserve the place in history without exposing their data.
				copy.Content, copy.Forwarded = "此处的受限消息未复制到分支。", true
			} else if m.ReplyStatus == "completed" && (item.Seq != high || part == "answer") {
				copy.Reply, copy.ReplyStatus, copy.ReplyModel = m.Reply, m.ReplyStatus, m.ReplyModel
			}
			if err := putRow(tx, "message", copy); err != nil {
				return err
			}
			after = item.Seq
		}
		if len(rows) == 0 {
			return sql.ErrNoRows
		}
	}
	return nil
}
