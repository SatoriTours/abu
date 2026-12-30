package httpapi

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strings"

	"abu.local/backend/internal/model"
)

type groupKnowledge struct {
	ID, Question, Ask, Destination, Confirm string
	Files                                   []string
	Hits                                    []documentHit `json:"-"`
}

func groupMembership(room groupRoom) string {
	return documentFingerprint(string(eventJSON(room.Members)))
}

func groupKnowledgeRows(ctx context.Context, db *rowStore, room, question string, files []string) ([]documentHit, error) {
	out := []documentHit{}
	query := "SELECT id,name,parts FROM group_files WHERE room=? AND message!='' AND mime NOT LIKE 'image/%'"
	args := []any{room}
	if len(files) != 0 {
		query += " AND id IN (?" + strings.Repeat(",?", len(files)-1) + ")"
		for _, id := range files {
			args = append(args, id)
		}
	}
	rows, err := db.QueryContext(ctx, query+" ORDER BY staged_at DESC,id", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	terms := documentQuestionTerms(question)
	sink := chatCandidateSink{table: &terms, seen: make([]uint32, terms.count)}
	for rows.Next() {
		var d documentInfo
		var raw []byte
		if err := rows.Scan(&d.ID, &d.Name, &raw); err != nil {
			return nil, err
		}
		d.Scope = "group"
		var parts []documentPart
		if err := json.Unmarshal(raw, &parts); err != nil {
			return nil, err
		}
		for _, part := range documentAskParts(parts, question) {
			text := part.Text
			if len(files) == 0 {
				hit := sink.match(text)
				runes := []rune(text)
				begin, end := chatExcerptWindow(runes, hit.at, min(220, len(runes)), hit.length)
				text = string(runes[begin:end])
			}
			out = append(out, documentHit{d.cite(part), text})
			if len(out) == maxDocumentSearchHits && len(files) == 0 {
				return out, nil
			}
		}
	}
	return out, rows.Err()
}

func (g *groupService) searchGroupKnowledge(w http.ResponseWriter, r *http.Request) {
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	if !boundedText(q, 120) || !documentTextValid(q) {
		apiError(w, 400, "invalid_document_search")
		return
	}
	if !startDocumentWork(w) {
		return
	}
	defer func() { <-documentWorkSlots }()
	g.mu.Lock()
	room, actor, ok := g.memberRoom(w, r)
	db := g.db
	g.mu.Unlock()
	if !ok {
		return
	}
	hits, err := groupKnowledgeRows(r.Context(), db, room.ID, q, nil)
	if err != nil {
		groupAccessError(w, err)
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	current, caller, ok := g.memberRoom(w, r)
	if !ok {
		return
	}
	if !actor.same(caller) || !room.Owner.same(current.Owner) || db != g.db {
		apiError(w, 409, "group_knowledge_changed")
		return
	}
	live := make(map[string]bool)
	for _, hit := range hits {
		if _, checked := live[hit.DocumentID]; checked {
			continue
		}
		_, err := groupFileInfo(db, current.ID, hit.DocumentID, "")
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			groupAccessError(w, err)
			return
		}
		live[hit.DocumentID] = err == nil
	}
	hits = slices.DeleteFunc(hits, func(hit documentHit) bool { return !live[hit.DocumentID] })
	writeJSON(w, 200, map[string]any{"hits": hits})
}

func (g *groupService) askGroupKnowledge(w http.ResponseWriter, r *http.Request) {
	var in groupKnowledge
	if !groupJSON(w, r, &in) {
		return
	}
	in.Question = strings.TrimSpace(in.Question)
	if !taskIDPattern.MatchString(in.ID) || !taskIDPattern.MatchString(in.Ask) || !groupText(in.Question) ||
		!boundedText(in.Question, 120) || len(in.Files) < 1 || len(in.Files) > maxSelectedDocuments || in.Destination == "" {
		apiError(w, 400, "invalid_group_request")
		return
	}
	for i, id := range in.Files {
		if !taskIDPattern.MatchString(id) || slices.Contains(in.Files[:i], id) {
			apiError(w, 400, "invalid_group_request")
			return
		}
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	room, actor, ok := g.memberRoom(w, r)
	if !ok {
		return
	}
	if in.Confirm != "" {
		g.send(w, r, room, actor, groupPost{ID: in.ID, Text: in.Question, Ask: in.Ask, Destination: in.Destination, knowledge: &in})
		return
	}
	g.mu.Unlock()
	bot, present := g.h.groupBot(room.Owner, in.Ask)
	g.mu.Lock()
	current, caller, ok := g.memberRoom(w, r)
	if !ok {
		return
	}
	if !present || !caller.same(actor) || !current.Owner.same(room.Owner) ||
		!slices.ContainsFunc(current.Bots, func(b groupBot) bool { return b.ID == in.Ask && b.Birth == bot.Birth && b.Limit != "paused" }) ||
		groupMode(current) == "paused" {
		apiError(w, 409, "group_model_unavailable")
		return
	}
	p, vision, dest := model.Resolve(g.h.provider, bot.ModelID)
	if p == nil || model.PreviewID(p, dest) != in.Destination {
		apiError(w, 409, "material_model_changed")
		return
	}
	hits, tag, err := g.groupKnowledgeSnapshot(r.Context(), current, caller, in)
	if err != nil {
		groupKnowledgeError(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"hits": hits, "question": in.Question, "confirm": tag, "model": model.DefaultDisplayName(p), "vision": vision, "bot": bot.Name})
}

func (g *groupService) groupKnowledgeSnapshot(ctx context.Context, room groupRoom, actor groupPerson, in groupKnowledge) ([]documentHit, string, error) {
	hits, err := groupKnowledgeRows(ctx, g.db, room.ID, in.Question, in.Files)
	if err != nil {
		return nil, "", err
	}
	for _, id := range in.Files {
		if !slices.ContainsFunc(hits, func(h documentHit) bool { return h.DocumentID == id }) {
			return nil, "", sql.ErrNoRows
		}
	}
	promptBytes := 0
	for _, hit := range hits {
		promptBytes += len(eventJSON(hit))
	}
	if promptBytes > groupPromptLimit {
		return nil, "", documentLimit
	}
	var key string
	if err := g.db.QueryRow("SELECT identity FROM meta").Scan(&key); err != nil {
		return nil, "", err
	}
	mac := hmac.New(sha256.New, []byte(key))
	mac.Write(eventJSON([]string{"group-knowledge-v1", room.ID, room.Config, groupMembership(room), actor.Name,
		actor.Birth.UTC().String(), in.ID, in.Question, in.Ask, in.Destination}))
	mac.Write(eventJSON(in.Files))
	mac.Write(eventJSON(hits))
	return hits, hex.EncodeToString(mac.Sum(nil)), nil
}

func groupKnowledgeError(w http.ResponseWriter, err error) {
	if errors.Is(err, documentLimit) {
		apiError(w, 413, "group_knowledge_limit")
		return
	}
	apiError(w, 409, "group_knowledge_changed")
}

func (g *groupService) groupKnowledgeParts(w http.ResponseWriter, r *http.Request, room groupRoom, actor groupPerson, in groupKnowledge) ([]documentHit, bool) {
	hits, tag, err := g.groupKnowledgeSnapshot(r.Context(), room, actor, in)
	if err != nil || !hmac.Equal([]byte(tag), []byte(in.Confirm)) {
		groupKnowledgeError(w, err)
		return nil, false
	}
	return hits, true
}
