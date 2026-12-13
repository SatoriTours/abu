package httpapi

import (
	"context"
	"fmt"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

type monitorModel struct{ calls atomic.Int32 }

func (m *monitorModel) Complete(_ context.Context, in []model.Message) (string, error) {
	m.calls.Add(1)
	return "价格变化：" + in[len(in)-2].Content + in[len(in)-1].Content, nil
}

const authErrorBody = "401 Unauthorized - Authentication is required to access this resource."

func TestMonitorBaselineRestartQuietFailureAndChange(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	provider := new(monitorModel)
	base := time.Date(2027, 1, 1, 8, 0, 0, 0, time.UTC)
	var clock atomic.Int64
	rt := &planRuntime{now: func() time.Time { return time.Unix(clock.Load(), 0) }, active: func() bool { return true }}
	checks := []struct {
		body, status string
		calls        int32
		events       int
	}{
		{"旧价 12", "baseline", 0, 1},
		{"旧价   12", "unchanged", 0, 1},
		{"verify you are human", "verification", 0, 2},
		{"Public price 15", "changed", 1, 3},
		{authErrorBody, "verification", 1, 4},
		{"Public price 15", "unchanged", 1, 4},
		{"502 Bad Gateway", "failed", 1, 5},
		{"503 Service Unavailable", "failed", 1, 6},
		{"504 Gateway Timeout", "failed", 1, 7},
		{"禁止读取", "failed", 1, 8},
	}
	for day, check := range checks {
		func() {
			start := base.AddDate(0, 0, day)
			clock.Store(start.Unix())
			sp, e := newSpaceWithBrowser(dir, "", provider, rt, fakeBrowserConfig(), false)
			if e != nil {
				t.Fatal(e)
			}
			defer sp.Shutdown(context.Background())
			sp.Browser.setRuntimeFactoryForTest(func(a, b, c, d, e, f, g, h string) (browserRuntime, error) {
				return &fakeBrowserRuntime{text: check.body, title: "QA 公告"}, nil
			})
			sp.Browser.setRunnerForTest(&fakeBrowserRunner{})
			call := func(method, path, body string, code int) string {
				r := httptest.NewRequest(method, path, strings.NewReader(body))
				w := httptest.NewRecorder()
				sp.Handler.ServeHTTP(w, r)
				if w.Code != code {
					t.Fatalf("day %d %d %s", day, w.Code, w.Body)
				}
				return w.Body.String()
			}
			const path = "/api/task-plans"
			if day == 0 {
				const input = `{"id":"news","botId":"abu","sessionId":"default","content":"只分析价格","kind":"web_monitor","frequency":"daily","localTime":"08:30","timeZone":"UTC","targetUrl":"https://app.example.org/news","confirmed":true}`
				call("POST", path, strings.Replace(input, "true", "false", 1), 400)
				call("POST", path, strings.Replace(input, "app.example.org", "localhost", 1), 400)
				call("POST", path, input, 201)
				call("POST", path, input, 200)
			}
			if day == len(checks)-1 {
				call("PUT", path+"/news?botId=abu&sessionId=default", `{"paused":false}`, 200)
				browserGrant(t, sp.Browser, browserBotIdentityID("abu"), "abu", false)
			}
			clock.Store(start.Add(time.Hour).Unix())
			s := sp.Tasks
			s.notifyPlans()
			want := check.status
			browserWait(t, fmt.Sprintf("day %d %s", day, want), func() bool {
				raw := call("GET", path+"?botId=abu&sessionId=default", "", 200)
				return strings.Contains(raw, `"lastStatus":"`+want+`"`) && strings.Contains(raw, `"lastAt":"`+start.Format("2006-01-02")+"T08:30")
			})
			s.notifyPlans()
			deliveries := 1 + int(check.calls)
			browserWait(t, "chat delivery", func() bool {
				raw := call("GET", "/api/chat/messages?botId=abu&sessionId=default", "", 200)
				return strings.Count(raw, "taskDeliveryId") == deliveries && (check.calls == 0 || strings.Contains(raw, "旧价 12") && strings.Contains(raw, "Public price 15"))
			})
			if check.calls > 0 {
				state, err := readMonitor(s, "abu", "default", "news")
				if err != nil || state.Baseline != "QA 公告\nPublic price 15" {
					t.Fatalf("successful baseline replaced: %+v err=%v", state, err)
				}
			}
			var n int
			if e := s.QueryRow("SELECT count(*) FROM records WHERE kind='event'").Scan(&n); e != nil || n != check.events || provider.calls.Load() != check.calls {
				t.Fatal(n, e, provider.calls.Load())
			}
			if day >= len(checks)-2 && !strings.Contains(call("GET", path+"?botId=abu&sessionId=default", "", 200), `"status":"paused"`) {
				t.Fatal("should pause after failed reads or revocation")
			}
			if day == len(checks)-1 {
				call("PUT", path+"/news?botId=abu&sessionId=default", `{"paused":true}`, 200)
				call("DELETE", path+"/news?botId=abu&sessionId=default", "", 204)
			}
		}()
	}
}

func TestMonitorRestartInterruptedOccurrenceIsNotReissued(t *testing.T) {
	dir := t.TempDir()
	now := time.Date(2027, 1, 1, 9, 0, 0, 0, time.UTC)
	rt := &planRuntime{now: func() time.Time { return now }, active: func() bool { return true }}
	provider := new(monitorModel)
	sp, e := newSpace(dir, "", provider, rt)
	if e != nil {
		t.Fatal(e)
	}
	p := taskPlan{planInput: planInput{ID: "watch", BotID: "abu", SessionID: "default", TargetURL: "https://example.com/news", Kind: "web_monitor", Confirmed: true, Content: "price", Frequency: "daily", LocalTime: "08:00", TimeZone: "UTC"}, Status: "active", LastAt: "2027-01-01T08:00:00Z", NextAt: "2027-01-02T08:00:00Z", LastTaskID: "run", LastStatus: "queued"}
	row := storedTask{PlanID: p.ID, MonitorBirth: "default", task: task{WebMonitor: true, ID: "run", BotID: "abu", SessionID: "default", Content: p.Content, Status: "running"}}
	if e = putRow(sp.Tasks, "plan", p); e != nil {
		t.Fatal(e)
	}
	if e = putRow(sp.Tasks, "task", row); e != nil {
		t.Fatal(e)
	}
	if e = sp.Shutdown(context.Background()); e != nil {
		t.Fatal(e)
	}
	sp, e = newSpace(dir, "", provider, rt)
	if e != nil {
		t.Fatal(e)
	}
	defer sp.Shutdown(context.Background())
	got, e := readOne[taskPlan](sp.Tasks, "kind='plan' AND id='watch'")
	if e != nil || got.LastStatus != "interrupted" || got.LastTaskID != "" || provider.calls.Load() != 0 {
		t.Fatal(got, e)
	}
}
