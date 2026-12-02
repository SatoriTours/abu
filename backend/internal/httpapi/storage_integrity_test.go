package httpapi

import (
	"context"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

func TestCancelledTaskSettlesAgainstOriginalGeneration(t *testing.T) {
	for _, mode := range []string{"purged", "recreated", "unexplained missing", "read error after purge"} {
		t.Run(mode, func(t *testing.T) {
			entered, release := make(chan struct{}), make(chan struct{})
			var once sync.Once
			provider := taskProviderFunc(func(ctx context.Context, msg []model.Message) (string, error) {
				if msg[len(msg)-1].Content != "old" {
					return "new result", nil
				}
				close(entered)
				<-ctx.Done()
				<-release
				return "late old result", nil
			})
			s, e := NewSpace(t.TempDir(), testToken, provider)
			if e != nil {
				t.Fatal(e)
			}
			defer func() {
				once.Do(func() { close(release) })
				ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
				defer cancel()
				if e := s.Shutdown(ctx); e != nil {
					t.Error(e)
				}
			}()
			call := func(method, path, body string, code int) string {
				t.Helper()
				r := rawCall(s.Handler, method, path, testToken, body)
				if r.Code != code {
					t.Fatalf("%s %s: %d %s", method, path, r.Code, r.Body)
				}
				return r.Body.String()
			}
			call("POST", "/api/bots", roleBody("writer"), 201)
			call("POST", "/api/tasks", `{"id":"same","botId":"writer","content":"old"}`, 201)
			taskSignal(t, entered)
			call("POST", "/api/tasks/same/cancel?botId=writer", "", 200)
			if mode == "unexplained missing" {
				if _, e := s.Tasks.Exec("DELETE FROM records WHERE kind='task' AND bot='writer'"); e != nil {
					t.Fatal(e)
				}
			} else {
				call("DELETE", "/api/bots/writer", "", 200)
			}
			call("POST", "/api/tasks", `{"id":"b","content":"other role"}`, 201)
			if mode == "recreated" {
				call("POST", "/api/bots", roleBody("writer"), 201)
				call("POST", "/api/tasks", `{"id":"same","botId":"writer","content":"new"}`, 201)
			}
			if mode == "read error after purge" {
				if _, e := s.Tasks.Exec("ALTER TABLE records RENAME TO unreadable"); e != nil {
					t.Fatal(e)
				}
			}
			once.Do(func() { close(release) })
			if mode == "unexplained missing" || mode == "read error after purge" {
				taskSignal(t, s.Tasks.done)
				if mode == "read error after purge" {
					if _, e := s.Tasks.Exec("ALTER TABLE unreadable RENAME TO records"); e != nil {
						t.Fatal(e)
					}
				}
				if got := call("GET", "/api/tasks/b", "", 200); !strings.Contains(got, `"storageAvailable":false`) || !strings.Contains(got, `"status":"queued"`) {
					t.Fatal("unexpected read fault not frozen", got)
				}
				return
			}
			wait := func(path string) {
				t.Helper()
				for end := time.Now().Add(3 * time.Second); time.Now().Before(end); {
					got := call("GET", path, "", 200)
					if strings.Contains(got, `"storageAvailable":false`) || strings.Contains(got, "late old result") {
						t.Fatal(got)
					}
					if strings.Contains(got, `"result":"new result"`) {
						return
					}
					time.Sleep(time.Millisecond)
				}
				t.Fatal("new task never finished", path)
			}
			wait("/api/tasks/b")
			if mode == "recreated" {
				wait("/api/tasks/same?botId=writer")
			}
		})
	}
}

func TestLostStorePairCannotReimportLegacy(t *testing.T) {
	for _, store := range []string{"messages", "tasks", "generated"} {
		t.Run(store, func(t *testing.T) {
			dir := t.TempDir()
			path := filepath.Join(dir, store+".json")
			legacy := "[]"
			if store == "generated" {
				legacy = "{\"apps\":[],\"jobs\":[]}\n"
			} else if store == "messages" {
				legacy = `[{"id":"old","content":"deleted","createdAt":"now"}]`
			}
			if e := os.WriteFile(path, []byte(legacy), 0600); e != nil {
				t.Fatal(e)
			}
			s, e := NewSpace(dir, testToken, nil)
			if e != nil {
				t.Fatal(e)
			}
			if store == "messages" {
				if w := rawCall(s.Handler, "DELETE", "/api/chat/messages/old", testToken, ""); w.Code != 200 {
					t.Fatal(w.Body)
				}
			}
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			if e = s.Shutdown(ctx); e != nil {
				t.Fatal(e)
			}
			for _, p := range []string{path + ".sqlite", path + ".sqlite.ready"} {
				if e = os.Rename(p, p+".preserved"); e != nil {
					t.Fatal(e)
				}
			}
			s, e = NewSpace(dir, testToken, nil)
			if store == "messages" {
				if e == nil {
					defer s.Shutdown(ctx)
					t.Fatal("chat reimported old history")
				}
			} else {
				if e != nil {
					t.Fatal(e)
				}
				defer s.Shutdown(ctx)
				route := "/api/tasks"
				if store == "generated" {
					route = "/api/app-drafts"
				}
				if w := rawCall(s.Handler, "GET", route, testToken, ""); w.Code != http.StatusServiceUnavailable {
					t.Fatal("store should be unavailable", w.Code, w.Body)
				}
			}
			if _, e = os.Stat(path + ".sqlite"); !os.IsNotExist(e) {
				t.Fatal("missing database was replaced", e)
			}
			if raw, e := os.ReadFile(path); e != nil || string(raw) != legacy {
				t.Fatal("legacy snapshot changed")
			}
		})
	}
}

func TestCreateMemoryAndEmptySessionDeleteSeekIndexes(t *testing.T) {
	h, _ := newChatHandler(t)
	s := h.(*chatHandler).store
	defer s.Close()
	for i, scale := range []struct{ receipts, messages int }{{1024, 20000}, {16384, 100000}} {
		for _, batch := range []struct {
			kind, doc string
			n         int
		}{{"message", `json_object('botId','abu','id','m'||i,'sessionId','default')`, scale.messages}, {"memory", `json_object('botId','abu','id','r'||i,'text','','revision',2,'shared',json('false'))`, scale.receipts}} {
			q := "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<?) INSERT OR IGNORE INTO records(kind,data) SELECT ?," + batch.doc + " FROM n"
			if _, e := s.Exec(q, batch.n, batch.kind); e != nil {
				t.Fatal(e)
			}
		}
		t.Logf("scale %d: %d receipts, %d unrelated messages", i, scale.receipts, scale.messages)
		requireIndex(t, s.rowStore, liveMemoryCountSQL, "live_memories", "abu")
		requireIndex(t, s.rowStore, deleteSessionRowSQL, "(kind=? AND bot=? AND session=? AND id=?)", "abu", "empty")
		for _, kind := range []string{"message", "grant", "run"} {
			requireIndex(t, s.rowStore, deleteSessionChildrenSQL, "scope_page", kind, "abu", "empty")
		}
		extCall(t, h, "POST", "sessions", `{"id":"empty"}`, 201)
		if v := extCall(t, h, "DELETE", "sessions/empty", "", 200); !strings.Contains(v, `"deletedMessages":0`) {
			t.Fatal(v)
		}
		extCall(t, h, "POST", "messages", fmt.Sprintf(`{"id":"cmd%d","content":"记住：live"}`, i), 201)
	}
}
