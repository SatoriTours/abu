package httpapi

import (
	"abu.local/backend/internal/model"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

func (*fakeCompleter) WorkflowDestinationID() string { return "fixture-route" }

func TestWorkflowCreateBoundSources(t *testing.T) {
	h, e := NewChatHandler(filepath.Join(t.TempDir(), "messages.json"), testToken)
	if e != nil {
		t.Fatal(e)
	}
	makeTurn := func(body string, code int) map[string]any {
		t.Helper()
		w := request(h, "POST", body, testToken)
		if w.Code != code {
			t.Fatalf("got %d %s, want %d", w.Code, w.Body, code)
		}
		var out map[string]any
		json.Unmarshal(w.Body.Bytes(), &out)
		return out
	}
	orig := `{"id":"one","content":"每周五晚上八点提醒我倒垃圾","reminder":true}`
	a := makeTurn(orig, 201)
	b := makeTurn(orig, 200)
	if a["reminderPlanId"] == nil || a["reminderPlanId"] != b["reminderPlanId"] {
		t.Fatal("missing stable plan link")
	}
	makeTurn(`{"id":"two","content":"解释","quoteId":"one"}`, 201)
	if r := makeTurn(`{"id":"three","content":"解释","quoteId":"unrelated"}`, 404); r["error"] != "source_not_found" {
		t.Fatal(r)
	}
	r := makeTurn(`{"id":"four","content":"检查","material":{"name":"note","mime":"text/plain","modelId":"","destinationId":"fixture-route","data":"private text"}}`, 503)
	if r["error"] != "model_not_configured" {
		t.Fatal(r)
	}
	if strings.Contains(request(h, "GET", "", testToken).Body.String(), "private text") {
		t.Fatal("history leaked material")
	}
}

func TestReminderDraftChineseClock(t *testing.T) {
	h, _, _ := collabFixture(t, nil)
	for i, v := range []struct {
		text, freq, local, item string
		day                     int
	}{{"每周五晚上八点提醒我倒垃圾", "weekly", "20:00", "倒垃圾", 5}, {"明天上午九点半提醒我开会", "once", "09:30", "开会", 0}, {"有空提醒我买菜", "once", "", "买菜", 0}} {
		id := fmt.Sprintf("draft%d", i)
		r := request(h, "POST", fmt.Sprintf(`{"id":%q,"content":%q,"reminder":true}`, id, v.text), testToken)
		if r.Code != 201 {
			t.Fatal(r.Body)
		}
		data := extCall(t, h, "POST", "reminder-draft", fmt.Sprintf(`{"botId":"abu","sessionId":"default","id":%q,"timeZone":"Asia/Shanghai"}`, id), 200)
		var d struct {
			Content, Frequency, LocalTime, RunAt string
			Weekday                              int
		}
		json.Unmarshal([]byte(data), &d)
		if d.Content != v.item || d.Frequency != v.freq || d.Weekday != v.day || d.LocalTime != v.local || (v.freq == "once" && v.local != "") != (d.RunAt != "") {
			t.Fatalf("%s -> %s", v.text, data)
		}
	}
}

func TestMaterialAndLiveSummary(t *testing.T) {
	p := &fakeCompleter{}
	h, _, _ := collabFixture(t, p)
	extCall(t, h, "POST", "messages", `{"id":"first","content":"决定六月出发","material":{"name":"note.txt","mime":"text/plain","modelId":"","destinationId":"fixture-route","data":"材料密码字样-FIXTURE"}}`, 201)
	for i := 0; i < 21; i++ {
		extCall(t, h, "POST", "messages", fmt.Sprintf(`{"id":"n%d","content":"讨论"}`, i), 201)
	}
	extCall(t, h, "POST", "messages", `{"id":"ask","content":"前面选的月份？","quoteId":"first"}`, 201)
	extCall(t, h, "POST", "replies", `{"messageId":"ask"}`, 200)
	if got := fmt.Sprint(p.received); !strings.Contains(got, "材料密码字样-FIXTURE") || !strings.Contains(got, "决定六月出发") {
		t.Fatal("missing selected context")
	}
	extCall(t, h, "DELETE", "messages/first", "", 200)
	extCall(t, h, "POST", "replies", `{"messageId":"ask","regenerate":true}`, 404)
	if got := extCall(t, h, "GET", "summary?botId=abu&sessionId=default", "", 200); strings.Contains(got, "六月") {
		t.Fatal(got)
	}
}

func TestDirectedHandoffOnlySelectedSource(t *testing.T) {
	p := &fakeCompleter{}
	h, _, _ := collabFixture(t, p, "writer", "editor")
	extCall(t, h, "POST", "messages", `{"id":"private","content":"不应转发"}`, 201)
	extCall(t, h, "POST", "messages", `{"id":"selected","content":"请检查","material":{"name":"a.txt","mime":"text/plain","modelId":"","destinationId":"fixture-route","data":"可分享资料"}}`, 201)
	extCall(t, h, "PUT", "collaboration", enableDefault, 200)
	body := `{"id":"hand","botId":"abu","sessionId":"default","revision":1,"task":"总结","targetBotId":"editor","targetModelId":"","targetDestinationId":"fixture-route","sourceMessageId":"selected"}`
	extCall(t, h, "POST", "collaboration/runs", body, 201)
	waitWorkers(t, h.store)
	got := extCall(t, h, "POST", "collaboration/runs", body, 200)
	for _, part := range []string{`"targetBotId":"editor"`, `"sourceMessageId":"selected"`, `"status":"completed"`, `"result":"真实测试回复"`} {
		if !strings.Contains(got, part) {
			t.Fatal(got)
		}
	}
	prompt := fmt.Sprint(p.received)
	if p.calls != 1 || !strings.Contains(prompt, "可分享资料") || !strings.Contains(prompt, "editor职责") || strings.Contains(prompt, "不应转发") || strings.Contains(prompt, "writer职责") {
		t.Fatal(prompt)
	}
	extCall(t, h, "POST", "collaboration/runs", strings.Replace(body, "selected", "private", 1), 409)
}

func TestSelectedModelVisionAndDirectedHandoffWire(t *testing.T) {
	var requests []string
	var mu sync.Mutex
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		mu.Lock()
		requests = append(requests, string(raw))
		mu.Unlock()
		fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":"材料回执"},"finish_reason":"stop"}]}`)
	}))
	defer srv.Close()
	p, e := model.NewOpenAI(model.Config{BaseURL: srv.URL, APIKey: "loopback-test", Model: "old-text", Catalog: `[{"id":"view","name":"看图","model":"vision-v2","vision":true},{"id":"receive","name":"审阅","model":"reader-v3","vision":true}]`})
	if e != nil {
		t.Fatal(e)
	}
	h, bots, _ := collabFixture(t, p, "editor")
	update := func(id, modelID string, revision int) {
		t.Helper()
		r := botCall(bots, "PUT", "/"+id, testToken, fmt.Sprintf(`{"name":%q,"instructions":"","avatar":"leaf","revision":%d,"modelId":%q}`, id, revision, modelID))
		if r.Code != 200 {
			t.Fatal(r.Body)
		}
	}
	catalog := botCall(bots, "GET", "/models", testToken, "")
	if catalog.Code != 200 || !strings.Contains(catalog.Body.String(), "看图") || strings.Contains(catalog.Body.String(), "vision-v2") {
		t.Fatal(catalog.Body)
	}
	var img bytes.Buffer
	png.Encode(&img, image.NewRGBA(image.Rect(0, 0, 2, 2)))
	encoded := base64.StdEncoding.EncodeToString(img.Bytes())
	stamp := func(id string) string { pp, _, dest := model.Resolve(p, id); return model.PreviewID(pp, dest) }
	body := fmt.Sprintf(`{"id":"photo","content":"这张图是什么？","material":{"name":"pic.png","mime":"image/png","modelId":"","destinationId":%q,"data":%q}}`, stamp(""), encoded)
	extCall(t, h, "POST", "messages", body, 409)
	update("abu", "view", 1)
	update("editor", "receive", 1)
	if r := botCall(bots, "GET", "", testToken, ""); strings.Contains(r.Body.String(), "modelId") {
		t.Fatal("legacy exact schema broken")
	}
	body = strings.Replace(body, stamp(""), stamp("view"), 1)
	body = strings.Replace(body, `"modelId":""`, `"modelId":"view"`, 1)
	extCall(t, h, "POST", "messages", body, 201)
	extCall(t, h, "POST", "replies", `{"messageId":"photo"}`, 200)
	extCall(t, h, "POST", "messages", `{"id":"ask","content":"再看一下"}`, 201)
	extCall(t, h, "POST", "replies", `{"messageId":"ask"}`, 200)
	extCall(t, h, "PUT", "collaboration", enableDefault, 200)
	extCall(t, h, "POST", "collaboration/runs", fmt.Sprintf(`{"id":"stale","botId":"abu","sessionId":"default","revision":1,"task":"复核","targetBotId":"editor","targetModelId":"view","targetDestinationId":%q,"sourceMessageId":"photo"}`, stamp("view")), 409)
	extCall(t, h, "POST", "collaboration/runs", fmt.Sprintf(`{"id":"one","botId":"abu","sessionId":"default","revision":1,"task":"复核","targetBotId":"editor","targetModelId":"receive","targetDestinationId":%q,"sourceMessageId":"photo"}`, stamp("receive")), 201)
	waitWorkers(t, h.store)
	update("abu", "receive", 2)
	extCall(t, h, "POST", "replies", `{"messageId":"ask","regenerate":true}`, 409)
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 3 {
		t.Fatalf("unexpected model calls: %d", len(requests))
	}
	for i, wire := range requests {
		want := "vision-v2"
		if i == 2 {
			want = "reader-v3"
		}
		if !strings.Contains(wire, `"model":"`+want+`"`) || !strings.Contains(wire, "data:image/png;base64,"+encoded) || !strings.Contains(wire, `"type":"image_url"`) {
			t.Fatalf("request %d wrong", i)
		}
	}
}

