package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const syncURL = "/api/chat/sync?botId=abu"

type syncProbe struct {
	Cursor, Directory string
	Sessions          []struct {
		SessionID, Version string
		Unread             bool
	}
}

func probeSync(t *testing.T, raw string) syncProbe {
	t.Helper()
	var p syncProbe
	if json.Unmarshal([]byte(raw), &p) != nil || p.Cursor == "" || len(p.Sessions) == 0 || p.Sessions[0].SessionID != "default" || p.Sessions[0].Version == "" || strings.Contains(raw, "private text") {
		t.Fatalf("snapshot: %s", raw)
	}
	return p
}

func waitSync(t *testing.T, env *householdEnv, token, cursor string, status int, change func()) string {
	t.Helper()
	result := make(chan string, 1)
	go func() {
		code, raw, err := householdCall(env.server.Client(), env.server.URL, "GET", syncURL+"&cursor="+cursor, token, "")
		if err != nil || code != status {
			result <- fmt.Sprintf("bad sync %d %v %s", code, err, raw)
			return
		}
		result <- raw
	}()
	select {
	case raw := <-result:
		t.Fatalf("idle request returned early: %s", raw)
	case <-time.After(75 * time.Millisecond):
	}
	change()
	select {
	case raw := <-result:
		if strings.HasPrefix(raw, "bad sync") {
			t.Fatal(raw)
		}
		return raw
	case <-time.After(2 * time.Second):
		t.Fatal("sync was not woken")
	}
	return ""
}

func TestChatSyncTwoLogins(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, householdProvider{}, "")
	phone := registerMember(t, env, "alice", "correct horse")
	pc := decodeAuthSession(t, apiRequest(t, env, "POST", "/api/auth/login", "", loginBody("alice", "correct horse"), 200)).Token
	bob := registerMember(t, env, "bob", "correct horse")
	read := func(token, url string) syncProbe { return probeSync(t, apiRequest(t, env, "GET", url, token, "", 200)) }
	apiRequest(t, env, "GET", syncURL, "", "", 401)
	apiRequest(t, env, "GET", syncURL+"&botId=abu", pc, "", 400)
	apiRequest(t, env, "POST", "/api/bots", phone, `{"id":"leaf","name":"叶子","instructions":"leaf system","avatar":"leaf"}`, 201)
	base := read(pc, syncURL)
	if base.Sessions[0].Unread {
		t.Fatal("legacy baseline unread")
	}
	first := probeSync(t, waitSync(t, env, pc, base.Cursor, 200, func() {
		apiRequest(t, env, "POST", "/api/chat/messages", phone, `{"id":"one","content":"private text"}`, 201)
	}))
	if first.Directory == base.Directory || first.Cursor == base.Cursor || !first.Sessions[0].Unread || read(bob, syncURL).Sessions[0].Unread || read(pc, "/api/chat/sync?botId=leaf").Sessions[0].Unread {
		t.Fatal("scope or unread")
	}
	ack := func(p syncProbe, status int) {
		apiRequest(t, env, "POST", "/api/chat/read", pc, fmt.Sprintf(`{"botId":"abu","sessionId":"default","version":%q}`, p.Sessions[0].Version), status)
	}
	apiRequest(t, env, "GET", "/api/chat/messages", pc, "", 200)
	apiRequest(t, env, "POST", "/api/chat/replies/stream", phone, `{"messageId":"one"}`, 200)
	ack(first, 409)
	replied := read(pc, syncURL)
	if !replied.Sessions[0].Unread || replied.Sessions[0].Version == first.Sessions[0].Version {
		t.Fatal("in-place reply or stale ack")
	}
	seen := probeSync(t, waitSync(t, env, phone, replied.Cursor, 200, func() { ack(replied, 200) }))
	if seen.Sessions[0].Unread || seen.Sessions[0].Version != replied.Sessions[0].Version {
		t.Fatal("ack did not propagate")
	}
	apiRequest(t, env, "PUT", "/api/chat/messages/one", phone, `{"content":"edited"}`, 200)
	edited := read(pc, syncURL)
	if !edited.Sessions[0].Unread || edited.Sessions[0].Version == seen.Sessions[0].Version {
		t.Fatal("edit")
	}
	env.cleanup()
	env = newHouseholdEnv(t, dir, householdProvider{}, "")
	restarted := read(pc, syncURL+"&cursor="+edited.Cursor)
	if restarted.Cursor == edited.Cursor || !restarted.Sessions[0].Unread {
		t.Fatal("restart")
	}
	apiRequest(t, env, "DELETE", "/api/chat/messages/one", phone, "", 200)
	deleted := read(pc, syncURL)
	if deleted.Sessions[0].Version == restarted.Sessions[0].Version || deleted.Sessions[0].Unread {
		t.Fatal("delete")
	}
	apiRequest(t, env, "POST", "/api/chat/messages", phone, `{"id":"two","content":"another"}`, 201)
	apiRequest(t, env, "DELETE", "/api/chat/messages", phone, "", 200)
	cleared := read(pc, syncURL)
	if cleared.Sessions[0].Version == deleted.Sessions[0].Version || cleared.Sessions[0].Unread {
		t.Fatal("clear")
	}
	created := probeSync(t, waitSync(t, env, pc, cleared.Cursor, 200, func() { apiRequest(t, env, "POST", "/api/chat/sessions", phone, `{"id":"work"}`, 201) }))
	apiRequest(t, env, "PUT", "/api/chat/sessions/work", phone, `{"title":"private text"}`, 200)
	renamed := read(pc, syncURL)
	if renamed.Cursor == created.Cursor || len(renamed.Sessions) != 2 || renamed.Sessions[1].Unread {
		t.Fatal("rename")
	}
	apiRequest(t, env, "DELETE", "/api/chat/sessions/work", phone, "", 200)
	end := read(pc, syncURL)
	if len(end.Sessions) != 1 {
		t.Fatal("session delete")
	}
	waitSync(t, env, pc, end.Cursor, 401, func() { apiRequest(t, env, "POST", "/api/auth/logout", pc, "", 204) })
}

