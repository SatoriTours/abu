package httpapi

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

const (
	groupLimit       = 128
	groupPeopleLimit = 32
	groupBotLimit    = 8
	groupPageSize    = 50
)

type groupPerson struct {
	Name  string    `json:"username"`
	Birth time.Time `json:"birth"`
}

func (p groupPerson) same(q groupPerson) bool { return p.Name == q.Name && p.Birth.Equal(q.Birth) }

type groupInvite struct {
	ID     string      `json:"id"`
	Person groupPerson `json:"person"`
}

type groupBot struct {
	ID         string `json:"id"`
	Birth      string `json:"birth"`
	Assignment string `json:"assignment"`
	Limit      string `json:"limit,omitempty"`
}

type groupRoom struct {
	Scope       string                    `json:"botId"`
	ID          string                    `json:"id"`
	Title       string                    `json:"title"`
	Owner       groupPerson               `json:"owner"`
	Members     []groupPerson             `json:"members"`
	Invitations []groupInvite             `json:"invitations"`
	Bots        []groupBot                `json:"bots"`
	Sent        int                       `json:"sent"`
	Generation  string                    `json:"generation,omitempty"`
	Reads       map[string]groupReadState `json:"reads,omitempty"`
	Mode        string                    `json:"mode,omitempty"`
	Host        string                    `json:"host,omitempty"`
	Config      string                    `json:"config,omitempty"`
	Changes     int64                     `json:"changes,omitempty"`
}

func (room groupRoom) includes(person groupPerson) bool {
	return slices.ContainsFunc(room.Members, person.same)
}

type groupEvent struct {
	Scope            string               `json:"botId"`
	ID               string               `json:"id"`
	Kind             string               `json:"kind"`
	Author           string               `json:"author"`
	Text             string               `json:"text"`
	State            string               `json:"state,omitempty"`
	Role             string               `json:"role,omitempty"`
	Cause            string               `json:"cause,omitempty"`
	At               string               `json:"at"`
	Revision         int64                `json:"revision,omitempty"`
	Withdrawn        bool                 `json:"withdrawn,omitempty"`
	Quote            int64                `json:"quote,omitempty"`
	Attachment       *groupAttachmentInfo `json:"attachment,omitempty"`
	PassiveForward   bool                 `json:"passiveForward,omitempty"`
	ForwardedBy      string               `json:"forwardedBy,omitempty"`
	ForwardOwner     string               `json:"forwardOwner,omitempty"`
	Receipt          string               `json:"receipt,omitempty"`
	Mentions         []string             `json:"mentions,omitempty"`
	Trigger          string               `json:"trigger,omitempty"`
	KnowledgeSources []documentCitation   `json:"knowledgeSources,omitempty"`
}

type groupMessage struct {
	Seq int64 `json:"seq"`
	groupEvent
	QuoteText   string `json:"quoteText,omitempty"`
	QuoteAuthor string `json:"quoteAuthor,omitempty"`
}

type groupJob struct {
	Scope               string      `json:"botId"`
	ID                  string      `json:"id"`
	Owner               groupPerson `json:"owner"`
	Sender              groupPerson `json:"sender"`
	Bot                 groupBot    `json:"bot"`
	Direct              bool        `json:"direct,omitempty"`
	Trigger             string      `json:"trigger,omitempty"`
	Config              string      `json:"config,omitempty"`
	Moderate            bool        `json:"moderate,omitempty"`
	AskTarget           string      `json:"askTarget,omitempty"`
	File                string      `json:"file,omitempty"`
	KnowledgeFiles      []string    `json:"knowledgeFiles,omitempty"`
	KnowledgeMembership string      `json:"knowledgeMembership,omitempty"`
	Choices             []groupBot  `json:"choices,omitempty"`
}

type groupService struct {
	h       *Household
	handler *http.ServeMux
	mu      sync.Mutex
	db      *rowStore
	failed  bool
	ctx     context.Context
	cancel  context.CancelFunc
	wg      sync.WaitGroup
	running map[string]groupRun
	slots   chan struct{}
}

func groupPath(path string) bool {
	return path == "/api/groups" || strings.HasPrefix(path, "/api/groups/")
}

