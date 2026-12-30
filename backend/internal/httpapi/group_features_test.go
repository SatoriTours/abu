package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

type groupFeatureModel struct {
	id    string
	calls chan groupFeatureCall
}

type groupFeatureCall struct {
	bot, text string
	moderates bool
	prompt    []model.Message
	stop      chan struct{}
}

func (m groupFeatureModel) WorkflowDestinationID() string { return m.id }

func (m groupFeatureModel) Complete(ctx context.Context, prompt []model.Message) (string, error) {
	call := groupFeatureCall{prompt: prompt}
	var turn struct{ Text string }
	_ = json.Unmarshal([]byte(prompt[len(prompt)-1].Content), &turn)
	call.text = turn.Text
	for _, row := range prompt {
		if row.Role != "system" {
			continue
		}
		var identity struct{ BotID string }
		if json.Unmarshal([]byte(row.Content), &identity) == nil && identity.BotID != "" {
			call.bot = identity.BotID
		}
		call.moderates = call.moderates || strings.Contains(row.Content, "群聊主持人")
	}
	if strings.HasPrefix(call.text, "hold") {
		call.stop = make(chan struct{})
	}
	m.calls <- call
	if call.stop != nil {
		select {
		case <-call.stop:
		case <-ctx.Done():
		}
	}
	if call.moderates {
		return `{"bots":["lamp","lamp","ghost","abu"],"text":"主持人回复"}`, nil
	}
	return "fixture reply", nil
}

type groupFeaturePage struct {
	Messages, Patches []groupMessage
	Bots              []struct{ ID, Destination string }
	Generation        string
	Cursor, Changes   int64
}

