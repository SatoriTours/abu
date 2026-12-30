package httpapi

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
)

func legacyKnowledgeClient(r *http.Request) bool {
	return r.Header.Get("Abu-Chat-Workflows") == "1" && r.Header.Get("Abu-Chat-Knowledge") != "1"
}

func memoryForClient(r *http.Request, m BotMemory) BotMemory {
	if legacyKnowledgeClient(r) {
		source := m.Source
		if source == "message" {
			source = ""
		}
		return BotMemory{ID: m.ID, BotID: m.BotID, Text: m.Text, Shared: m.Shared, Revision: m.Revision, Source: source}
	}
	return m
}

func memoryQuery(r *http.Request) (bot, session string, ok bool) {
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil || len(r.URL.RawQuery) > 2048 {
		return "", "", false
	}
	for key, values := range q {
		if len(values) != 1 || !slices.Contains([]string{"botId", "sessionId", "q", "tag"}, key) {
			return "", "", false
		}
	}
	bot, session = q.Get("botId"), q.Get("sessionId")
	if bot == "" {
		if q.Has("botId") {
			return "", "", false
		}
		bot = defaultBotID
	}
	return bot, session, taskIDPattern.MatchString(bot) && (!q.Has("sessionId") || taskIDPattern.MatchString(session))
}

func validMemoryMetadata(m BotMemory) bool {
	if m.Category != "" && (m.Category != strings.TrimSpace(m.Category) || !boundedText(m.Category, 32) ||
		!documentTextValid(m.Category)) || len(m.Tags) > 8 || m.ExpiresAt < 0 || m.ExpiresAt > 4102444800 {
		return false
	}
	for i, tag := range m.Tags {
		if tag != strings.TrimSpace(tag) || !boundedText(tag, 24) || !documentTextValid(tag) ||
			slices.Contains(m.Tags[:i], tag) {
			return false
		}
	}
	return true
}

func memoryTombstone(m savedMemory) savedMemory {
	return savedMemory{BotMemory: BotMemory{ID: m.ID, BotID: m.BotID, Revision: m.Revision}}
}

func (s *chatStore) memorySource(w http.ResponseWriter, r *http.Request) {
	bot, session, ok := memoryQuery(r)
	if !ok {
		apiError(w, 400, "invalid_memory")
		return
	}
	s.scoped(w, bot, session, func(Bot) {
		if s.isTemporarySession(bot, session) {
			apiError(w, 409, "long_term_memory_disabled")
			return
		}
		m, err := readOne[savedMemory](s, "kind='memory' AND bot=? AND id=? AND session=''", bot, r.PathValue("id"))
		if err != nil || m.Text == "" || m.SourceSession == "" || s.isTemporarySession(bot, m.SourceSession) {
			apiError(w, 404, "memory_source_changed")
			return
		}
		msg, err := s.source(bot, m.SourceSession, m.SourceMessage)
		if err != nil || msg.CreatedAt != m.SourceCreated || msg.Document != nil || msg.MaterialName != "" ||
			msg.QuoteID != "" || msg.UsesSource || msg.Forwarded {
			apiError(w, 404, "memory_source_changed")
			return
		}
		writeJSON(w, 200, publicChatMessage(msg))
	})
}

func (s *chatStore) mergeMemory(w http.ResponseWriter, r *http.Request) {
	var input struct {
		BotID, SessionID, SourceID, Text string
		Revision, SourceRevision         int64
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	_, ok := scopedBody(raw, []string{"botId", "sourceId", "text", "revision", "sourceRevision"}, []string{"sessionId"})
	id := r.PathValue("id")
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil || !taskIDPattern.MatchString(id) ||
		!taskIDPattern.MatchString(input.SourceID) || input.SourceID == id || !boundedText(input.Text, 512) ||
		input.Revision < 1 || input.SourceRevision < 1 || input.Revision >= maxBotRevision || input.SourceRevision >= maxBotRevision {
		apiError(w, 400, "invalid_memory")
		return
	}
	s.scoped(w, input.BotID, input.SessionID, func(Bot) {
		if s.isTemporarySession(input.BotID, input.SessionID) {
			apiError(w, 409, "long_term_memory_disabled")
			return
		}
		const byID = "kind='memory' AND bot=? AND id=? AND session=''"
		target, te := readOne[savedMemory](s, byID, input.BotID, id)
		source, se := readOne[savedMemory](s, byID, input.BotID, input.SourceID)
		receipt := documentFingerprint(id, input.SessionID, input.SourceID, fmt.Sprint(input.Revision), fmt.Sprint(input.SourceRevision), input.Text)
		if te == nil && se == nil && target.Text != "" && source.Text == "" &&
			target.Revision == input.Revision+1 && source.Revision == input.SourceRevision+1 && source.MergeReceipt == receipt {
			writeJSON(w, 200, target.BotMemory)
			return
		}
		if te != nil || se != nil || target.Text == "" || source.Text == "" ||
			target.Revision != input.Revision || source.Revision != input.SourceRevision {
			apiError(w, 409, "revision_conflict")
			return
		}
		target.Text, target.Revision = input.Text, target.Revision+1
		target.Shared = target.Shared && source.Shared
		if source.ExpiresAt != 0 && (target.ExpiresAt == 0 || source.ExpiresAt < target.ExpiresAt) {
			target.ExpiresAt = source.ExpiresAt
		}
		for _, tag := range source.Tags {
			if len(target.Tags) < 8 && !slices.Contains(target.Tags, tag) {
				target.Tags = append(target.Tags, tag)
			}
		}
		source.Revision++
		deleted := memoryTombstone(source)
		deleted.MergeReceipt = receipt
		if transaction(s.DB, func(tx *sql.Tx) error {
			if err := putRow(tx, "memory", target); err != nil {
				return err
			}
			return putRow(tx, "memory", deleted)
		}) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		writeJSON(w, 200, target.BotMemory)
	})
}
