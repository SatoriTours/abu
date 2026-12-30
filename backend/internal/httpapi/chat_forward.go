package httpapi

import (
	"cmp"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"slices"
	"strings"
)

type chatForwardGroupKey struct{}

type chatForwardGroups struct {
	service *groupService
	actor   groupPerson
}

type chatForwardRequest struct {
	ID, SessionID, BotTarget, SessionTarget, GroupTarget, Confirm string
	Messages                                                      []string
}

type chatForwardPreview struct {
	Target       string `json:"target"`
	Content      string `json:"content"`
	Confirmation string `json:"confirmation"`
}

func (s *chatStore) forwardChat(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	fields, ok := scopedBody(raw, []string{"id", "messages"}, []string{"sessionId", "botTarget", "sessionTarget", "groupTarget", "confirm"})
	var input chatForwardRequest
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil || !taskIDPattern.MatchString(input.ID) ||
		len(input.Messages) < 1 || len(input.Messages) > 10 ||
		(input.GroupTarget == "") == (input.BotTarget == "") ||
		input.GroupTarget != "" && (!taskIDPattern.MatchString(input.GroupTarget) || input.SessionTarget != "") ||
		input.BotTarget != "" && (!taskIDPattern.MatchString(input.BotTarget) || !taskIDPattern.MatchString(input.SessionTarget)) {
		apiError(w, 400, "invalid_chat_forward")
		return
	}
	source, ok := optionalSessionID(fields)
	if !ok {
		apiError(w, 400, "invalid_session_id")
		return
	}
	groups, _ := r.Context().Value(chatForwardGroupKey{}).(chatForwardGroups)
	var room groupRoom
	if input.GroupTarget != "" {
		g := groups.service
		if g == nil {
			apiError(w, 404, "group_not_found")
			return
		}
		// Group operations may resolve private roles. Acquire the group lock first.
		g.mu.Lock()
		defer g.mu.Unlock()
		if err := g.openLocked(false); err != nil {
			groupAccessError(w, err)
			return
		}
		room, err = g.room(input.GroupTarget)
		if err != nil || !room.includes(groups.actor) || !g.available(groups.actor) || !g.available(room.Owner) {
			groupAccessError(w, err)
			return
		}
	}
	botID := bodyBotID(fields)
	if status, code := s.bots.withBotReadLock(botID, func(bot Bot) {
		var destination Bot
		var sourceBirth, targetBirth string
		if s.bots != nil {
			for _, role := range s.bots.records {
				if role.ID == bot.ID {
					sourceBirth = role.Birth
				}
				if role.ID == input.BotTarget {
					targetBirth = role.Birth
				}
			}
		}
		if input.BotTarget != "" {
			if s.bots == nil {
				destination = defaultBot()
			} else {
				destination, _ = s.bots.findLocked(input.BotTarget)
				if s.bots.pendingDeleteID == input.BotTarget {
					destination = Bot{}
				}
			}
			if destination.ID != input.BotTarget {
				apiError(w, 404, "bot_not_found")
				return
			}
		}
		s.mu.Lock()
		defer s.mu.Unlock()
		if r.Context().Err() != nil {
			return
		}
		parts := []string{"合并转发 · " + bot.Name}
		signature := []string{bot.ID, sourceBirth, source, input.ID}
		type picked struct {
			seq     int64
			message Message
		}
		selected := make([]picked, 0, len(input.Messages))
		seen := map[string]bool{}
		for _, id := range input.Messages {
			if id == "" || len(id) > 128 || seen[id] {
				apiError(w, 400, "invalid_chat_forward")
				return
			}
			seen[id] = true
			m, ok := s.message(w, bot.ID, source, id)
			if !ok {
				return
			}
			if !shareableChat(m) {
				apiError(w, 409, "message_cannot_be_forwarded")
				return
			}
			var seq int64
			if err := s.QueryRow("SELECT seq FROM records WHERE kind='message' AND bot=? AND session=? AND id=?", bot.ID, source, id).Scan(&seq); err != nil {
				apiError(w, 500, "storage_failed")
				return
			}
			selected = append(selected, picked{seq, m})
		}
		slices.SortFunc(selected, func(a, b picked) int { return cmp.Compare(a.seq, b.seq) })
		for _, item := range selected {
			m := item.message
			signature = append(signature, m.ID, m.CreatedAt, m.AnswerID)
			part := "提问：" + m.Content
			if m.Forwarded {
				part = m.Content
			} else if m.ReplyStatus == "completed" {
				part += "\n回复：" + m.Reply
			}
			parts = append(parts, part)
		}
		content := strings.Join(parts, "\n\n")
		if room.ID != "" {
			if !groupText(content) {
				apiError(w, 422, "chat_forward_too_long")
				return
			}
			s.finishGroupForward(w, groups, room, input.ID, input.Confirm, content, signature)
			return
		}
		row, err := s.sessionLocked(destination.ID, input.SessionTarget)
		if errors.Is(err, sql.ErrNoRows) {
			apiError(w, 404, "session_not_found")
			return
		}
		if err != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		if !validTaskText(content) {
			apiError(w, 422, "chat_forward_too_long")
			return
		}
		s.finishPrivateForward(w, row, destination.Name, input.ID, input.Confirm, content, append(signature, targetBirth))
	}); code != "" {
		apiError(w, status, code)
	}
}