func TestChatSyncCancelAndRevoke(t *testing.T) {
	provider := &gatedStreamProvider{started: make(chan struct{}), release: make(chan struct{})}
	env := newHouseholdEnv(t, t.TempDir(), provider, "")
	defer close(provider.release)
	phone := registerMember(t, env, "alice", "correct horse")
	pc := decodeAuthSession(t, apiRequest(t, env, "POST", "/api/auth/login", "", loginBody("alice", "correct horse"), 200)).Token
	apiRequest(t, env, "POST", "/api/chat/messages", phone, `{"id":"one","content":"text"}`, 201)
	finished := make(chan int, 1)
	go func() {
		status, _, _ := householdCall(env.server.Client(), env.server.URL, "POST", "/api/chat/replies/stream", phone, `{"messageId":"one","runId":"round"}`)
		finished <- status
	}()
	select {
	case <-provider.started:
	case <-time.After(2 * time.Second):
		t.Fatal("no partial")
	}
	running := probeSync(t, apiRequest(t, env, "GET", syncURL, pc, "", 200))
	apiRequest(t, env, "POST", "/api/chat/read", pc, fmt.Sprintf(`{"botId":"abu","sessionId":"default","version":%q}`, running.Sessions[0].Version), 200)
	partial := probeSync(t, apiRequest(t, env, "GET", syncURL, pc, "", 200))
	end := probeSync(t, waitSync(t, env, pc, partial.Cursor, 200, func() {
		apiRequest(t, env, "POST", "/api/chat/replies/cancel", phone, `{"messageId":"one","runId":"round"}`, 200)
	}))
	if <-finished != 200 || !end.Sessions[0].Unread || end.Sessions[0].Version == partial.Sessions[0].Version || !strings.Contains(apiRequest(t, env, "GET", "/api/chat/messages", pc, "", 200), `"replyStatus":"interrupted"`) {
		t.Fatal("cancel did not publish the terminal reply")
	}
	list, err := env.store.Sessions(phone)
	if err != nil || len(list) != 2 {
		t.Fatal("sessions")
	}
	for _, session := range list {
		if !session.Current {
			waitSync(t, env, pc, end.Cursor, 401, func() { apiRequest(t, env, "DELETE", "/api/auth/sessions/"+session.ID, phone, "", 204) })
		}
	}
	apiRequest(t, env, "GET", syncURL, pc, "", 401)
}

