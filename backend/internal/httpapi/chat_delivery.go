package httpapi

import (
	"database/sql"
	"errors"
	"fmt"
)

// errTaskDeliveryPermanent marks a handoff that can never succeed for this task (unknown or
// deleted session/role, conflicting id). The scheduler records it as terminal instead of letting it
// block other recoverable deliveries.
var errTaskDeliveryPermanent = errors.New("task delivery permanent")

func permanentDelivery(code string) error {
	return fmt.Errorf("%w: %s", errTaskDeliveryPermanent, code)
}

// deliveryPrompt is the visible user-side label of a scheduled execution turn. The model output
// is stored as the reply, so the conversation shows both without inventing a user message.
const deliveryPrompt = "定时任务执行结果"

// DeliverTaskResult writes one finished scheduled occurrence back into its conversation. The
// message id is derived from the task id, so a repeated completion or recovery never duplicates
// the turn, and a non-existent session/role is reported instead of being attached elsewhere.
func (s *chatStore) DeliverTaskResult(botID, sessionID, taskID, content string) error {
	if !taskIDPattern.MatchString(botID) || !taskIDPattern.MatchString(sessionID) ||
		!taskIDPattern.MatchString(taskID) || !validReplyText(content) {
		return permanentDelivery("invalid_delivery")
	}
	if _, ok := s.bots.lookup(botID); !ok {
		return permanentDelivery("unknown_role")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.hasSessionLocked(botID, sessionID) {
		return permanentDelivery("unknown_session")
	}
	messageID := "task-" + taskID
	existing, e := readOne[Message](s, "kind='message' AND bot=? AND id=?", botID, messageID)
	if e == nil {
		if existing.TaskDeliveryID == taskID {
			return nil
		}
		return permanentDelivery("id_conflict")
	}
	if !errors.Is(e, sql.ErrNoRows) {
		return e
	}
	now := nowStamp()
	message := Message{
		ID: messageID, BotID: botID, SessionID: sessionID, Content: deliveryPrompt,
		Reply: content, ReplyStatus: "completed", CreatedAt: now, TaskDeliveryID: taskID,
	}
	if err := s.writeTurn(botID, sessionID, now, func(tx *sql.Tx) error {
		return putRow(tx, "message", message)
	}); err != nil {
		return err
	}
	return nil
}