func TestReminderPlanReceiptAfterRestartAndDeletion(t *testing.T) {
	dir := t.TempDir()
	env := newHouseholdEnv(t, dir, nil, "")
	a := registerMember(t, env, "alice", "password")
	b := registerMember(t, env, "bob", "password")
	raw := apiRequest(t, env, "POST", "/api/chat/messages", a, `{"id":"weekly","content":"每周五晚上八点提醒我倒垃圾","reminder":true}`, 201)
	var msg Message
	if json.Unmarshal([]byte(raw), &msg) != nil || msg.ReminderPlanID == "" {
		t.Fatal(raw)
	}
	path := "/api/task-plans/" + msg.ReminderPlanID + "?botId=abu"
	apiRequest(t, env, "GET", path, a, "", 404)
	plan := fmt.Sprintf(`{"id":%q,"botId":"abu","kind":"reminder","frequency":"weekly","timeZone":"Asia/Shanghai","content":"倒垃圾","localTime":"20:00","weekday":5}`, msg.ReminderPlanID)
	apiRequest(t, env, "POST", "/api/task-plans", a, plan, 201)
	env.cleanup()
	env = newHouseholdEnv(t, dir, nil, "")
	apiRequest(t, env, "POST", "/api/task-plans", a, plan, 200)
	apiRequest(t, env, "GET", path, b, "", 404)
	if r := apiRequest(t, env, "GET", path, a, "", 200); !strings.Contains(r, `"status":"active"`) {
		t.Fatal(r)
	}
	if r := apiRequest(t, env, "GET", "/api/chat/messages", a, "", 200); !strings.Contains(r, msg.ReminderPlanID) {
		t.Fatal(r)
	}
	apiRequest(t, env, "DELETE", path, a, "", 204)
	apiRequest(t, env, "GET", path, a, "", 410)
	apiRequest(t, env, "POST", "/api/task-plans", a, plan, 409)
}
func TestRejectUnsafeSources(t *testing.T) {
	h, _, _ := collabFixture(t, &fakeCompleter{})
	for _, payload := range []string{`{"name":"bad","mime":"image/png","modelId":"","destinationId":"fixture-route","data":"http://test.invalid/bad.png"}`, `{"name":"bad","mime":"application/pdf","modelId":"","destinationId":"fixture-route","data":"aGVsbG8="}`, `{"name":"bad","mime":"image/png","modelId":"","destinationId":"fixture-route","data":"aGVsbG8="}`} {
		extCall(t, h, "POST", "messages", `{"id":"m","content":"hi","material":`+payload+"}", 400)
	}
	extCall(t, h, "POST", "sessions", `{"id":"elsewhere"}`, 201)
	extCall(t, h, "POST", "messages", `{"id":"there","content":"isolated","sessionId":"elsewhere"}`, 201)
	extCall(t, h, "POST", "messages", `{"id":"bad","content":"引用","quoteId":"there"}`, 404)
}

