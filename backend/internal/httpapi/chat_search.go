package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	defaultChatSearchLimit  = 20
	maxChatSearchLimit      = 50
	maxChatSearchQueryRunes = 120
	// chatSearchExcerptRunes keeps one hit short; the lookup path keeps its
	// existing 500-rune budget so the model sees at most the same amount.
	chatSearchExcerptRunes   = 120
	lookupSearchExcerptRunes = 500
)

// chatSearchQuery is one literal search over the messages of one role. SessionID
// empty means every session of the role; BeforeSeq follows the seq cursor from
// newest to oldest.
type chatSearchQuery struct {
	BotID      string
	Authorized []string
	Bookmarked bool
	SessionID  string
	Text       string
	From       time.Time
	To         time.Time
	BeforeSeq  int64
	Limit      int
	ExcludeID  string
	Combine    bool
	Excerpt    int
	Ctx        context.Context
}

// chatSearchHit names one stored message without copying attachments, memories or
// other private metadata. Match says which ordinary text matched.
type chatSearchHit struct {
	Seq       int64  `json:"-"`
	BotID     string `json:"botId,omitempty"`
	MessageID string `json:"messageId"`
	SessionID string `json:"sessionId"`
	CreatedAt string `json:"createdAt"`
	Match     string `json:"match"`
	Excerpt   string `json:"excerpt"`
}