func TestChatSyncRollbackShutdownAndUpgrade(t *testing.T) {
	h, err := NewChatHandler(filepath.Join(t.TempDir(), "messages.json"), testToken)
	if err != nil {
		t.Fatal(err)
	}
	handler := h.(*chatHandler)
	defer handler.shutdown(context.Background())
	seedChatMessage(t, h, Message{ID: "legacy", BotID: "abu", SessionID: "default", Content: "old", CreatedAt: nowStamp()})
	get := func(ctx context.Context, suffix string) *httptest.ResponseRecorder {
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, syncURL+suffix, nil)
		req.Header.Set("Authorization", "Bearer "+testToken)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		return w
	}
	base := probeSync(t, get(t.Context(), "").Body.String())
	if base.Sessions[0].Unread {
		t.Fatal("upgrade must not mark old history")
	}
	if _, err := handler.store.Exec("CREATE TRIGGER fail_sync BEFORE INSERT ON records WHEN NEW.kind='chat_sync' BEGIN SELECT RAISE(ABORT,'fault'); END"); err != nil {
		t.Fatal(err)
	}
	if request(h, "POST", `{"id":"new","content":"test"}`, testToken).Code != 500 || probeSync(t, get(t.Context(), "").Body.String()).Cursor != base.Cursor || strings.Contains(request(h, "GET", "", testToken).Body.String(), `"id":"new"`) {
		t.Fatal("failed revision or message escaped rollback")
	}
	if _, err := handler.store.Exec("DROP TRIGGER fail_sync"); err != nil {
		t.Fatal(err)
	}
	if request(h, "POST", `{"id":"new","content":"test"}`, testToken).Code != 201 || deleteRequest(h, "/api/chat/messages/new", testToken).Code != 200 {
		t.Fatal("insert/delete")
	}
	after := probeSync(t, get(t.Context(), "").Body.String())
	if after.Sessions[0].Unread {
		t.Fatal("deleted only unseen turn; read history must stay read")
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if get(ctx, "&cursor="+after.Cursor).Body.Len() != 0 {
		t.Fatal("returned after cancellation")
	}
	done := make(chan int, 1)
	go func() { done <- get(t.Context(), "&cursor="+after.Cursor).Code }()
	handler.cancelWorkers()
	select {
	case status := <-done:
		if status != 503 {
			t.Fatalf("shutdown: %d", status)
		}
	case <-time.After(time.Second):
		t.Fatal("still waiting after shutdown")
	}
}

func TestChatSyncInterruptedAtRestart(t *testing.T) {
	file := filepath.Join(t.TempDir(), "messages.json")
	open := func() *chatHandler {
		h, err := NewChatHandler(file, testToken)
		if err != nil {
			t.Fatal(err)
		}
		return h.(*chatHandler)
	}
	h := open()
	seedChatMessage(t, h, Message{ID: "run", BotID: "abu", SessionID: "default", Content: "unfinished", ReplyStatus: "running", CreatedAt: nowStamp()})
	if err := h.shutdown(t.Context()); err != nil {
		t.Fatal(err)
	}
	h = open()
	defer h.shutdown(context.Background())
	req := httptest.NewRequest("GET", syncURL, nil)
	req.Header.Set("Authorization", "Bearer "+testToken)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, req)
	snapshot := probeSync(t, w.Body.String())
	if !snapshot.Sessions[0].Unread || !strings.Contains(request(h, "GET", "", testToken).Body.String(), `"replyStatus":"interrupted"`) {
		t.Fatal("restart lost interruption")
	}
}

func TestChatSyncIdleBound(t *testing.T) {
	if testing.Short() {
		t.Skip("exercises real idle timeout")
	}
	h, _ := newChatHandler(t)
	get := func(url string) syncProbe {
		ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
		defer cancel()
		req := httptest.NewRequestWithContext(ctx, "GET", url, nil)
		req.Header.Set("Authorization", "Bearer "+testToken)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		return probeSync(t, w.Body.String())
	}
	base := get(syncURL)
	start := time.Now()
	end := get(syncURL + "&cursor=" + base.Cursor)
	if elapsed := time.Since(start); elapsed < 9*time.Second || elapsed > 12*time.Second || end.Cursor != base.Cursor {
		t.Fatalf("idle poll: %v", elapsed)
	}
}