// The public option id and label don't identify the actual upstream. A preview is
// consent to a particular destination, not any future configuration of that option.
func TestPreviewDestinationMustMatchActiveRoute(t *testing.T) {
	cfg := func(base, modelName string) *model.OpenAI {
		p, e := model.NewOpenAI(model.Config{BaseURL: base, Model: modelName, APIKey: "loopback-test", Catalog: fmt.Sprintf(`[{"id":"reader","name":"审阅","vision":false,"model":%q}]`, modelName)})
		if e != nil {
			t.Fatal(e)
		}
		return p
	}
	old, _, _ := collabFixture(t, cfg("http://127.0.0.1:1111", "first"), "peer")
	h, bots, _ := collabFixture(t, cfg("http://127.0.0.1:2222", "second"), "peer")
	getStamp := func(b *Bots, id string) string {
		t.Helper()
		r := botCall(b, "GET", "/models", testToken, "")
		var v struct {
			Models []struct{ ID, DestinationID string }
		}
		_ = json.Unmarshal(r.Body.Bytes(), &v)
		for _, m := range v.Models {
			if m.ID == id && m.DestinationID != "" {
				return m.DestinationID
			}
		}
		t.Fatalf("catalog does not bind preview to destination: %s", r.Body)
		return ""
	}
	stale := getStamp(old.store.bots, "")
	current := getStamp(bots, "")
	if stale == current {
		t.Fatal("changing default upstream must invalidate preview")
	}
	post := func(stamp string, want int) {
		t.Helper()
		extCall(t, h, "POST", "messages", fmt.Sprintf(`{"id":"attachment","content":"问题","material":{"name":"选择的资料","mime":"text/plain","modelId":"","destinationId":%q,"data":"fixture"}}`, stamp), want)
	}
	post(stale, 409)
	post(current, 201)
	if r := botCall(bots, "PUT", "/peer", testToken, `{"name":"接手者","instructions":"","revision":1,"avatar":"wave","modelId":"reader"}`); r.Code != 200 {
		t.Fatal(r.Body)
	}
	extCall(t, h, "PUT", "collaboration", enableDefault, 200)
	extCall(t, h, "POST", "collaboration/runs", fmt.Sprintf(`{"id":"handoff","task":"归纳","botId":"abu","sessionId":"default","revision":1,"targetBotId":"peer","targetModelId":"reader","targetDestinationId":%q,"sourceMessageId":"attachment"}`, getStamp(old.store.bots, "reader")), 409)
}

