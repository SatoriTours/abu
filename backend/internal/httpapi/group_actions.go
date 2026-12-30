package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"slices"
	"strings"
)

type groupPost struct {
	ID, Text, Attachment, Ask, Destination string
	Quote                                  int64
	knowledge                              *groupKnowledge
}

type groupPatch struct {
	Room   string `json:"botId"`
	ID     string `json:"id"`
	Target int64  `json:"target"`
}

func groupJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 16<<10))
	if err == nil && validRoleJSON(raw) {
		d := json.NewDecoder(strings.NewReader(string(raw)))
		d.DisallowUnknownFields()
		if d.Decode(dst) == nil && d.Decode(new(any)) == io.EOF {
			return true
		}
	}
	apiError(w, 400, "invalid_group_request")
	return false
}

func (g *groupService) post(w http.ResponseWriter, r *http.Request) {
	var input groupPost
	if !groupJSON(w, r, &input) {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	room, actor, ok := g.memberRoom(w, r)
	if ok {
		g.send(w, r, room, actor, input)
	}
}

func groupEventAt(db sqlReader, room string, seq int64) (groupEvent, error) {
	return readOne[groupEvent](db, visibleGroupEvent+" AND bot=? AND seq=?", room, seq)
}

func groupMessageError(w http.ResponseWriter, err error) {
	if err == nil || errors.Is(err, sql.ErrNoRows) {
		apiError(w, 404, "group_message_not_found")
		return
	}
	groupAccessError(w, err)
}

func publicGroupMessage(seq int64, event groupEvent) groupMessage {
	event.Scope, event.ID, event.Receipt, event.Cause, event.Trigger = "", "", "", "", ""
	event.Mentions = nil
	event.ForwardOwner = ""
	return groupMessage{Seq: seq, groupEvent: event}
}

func resolveGroupQuotes(db sqlReader, room string, messages []groupMessage) error {
	for i := range messages {
		m := &messages[i]
		if len(m.KnowledgeSources) != 0 {
			for _, source := range m.KnowledgeSources {
				if _, err := groupFileInfo(db, room, source.DocumentID, ""); err != nil {
					if !errors.Is(err, sql.ErrNoRows) {
						return err
					}
					m.KnowledgeSources = nil
					break
				}
			}
		}
		if m.Attachment != nil {
			if _, err := groupFileInfo(db, room, m.Attachment.ID, ""); errors.Is(err, sql.ErrNoRows) {
				m.Attachment.Unavailable = true
			} else if err != nil {
				return err
			}
		}
		if m.Quote == 0 {
			continue
		}
		quoted, err := groupEventAt(db, room, m.Quote)
		if errors.Is(err, sql.ErrNoRows) || err == nil && quoted.Withdrawn {
			m.QuoteText = "原消息已失效"
		} else if err != nil {
			return err
		} else {
			m.QuoteText, m.QuoteAuthor = quoted.Text, quoted.Author
			if quoted.Attachment != nil && m.QuoteText == "" {
				m.QuoteText = quoted.Attachment.Name
			}
		}
	}
	return nil
}

func groupPatches(db sqlReader, room groupRoom, cursor int64) ([]groupMessage, int64, error) {
	patches, err := readRows[groupPatch](db, "kind='group_patch' AND bot=? AND session='' AND seq>? ORDER BY seq LIMIT 50", room.ID, cursor)
	if err != nil {
		return nil, cursor, err
	}
	out := []groupMessage{}
	for _, patch := range patches {
		if err := db.QueryRow("SELECT seq FROM records WHERE kind='group_patch' AND bot=? AND session='' AND id=?", room.ID, patch.ID).Scan(&cursor); err != nil {
			return nil, cursor, err
		}
		event, err := groupEventAt(db, room.ID, patch.Target)
		if errors.Is(err, sql.ErrNoRows) {
			continue
		}
		if err != nil {
			return nil, cursor, err
		}
		out = append(out, publicGroupMessage(patch.Target, event))
	}
	if len(patches) < 50 {
		cursor = room.Changes
	}
	return out, cursor, nil
}

func groupMode(room groupRoom) string {
	if room.Mode == "" {
		return "smart"
	}
	return room.Mode
}

func groupBotLimitMode(bot groupBot) string {
	if bot.Limit == "" {
		return "inherit"
	}
	return bot.Limit
}

func (g *groupService) action(w http.ResponseWriter, r *http.Request) {
	var input struct {
		Op, Mode, Host, BotID, Limit, Text, Destination, ID string
		Seq, Revision                                       int64
		Messages, Revisions                                 []int64
		Muted                                               bool
	}
	if !groupJSON(w, r, &input) {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	room, p, ok := g.memberRoom(w, r)
	if !ok {
		return
	}
	var err error
	switch input.Op {
	case "mute":
		state := room.Reads[p.Name]
		if room.Reads == nil {
			room.Reads = make(map[string]groupReadState)
		}
		if _, ok := room.Reads[p.Name]; !ok {
			state.Seen, err = groupLatest(g.db, room.ID)
			if err != nil {
				groupAccessError(w, err)
				return
			}
		}
		state.Muted = input.Muted
		if state.Muted {
			state.Notify, state.Mention = 0, 0
		}
		room.Reads[p.Name] = state
	case "mode", "botLimit":
		if !p.same(room.Owner) {
			apiError(w, 403, "group_owner_required")
			return
		}
		if input.Op == "mode" {
			if !slices.Contains([]string{"smart", "mentions", "host", "paused"}, input.Mode) ||
				input.Mode == "host" && !slices.ContainsFunc(room.Bots, func(bot groupBot) bool { return bot.ID == input.Host && bot.Limit != "paused" }) {
				apiError(w, 400, "invalid_group_mode")
				return
			}
			room.Mode, room.Host = input.Mode, input.Host
		} else {
			i := slices.IndexFunc(room.Bots, func(bot groupBot) bool { return bot.ID == input.BotID })
			if i < 0 || !slices.Contains([]string{"inherit", "mentions", "paused"}, input.Limit) {
				apiError(w, 400, "invalid_group_mode")
				return
			}
			room.Bots[i].Limit = input.Limit
		}
		room.Config = newSyncVersion()
	case "edit", "withdraw":
		g.editGroupMessage(w, room, p, input.Op, input.Seq, input.Revision, input.Text)
		return
	case "forward":
		g.forwardGroupMessages(w, room, p, input.Destination, input.ID, input.Messages, input.Revisions)
		return
	default:
		apiError(w, 400, "invalid_group_request")
		return
	}
	if err := putRow(g.db, "group_room", room); err != nil {
		groupAccessError(w, err)
		return
	}
	g.cancelRevokedLocked(room)
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func recordGroupPatch(tx *sql.Tx, room *groupRoom, target int64) error {
	key := newSyncVersion()
	if err := putRow(tx, "group_patch", groupPatch{room.ID, key, target}); err != nil {
		return err
	}
	return tx.QueryRow("SELECT seq FROM records WHERE kind='group_patch' AND bot=? AND session='' AND id=?", room.ID, key).Scan(&room.Changes)
}

func (g *groupService) editGroupMessage(w http.ResponseWriter, room groupRoom, p groupPerson, op string, seq, revision int64, text string) {
	event, err := groupEventAt(g.db, room.ID, seq)
	if err != nil {
		groupMessageError(w, err)
		return
	}
	if event.Kind != "human" || event.Author != p.Name {
		apiError(w, 403, "group_message_owner_required")
		return
	}
	if event.Revision != revision || event.Withdrawn {
		apiError(w, 409, "group_revision_changed")
		return
	}
	text = strings.TrimSpace(text)
	if op == "edit" && !groupText(text) {
		apiError(w, 400, "invalid_group_message")
		return
	}
	var removedFile string
	err = transaction(g.db.DB, func(tx *sql.Tx) error {
		if event.Receipt == "" {
			event.Receipt = groupPostFingerprint(groupPost{Text: event.Text})
		}
		event.Revision++
		if op == "withdraw" {
			if event.Attachment != nil {
				result, err := tx.Exec("DELETE FROM group_files WHERE room=? AND id=? AND message=?", room.ID, event.Attachment.ID, event.ID)
				if err != nil {
					return err
				}
				removed, err := result.RowsAffected()
				if err != nil {
					return err
				}
				if removed != 0 {
					removedFile = event.Attachment.ID
					if err := putRow(tx, "group_file_withdrawn", groupPatch{Room: room.ID, ID: removedFile, Target: seq}); err != nil {
						return err
					}
				}
			}
			for name, state := range room.Reads {
				if seq > state.Seen && name != event.Author {
					state.Unread = max(0, state.Unread-1)
				}
				if state.Notify == seq {
					state.Notify = 0
				}
				if state.Mention == seq {
					state.Mention = 0
				}
				room.Reads[name] = state
			}
			event.Text, event.Withdrawn, event.Attachment = "消息已撤回", true, nil
			event.Quote, event.Mentions = 0, nil
		} else {
			event.Text = text
		}
		if err := putRow(tx, "group_event", event); err != nil {
			return err
		}
		if err := recordGroupPatch(tx, &room, seq); err != nil {
			return err
		}
		if removedFile != "" {
			rows, err := tx.Query(`SELECT seq FROM records INDEXED BY group_event_file
				WHERE kind='group_event' AND bot=? AND json_extract(data,'$.attachment.id')=?
				UNION
				SELECT records.seq FROM records, json_each(records.data,'$.knowledgeSources') AS source
				WHERE records.kind='group_event' AND records.bot=? AND json_extract(source.value,'$.documentId')=?
				ORDER BY seq`, room.ID, removedFile, room.ID, removedFile)
			if err != nil {
				return err
			}
			var references []int64
			for rows.Next() {
				var target int64
				if err := rows.Scan(&target); err != nil {
					rows.Close()
					return err
				}
				references = append(references, target)
			}
			rows.Close()
			if err := rows.Err(); err != nil {
				return err
			}
			for _, target := range references {
				if err := recordGroupPatch(tx, &room, target); err != nil {
					return err
				}
			}
		}
		return putRow(tx, "group_room", room)
	})
	if err != nil {
		groupAccessError(w, err)
		return
	}
	if event.Withdrawn {
		for _, run := range g.running {
			if run.job.Scope == room.ID && (run.job.Trigger == event.ID ||
				removedFile != "" && (run.job.File == removedFile || slices.Contains(run.job.KnowledgeFiles, removedFile))) {
				run.cancel()
			}
		}
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func (g *groupService) forwardGroupMessages(w http.ResponseWriter, source groupRoom, p groupPerson, destination, id string, seqs, revisions []int64) {
	if !taskIDPattern.MatchString(id) || len(seqs) < 1 || len(seqs) > 10 || len(seqs) != len(revisions) {
		apiError(w, 400, "invalid_group_request")
		return
	}
	room, err := g.room(destination)
	if err != nil || !room.includes(p) || !g.available(room.Owner) {
		groupAccessError(w, err)
		return
	}
	fingerprint := documentFingerprint("forward", source.ID, fmt.Sprint(seqs), fmt.Sprint(revisions))
	first := "forward:" + p.Name + ":" + id + ":0"
	if g.groupMessageExists(w, room.ID, first, fingerprint) {
		return
	}
	var events []groupEvent
	seen := map[int64]bool{}
	for i, seq := range seqs {
		old, err := groupEventAt(g.db, source.ID, seq)
		if err != nil || old.Withdrawn {
			groupMessageError(w, err)
			return
		}
		if old.Revision != revisions[i] {
			apiError(w, 409, "group_revision_changed")
			return
		}
		if seen[seq] {
			apiError(w, 400, "invalid_group_request")
			return
		}
		seen[seq] = true
		author, owner := old.Author, old.Cause
		if old.Kind == "human" {
			owner = old.Author
		}
		if old.ForwardedBy != "" {
			author, owner = old.ForwardedBy, old.ForwardOwner
		}
		events = append(events, groupEvent{Scope: room.ID, ID: fmt.Sprintf("forward:%s:%s:%d", p.Name, id, i),
			Kind: "human", Author: p.Name, Text: old.Text, At: groupTime(), ForwardedBy: author, ForwardOwner: owner, Receipt: fingerprint, Attachment: old.Attachment, PassiveForward: old.PassiveForward})
	}
	var extra int64
	for _, event := range events {
		if event.Attachment == nil {
			continue
		}
		var size int64
		if err := g.db.QueryRow("SELECT length(raw)+length(parts) FROM group_files WHERE room=? AND id=? AND message!=''", source.ID, event.Attachment.ID).Scan(&size); err != nil {
			groupFileError(w, err)
			return
		}
		extra += size
	}
	if status, err := groupFileBudget(g.db, room.ID, extra); err != nil {
		apiError(w, status, err.Error())
		return
	}
	err = transaction(g.db.DB, func(tx *sql.Tx) error {
		for _, event := range events {
			if event.Attachment != nil {
				old := event.Attachment.ID
				info := *event.Attachment
				info.ID = newSyncVersion()
				event.Attachment = &info
				if _, err := tx.Exec("INSERT INTO group_files(room,id,uploader,message,name,mime,raw,parts,prompt_bytes,staged_at) SELECT ?,?,?,?,name,mime,raw,parts,prompt_bytes,staged_at FROM group_files WHERE room=? AND id=? AND message!=''", room.ID, info.ID, p.Name, event.ID, source.ID, old); err != nil {
					return err
				}
			}
			if err := appendGroupEvent(tx, &room, event); err != nil {
				return err
			}
		}
		return putRow(tx, "group_room", room)
	})
	if err != nil {
		groupAccessError(w, err)
		return
	}
	writeJSON(w, 201, map[string]bool{"ok": true})
}