func newGroupService(h *Household) *groupService {
	ctx, cancel := context.WithCancel(context.Background())
	g := &groupService{h: h, handler: http.NewServeMux(), ctx: ctx, cancel: cancel,
		running: map[string]groupRun{}, slots: make(chan struct{}, groupModelConcurrency)}
	g.handler.HandleFunc("GET /api/groups", g.list)
	g.handler.HandleFunc("GET /api/groups/{group}", g.read)
	g.handler.HandleFunc("GET /api/groups/{group}/messages/{id}", g.messageStatus)
	g.handler.HandleFunc("POST /api/groups/{group}/messages/{id}", g.messageStatus)
	g.handler.HandleFunc("POST /api/groups/{group}/read", g.acknowledge)
	g.handler.HandleFunc("POST /api/groups/{group}/actions", g.action)
	g.handler.HandleFunc("POST /api/groups/{group}/attachments/{id}", g.uploadAttachment)
	g.handler.HandleFunc("GET /api/groups/{group}/attachments/{id}", g.readAttachment)
	g.handler.HandleFunc("DELETE /api/groups/{group}/attachments/{id}", g.discardAttachment)
	g.handler.HandleFunc("POST /api/groups/{group}/messages", g.post)
	g.handler.HandleFunc("GET /api/groups/{group}/knowledge", g.searchGroupKnowledge)
	g.handler.HandleFunc("POST /api/groups/{group}/knowledge", g.askGroupKnowledge)
	for pattern, action := range map[string]string{
		"POST /api/groups":                            "create",
		"POST /api/groups/{group}/invites":            "invite",
		"POST /api/groups/{group}/join":               "join",
		"DELETE /api/groups/{group}/invites/{target}": "revoke",
		"DELETE /api/groups/{group}/members/{target}": "remove",
		"POST /api/groups/{group}/bots":               "add_bot",
		"DELETE /api/groups/{group}/bots/{target}":    "remove_bot",
	} {
		g.handler.HandleFunc(pattern, func(w http.ResponseWriter, r *http.Request) { g.mutate(w, r, action) })
	}
	return g
}

