package httpapi

import (
	"abu.local/backend/internal/model"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestLongLivedChat(t *testing.T) {
	h, path := newChatHandler(t)
	content := strings.Repeat("容量", 610) // >32 MiB of user content, without counting indexes.
	write := func(i int, want int) {
		t.Helper()
		w := request(h, "POST", fmt.Sprintf(`{"id":"row-%d","content":%q}`, i, content), testToken)
		if w.Code != want {
			t.Fatalf("row %d: %d %s", i, w.Code, w.Body.String())
		}
	}
	for i := 0; i < 10001; i++ {
		write(i, 201)
	}
	s := h.(*chatHandler).store
	requireIndex(t, s.rowStore, "SELECT data FROM records WHERE kind=? AND bot=? AND session=? AND seq<? ORDER BY seq DESC LIMIT ?", "scope_page", "message", "abu", "default", 10000, 21)
	requireIndex(t, s.rowStore, "SELECT data FROM records WHERE kind='message' AND bot=? AND id=?", "message_id", "abu", "row-1")
	requireIndex(t, s.rowStore, "SELECT data FROM records WHERE kind=? AND state='running'", "active_rows", "message")
	if _, e := s.Exec("CREATE TRIGGER guard_history BEFORE UPDATE ON records WHEN old.kind='message' AND old.id!='row-10001' BEGIN SELECT RAISE(ABORT,'old row rewrite'); END"); e != nil {
		t.Fatal(e)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	var err error
	h, err = NewChatHandler(path, testToken)
	if err != nil {
		t.Fatal(err)
	}
	defer h.(*chatHandler).store.Close()
	write(10001, 201)
	write(0, 200)
	for _, q := range []struct{ query, id string }{{"?limit=1", "row-10001"}, {"?limit=1&before=row-1", "row-0"}} {
		p := decodeHistory(t, chatRequest(h, "GET", "/api/chat/messages"+q.query, ""))
		if len(p.Messages) != 1 || p.Messages[0].ID != q.id {
			t.Fatal(p)
		}
	}
}

// Inspect the committed rows through an independent reader, never the serving cache
// (or free pages of the SQLite file, which can still contain old bytes).
func diskRecords(path string) ([]byte, error) {
	if _, e := os.Stat(path + ".sqlite"); os.IsNotExist(e) {
		return os.ReadFile(path)
	}
	db, e := connectRows(path + ".sqlite")
	if e != nil {
		return nil, e
	}
	defer db.Close()
	rows, e := readRows[json.RawMessage](db, "1 ORDER BY seq")
	if e != nil {
		return nil, e
	}
	return json.Marshal(rows)
}
func queryOnly(t *testing.T, s *rowStore, on bool) {
	t.Helper()
	q := "PRAGMA query_only=OFF"
	if on {
		q = "PRAGMA query_only=ON"
	}
	if _, e := s.Exec(q); e != nil {
		t.Fatal(e)
	}
}

func TestDeletedReceiptsDoNotConsumeLiveMemoryCapacity(t *testing.T) {
	h, path := newChatHandler(t)
	for i := 0; i <= memoryReceiptLimit; i++ {
		id := fmt.Sprintf("m%d", i)
		extCall(t, h, "POST", "memories", fmt.Sprintf(`{"id":%q,"botId":"abu","text":"keep"}`, id), 201)
		extCall(t, h, "DELETE", "memories/"+id, `{"botId":"abu","revision":1}`, 200)
	}
	h.(*chatHandler).store.Close()
	h, e := NewChatHandler(path, testToken)
	if e != nil {
		t.Fatal(e)
	}
	defer h.(*chatHandler).store.Close()
	extCall(t, h, "POST", "memories", `{"id":"m0","botId":"abu","text":"keep"}`, 409)
	extCall(t, h, "DELETE", "memories/m0", `{"botId":"abu","revision":1}`, 200)
	db := h.(*chatHandler).store.rowStore
	requireIndex(t, db, ownMemoryContext, "live_memories", "abu", 8)
	requireIndex(t, db, sharedMemoryContext, "shared_memories", "abu", 8)
	extCall(t, h, "POST", "memories", `{"id":"fresh","botId":"abu","text":"live"}`, 201)
}
func TestMigrationFailureAndGenerationRecovery(t *testing.T) {
	path := filepath.Join(t.TempDir(), "messages.json")
	original := `[{"id":"one","createdAt":"now","content":"original"}]`
	if e := os.WriteFile(path, []byte(original), 0600); e != nil {
		t.Fatal(e)
	}
	injected := errors.New("interrupted import")
	if _, e := openRows(path, "abu-chat-v1", func(tx *sql.Tx) error {
		if err := putRow(tx, "message", Message{ID: "partial", BotID: defaultBotID, SessionID: defaultSessionID}); err != nil {
			return err
		}
		return injected
	}); !errors.Is(e, injected) {
		t.Fatal(e)
	}
	for _, suffix := range []string{".sqlite", ".sqlite.ready"} {
		if _, e := os.Stat(path + suffix); !os.IsNotExist(e) {
			t.Fatalf("partial database published: %v", e)
		}
	}
	h, e := NewChatHandler(path, testToken)
	if e != nil {
		t.Fatal(e)
	}
	if got := decodeHistory(t, chatGet(h, "")); len(got.Messages) != 1 || got.Messages[0].ID != "one" {
		t.Fatal(got)
	}
	if w := deleteRequest(h, "/api/chat/messages/one", testToken); w.Code != 200 {
		t.Fatal(w.Body)
	}
	h.(*chatHandler).store.Close()
	// Crash between publishing the fully checked database and sealing it.
	if e = os.Remove(path + ".sqlite.ready"); e != nil {
		t.Fatal(e)
	}
	h, e = NewChatHandler(path, testToken)
	if e != nil {
		t.Fatal(e)
	}
	if page := decodeHistory(t, chatGet(h, "")); len(page.Messages) != 0 {
		t.Fatal("deleted row came back", page)
	}
	h.(*chatHandler).store.Close()
	if e = os.Remove(path + ".sqlite"); e != nil {
		t.Fatal(e)
	}
	if _, e = NewChatHandler(path, testToken); e == nil {
		t.Fatal("missing database re-imported old rows")
	}
	if e = os.WriteFile(path+".sqlite", []byte("damaged database"), 0600); e != nil {
		t.Fatal(e)
	}
	if _, e = NewChatHandler(path, testToken); e == nil {
		t.Fatal("corrupt database opened")
	}
	raw, e := os.ReadFile(path)
	if e != nil || string(raw) != original {
		t.Fatal("original lost", e)
	}
}

func requireIndex(t *testing.T, db *rowStore, q, index string, args ...any) {
	t.Helper()
	rs, e := db.Query("EXPLAIN QUERY PLAN "+q, args...)
	if e != nil {
		t.Fatal(e)
	}
	defer rs.Close()
	var plan []string
	for rs.Next() {
		var a, b, c int
		var d string
		if e := rs.Scan(&a, &b, &c, &d); e != nil {
			t.Fatal(e)
		}
		plan = append(plan, d)
	}
	detail := strings.Join(plan, "; ")
	if e = rs.Err(); e != nil || !strings.Contains(detail, index) || strings.Contains(detail, "SCAN records") || strings.Contains(detail, "TEMP B-TREE") {
		t.Fatalf("non-indexed plan %s (%v)", detail, e)
	}
	t.Log(detail)
}

func TestMessageStoragePreservesUnrestrictedLegacyIdentifiers(t *testing.T) {
	h, _ := newChatHandler(t)
	defer h.(*chatHandler).store.Close()
	for _, id := range []string{"prefix\x00a", "prefix\x00b", "prefix", "\n", "历史-😀"} {
		b, e := json.Marshal(map[string]string{"id": id, "content": "q"})
		if e != nil {
			t.Fatal(e)
		}
		for _, want := range []int{201, 200} {
			if w := request(h, "POST", string(b), testToken); w.Code != want {
				t.Fatalf("id %q: %d %s", id, w.Code, w.Body)
			}
		}
	}
}

func TestOldV2ExtensionsMigrateTogether(t *testing.T) {
	path := filepath.Join(t.TempDir(), "messages.json")
	session := Session{ID: "work", BotID: "abu", Title: "Work", CreatedAt: "2025", UpdatedAt: "2026"}
	msg := Message{ID: "prior", BotID: "abu", SessionID: "work", Content: "q", CreatedAt: "now", ReplyStatus: "running"}
	hash := sha256.Sum256([]byte("tea"))
	x := chatExtras{Memories: []savedMemory{{BotMemory: BotMemory{ID: "note", BotID: "abu", Text: "tea", Shared: true, Revision: 2}, CreationHash: hex.EncodeToString(hash[:])}, {BotMemory: BotMemory{ID: "gone", BotID: "abu", Revision: 2}}}, Grants: []collabGrant{{"abu", "work", true, 1}}, Runs: []CollaborationRun{{ID: "old", BotID: "abu", SessionID: "work", Task: "one", Status: "running", Steps: []CollaborationStep{}}}}
	raw, e := json.Marshal(chatSnapshot{2, []Session{session}, []Message{msg}, &x})
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(path, raw, 0600); e != nil {
		t.Fatal(e)
	}
	for range 2 {
		h, e := NewChatHandler(path, testToken)
		if e != nil {
			t.Fatal(e)
		}
		if page := decodeHistory(t, chatGet(h, "?sessionId=work")); len(page.Messages) != 1 || page.Messages[0].ReplyStatus != "interrupted" {
			t.Fatal(page)
		}
		if got := extCall(t, h, "GET", "collaboration?sessionId=work", "", 200); !strings.Contains(got, `"enabled":true`) || !strings.Contains(got, `"status":"interrupted"`) {
			t.Fatal(got)
		}
		if got := extCall(t, h, "GET", "memories", "", 200); !strings.Contains(got, `"text":"tea"`) || strings.Contains(got, `"id":"gone"`) {
			t.Fatal(got)
		}
		extCall(t, h, "POST", "memories", `{"id":"gone","botId":"abu","text":"recover"}`, 409)
		h.(*chatHandler).store.Close()
	}
}

func TestEmptyClearDoesNotRestampSession(t *testing.T) {
	h, _ := newChatHandler(t)
	defer h.(*chatHandler).store.Close()
	extCall(t, h, "POST", "sessions", `{"id":"quiet"}`, 201)
	before := extCall(t, h, "GET", "sessions", "", 200)
	extCall(t, h, "DELETE", "messages?sessionId=quiet", "", 200)
	if after := extCall(t, h, "GET", "sessions", "", 200); after != before {
		t.Fatal("empty clear changed activity")
	}
}

func TestInvalidPersistedGrantCannotAuthorizeDispatch(t *testing.T) {
	h, _, _ := collabFixture(t, &sequenceProvider{replies: []string{"invalid"}}, "r1")
	extCall(t, h, "PUT", "collaboration", enableDefault, 200)
	// Logical damage, not a damaged SQLite page: even revision means revoked.
	if _, e := h.store.Exec("UPDATE records SET data=json_set(data,'$.revision',2) WHERE kind='grant'"); e != nil {
		t.Fatal(e)
	}
	extCall(t, h, "POST", "collaboration/runs", runBody("no", "work", 2), 503)
}

func TestActiveQueueRemainsBounded(t *testing.T) {
	p := taskProviderFunc(func(ctx context.Context, _ []model.Message) (string, error) { <-ctx.Done(); return "", ctx.Err() })
	a := openTaskAPI(t, filepath.Join(t.TempDir(), "tasks.json"), p, time.Minute)
	for i := 0; i < taskLimit; i++ {
		taskCall(t, a, "POST", "", fmt.Sprintf(`{"id":"q%d","content":"hold"}`, i), 201)
	}
	taskCall(t, a, "POST", "", `{"id":"new","content":"wait"}`, 409)
	taskCall(t, a, "POST", "/q199/cancel", "", 200)
	taskCall(t, a, "POST", "", `{"id":"new","content":"wait"}`, 201)
}