// searchMessages streams the role's messages newest first and stops after Limit
// hits. It never loads the whole history or attachment rows into memory, and it
// obeys cancellation between rows.
func (s *chatStore) searchMessages(q chatSearchQuery) ([]chatSearchHit, error) {
	if q.Limit < 1 {
		return nil, errors.New("invalid search limit")
	}
	if q.Ctx == nil {
		q.Ctx = context.Background()
	}
	if q.Excerpt < 1 {
		q.Excerpt = chatSearchExcerptRunes
	}
	query := "SELECT seq,data FROM records WHERE kind='message'"
	var args []any
	if q.Authorized == nil {
		query += " AND bot=?"
		args = append(args, q.BotID)
	} else {
		if len(q.Authorized) == 0 {
			return []chatSearchHit{}, nil
		}
		query += " AND bot IN (?" + strings.Repeat(",?", len(q.Authorized)-1) + ")"
		for _, id := range q.Authorized {
			args = append(args, id)
		}
	}
	if q.Bookmarked {
		query += " AND json_extract(data,'$.bookmarked')=1"
	}
	if q.SessionID != "" {
		query += " AND session=?"
		args = append(args, q.SessionID)
	}
	if q.BeforeSeq > 0 {
		query += " AND seq<?"
		args = append(args, q.BeforeSeq)
	}
	query += " ORDER BY seq DESC"
	rows, err := s.QueryContext(q.Ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	hits := make([]chatSearchHit, 0, q.Limit)
	for rows.Next() {
		if err = q.Ctx.Err(); err != nil {
			return nil, err
		}
		var seq int64
		var raw []byte
		if err = rows.Scan(&seq, &raw); err != nil {
			return nil, err
		}
		var m Message
		if err = decodeRow(raw, &m); err != nil {
			return nil, err
		}
		if !searchableMessage(m, q) {
			continue
		}
		var match, excerpt string
		var ok bool
		if q.Bookmarked && q.Text == "" {
			match, excerpt, ok = "content", clipped(m.Content, q.Excerpt), true
		} else if q.Combine {
			match, excerpt, ok = chatQAHit(m, q.Text, q.Excerpt)
		} else {
			match = "content"
			excerpt, ok = chatMatchExcerpt(m.Content, q.Text, q.Excerpt)
			if !ok && m.ReplyStatus == "completed" {
				match = "reply"
				excerpt, ok = chatMatchExcerpt(m.Reply, q.Text, q.Excerpt)
			}
		}
		if !ok {
			continue
		}
		hit := chatSearchHit{Seq: seq, MessageID: m.ID, SessionID: m.SessionID,
			CreatedAt: m.CreatedAt, Match: match, Excerpt: excerpt}
		if q.Authorized != nil {
			hit.BotID = m.BotID
		}
		hits = append(hits, hit)
		if len(hits) == q.Limit {
			break
		}
	}
	return hits, rows.Err()
}

// searchableMessage reuses the existing ordinary-text and source boundary. A
// completed reply is searchable only when the turn is ordinary too.
func searchableMessage(m Message, q chatSearchQuery) bool {
	if m.ID == q.ExcludeID || m.UsesSource || !m.lookupTextAllowed() {
		return false
	}
	if q.From.IsZero() && q.To.IsZero() {
		return true
	}
	at, err := time.Parse(time.RFC3339Nano, m.CreatedAt)
	if err != nil {
		return false
	}
	return (q.From.IsZero() || !at.Before(q.From)) && (q.To.IsZero() || at.Before(q.To))
}

// chatQAHit keeps the question and its completed answer together for the
// automatic lookup. A short turn fits whole; a long turn is excerpted around
// the hit. Only completed replies are appended, so running or failed output
// never becomes evidence.
func chatQAHit(m Message, query string, limit int) (string, string, bool) {
	match := "content"
	if _, ok := chatMatchExcerpt(m.Content, query, limit); !ok {
		if m.ReplyStatus != "completed" || m.Reply == "" {
			return "", "", false
		}
		if _, ok := chatMatchExcerpt(m.Reply, query, limit); !ok {
			return "", "", false
		}
		match = "reply"
	}
	body := m.Content
	if m.ReplyStatus == "completed" && m.Reply != "" {
		body += "\n" + m.Reply
	}
	excerpt, ok := chatMatchExcerpt(body, query, limit)
	return match, excerpt, ok
}

// chatMatchExcerpt finds a case-insensitive literal match at rune level and
// returns a window around it, so a hit near the end of a long message is still
// recognizable. The query is never interpreted as a pattern. Limit counts the
// ellipsis too; when the query fills the budget the markers are dropped rather
// than cutting the query.
func chatMatchExcerpt(text, query string, limit int) (string, bool) {
	if limit < 1 || query == "" {
		return "", false
	}
	folded := foldChatText(text)
	idx := strings.Index(folded, foldChatText(query))
	if idx < 0 {
		return "", false
	}
	runes := []rune(text)
	// Folding maps one rune to one rune, so a rune offset in the folded text
	// names the same rune in the original even when byte lengths differ.
	hit := utf8.RuneCountInString(folded[:idx])
	queryRunes := utf8.RuneCountInString(query)
	span := min(limit, len(runes))
	if queryRunes > limit {
		// Validated callers keep the query within the budget; keep the hard
		// bound even if an internal caller ever passes a longer one.
		span = limit
	}
	for {
		first, last := chatExcerptWindow(runes, hit, span, queryRunes)
		total := span
		if first > 0 {
			total++
		}
		if last < len(runes) {
			total++
		}
		if total <= limit {
			out := string(runes[first:last])
			if first > 0 {
				out = "…" + out
			}
			if last < len(runes) {
				out += "…"
			}
			return out, true
		}
		if span > queryRunes {
			span--
			continue
		}
		return string(runes[first:last]), true
	}
}

func chatExcerptWindow(runes []rune, hit, span, queryRunes int) (int, int) {
	offset := (span - queryRunes) / 2
	if offset < 0 {
		offset = 0
	}
	first := hit - offset
	if first < 0 {
		first = 0
	}
	if first+span > len(runes) {
		first = len(runes) - span
	}
	if first < 0 {
		first = 0
	}
	return first, min(len(runes), first+span)
}

// strings.Map with unicode.ToLower maps one rune to one rune, so rune offsets
// (not byte offsets) stay meaningful in the original text.
func foldChatText(text string) string {
	return strings.Map(unicode.ToLower, text)
}

func validChatSearchQuery(query string) bool {
	return utf8.ValidString(query) && strings.TrimSpace(query) != "" &&
		utf8.RuneCountInString(query) <= maxChatSearchQueryRunes &&
		strings.IndexFunc(query, unicode.IsControl) < 0
}

type chatSearchRequest struct {
	AllRoles   bool   `json:"allRoles"`
	Bookmarked bool   `json:"bookmarked"`
	Query      string `json:"query"`
	SessionID  string `json:"sessionId"`
	From       string `json:"from"`
	To         string `json:"to"`
	Limit      int    `json:"limit"`
	Cursor     string `json:"cursor"`
}

type chatSearchResponse struct {
	Hits       []chatSearchHit `json:"hits"`
	SessionID  string          `json:"sessionId,omitempty"`
	HasMore    bool            `json:"hasMore"`
	NextCursor string          `json:"nextCursor,omitempty"`
}

// search is the client-driven literal search. It never logs the query and never
// returns attachment text, memory records or other private metadata.
func (s *chatStore) search(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	fields, ok := scopedBody(raw, nil, []string{"query", "sessionId", "from", "to", "limit", "cursor", "allRoles", "bookmarked"})
	var input chatSearchRequest
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil ||
		(!input.Bookmarked || input.Query != "") && !validChatSearchQuery(input.Query) ||
		input.AllRoles && (fields["botId"] != nil || fields["sessionId"] != nil) {
		apiError(w, 400, "invalid_search")
		return
	}
	botID := bodyBotID(fields)
	if !taskIDPattern.MatchString(botID) {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	sessionID := ""
	if fields["sessionId"] != nil {
		if !taskIDPattern.MatchString(input.SessionID) {
			apiError(w, 400, "invalid_session_id")
			return
		}
		sessionID = input.SessionID
	}
	var from, to time.Time
	if fields["from"] != nil {
		if from, err = time.Parse(time.RFC3339, input.From); err != nil || from.IsZero() {
			apiError(w, 400, "invalid_search")
			return
		}
	}
	if fields["to"] != nil {
		if to, err = time.Parse(time.RFC3339, input.To); err != nil || to.IsZero() {
			apiError(w, 400, "invalid_search")
			return
		}
	}
	if !from.IsZero() && !to.IsZero() && !from.Before(to) {
		apiError(w, 400, "invalid_search")
		return
	}
	limit := defaultChatSearchLimit
	if fields["limit"] != nil {
		if input.Limit < 1 || input.Limit > maxChatSearchLimit {
			apiError(w, 400, "invalid_search")
			return
		}
		limit = input.Limit
	}
	var before int64
	if fields["cursor"] != nil {
		parsed, convErr := strconv.ParseInt(input.Cursor, 10, 64)
		if convErr != nil || parsed < 1 || strconv.FormatInt(parsed, 10) != input.Cursor {
			apiError(w, 400, "invalid_cursor")
			return
		}
		before = parsed
	}
	q := chatSearchQuery{BotID: botID, SessionID: sessionID, Text: input.Query,
		From: from, To: to, BeforeSeq: before, Limit: limit + 1, Excerpt: chatSearchExcerptRunes,
		Bookmarked: input.Bookmarked, Ctx: r.Context()}
	var hits []chatSearchHit
	if input.AllRoles {
		q.Authorized = []string{}
		if s.bots == nil {
			q.Authorized = append(q.Authorized, defaultBotID)
		} else {
			s.bots.mu.RLock()
			defer s.bots.mu.RUnlock()
			for _, bot := range s.bots.records {
				if bot.ID != s.bots.pendingDeleteID {
					q.Authorized = append(q.Authorized, bot.ID)
				}
			}
		}
		s.mu.Lock()
		hits, err = s.searchMessages(q)
		s.mu.Unlock()
	} else {
		found := true
		status, code := s.bots.withBotReadLock(botID, func(Bot) {
			s.mu.Lock()
			defer s.mu.Unlock()
			found = sessionID == "" || s.hasSessionLocked(botID, sessionID)
			if found {
				hits, err = s.searchMessages(q)
			}
		})
		if code != "" {
			apiError(w, status, code)
			return
		}
		if !found {
			apiError(w, 404, "session_not_found")
			return
		}
	}
	if err != nil {
		if r.Context().Err() != nil {
			return
		}
		apiError(w, 500, "storage_failed")
		return
	}
	hasMore := len(hits) > limit
	if hasMore {
		hits = hits[:limit]
	}
	next := ""
	if hasMore {
		next = strconv.FormatInt(hits[len(hits)-1].Seq, 10)
	}
	writeJSON(w, 200, chatSearchResponse{Hits: hits, SessionID: sessionID, HasMore: hasMore, NextCursor: next})
}

// messageByID reads one stored message with an exact role and session check, so a
// search hit can be opened without guessing or crossing a scope. The store lock
// is released before the response is written, as in historyPage.
func (s *chatStore) messageByID(w http.ResponseWriter, r *http.Request) {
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
	bot, ok := s.bots.resolve(w, botID)
	if !ok {
		return
	}
	m, status, code := s.messagePage(bot.ID, sessionID, id)
	if code != "" {
		apiError(w, status, code)
		return
	}
	writeJSON(w, 200, publicChatMessage(m))
}

func (s *chatStore) messagePage(botID, sessionID, id string) (Message, int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.hasSessionLocked(botID, sessionID) {
		return Message{}, 404, "session_not_found"
	}
	m, err := readOne[Message](s, "kind='message' AND bot=? AND id=? AND session=?", botID, id, sessionID)
	if errors.Is(err, sql.ErrNoRows) {
		return Message{}, 404, "message_not_found"
	}
	if err != nil {
		return Message{}, 500, "storage_failed"
	}
	return s.visibleMessage(m), 200, ""
}