func TestReopenMaterialUsesPinnedDestinationNotOldPreviewStamp(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":"test"},"finish_reason":"stop"}]}`)
	}))
	defer server.Close()
	path := filepath.Join(t.TempDir(), "messages.json")
	open := func(modelName string) (*chatHandler, string) {
		t.Helper()
		p, e := model.NewOpenAI(model.Config{BaseURL: server.URL, APIKey: "local-fixture", Model: modelName})
		if e != nil {
			t.Fatal(e)
		}
		h, e := NewChatHandlerWithModel(path, testToken, p)
		if e != nil {
			t.Fatal(e)
		}
		return h.(*chatHandler), model.Options(p)[0].DestinationID
	}
	h, first := open("configured")
	extCall(t, h, "POST", "messages", fmt.Sprintf(`{"id":"m","content":"看资料","material":{"name":"note","mime":"text/plain","modelId":"","destinationId":%q,"data":"chosen"}}`, first), 201)
	h.store.Close()
	h, second := open("configured")
	if first == second {
		t.Fatal("a preview must expire across service restarts")
	}
	extCall(t, h, "POST", "messages", `{"id":"q","content":"资料写了什么"}`, 201)
	extCall(t, h, "POST", "replies", `{"messageId":"q"}`, 200)
	h.store.Close()
	h, _ = open("changed")
	defer h.store.Close()
	extCall(t, h, "POST", "replies", `{"messageId":"q","regenerate":true}`, 409)
	if got := calls.Load(); got != 1 {
		t.Fatalf("unexpected provider calls: %d", got)
	}
}