func groupForwardContext(r *http.Request, g *groupService) *http.Request {
	name, birth := g.h.accounts.AuthenticatedAccount(bearerToken(r))
	return r.WithContext(context.WithValue(r.Context(), chatForwardGroupKey{}, chatForwardGroups{g, groupPerson{name, birth}}))
}

func confirmChatForward(w http.ResponseWriter, target, content, confirm string, signature []string) bool {
	expected := documentFingerprint(append(signature, target, content)...)
	switch {
	case confirm == "":
		writeJSON(w, 200, chatForwardPreview{target, content, expected})
	case expected != confirm:
		apiError(w, 409, "chat_forward_changed")
	default:
		return true
	}
	return false
}

func (s *chatStore) finishPrivateForward(w http.ResponseWriter, row Session, botName, id, confirm, content string, signature []string) {
	if row.Archived {
		apiError(w, 409, "session_archived")
		return
	}
	target := botName + " / " + row.Title
	signature = append(signature, "private", row.BotID, row.ID)
	if row.ID != defaultSessionID {
		signature = append(signature, row.CreatedAt)
	}
	if !confirmChatForward(w, target, content, confirm, signature) {
		return
	}
	if s.generating[[2]string{row.BotID, row.ID}] || s.sessionWorker(row.BotID, row.ID) {
		apiError(w, 409, "reply_in_progress")
		return
	}
	key := documentFingerprint("merge", id)
	old, err := readOne[map[string]string](s, "kind='forward_receipt' AND bot=? AND id=?", row.BotID, key)
	if err == nil {
		if old["confirmation"] == confirm {
			writeJSON(w, 200, map[string]bool{"ok": true})
		} else {
			apiError(w, 409, "id_conflict")
		}
		return
	}
	if !errors.Is(err, sql.ErrNoRows) {
		apiError(w, 500, "storage_failed")
		return
	}
	m := Message{ID: key, BotID: row.BotID, SessionID: row.ID, Content: content, CreatedAt: nowStamp(), Forwarded: true}
	if err = s.writeTurn(row.BotID, row.ID, m.CreatedAt, func(tx *sql.Tx) error {
		if err := putRow(tx, "forward_receipt", map[string]string{"botId": row.BotID, "id": key, "confirmation": confirm}); err != nil {
			return err
		}
		raw, err := json.Marshal(m)
		if err != nil {
			return err
		}
		_, err = tx.Exec("INSERT INTO records(kind,data) VALUES('message',?)", string(raw))
		return err
	}); err != nil {
		apiError(w, 500, "storage_failed")
		return
	}
	writeJSON(w, 201, map[string]bool{"ok": true})
}

func (s *chatStore) finishGroupForward(w http.ResponseWriter, groups chatForwardGroups, room groupRoom, id, confirm, content string, signature []string) {
	g := groups.service
	that := append(signature, "group", room.ID, room.Owner.Birth.String(), room.Config, groups.actor.Birth.String())
	if !confirmChatForward(w, room.Title, content, confirm, that) {
		return
	}
	key := "merge:" + documentFingerprint(groups.actor.Name, groups.actor.Birth.String(), id)
	if g.groupMessageExists(w, room.ID, key, confirm) {
		return
	}
	event := groupEvent{Scope: room.ID, ID: key, Kind: "human", Author: groups.actor.Name, At: groupTime(),
		Text: content, ForwardedBy: "合并转发", ForwardOwner: groups.actor.Name, Receipt: confirm, PassiveForward: true}
	if err := transaction(g.db.DB, func(tx *sql.Tx) error {
		if err := appendGroupEvent(tx, &room, event); err != nil {
			return err
		}
		return putRow(tx, "group_room", room)
	}); err != nil {
		groupAccessError(w, err)
		return
	}
	writeJSON(w, 201, map[string]bool{"ok": true})
}
