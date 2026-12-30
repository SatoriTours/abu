package httpapi

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func TestGroupHistoryPagingReadAndErasure(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, testToken)
	alice := registerMember(t, env, "alice", "test-password")
	bob := registerMember(t, env, "bob", "test-password")
	var group groupSummary
	unpack := func(raw string, dest any) {
		t.Helper()
		if err := json.Unmarshal([]byte(raw), dest); err != nil {
			t.Fatal(err)
		}
	}
	var secondLogin struct{ Token string }
	unpack(apiRequest(t, env, "POST", "/api/auth/login", "", `{"username":"bob","password":"test-password"}`, 200), &secondLogin)
	bobOther := secondLogin.Token
	unpack(apiRequest(t, env, "POST", "/api/groups", alice, `{"title":"Long group","botId":"abu"}`, 201), &group)
	base := "/api/groups/" + group.ID
	apiRequest(t, env, "DELETE", base+"/bots/abu", alice, "", 200)

	// Historical v1 rows predate read tracking. Seed them in one transaction.
	groups := env.household.groups
	groups.mu.Lock()
	err := transaction(groups.db.DB, func(tx *sql.Tx) error {
		room, err := readOne[groupRoom](tx, "kind='group_room' AND bot=?", group.ID)
		if err != nil {
			return err
		}
		room.Sent = 2100
		for i := range room.Sent {
			if err := putRow(tx, "group_event", groupEvent{Scope: group.ID, ID: fmt.Sprintf("human:alice:old-%d", i),
				Author: "alice", Kind: "human", Text: fmt.Sprint(i), At: groupTime()}); err != nil {
				return err
			}
		}
		return putRow(tx, "group_room", room)
	})
	groups.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	requireIndex(t, groups.db, "SELECT seq,data FROM "+visibleGroupRows+
		" AND bot=? AND seq<? ORDER BY seq DESC LIMIT 51", "group_visible", group.ID, 2100)
	requireIndex(t, groups.db, "SELECT seq,data FROM "+contextGroupRows+
		" AND bot=? AND seq>0 ORDER BY seq DESC LIMIT 11", "group_context", group.ID)
	requireIndex(t, groups.db, "SELECT data FROM records WHERE kind='group_event' AND bot=? AND session='' AND id=?",
		"id=?", group.ID, "human:alice:old-0")
	list := func(token string) (rooms, invites []groupSummary) {
		t.Helper()
		var response struct{ Groups, Invitations []groupSummary }
		unpack(apiRequest(t, env, "GET", "/api/groups", token, "", 200), &response)
		return response.Groups, response.Invitations
	}
	invite := func() string {
		t.Helper()
		apiRequest(t, env, "POST", base+"/invites", alice, `{"username":"bob"}`, 200)
		rooms, invites := list(bobOther)
		if len(rooms) != 0 || len(invites) != 1 || invites[0].Latest != nil || invites[0].Unread != 0 {
			t.Fatal("invite leaked a preview")
		}
		return invites[0].InviteID
	}
	apiRequest(t, env, "POST", base+"/join", bob, fmt.Sprintf(`{"inviteId":%q}`, invite()), 200)

	type page struct {
		Messages    []groupMessage
		Cursor      int64
		Unread      int
		Generation  string
		More, Reset bool
	}
	get := func(query string) page {
		t.Helper()
		var result page
		unpack(apiRequest(t, env, "GET", base+query, bob, "", 200), &result)
		return result
	}
	legacy := get("?after=0")
	latest := get("?page=latest")
	if !latest.More || len(latest.Messages) != 50 || latest.Messages[0].Text != "2050" || legacy.Messages[0].Text != "0" {
		t.Fatalf("wrong oldest or latest page: %+v", latest)
	}
	original := get(fmt.Sprintf("?page=at&at=%d", legacy.Messages[0].Seq))
	if len(original.Messages) != 50 || original.Messages[0].Seq != legacy.Messages[0].Seq || original.Messages[0].Text != "0" {
		t.Fatal("jump to an original outside the latest window missed its sequence")
	}
	ack := func(token string, from page, status int) {
		t.Helper()
		apiRequest(t, env, "POST", base+"/read", token,
			fmt.Sprintf(`{"seq":%d,"generation":%q}`, from.Cursor, from.Generation), status)
	}

	posts := make(chan int, 70)
	for i := range cap(posts) {
		go func() {
			status, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", base+"/messages", alice,
				fmt.Sprintf(`{"id":"concurrent-%d","text":"sent-%d"}`, i, i))
			posts <- status
		}()
	}
	earlier := get(fmt.Sprintf("?page=before&before=%d", latest.Messages[0].Seq))
	if len(earlier.Messages) != 50 || earlier.Messages[49].Text != "2049" || earlier.Cursor >= latest.Messages[0].Seq {
		t.Fatal("older page drifted during concurrent writes")
	}
	for range cap(posts) {
		if status := <-posts; status != 201 {
			t.Fatalf("send beyond 2000 returned %d", status)
		}
	}
	ack(bob, latest, 409)
	if rooms, _ := list(bobOther); len(rooms) != 1 || rooms[0].Unread != 70 || rooms[0].Latest == nil {
		t.Fatalf("unread lost across sessions: %+v", rooms)
	}
	first := get(fmt.Sprintf("?page=after&after=%d", latest.Cursor))
	next := get(fmt.Sprintf("?page=after&after=%d", first.Cursor))
	if first.Unread != 70 || !first.More || next.More || len(first.Messages) != 50 || len(next.Messages) != 20 || first.Cursor >= next.Messages[0].Seq {
		t.Fatal("incremental pages overlapped or missed events")
	}

	groups.mu.Lock()
	err = putRow(groups.db, "group_event", groupEvent{Scope: group.ID, ID: "silent-event", Kind: "decision",
		Author: "abu", State: "silent", Cause: "alice", At: groupTime()})
	groups.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	if delta := get(fmt.Sprintf("?page=after&after=%d", next.Cursor)); len(delta.Messages) != 0 || delta.Cursor != next.Cursor {
		t.Fatal("silent decision advanced visible page")
	}
	if delta := get(fmt.Sprintf("?after=%d", next.Cursor)); len(delta.Messages) != 1 || delta.Messages[0].State != "silent" {
		t.Fatal("legacy client lost its raw cursor")
	}
	ack(bobOther, next, 200)
	if rooms, _ := list(bob); rooms[0].Unread != 0 || rooms[0].Latest.Seq != next.Cursor {
		t.Fatal("read receipt affected visibility or failed to reach the second session")
	}
	const draft = `{"id":"lost-response","text":"Keep this exact draft"}`
	apiRequest(t, env, "POST", base+"/messages", bob, draft, 201)
	if raw := apiRequest(t, env, "GET", base+"/messages/lost-response", bobOther, "", 200); !strings.Contains(raw, "Keep this exact draft") {
		t.Fatal("could not recover saved send")
	}
	apiRequest(t, env, "GET", base+"/messages/lost-response", alice, "", 404)
	apiRequest(t, env, "POST", base+"/messages", bobOther, draft, 200)
	if rooms, _ := list(bob); rooms[0].Unread != 0 {
		t.Fatal("own send increased unread")
	}
	if rooms, _ := list(alice); rooms[0].Unread != 1 {
		t.Fatal("idempotent retry changed unread")
	}

	apiRequest(t, env, "DELETE", base+"/members/bob", alice, "", 200)
	apiRequest(t, env, "GET", base+"/messages/lost-response", bobOther, "", 404)
	apiRequest(t, env, "GET", base+"?page=latest", bobOther, "", 404)
	ack(bobOther, next, 404)
	apiRequest(t, env, "POST", base+"/join", bob, fmt.Sprintf(`{"inviteId":%q}`, invite()), 200)

	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, testToken)
	apiRequest(t, env, "GET", base+"/messages/lost-response", bob, "", 200)
	apiRequest(t, env, "POST", "/api/auth/delete-account", bob,
		`{"currentPassword":"test-password","confirmUsername":"bob"}`, 204)
	var repaired page
	unpack(apiRequest(t, env, "GET", fmt.Sprintf("%s?page=after&after=%d", base, next.Cursor), alice, "", 200), &repaired)
	if !repaired.Reset || repaired.Generation == "" || repaired.Cursor != next.Cursor {
		t.Fatal("erasure did not invalidate other clients' visible history")
	}
	if rooms, _ := list(alice); rooms[0].Unread != 0 || rooms[0].Latest.Seq != next.Cursor {
		t.Fatal("erasure left a stale unread count or preview")
	}
}
