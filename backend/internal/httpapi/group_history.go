package httpapi

import (
	"crypto/rand"
	"database/sql"
	"errors"
	"io"
	"net/http"
	"slices"
	"strings"
)

const (
	visibleGroupEvent = "kind='group_event' AND NOT (json_extract(data,'$.kind')='decision' AND coalesce(json_extract(data,'$.state'),'')='silent')"
	contextGroupEvent = "kind='group_event' AND json_extract(data,'$.kind') IN ('human','bot') AND coalesce(json_extract(data,'$.withdrawn'),0)=0"
	groupEventSender  = "CASE WHEN json_extract(data,'$.kind')='human' THEN json_extract(data,'$.author') ELSE json_extract(data,'$.cause') END"
	visibleGroupRows  = "records INDEXED BY group_visible WHERE " + visibleGroupEvent
	contextGroupRows  = "records INDEXED BY group_context_live WHERE " + contextGroupEvent
	legacyGroupRows   = "records INDEXED BY scope_page WHERE kind='group_event' AND session=''"
)

type groupReadState struct {
	Seen    int64 `json:"seen"`
	Unread  int   `json:"unread"`
	Notify  int64 `json:"notify,omitempty"`
	Mention int64 `json:"mention,omitempty"`
	Muted   bool  `json:"muted,omitempty"`
}

func groupLatest(db sqlReader, id string) (int64, error) {
	var seq int64
	err := db.QueryRow("SELECT seq FROM "+visibleGroupRows+" AND bot=? ORDER BY seq DESC LIMIT 1", id).Scan(&seq)
	if errors.Is(err, sql.ErrNoRows) {
		err = nil
	}
	return seq, err
}

func appendGroupEvent(tx *sql.Tx, room *groupRoom, event groupEvent) error {
	if event.State != "silent" {
		if room.Reads == nil {
			room.Reads = make(map[string]groupReadState)
		}
		var baseline int64
		for _, member := range room.Members {
			if _, ok := room.Reads[member.Name]; !ok {
				var err error
				baseline, err = groupLatest(tx, room.ID)
				if err != nil {
					return err
				}
				break
			}
		}
		for _, member := range room.Members {
			state, ok := room.Reads[member.Name]
			if !ok {
				state.Seen = baseline
			}
			if event.Kind != "human" || event.Author != member.Name {
				state.Unread++
			}
			room.Reads[member.Name] = state
		}
	}
	if err := putRow(tx, "group_event", event); err != nil {
		return err
	}
	if event.State == "silent" {
		return nil
	}
	seq, err := groupLatest(tx, room.ID)
	if err != nil {
		return err
	}
	for _, member := range room.Members {
		if event.Kind == "human" && event.Author == member.Name {
			continue
		}
		state := room.Reads[member.Name]
		if state.Muted {
			continue
		}
		state.Notify = seq
		if slices.Contains(event.Mentions, member.Name) {
			state.Mention = seq
		}
		room.Reads[member.Name] = state
	}
	return nil
}

func eraseGroupMessages(tx *sql.Tx, room *groupRoom, username string) error {
	const sender = "(" + groupEventSender + ")"
	const forwardOwner = "json_extract(data,'$.forwardOwner')"
	const unread = " AND seq>? AND coalesce(json_extract(data,'$.withdrawn'),0)=0" +
		" AND NOT (json_extract(data,'$.kind')='human' AND json_extract(data,'$.author')=?)"
	for member, state := range room.Reads {
		var removed, forwarded int
		if err := tx.QueryRow("SELECT count(*) FROM records INDEXED BY group_sender WHERE "+visibleGroupEvent+
			" AND "+sender+"=? AND bot=?"+unread, username, room.ID, state.Seen, member).Scan(&removed); err != nil {
			return err
		}
		if err := tx.QueryRow("SELECT count(*) FROM records INDEXED BY group_forwarder WHERE "+visibleGroupEvent+
			" AND bot=? AND "+forwardOwner+"=? AND coalesce("+sender+",'')!=?"+unread,
			room.ID, username, username, state.Seen, member).Scan(&forwarded); err != nil {
			return err
		}
		removed += forwarded
		state.Unread = max(0, state.Unread-removed)
		if removed > 0 {
			state.Mention = 0
			if state.Unread == 0 {
				state.Notify = 0
			}
		}
		room.Reads[member] = state
	}
	for _, filter := range []string{sender, forwardOwner} {
		result, err := tx.Exec("DELETE FROM records WHERE kind='group_event' AND bot=? AND "+filter+"=?", room.ID, username)
		if err != nil {
			return err
		}
		removed, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if removed > 0 {
			room.Generation = rand.Text()
		}
	}
	return nil
}

// Both routes serialize access checks with membership changes and account erasure.
func (g *groupService) memberRoom(w http.ResponseWriter, r *http.Request) (groupRoom, groupPerson, bool) {
	p, ok := g.actor(w, r)
	if !ok {
		return groupRoom{}, p, false
	}
	if err := g.openLocked(false); err != nil {
		apiError(w, 503, "storage_unavailable")
		return groupRoom{}, p, false
	}
	room, err := g.room(r.PathValue("group"))
	if err != nil || !room.includes(p) || !g.available(room.Owner) {
		groupAccessError(w, err)
		return groupRoom{}, p, false
	}
	return room, p, true
}

func (g *groupService) messageStatus(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if !taskIDPattern.MatchString(id) {
		apiError(w, 400, "invalid_group_message")
		return
	}
	var original groupPost
	verify := r.Method == http.MethodPost
	if verify && !groupJSON(w, r, &original) {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	room, p, ok := g.memberRoom(w, r)
	if !ok {
		return
	}
	event, err := readOne[groupEvent](g.db, "kind='group_event' AND bot=? AND session='' AND id=?", room.ID, "human:"+p.Name+":"+id)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		apiError(w, 404, "group_message_not_found")
	case err != nil:
		apiError(w, 503, "storage_unavailable")
	default:
		response := map[string]any{"id": id, "text": event.Text, "revised": event.Revision > 0}
		if verify {
			original.Text = strings.TrimSpace(original.Text)
			fingerprint := groupPostFingerprint(original)
			response["matches"] = event.Receipt == fingerprint || event.Receipt == "" && event.Text == original.Text &&
				fingerprint == groupPostFingerprint(groupPost{Text: original.Text})
		}
		writeJSON(w, 200, response)
	}
}

func (g *groupService) acknowledge(w http.ResponseWriter, r *http.Request) {
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1024))
	fields := exactTodoObject(raw, "seq", "generation")
	var input struct {
		Seq        int64
		Generation string
	}
	if err != nil || fields == nil || decodeRow(raw, &input) != nil || input.Seq <= 0 || len(input.Generation) > 128 {
		apiError(w, 400, "invalid_group_request")
		return
	}

	g.mu.Lock()
	defer g.mu.Unlock()
	room, p, ok := g.memberRoom(w, r)
	if !ok {
		return
	}
	seq, err := groupLatest(g.db, room.ID)
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if input.Seq != seq || input.Generation != room.Generation {
		apiError(w, 409, "group_snapshot_changed")
		return
	}
	state := room.Reads[p.Name]
	if state.Unread != 0 || state.Seen != seq {
		if room.Reads == nil {
			room.Reads = make(map[string]groupReadState)
		}
		room.Reads[p.Name] = groupReadState{Seen: seq, Muted: state.Muted}
		if err := putRow(g.db, "group_room", room); err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}
