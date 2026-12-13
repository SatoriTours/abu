package httpapi

import (
	"encoding/json"
	"io"
	"net/http"
	"time"
)

// The ticket is stored on the blocked turn, not a bearer credential. It only
// names the original public request; manual tabs and credentials never flow back.
type lookupHandoff struct {
	ID       string `json:"id"`
	URL      string `json:"url"`
	Revision int64  `json:"revision"`
	Expires  int64  `json:"expires"`
	Opened   bool   `json:"opened,omitempty"`
}

func (m Message) handoff(id string) *lookupHandoff {
	if id == "" || m.ReplyStatus != "completed" || len(m.Lookup) == 0 {
		return nil
	}
	last := m.Lookup[len(m.Lookup)-1]
	if (last.Status != "verification" && last.Status != "manual") || last.Handoff == nil || last.Handoff.ID != id {
		return nil
	}
	return last.Handoff
}

func (h *lookupHandoff) valid(b *Browser, bot string) bool {
	if h == nil || b == nil || h.Revision <= 0 || b.now().Unix() >= h.Expires || b.webRevision(bot, false) != h.Revision {
		return false
	}
	safe, err := b.validatePublicPageURL(h.URL)
	return err == nil && safe == h.URL
}

func (s *chatStore) lookupHandoff(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	var input struct{ MessageID, Ticket, Action string }
	raw, e := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	fields, ok := scopedBody(raw, []string{"messageId", "ticket", "action"}, []string{"sessionId"})
	session, sessionOK := optionalSessionID(fields)
	if e != nil || !ok || !sessionOK || json.Unmarshal(raw, &input) != nil || !taskIDPattern.MatchString(input.Ticket) || (input.Action != "open" && input.Action != "cancel") {
		apiError(w, 400, "invalid_lookup_handoff")
		return
	}
	bot, ok := s.bots.resolve(w, bodyBotID(fields))
	if !ok {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	m, ok := s.message(w, bot.ID, session, input.MessageID)
	if !ok {
		return
	}
	ticket := m.handoff(input.Ticket)
	if ticket == nil {
		apiError(w, 409, "stale_lookup_handoff")
		return
	}
	if input.Action == "cancel" {
		m.Lookup[len(m.Lookup)-1].Handoff = nil
		m.Reply = "已取消人工接管，未继续查询。"
	} else {
		latest, err := scopedPage[Message](s.rowStore, "message", bot.ID, session, "", 1)
		if err != nil || len(latest) != 1 || latest[0].ID != m.ID || !ticket.valid(s.browser, bot.ID) {
			apiError(w, 409, "stale_lookup_handoff")
			return
		}
		ticket.Opened = true
	}
	if putRow(s, "message", m) != nil {
		apiError(w, 500, "storage_failed")
		return
	}
	writeJSON(w, 200, m)
}

func (p *webPermit) handoff(target string) *lookupHandoff {
	safe, e := p.b.validatePublicPageURL(target)
	if e != nil || !p.valid() {
		return nil
	}
	return &lookupHandoff{ID: newBrowserRandomID("manual-"), URL: safe, Revision: p.revision, Expires: p.b.now().Add(10 * time.Minute).Unix()}
}
