package httpapi

import (
	"encoding/json"
	"net/http"
	"slices"
)

const maxChatAnswers = 32

type chatAnswer struct {
	ID         string `json:"id"`
	Reply      string `json:"reply,omitempty"`
	Model      string `json:"model,omitempty"`
	UsesSource bool   `json:"usesSource,omitempty"`
}

func publicChatMessage(m Message) Message {
	m.FallbackAllowed = m.canFallback()
	m.FallbackRoute = ""
	m.Answers = slices.Clone(m.Answers)
	for i := range m.Answers {
		m.Answers[i].Reply = ""
	}
	return m
}

func (m Message) answer() chatAnswer {
	id := m.AnswerID
	if id == "" {
		id = newSyncVersion()
	}
	return chatAnswer{id, m.Reply, m.ReplyModel, m.UsesSource}
}

func (s *chatStore) selectChatAnswer(w http.ResponseWriter, r *http.Request) {
	s.changeStoredMessage(w, r, "answerId", func(m *Message, value json.RawMessage) bool {
		var id string
		if json.Unmarshal(value, &id) != nil || !taskIDPattern.MatchString(id) {
			apiError(w, 400, "invalid_answer")
			return false
		}
		for _, a := range m.Answers {
			if a.ID == id {
				if m.AnswerID != a.ID {
					m.AnswerID, m.Reply, m.ReplyModel = a.ID, a.Reply, a.Model
					m.ReplyStatus, m.UsesSource = "completed", a.UsesSource
					m.Lookup = nil
				}
				return true
			}
		}
		apiError(w, 404, "answer_not_available")
		return false
	})
}
