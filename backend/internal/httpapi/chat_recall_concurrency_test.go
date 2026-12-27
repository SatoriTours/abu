package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	"time"
)

func recallRequest(h http.Handler, ctx context.Context, method, path, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body)).WithContext(ctx)
	r.Header.Set("Authorization", "Bearer "+testToken)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

func seedRecallHistory(t *testing.T, h http.Handler, session string, count int) {
	t.Helper()
	s := h.(*chatHandler).store
	err := transaction(s.DB, func(tx *sql.Tx) error {
		filler := strings.Repeat("容量", 1920)
		matchAt := count / 2
		if count == 14000 {
			matchAt = count * 7 / 8
		}
		for i := range count {
			text := filler
			switch i {
			case matchAt:
				text = "历史决定 OrBiTaLkEy 蓝绿色"
			case count - 1:
				text = "orbitalkey"
			}
			if err := putRow(tx, "message", Message{BotID: "abu", SessionID: session,
				ID: fmt.Sprintf("recall-%d", i), Content: text, CreatedAt: contextTestStamp(i)}); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestChatRecallConcurrentAccountHistory(t *testing.T) {
	h := contextHandler(t, nil)
	t.Cleanup(func() { _ = h.(*chatHandler).store.Close() })
	seedRecallHistory(t, h, "default", 14000)
	if w := chatRequest(h, "POST", "/api/chat/sessions", `{"id":"other"}`); w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	if w := chatRequest(h, "POST", "/api/chat/messages", `{"id":"other-msg","sessionId":"other","content":"无关会话"}`); w.Code != 201 {
		t.Fatal(w.Code, w.Body.String())
	}
	other := "/api/chat/messages?sessionId=other&limit=1"
	begin := time.Now()
	if w := chatRequest(h, "GET", other, ""); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	baseline := time.Since(begin)

	result := make(chan *httptest.ResponseRecorder, 1)
	summaryStart := time.Now()
	go func() { result <- chatRequest(h, "GET", "/api/chat/summary", "") }()
	time.Sleep(20 * time.Millisecond)
	var worst time.Duration
	for range 8 {
		begin := time.Now()
		w := chatRequest(h, "GET", other, "")
		worst = max(worst, time.Since(begin))
		if w.Code != 200 || !strings.Contains(w.Body.String(), "无关会话") {
			t.Fatalf("other history: %d %s", w.Code, w.Body.String())
		}
		time.Sleep(time.Millisecond)
	}
	t.Logf("unrelated history baseline %v, concurrent max %v", baseline, worst)
	if worst >= 180*time.Millisecond {
		t.Errorf("recall blocked the other conversation for %v", worst)
	}
	select {
	case w := <-result:
		t.Logf("full candidate request returned in %v", time.Since(summaryStart))
		var body struct{ Summary string }
		if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil || w.Code != 200 ||
			!strings.Contains(body.Summary, "OrBiTaLkEy 蓝绿色") || len([]rune(body.Summary)) > 1600 {
			t.Fatalf("middle recall or summary budget failed: %d %s", w.Code, w.Body.String())
		}
	case <-time.After(5 * time.Second):
		t.Fatal("summary did not finish")
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	gate := &recallDeadlineGate{
		Context: ctx, entered: make(chan struct{}), release: make(chan struct{}),
	}
	go func() { result <- recallRequest(h, gate, "GET", "/api/chat/summary", "") }()
	select {
	case <-gate.entered:
	case <-time.After(3 * time.Second):
		t.Fatal("summary did not reach the request-scoped scan")
	}
	close(gate.release)
	time.Sleep(20 * time.Millisecond)
	select {
	case <-result:
		t.Fatal("summary did not overlap the cancellation")
	default:
	}
	begin = time.Now()
	cancel()
	select {
	case <-result:
		elapsed := time.Since(begin)
		t.Logf("cancellation during long recall released in %v", elapsed)
		if elapsed >= 180*time.Millisecond {
			t.Fatalf("long recall kept resources after cancellation: %v", elapsed)
		}
	case <-time.After(time.Second):
		t.Fatal("long recall did not honor request cancellation")
	}
}

type recallDeadlineGate struct {
	context.Context
	once             sync.Once
	entered, release chan struct{}
}

func (g *recallDeadlineGate) Deadline() (time.Time, bool) {
	g.once.Do(func() {
		close(g.entered)
		select {
		case <-g.release:
		case <-g.Context.Done():
		}
	})
	return g.Context.Deadline()
}

func TestChatRecallCancelAndRecheck(t *testing.T) {
	for _, mode := range []string{"cancel", "edit", "delete", "logout", "delete-session", "delete-source"} {
		t.Run(mode, func(t *testing.T) {
			p := &sequenceProvider{replies: []string{"只使用当前会话"}}
			h := contextHandler(t, p)
			t.Cleanup(func() { _ = h.(*chatHandler).store.Close() })
			session := "default"
			if mode == "delete-session" {
				session = "work"
				if w := chatRequest(h, "POST", "/api/chat/sessions", `{"id":"work"}`); w.Code != 201 {
					t.Fatal(w.Code, w.Body.String())
				}
			}
			seedRecallHistory(t, h, session, 180)
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			login, revoke := context.WithCancel(context.Background())
			defer revoke()
			gate := &recallDeadlineGate{Context: context.WithValue(ctx, replyLoginKey{}, login),
				entered: make(chan struct{}), release: make(chan struct{})}
			result := make(chan *httptest.ResponseRecorder, 1)
			go func() {
				result <- recallRequest(h, gate, "POST", "/api/chat/replies", fmt.Sprintf(`{"messageId":"recall-179","sessionId":%q}`, session))
			}()
			select {
			case <-gate.entered:
			case <-time.After(3 * time.Second):
				t.Fatal("reply did not enter request-scoped recall")
			}
			cancelAt := time.Now()
			switch mode {
			case "cancel":
				cancel()
			case "logout":
				revoke()
			case "edit":
				if w := chatRequest(h, "PUT", "/api/chat/messages/recall-179", `{"content":"刚刚编辑的不同问题"}`); w.Code != 200 {
					t.Fatal(w.Code, w.Body.String())
				}
			case "delete":
				if w := chatRequest(h, "DELETE", "/api/chat/messages", ""); w.Code != 200 {
					t.Fatal(w.Code, w.Body.String())
				}
			case "delete-session":
				if w := chatRequest(h, "DELETE", "/api/chat/sessions/work", ""); w.Code != 200 {
					t.Fatal(w.Code, w.Body.String())
				}
			case "delete-source":
				if w := chatRequest(h, "DELETE", "/api/chat/messages/recall-90", ""); w.Code != 200 {
					t.Fatal(w.Code, w.Body.String())
				}
			}
			close(gate.release)
			select {
			case w := <-result:
				calls, contexts := p.stats()
				if mode == "delete-source" {
					if w.Code != 200 || calls != 1 || strings.Contains(contextSummarySource(contexts[0]), "蓝绿色") {
						t.Fatalf("deleted source reached model: status %d, calls %d", w.Code, calls)
					}
				} else if calls != 0 {
					t.Fatalf("changed or canceled reply reached model: status %d, calls %d", w.Code, calls)
				}
				if mode == "cancel" {
					elapsed := time.Since(cancelAt)
					t.Logf("canceled recall released in %v", elapsed)
					if elapsed >= 180*time.Millisecond {
						t.Fatalf("canceled recall took %v", elapsed)
					}
				}
			case <-time.After(time.Second):
				t.Fatal("request did not release")
			}
		})
	}
}

func TestChatRecallHouseholdLoginRevocation(t *testing.T) {
	for _, path := range []string{"/api/chat/summary", "/api/chat/replies"} {
		t.Run(path, func(t *testing.T) {
			provider := &sequenceProvider{replies: []string{"不可在撤销后调用"}}
			e := newHouseholdEnv(t, t.TempDir(), provider, "")
			first := registerMember(t, e, "alice", "test password")
			second := decodeAuthSession(t, apiRequest(t, e, "POST", "/api/auth/login", "", loginBody("alice", "test password"), 200)).Token
			apiRequest(t, e, "GET", "/api/chat/messages", first, "", 200)
			e.household.mu.Lock()
			chat := e.household.spaces["alice"].space.chat
			e.household.mu.Unlock()
			seedRecallHistory(t, chat, "default", 180)
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			gate := &recallDeadlineGate{Context: ctx, entered: make(chan struct{}), release: make(chan struct{})}
			result := make(chan *httptest.ResponseRecorder, 1)
			go func() {
				method, body := "GET", ""
				if path == "/api/chat/replies" {
					method, body = "POST", `{"messageId":"recall-179"}`
				}
				r := httptest.NewRequest(method, path, strings.NewReader(body)).WithContext(gate)
				r.Header.Set("Authorization", "Bearer "+first)
				w := httptest.NewRecorder()
				e.server.Config.Handler.ServeHTTP(w, r)
				result <- w
			}()
			select {
			case <-gate.entered:
			case <-time.After(3 * time.Second):
				t.Fatal("household request did not reach recall")
			}
			apiRequest(t, e, "POST", "/api/auth/logout", first, "", 204)
			apiRequest(t, e, "GET", "/api/chat/messages?limit=1", second, "", 200)
			close(gate.release)
			select {
			case w := <-result:
				calls, _ := provider.stats()
				if w.Code != 401 || calls != 0 || strings.Contains(w.Body.String(), "蓝绿色") {
					t.Fatalf("revoked login reached recall or model: %d %s, calls %d", w.Code, w.Body.String(), calls)
				}
			case <-time.After(time.Second):
				t.Fatal("revoked login did not leave recall")
			}
		})
	}
}