func groupFeatureJSON[T any](t *testing.T, raw string) T {
	t.Helper()
	var out T
	if err := json.Unmarshal([]byte(raw), &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func groupFeatureRoom(t *testing.T, env *householdEnv, owner, member string) string {
	t.Helper()
	room := groupFeatureJSON[groupSummary](t, apiRequest(t, env, "POST", "/api/groups", owner, `{"title":"Features","botId":"abu"}`, 201))
	path := "/api/groups/" + room.ID
	apiRequest(t, env, "POST", path+"/invites", owner, `{"username":"bob"}`, 200)
	in := groupFeatureJSON[struct{ Invitations []groupSummary }](t, apiRequest(t, env, "GET", "/api/groups", member, "", 200))
	apiRequest(t, env, "POST", path+"/join", member, fmt.Sprintf(`{"inviteId":%q}`, in.Invitations[0].InviteID), 200)
	return path
}

func TestGroupModesMuteAndLiveModeration(t *testing.T) {
	stub := groupFeatureModel{"fixture-version", make(chan groupFeatureCall, 20)}
	env := newHouseholdEnv(t, t.TempDir(), stub, "")
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	bob2 := groupFeatureJSON[struct{ Token string }](t, apiRequest(t, env, "POST", "/api/auth/login", "", `{"username":"bob","password":"test-password"}`, 200)).Token
	path := groupFeatureRoom(t, env, alice, bob)
	apiRequest(t, env, "POST", "/api/bots", alice, `{"id":"lamp","name":"bob","avatar":"leaf","instructions":""}`, 201)
	apiRequest(t, env, "POST", path+"/bots", alice, `{"botId":"lamp"}`, 200)
	action := func(token, body string, status int) { apiRequest(t, env, "POST", path+"/actions", token, body, status) }
	post := func(id, text string) {
		apiRequest(t, env, "POST", path+"/messages", alice, fmt.Sprintf(`{"id":%q,"text":%q}`, id, text), 201)
	}
	list := func() groupSummary {
		return groupFeatureJSON[struct{ Groups []groupSummary }](t, apiRequest(t, env, "GET", "/api/groups", bob2, "", 200)).Groups[0]
	}
	next := func(bot string, host bool) {
		t.Helper()
		select {
		case call := <-stub.calls:
			if call.bot != bot || call.moderates != host {
				t.Fatalf("unexpected BOT dispatch: %s, host=%v", call.bot, call.moderates)
			}
		case <-time.After(4 * time.Second):
			t.Fatalf("missing call for %s", bot)
		}
	}
	action(bob, `{"op":"mode","mode":"paused"}`, 403)
	action(alice, `{"op":"mode","mode":"paused"}`, 200)
	action(bob, `{"op":"mute","muted":true}`, 200)
	post("paused", "@{bob} @[abu] @[lamp]")
	if got := list(); !got.Muted || got.Unread != 1 || got.Notify != 0 || got.Mention != 0 {
		t.Fatalf("muting changed unread or emitted notice: %+v", got)
	}
	action(bob2, `{"op":"mute","muted":false}`, 200)
	action(alice, `{"op":"mode","mode":"mentions"}`, 200)
	post("member", "hello @{bob}")
	if got := list(); got.Muted || got.Unread != 2 || got.Notify == 0 || got.Mention != got.Notify {
		t.Fatalf("special notice did not cross sessions: %+v", got)
	}
	post("target", "hello @[lamp]")
	next("lamp", false)
	action(alice, `{"op":"mode","mode":"host","host":"abu"}`, 200)
	post("plan", "moderate this")
	next("abu", true)
	next("lamp", false)
	action(alice, `{"op":"botLimit","botId":"abu","limit":"mentions"}`, 200)
	post("nohost", "restricted host")
	post("hosttag", "explicit @[abu]")
	next("abu", true)
	next("lamp", false)
	action(alice, `{"op":"botLimit","botId":"lamp","limit":"mentions"}`, 200)
	post("strict", "explicit host @[abu]")
	next("abu", true)
	action(alice, `{"op":"botLimit","botId":"abu","limit":"paused"}`, 200)
	action(alice, `{"op":"mode","mode":"host","host":"abu"}`, 400)
	post("hostpaused", "explicit paused @[abu]")
	post("target2", "direct @[lamp]")
	next("lamp", false)
	select {
	case call := <-stub.calls:
		t.Fatalf("unexpected extra model call for %s: %s", call.bot, call.text)
	default:
	}
}

func TestGroupAttachmentsQuotesAndModelPin(t *testing.T) {
	stub := groupFeatureModel{"target-A", make(chan groupFeatureCall, 24)}
	live := new(model.Live)
	live.Store(stub)
	env := newHouseholdEnv(t, t.TempDir(), live, "")
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	other := registerMember(t, env, "outsider", "test-password")
	path := groupFeatureRoom(t, env, alice, bob)
	dest := groupFeatureRoom(t, env, alice, bob)
	get := func(base, suffix string) groupFeaturePage {
		t.Helper()
		return groupFeatureJSON[groupFeaturePage](t, apiRequest(t, env, "GET", base+suffix, bob, "", 200))
	}
	find := func(rows []groupMessage, text string) groupMessage {
		t.Helper()
		for _, row := range rows {
			if row.Text == text {
				return row
			}
		}
		t.Fatalf("missing %q in %+v", text, rows)
		return groupMessage{}
	}
	action := func(token, body string, status int) { apiRequest(t, env, "POST", path+"/actions", token, body, status) }
	upload := func(id, raw string) groupAttachmentInfo {
		t.Helper()
		return groupFeatureJSON[groupAttachmentInfo](t, apiRequest(t, env, "POST", path+"/attachments/"+id+"?name=notes.txt", alice, raw, 201))
	}
	posts := path + "/messages"
	target := get(path, "?page=latest").Bots[0].Destination
	if target != stub.id {
		t.Fatalf("wrong target advertised: %q", target)
	}
	const secret = "GROUP_MATERIAL_BEGIN"
	const end = "GROUP_MATERIAL_END"
	file := upload("shared", secret+strings.Repeat(" data entry\n", 1050)+end)
	apiRequest(t, env, "GET", path+"/attachments/shared", bob, "", 404)
	apiRequest(t, env, "POST", posts, alice, `{"id":"publish","text":"publish","attachment":"shared"}`, 201)
	apiRequest(t, env, "GET", path+"/attachments/shared", bob, "", 200)
	apiRequest(t, env, "POST", posts, bob, `{"id":"shared-again","text":"pure reference","attachment":"shared"}`, 201)
	apiRequest(t, env, "GET", path+"/attachments/shared", other, "", 404)
	apiRequest(t, env, "GET", dest+"/attachments/shared", bob, "", 404)
	if file.PromptBytes <= 4000 {
		t.Fatal("fixture did not exercise chunking")
	}
	big := upload("big", strings.Repeat("large upload line\n", 3200))
	if big.PromptBytes <= groupPromptLimit {
		t.Fatal("fixture below limit")
	}
	apiRequest(t, env, "POST", posts, alice, `{"id":"limit","text":"read all","attachment":"big","ask":"abu","destination":"target-A"}`, 413)
	apiRequest(t, env, "POST", posts, alice, `{"id":"limit","text":"sent normally","attachment":"big"}`, 201)
	upload("dispose", "unused")
	apiRequest(t, env, "DELETE", path+"/attachments/dispose", bob, "", 200)
	apiRequest(t, env, "GET", path+"/attachments/dispose", alice, "", 200)
	apiRequest(t, env, "DELETE", path+"/attachments/dispose", alice, "", 200)
	apiRequest(t, env, "GET", path+"/attachments/dispose", alice, "", 404)
	upload("expired", "unused")
	g := env.household.groups
	g.mu.Lock()
	_, err := g.db.Exec("UPDATE group_files SET staged_at=0 WHERE id='expired'")
	g.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	apiRequest(t, env, "GET", path+"/attachments/expired", alice, "", 404)
	action(alice, `{"op":"mode","mode":"mentions"}`, 200)
	live.Store(groupFeatureModel{"target-B", stub.calls})
	apiRequest(t, env, "POST", posts, bob, `{"id":"question","text":"hold question","attachment":"shared","ask":"abu","destination":"target-A"}`, 409)
	fresh := get(path, "?page=latest")
	origin := find(fresh.Messages, "publish")
	apiRequest(t, env, "POST", posts, bob, `{"id":"question","text":"hold question","attachment":"shared","ask":"abu","destination":"target-B"}`, 201)
	apiRequest(t, env, "POST", posts, bob, `{"id":"question","text":"hold question","attachment":"shared","ask":"abu","destination":"target-B"}`, 200)
	var call groupFeatureCall
	select {
	case call = <-stub.calls:
	case <-time.After(4 * time.Second):
		t.Fatal("confirmed question did not dispatch")
	}
	var material strings.Builder
	for _, row := range call.prompt {
		if utf8.RuneCountInString(row.Content) > 4000 {
			t.Fatal("material exceeded provider message limit")
		}
		material.WriteString(row.Content)
	}
	if call.text != "hold question" || !strings.Contains(material.String(), secret) || !strings.Contains(material.String(), end) {
		t.Fatal("question did not receive the selected complete material")
	}
	apiRequest(t, env, "POST", posts, alice, `{"id":"question-by-owner","text":"hold owner question","attachment":"shared","ask":"abu","destination":"target-B"}`, 201)
	var ownerCall groupFeatureCall
	select {
	case ownerCall = <-stub.calls:
		if ownerCall.text != "hold owner question" {
			t.Fatalf("unexpected question: %q", ownerCall.text)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("owner's confirmed question did not dispatch")
	}
	quote := fmt.Sprintf(`{"id":"quote","text":"quoted","quote":%d}`, origin.Seq)
	apiRequest(t, env, "POST", posts, bob, quote, 201)
	latest := get(path, "?page=latest")
	find(latest.Messages, "quoted")
	if at := get(path, fmt.Sprintf("?page=at&at=%d", origin.Seq)); at.Messages[0].Seq != origin.Seq {
		t.Fatal("quote did not jump to its original sequence")
	}
	edit := fmt.Sprintf(`{"op":"edit","seq":%d,"revision":0,"text":"updated"}`, origin.Seq)
	action(bob, edit, 403)
	action(alice, edit, 200)
	action(alice, edit, 409)
	apiRequest(t, env, "POST", posts, alice, `{"id":"publish","text":"publish","attachment":"shared"}`, 200)
	state := get(path, fmt.Sprintf("?page=after&after=%d&generation=%s&changes=%d", latest.Cursor, latest.Generation, latest.Changes))
	if delta := find(state.Patches, "updated"); delta.Revision != 1 {
		t.Fatalf("revision not advanced: %+v", delta)
	}
	if delta := find(get(path, "?page=latest").Messages, "quoted"); delta.QuoteText != "updated" {
		t.Fatalf("quote stale: %+v", delta)
	}
	forward := fmt.Sprintf(`{"op":"forward","id":"copied","destination":%q,"messages":[%d],"revisions":[1]}`, strings.TrimPrefix(dest, "/api/groups/"), origin.Seq)
	action(bob, forward, 201)
	action(bob, forward, 200)
	copied := find(get(dest, "?page=latest").Messages, "updated").Attachment
	if copied == nil || copied.ID == "shared" {
		t.Fatal("forward did not create a destination-scoped attachment")
	}
	apiRequest(t, env, "GET", dest+"/attachments/"+copied.ID, alice, "", 200)
	g.mu.Lock()
	_, err = g.db.Exec("INSERT INTO group_files(room,id,uploader,name,mime,raw,parts,prompt_bytes,staged_at) VALUES(?,?,?,?,?,zeroblob(?),'[]',0,?)",
		strings.TrimPrefix(dest, "/api/groups/"), "full", "alice", "full.txt", "text/plain", groupFilesLimit-int64(file.Size)-1, time.Now().Unix())
	g.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	action(bob, strings.Replace(forward, "copied", "over-budget", 1), 409)
	action(alice, fmt.Sprintf(`{"op":"withdraw","seq":%d,"revision":1}`, origin.Seq), 200)
	close(call.stop)
	close(ownerCall.stop)
	matches := groupFeatureJSON[struct{ Matches bool }](t, apiRequest(t, env, "POST", posts+"/publish", alice, `{"text":"publish","attachment":"shared"}`, 200))
	mismatches := groupFeatureJSON[struct{ Matches bool }](t, apiRequest(t, env, "POST", posts+"/publish", alice, `{"text":"different","attachment":"shared"}`, 200))
	if !matches.Matches || mismatches.Matches {
		t.Fatal("withdrawal lost exact receipt information")
	}
	apiRequest(t, env, "GET", path+"/attachments/shared", bob, "", 404)
	apiRequest(t, env, "GET", dest+"/attachments/"+copied.ID, alice, "", 200)
	state = get(path, fmt.Sprintf("?page=after&after=%d&generation=%s&changes=%d", latest.Cursor, latest.Generation, state.Changes))
	for _, text := range []string{"hold question", "hold owner question", "pure reference"} {
		if patch := find(state.Patches, text); patch.Attachment == nil || !patch.Attachment.Unavailable {
			t.Fatalf("%q still advertised withdrawn source as available", text)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		g.mu.Lock()
		active := len(g.running)
		g.mu.Unlock()
		if active == 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("withdrawn request did not finish cancellation")
		}
		time.Sleep(10 * time.Millisecond)
	}
	page := get(path, "?page=latest")
	for _, row := range page.Messages {
		if row.Kind == "bot" || row.Kind == "decision" {
			t.Fatalf("withdrawn request wrote a late result: %+v", row)
		}
	}
	found := find(page.Messages, "quoted")
	if found.QuoteText != "原消息已失效" {
		t.Fatal("withdrawn quote rendered as live")
	}
	apiRequest(t, env, "DELETE", path+"/members/bob", alice, "", 200)
	apiRequest(t, env, "GET", path+"/attachments/big", bob, "", 404)
	select {
	case extra := <-stub.calls:
		t.Fatalf("operation dispatched an extra model for %q", extra.text)
	default:
	}
}

func TestGroupQuestionRevalidatesAQueuedTarget(t *testing.T) {
	first := groupFeatureModel{"queue-old", make(chan groupFeatureCall, groupModelConcurrency+2)}
	next := groupFeatureModel{"queue-new", make(chan groupFeatureCall, 2)}
	live := new(model.Live)
	live.Store(first)
	env := newHouseholdEnv(t, t.TempDir(), live, "")
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	path := groupFeatureRoom(t, env, alice, bob)
	wait := time.After(5 * time.Second)
	var holding []chan struct{}
	for i := range groupModelConcurrency {
		apiRequest(t, env, "POST", path+"/messages", alice, fmt.Sprintf(`{"id":"hold%d","text":"hold %d"}`, i, i), 201)
		select {
		case started := <-first.calls:
			holding = append(holding, started.stop)
		case <-wait:
			t.Fatal("did not occupy the model slots")
		}
	}
	apiRequest(t, env, "POST", path+"/attachments/queued?name=queue.txt", alice, "queued material", 201)
	body := `{"id":"query","text":"queued question","attachment":"queued","ask":"abu","destination":"queue-old"}`
	apiRequest(t, env, "POST", path+"/messages", alice, body, 201)
	live.Store(next)
	for _, slot := range holding {
		close(slot)
	}
	for {
		page := groupFeatureJSON[groupFeaturePage](t, apiRequest(t, env, "GET", path+"?page=latest", alice, "", 200))
		found := false
		for _, row := range page.Messages {
			if row.State == "material_model_changed" {
				found = true
			}
		}
		if found {
			break
		}
		select {
		case call := <-first.calls:
			t.Fatalf("old target dispatched %q", call.text)
		case call := <-next.calls:
			t.Fatalf("changed target dispatched %q", call.text)
		case <-wait:
			t.Fatal("stale model decision was not visible")
		case <-time.After(15 * time.Millisecond):
		}
	}
	apiRequest(t, env, "POST", path+"/messages", alice, body, 200)
	receipt := groupFeatureJSON[struct{ Matches bool }](t, apiRequest(t, env, "POST", path+"/messages/query", alice, body, 200))
	if !receipt.Matches {
		t.Fatal("original material request did not match")
	}
}
