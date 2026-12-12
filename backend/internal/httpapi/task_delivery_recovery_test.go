package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

type flakySink struct {
	real  taskResultSink
	fail  atomic.Bool
	calls atomic.Int32
}

func (s *flakySink) DeliverTaskResult(botID, sessionID, taskID, content string) error {
	s.calls.Add(1)
	if s.fail.Load() {
		return errSinkUnavailable
	}
	if s.real != nil {
		return s.real.DeliverTaskResult(botID, sessionID, taskID, content)
	}
	return nil
}

var errSinkUnavailable = &sinkError{}

type sinkError struct{}

func (*sinkError) Error() string { return "chat store unavailable" }

func jsonOf(v any) string {
	raw, _ := json.Marshal(v)
	return string(raw)
}

func spaceRequest(h http.Handler, method, path, token, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

type taskListBody struct {
	Tasks []struct {
		ID            string `json:"id"`
		Status        string `json:"status"`
		SessionID     string `json:"sessionId"`
		DeliveryState string `json:"deliveryState"`
	} `json:"tasks"`
}

type historyBody struct {
	Messages []struct {
		TaskDeliveryID string `json:"taskDeliveryId"`
	} `json:"messages"`
}

func readTaskList(t *testing.T, h http.Handler) taskListBody {
	t.Helper()
	w := spaceRequest(h, "GET", "/api/tasks?botId=abu&sessionId=default", testToken, "")
	if w.Code != 200 {
		t.Fatalf("tasks=%d %s", w.Code, w.Body.String())
	}
	var body taskListBody
	if json.Unmarshal(w.Body.Bytes(), &body) != nil {
		t.Fatal(w.Body.String())
	}
	return body
}

func deliveredCount(t *testing.T, h http.Handler) int {
	t.Helper()
	w := spaceRequest(h, "GET", "/api/chat/messages?botId=abu&sessionId=default", testToken, "")
	var body historyBody
	if json.Unmarshal(w.Body.Bytes(), &body) != nil {
		t.Fatal(w.Body.String())
	}
	count := 0
	for _, m := range body.Messages {
		if m.TaskDeliveryID != "" {
			count++
		}
	}
	return count
}

func TestDeliveryFailureIsDurableAndRecoversOnce(t *testing.T) {
	dir := t.TempDir()
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { return "结果", nil })
	space, err := newSpace(dir, testToken, provider, nil)
	if err != nil {
		t.Fatal(err)
	}
	sink := &flakySink{real: space.Tasks.resultSinkSnapshot()}
	sink.fail.Store(true)
	space.Tasks.SetResultSink(sink)

	body := jsonOf(map[string]string{"id": "job", "content": "整理", "sessionId": "default"})
	if w := spaceRequest(space.Handler, "POST", "/api/tasks", testToken, body); w.Code != 201 {
		t.Fatalf("create=%d %s", w.Code, w.Body.String())
	}
	deadline := time.Now().Add(4 * time.Second)
	recorded := false
	for time.Now().Before(deadline) {
		list := readTaskList(t, space.Handler)
		if len(list.Tasks) == 1 && list.Tasks[0].Status == "completed" && list.Tasks[0].DeliveryState == "failed" {
			recorded = true
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if !recorded {
		list := readTaskList(t, space.Handler)
		t.Fatalf("delivery failure not recorded (sink calls=%d): %+v", sink.calls.Load(), list)
	}
	if got := deliveredCount(t, space.Handler); got != 0 {
		t.Fatalf("failed sink still delivered %d", got)
	}

	sink.fail.Store(false)
	// The worker may sweep before this call; the durable outcome is what matters.
	space.Tasks.deliverPending()
	if got := deliveredCount(t, space.Handler); got != 1 {
		t.Fatalf("recovered delivered=%d", got)
	}
	list := readTaskList(t, space.Handler)
	if len(list.Tasks) != 1 || list.Tasks[0].DeliveryState != "delivered" {
		t.Fatalf("delivery state=%+v", list)
	}
	if space.Tasks.deliverPending() {
		t.Fatal("second recovery delivered again")
	}
	if got := deliveredCount(t, space.Handler); got != 1 {
		t.Fatalf("duplicate delivered=%d", got)
	}

	// Reopening the same space must neither lose nor duplicate the handoff.
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	if err := space.Shutdown(ctx); err != nil {
		cancel()
		t.Fatal(err)
	}
	cancel()
	reopened, err := newSpace(dir, testToken, provider, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = reopened.Shutdown(ctx)
	}()
	reopened.Tasks.SetResultSink(&flakySink{real: reopened.Tasks.resultSinkSnapshot()})
	time.Sleep(150 * time.Millisecond)
	if got := deliveredCount(t, reopened.Handler); got != 1 {
		t.Fatalf("restart delivered=%d", got)
	}
}

type selectiveSink struct {
	real      taskResultSink
	permanent map[string]bool
	fail      atomic.Bool
	calls     atomic.Int32
}

func (s *selectiveSink) DeliverTaskResult(botID, sessionID, taskID, content string) error {
	s.calls.Add(1)
	if s.fail.Load() {
		return errSinkUnavailable
	}
	if s.permanent[taskID] {
		return permanentDelivery("fixture")
	}
	return s.real.DeliverTaskResult(botID, sessionID, taskID, content)
}

func createTask(t *testing.T, h http.Handler, id string) {
	t.Helper()
	body := jsonOf(map[string]string{"id": id, "content": "任务" + id, "sessionId": "default"})
	if w := spaceRequest(h, "POST", "/api/tasks", testToken, body); w.Code != 201 {
		t.Fatalf("create %s=%d %s", id, w.Code, w.Body.String())
	}
}

func waitAllDeliverySettled(t *testing.T, h http.Handler, count int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		list := readTaskList(t, h)
		if len(list.Tasks) == count {
			settled := true
			for _, task := range list.Tasks {
				if task.Status != "completed" || task.DeliveryState == "" {
					settled = false
				}
			}
			if settled {
				return
			}
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatalf("deliveries did not settle: %+v", readTaskList(t, h))
}

func TestRecoverySkipsPermanentHeadAndDeliversHealthy(t *testing.T) {
	dir := t.TempDir()
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { return "结果", nil })
	space, err := newSpace(dir, testToken, provider, nil)
	if err != nil {
		t.Fatal(err)
	}
	sink := &selectiveSink{real: space.Tasks.resultSinkSnapshot(), permanent: map[string]bool{"first": true}}
	sink.fail.Store(true)
	space.Tasks.SetResultSink(sink)
	createTask(t, space.Handler, "first")
	createTask(t, space.Handler, "second")
	waitAllDeliverySettled(t, space.Handler, 2)

	sink.fail.Store(false)
	// The worker may observe the cleared failure flag first. Either sweep is valid; the
	// assertion below checks the durable outcome, not which caller performed it.
	space.Tasks.deliverPending()
	list := readTaskList(t, space.Handler)
	states := map[string]string{}
	for _, task := range list.Tasks {
		states[task.ID] = task.DeliveryState
	}
	if states["first"] != "undeliverable" || states["second"] != "delivered" {
		t.Fatalf("states=%v", states)
	}
	if deliveredCount(t, space.Handler) != 1 {
		t.Fatal("healthy second result missing")
	}
	// Terminal rows are not retried on the next sweep.
	if space.Tasks.deliverPending() {
		t.Fatal("terminal delivery retried")
	}
}

func TestRecoveryAdvancesPastMoreFailuresThanBatchLimit(t *testing.T) {
	dir := t.TempDir()
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { return "结果", nil })
	space, err := newSpace(dir, testToken, provider, nil)
	if err != nil {
		t.Fatal(err)
	}
	space.Tasks.setDeliveryScanLimitForTest(2)
	sink := &selectiveSink{real: space.Tasks.resultSinkSnapshot(), permanent: map[string]bool{
		"one": true, "two": true, "three": true, "four": true,
	}}
	sink.fail.Store(true)
	space.Tasks.SetResultSink(sink)
	ids := []string{"one", "two", "three", "four", "five"}
	for _, id := range ids {
		createTask(t, space.Handler, id)
	}
	waitAllDeliverySettled(t, space.Handler, len(ids))

	sink.fail.Store(false)
	for i := 0; i < 10; i++ {
		space.Tasks.deliverPending()
		if deliveredCount(t, space.Handler) == 1 {
			break
		}
	}
	if deliveredCount(t, space.Handler) != 1 {
		list := readTaskList(t, space.Handler)
		t.Fatalf("batch did not advance: %+v", list)
	}
	list := readTaskList(t, space.Handler)
	for _, task := range list.Tasks {
		if task.ID == "five" && task.DeliveryState != "delivered" {
			t.Fatalf("healthy tail state=%+v", task)
		}
	}
	if space.Tasks.deliverPending() {
		t.Fatal("sweep did not terminate")
	}
}

func TestCrashWindowBetweenCompletionAndDeliveryRecovers(t *testing.T) {
	dir := t.TempDir()
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { return "结果", nil })
	space, err := newSpace(dir, testToken, provider, nil)
	if err != nil {
		t.Fatal(err)
	}
	// No sink yet: completion persists, delivery stays unrecorded (simulated crash window).
	space.Tasks.SetResultSink(nil)
	createTask(t, space.Handler, "orphan")
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		list := readTaskList(t, space.Handler)
		if len(list.Tasks) == 1 && list.Tasks[0].Status == "completed" {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if deliveredCount(t, space.Handler) != 0 {
		t.Fatal("delivered without sink")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	if err := space.Shutdown(ctx); err != nil {
		cancel()
		t.Fatal(err)
	}
	cancel()

	reopened, err := newSpace(dir, testToken, provider, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = reopened.Shutdown(ctx)
	}()
	reopened.Tasks.SetResultSink(&selectiveSink{real: reopened.Tasks.resultSinkSnapshot(), permanent: map[string]bool{}})
	for i := 0; i < 5 && deliveredCount(t, reopened.Handler) == 0; i++ {
		reopened.Tasks.deliverPending()
	}
	if deliveredCount(t, reopened.Handler) != 1 {
		t.Fatal("crash window delivery not recovered")
	}
}