func (g *groupService) openLocked(create bool) error {
	if g.failed || g.ctx.Err() != nil {
		return errors.New("group storage unavailable")
	}
	if g.db != nil {
		return nil
	}
	dir := filepath.Join(g.h.dir, "groups")
	info, err := os.Lstat(dir)
	if errors.Is(err, os.ErrNotExist) && !create {
		return nil
	}
	if (err == nil && (!info.IsDir() || info.Mode().Perm()&0077 != 0)) || (err != nil && !errors.Is(err, os.ErrNotExist)) {
		g.failed = true
		return errors.New("invalid group storage directory")
	}
	if errors.Is(err, os.ErrNotExist) {
		if err := os.Mkdir(dir, 0700); err != nil {
			return err
		}
		if err := syncDirectory(g.h.dir); err != nil {
			return err
		}
	}
	db, err := openRows(filepath.Join(dir, "chat"), "household-groups-v1", func(*sql.Tx) error { return nil })
	if err != nil {
		g.failed = true
		return err
	}
	err = transaction(db.DB, func(tx *sql.Tx) error {
		for _, query := range []string{
			"CREATE TABLE IF NOT EXISTS group_files(room TEXT NOT NULL, id TEXT NOT NULL, uploader TEXT NOT NULL, message TEXT NOT NULL DEFAULT '', name TEXT NOT NULL, mime TEXT NOT NULL, raw BLOB NOT NULL, parts TEXT NOT NULL, prompt_bytes INTEGER NOT NULL, staged_at INTEGER NOT NULL, PRIMARY KEY(room,id))",
			"CREATE INDEX IF NOT EXISTS group_file_message ON group_files(room,message)",
			"CREATE INDEX IF NOT EXISTS group_file_staging ON group_files(staged_at) WHERE message=''",
			"CREATE INDEX IF NOT EXISTS group_event_file ON records(bot,json_extract(data,'$.attachment.id')) WHERE kind='group_event'",
			"CREATE INDEX IF NOT EXISTS group_forwarder ON records(bot,json_extract(data,'$.forwardOwner')) WHERE kind='group_event'",
			"CREATE INDEX IF NOT EXISTS group_visible ON records(bot,seq) WHERE " + visibleGroupEvent,
			"CREATE INDEX IF NOT EXISTS group_context_live ON records(bot,seq) WHERE " + contextGroupEvent,
			"CREATE INDEX IF NOT EXISTS group_sender ON records(" + groupEventSender + ",bot,seq) WHERE kind='group_event'",
		} {
			if _, err := tx.Exec(query); err != nil {
				return err
			}
		}
		if _, err := tx.Exec("DELETE FROM group_files WHERE message='' AND staged_at<?", groupStageCutoff()); err != nil {
			return err
		}
		jobs, err := readRows[groupJob](tx, "kind='group_job' ORDER BY seq")
		if err != nil {
			return err
		}
		for _, job := range jobs {
			room, err := readOne[groupRoom](tx, "kind='group_room' AND bot=? AND id=?", job.Scope, job.Scope)
			if err != nil {
				return err
			}
			if err := recordGroupResult(tx, &room, job, "", "", "interrupted"); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		db.Close()
		g.failed = true
		return err
	}
	g.db = db
	return nil
}

func (g *groupService) actor(w http.ResponseWriter, r *http.Request) (groupPerson, bool) {
	name, birth := g.h.accounts.AuthenticatedAccount(bearerToken(r))
	if name == "" {
		apiError(w, 401, "unauthorized")
		return groupPerson{}, false
	}
	return groupPerson{name, birth}, true
}

func (g *groupService) available(p groupPerson) bool {
	_, birth := g.h.accounts.AccountBirth(p.Name)
	return !birth.IsZero() && birth.Equal(p.Birth)
}

type groupSummary struct {
	ID       string        `json:"id"`
	Title    string        `json:"title"`
	Owner    string        `json:"owner"`
	InviteID string        `json:"inviteId,omitempty"`
	Latest   *groupMessage `json:"latest,omitempty"`
	Unread   int           `json:"unread,omitempty"`
	Notify   int64         `json:"notify,omitempty"`
	Mention  int64         `json:"mention,omitempty"`
	Muted    bool          `json:"muted,omitempty"`
}

func (g *groupService) list(w http.ResponseWriter, r *http.Request) {
	g.mu.Lock()
	defer g.mu.Unlock()
	p, ok := g.actor(w, r)
	if !ok {
		return
	}
	rooms, invites := []groupSummary{}, []groupSummary{}
	if err := g.openLocked(false); err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if g.db != nil {
		rows, err := readRows[groupRoom](g.db, "kind='group_room' ORDER BY seq DESC")
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		for _, room := range rows {
			if !g.available(room.Owner) {
				continue
			}
			item := groupSummary{ID: room.ID, Title: room.Title, Owner: room.Owner.Name}
			if room.includes(p) {
				messages, err := groupMessages(g.db, room.ID, " AND seq>0 ORDER BY seq DESC", visibleGroupRows, 0, 1)
				if err != nil {
					apiError(w, 503, "storage_unavailable")
					return
				}
				if err := resolveGroupQuotes(g.db, room.ID, messages); err != nil {
					apiError(w, 503, "storage_unavailable")
					return
				}
				if len(messages) != 0 {
					preview := messages[0]
					if text := []rune(preview.Text); len(text) > 160 {
						preview.Text = string(text[:160]) + "…"
					}
					item.Latest = &preview
				}
				state := room.Reads[p.Name]
				item.Unread, item.Notify, item.Mention, item.Muted = state.Unread, state.Notify, state.Mention, state.Muted
				rooms = append(rooms, item)
				continue
			}
			for _, invite := range room.Invitations {
				if p.same(invite.Person) {
					item.InviteID = invite.ID
					invites = append(invites, item)
					break
				}
			}
		}
	}
	writeJSON(w, 200, map[string]any{"groups": rooms, "invitations": invites})
}

func (g *groupService) room(id string) (groupRoom, error) {
	if !taskIDPattern.MatchString(id) || g.db == nil {
		return groupRoom{}, sql.ErrNoRows
	}
	return readOne[groupRoom](g.db, "kind='group_room' AND bot=? AND id=?", id, id)
}

func groupMessages(db sqlReader, id, window, source string, cursor int64, limit int) ([]groupMessage, error) {
	args := []any{id}
	if strings.Contains(window, "?") {
		args = append(args, cursor)
	}
	rows, err := db.Query("SELECT seq,data FROM "+source+" AND bot=?"+window+" LIMIT ?", append(args, limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []groupMessage{}
	for rows.Next() {
		var seq int64
		var raw []byte
		var event groupEvent
		if err := rows.Scan(&seq, &raw); err != nil {
			return nil, err
		}
		if err := decodeRow(raw, &event); err != nil {
			return nil, err
		}
		out = append(out, publicGroupMessage(seq, event))
	}
	return out, rows.Err()
}

func (g *groupService) read(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	mode := q.Get("page")
	cursor := int64(0)
	if raw := q.Get("after"); raw != "" {
		var err error
		cursor, err = strconv.ParseInt(raw, 10, 64)
		if err != nil || cursor < 0 {
			apiError(w, 400, "invalid_cursor")
			return
		}
	}
	if mode == "before" {
		var err error
		cursor, err = strconv.ParseInt(q.Get("before"), 10, 64)
		if err != nil || cursor <= 0 {
			apiError(w, 400, "invalid_cursor")
			return
		}
	}
	changes, err := strconv.ParseInt(q.Get("changes"), 10, 64)
	if q.Get("changes") != "" && (err != nil || changes < 0) {
		apiError(w, 400, "invalid_cursor")
		return
	}
	if mode == "at" {
		cursor, err = strconv.ParseInt(q.Get("at"), 10, 64)
		if err != nil || cursor <= 0 {
			apiError(w, 400, "invalid_cursor")
			return
		}
	}
	if mode != "" && mode != "latest" && mode != "before" && mode != "after" && mode != "at" {
		apiError(w, 400, "invalid_cursor")
		return
	}
	g.mu.Lock()
	p, ok := g.actor(w, r)
	if !ok {
		g.mu.Unlock()
		return
	}
	if err := g.openLocked(false); err != nil {
		g.mu.Unlock()
		apiError(w, 503, "storage_unavailable")
		return
	}
	room, err := g.room(r.PathValue("group"))
	if err != nil || !room.includes(p) || !g.available(room.Owner) {
		g.mu.Unlock()
		groupAccessError(w, err)
		return
	}
	source := legacyGroupRows
	window := " AND seq>? ORDER BY seq"
	reset := (mode == "after" || mode == "before") && q.Get("generation") != room.Generation
	if reset {
		mode = "latest"
	}
	descending := mode == "latest" || mode == "before"
	if mode != "" {
		source = visibleGroupRows
	}
	switch mode {
	case "latest":
		cursor = 0
		window = " AND seq>0 ORDER BY seq DESC"
	case "before":
		window = " AND seq<? ORDER BY seq DESC"
	case "at":
		window = " AND seq>=? ORDER BY seq"
	}
	messages, err := groupMessages(g.db, room.ID, window, source, cursor, groupPageSize+1)
	var patches []groupMessage
	patchCursor := room.Changes
	if err == nil && mode == "at" && (len(messages) == 0 || messages[0].Seq != cursor) {
		g.mu.Unlock()
		apiError(w, 404, "group_message_not_found")
		return
	}
	if err == nil && mode == "after" && q.Get("changes") != "" && !reset {
		patches, patchCursor, err = groupPatches(g.db, room, changes)
	}
	if err == nil {
		err = resolveGroupQuotes(g.db, room.ID, messages)
	}
	if err == nil {
		err = resolveGroupQuotes(g.db, room.ID, patches)
	}
	g.mu.Unlock()
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	more := len(messages) > groupPageSize
	if more {
		messages = messages[:groupPageSize]
	}
	if descending {
		slices.Reverse(messages)
	}
	if len(messages) > 0 {
		cursor = messages[len(messages)-1].Seq
	}
	members := []string{}
	for _, member := range room.Members {
		if g.available(member) {
			members = append(members, member.Name)
		}
	}
	bots := []map[string]any{}
	adapter := model.Snapshot(g.h.provider)
	options := model.Options(adapter)
	for _, ref := range room.Bots {
		bot, valid := g.h.groupBot(room.Owner, ref.ID)
		name := ref.ID
		if valid && bot.Birth == ref.Birth {
			name = bot.Name
		} else {
			valid = false
		}
		target, label := "", ""
		if valid {
			for _, option := range options {
				if option.ID == bot.ModelID {
					target, label = option.DestinationID, option.Name
					if option.ID == "" {
						if name := model.DefaultDisplayName(adapter); name != "" {
							label = name
						}
					}
					break
				}
			}
		}
		bots = append(bots, map[string]any{"id": ref.ID, "name": name, "available": valid, "limit": groupBotLimitMode(ref),
			"modelId": bot.ModelID, "modelLabel": label, "destination": target})
	}
	invitations := []map[string]string{}
	if p.same(room.Owner) {
		for _, i := range room.Invitations {
			if g.available(i.Person) {
				invitations = append(invitations, map[string]string{"id": i.ID, "username": i.Person.Name})
			}
		}
	}
	g.mu.Lock()
	current, active := g.actor(w, r)
	latest, latestErr := g.room(room.ID)
	defer g.mu.Unlock()
	if !active {
		return
	}
	if latestErr != nil || !latest.includes(current) || !g.available(latest.Owner) {
		groupAccessError(w, latestErr)
		return
	}
	if latest.Generation != room.Generation || latest.Changes != room.Changes || latest.Config != room.Config || !slices.EqualFunc(room.Members, latest.Members, groupPerson.same) ||
		!slices.Equal(room.Bots, latest.Bots) || !slices.EqualFunc(room.Invitations, latest.Invitations, func(a, b groupInvite) bool {
		return a.ID == b.ID && a.Person.same(b.Person)
	}) {
		apiError(w, 409, "group_snapshot_changed")
		return
	}
	writeJSON(w, 200, map[string]any{"id": room.ID, "title": room.Title, "owner": room.Owner.Name,
		"members": members, "bots": bots, "invitations": invitations, "messages": messages, "cursor": cursor, "more": more, "generation": room.Generation, "reset": reset, "unread": latest.Reads[p.Name].Unread,
		"changes": patchCursor, "patches": patches, "changesMore": patchCursor < room.Changes, "mode": groupMode(room), "host": room.Host,
		"muted": latest.Reads[p.Name].Muted})
}

func groupAccessError(w http.ResponseWriter, err error) {
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		apiError(w, 503, "storage_unavailable")
		return
	}
	apiError(w, 404, "group_not_found")
}

func (h *Household) groupBotStore(owner groupPerson) *Bots {
	h.mu.Lock()
	defer h.mu.Unlock()
	_, birth := h.accounts.AccountBirth(owner.Name)
	if h.closed || birth.IsZero() || !birth.Equal(owner.Birth) {
		return nil
	}
	entry := h.spaces[owner.Name]
	if entry == nil {
		entry = h.openMemberLocked(owner.Name, false)
	}
	if entry.space == nil || entry.ctx.Err() != nil {
		return nil
	}
	return entry.space.chat.store.bots
}

func (h *Household) groupBot(owner groupPerson, id string) (storedBot, bool) {
	bots := h.groupBotStore(owner)
	if bots == nil {
		return storedBot{}, false
	}
	bots.mu.RLock()
	defer bots.mu.RUnlock()
	for _, bot := range bots.records {
		if bot.ID == id && bots.pendingDeleteID != id {
			return bot, true
		}
	}
	return storedBot{}, false
}

func (g *groupService) mutate(w http.ResponseWriter, r *http.Request, action string) {
	var input struct{ Title, BotID, Username, InviteID string }
	if r.Method == http.MethodPost {
		keys := map[string][]string{"create": {"title", "botId"}, "invite": {"username"}, "join": {"inviteId"}, "add_bot": {"botId"}}
		raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 16<<10))
		if err != nil || !validRoleJSON(raw) || exactTodoObject(raw, keys[action]...) == nil || json.Unmarshal(raw, &input) != nil {
			apiError(w, 400, "invalid_group_request")
			return
		}
	}
	p, ok := g.actor(w, r)
	if !ok {
		return
	}
	var bot storedBot
	if action == "create" || action == "add_bot" {
		bot, ok = g.h.groupBot(p, input.BotID)
		if !ok {
			apiError(w, 404, "bot_not_found")
			return
		}
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	current, ok := g.actor(w, r)
	if !ok {
		return
	}
	if !p.same(current) {
		apiError(w, 401, "unauthorized")
		return
	}
	if err := g.openLocked(action == "create"); err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if action == "create" {
		title := strings.TrimSpace(input.Title)
		if title == "" || utf8.RuneCountInString(title) > 80 {
			apiError(w, 400, "invalid_group_title")
			return
		}
		var count int
		if g.db.QueryRow("SELECT count(*) FROM records WHERE kind='group_room'").Scan(&count) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if count >= groupLimit {
			apiError(w, 409, "group_limit")
			return
		}
		id := rand.Text()
		room := groupRoom{Scope: id, ID: id, Title: title, Owner: p, Members: []groupPerson{p}, Bots: []groupBot{{ID: bot.ID, Birth: bot.Birth, Assignment: rand.Text()}}}
		if err := putRow(g.db, "group_room", room); err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		writeJSON(w, 201, groupSummary{ID: id, Title: title, Owner: p.Name})
		return
	}
	room, err := g.room(r.PathValue("group"))
	if err != nil || !g.available(room.Owner) || (action != "join" && !room.includes(p)) {
		groupAccessError(w, err)
		return
	}
	host := p.same(room.Owner)
	target := r.PathValue("target")
	if !host && action != "join" && (action != "remove" || target != p.Name) {
		apiError(w, 403, "group_owner_required")
		return
	}
	switch action {
	case "join":
		if room.includes(p) {
			writeJSON(w, 200, map[string]bool{"ok": true})
			return
		}
		i := slices.IndexFunc(room.Invitations, func(v groupInvite) bool { return v.ID == input.InviteID && p.same(v.Person) })
		if i < 0 {
			apiError(w, 404, "group_invite_not_found")
			return
		}
		room.Invitations = slices.Delete(room.Invitations, i, i+1)
		room.Members = append(room.Members, p)
	case "invite":
		name, birth := g.h.accounts.AccountBirth(input.Username)
		if birth.IsZero() {
			apiError(w, 404, "group_recipient_not_found")
			return
		}
		to := groupPerson{name, birth}
		if room.includes(to) || slices.ContainsFunc(room.Invitations, func(i groupInvite) bool { return to.same(i.Person) }) {
			writeJSON(w, 200, map[string]bool{"ok": true})
			return
		}
		if len(room.Members)+len(room.Invitations) >= groupPeopleLimit {
			apiError(w, 409, "group_member_limit")
			return
		}
		room.Invitations = append(room.Invitations, groupInvite{rand.Text(), to})
	case "revoke":
		room.Invitations = slices.DeleteFunc(room.Invitations, func(i groupInvite) bool { return i.ID == target })
	case "remove":
		if target == room.Owner.Name {
			if err := transaction(g.db.DB, func(tx *sql.Tx) error {
				if _, err := tx.Exec("DELETE FROM group_files WHERE room=?", room.ID); err != nil {
					return err
				}
				_, err := tx.Exec("DELETE FROM records WHERE bot=?", room.ID)
				return err
			}); err != nil {
				apiError(w, 503, "storage_unavailable")
				return
			}
			room.Members = nil
			g.cancelRevokedLocked(room)
			writeJSON(w, 200, map[string]bool{"ok": true})
			return
		}
		room.Members = slices.DeleteFunc(room.Members, func(m groupPerson) bool { return m.Name == target })
		delete(room.Reads, target)
		if _, err := g.db.Exec("DELETE FROM group_files WHERE room=? AND uploader=? AND message=''", room.ID, target); err != nil {
			groupAccessError(w, err)
			return
		}
	case "add_bot":
		i := slices.IndexFunc(room.Bots, func(b groupBot) bool { return b.ID == bot.ID })
		if i >= 0 {
			if room.Bots[i].Birth != bot.Birth {
				room.Bots[i] = groupBot{ID: bot.ID, Birth: bot.Birth, Assignment: rand.Text()}
			}
		} else {
			if len(room.Bots) >= groupBotLimit {
				apiError(w, 409, "group_bot_limit")
				return
			}
			room.Bots = append(room.Bots, groupBot{ID: bot.ID, Birth: bot.Birth, Assignment: rand.Text()})
		}
	case "remove_bot":
		room.Bots = slices.DeleteFunc(room.Bots, func(b groupBot) bool { return b.ID == target })
		if room.Host == target {
			room.Mode, room.Host, room.Config = "mentions", "", newSyncVersion()
		}
	}
	if err := putRow(g.db, "group_room", room); err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	g.cancelRevokedLocked(room)
	writeJSON(w, 200, map[string]bool{"ok": true})
}
