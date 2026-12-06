package httpapi

import (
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
	"testing"

	"abu.local/backend/internal/model"
)

type recordingModelUpstream struct {
	mu     sync.Mutex
	models []string
	server *httptest.Server
}

func newRecordingModelUpstream(t *testing.T) *recordingModelUpstream {
	t.Helper()
	u := &recordingModelUpstream{}
	u.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		var payload map[string]any
		_ = json.Unmarshal(raw, &payload)
		name, _ := payload["model"].(string)
		u.mu.Lock()
		u.models = append(u.models, name)
		u.mu.Unlock()
		fmt.Fprint(w, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"模型回复\"},\"finish_reason\":\"stop\"}]}")
	}))
	t.Cleanup(u.server.Close)
	return u
}

func (u *recordingModelUpstream) called() []string {
	u.mu.Lock()
	defer u.mu.Unlock()
	return append([]string(nil), u.models...)
}

func defaultCatalogJSON() string {
	return "[" +
		"{\"id\":\"fast\",\"name\":\"Fast\",\"model\":\"fast-model\"}," +
		"{\"id\":\"deep\",\"name\":\"Deep\",\"model\":\"deep-model\"}," +
		"{\"id\":\"vision\",\"name\":\"Vision\",\"model\":\"vision-model\",\"vision\":true}" +
		"]"
}

func sessionModelFixture(t *testing.T, upstream *recordingModelUpstream, catalog string) (http.Handler, *Bots, func()) {
	t.Helper()
	dir := t.TempDir()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), testToken)
	if err != nil {
		t.Fatal(err)
	}
	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.server.URL, APIKey: "loopback-test", Model: "server-default", Catalog: catalog})
	if err != nil {
		t.Fatal(err)
	}
	// The role model is validated against the live catalogue, so install the provider first.
	bots.provider = provider
	if w := botCall(bots, "POST", "", testToken, "{\"id\":\"leaf\",\"name\":\"叶子\",\"instructions\":\"\",\"avatar\":\"leaf\",\"modelId\":\"deep\"}"); w.Code != 201 {
		t.Fatalf("create leaf status=%d body=%s", w.Code, w.Body.String())
	}
	chatPath := filepath.Join(dir, "messages.json")
	h, err := NewChatHandlerWithBots(chatPath, testToken, provider, bots)
	if err != nil {
		t.Fatal(err)
	}
	return h, bots, func() {}
}

func modelStamp(t *testing.T, bots *Bots, modelID string) string {
	t.Helper()
	var payload struct {
		Models []struct {
			ID            string `json:"id"`
			DestinationID string `json:"destinationId"`
		} `json:"models"`
	}
	w := botCall(bots, "GET", "/models", testToken, "")
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &payload) != nil {
		t.Fatalf("catalog status=%d body=%s", w.Code, w.Body.String())
	}
	for _, entry := range payload.Models {
		if entry.ID == modelID {
			return entry.DestinationID
		}
	}
	t.Fatalf("model %q not found in %s", modelID, w.Body.String())
	return ""
}

func sessionReply(t *testing.T, h http.Handler, botID, sessionID, messageID string) *httptest.ResponseRecorder {
	t.Helper()
	body := fmt.Sprintf("{\"id\":%q,\"content\":\"问题\",\"sessionId\":%q}", messageID, sessionID)
	if botID != "" {
		body = fmt.Sprintf("{\"id\":%q,\"content\":\"问题\",\"botId\":%q,\"sessionId\":%q}", messageID, botID, sessionID)
	}
	if w := chatRequest(h, "POST", "/api/chat/messages", body); w.Code != 201 {
		t.Fatalf("message status=%d body=%s", w.Code, w.Body.String())
	}
	replyBody := fmt.Sprintf("{\"messageId\":%q,\"sessionId\":%q", messageID, sessionID)
	if botID != "" {
		replyBody += fmt.Sprintf(",\"botId\":%q", botID)
	}
	return reply(h, replyBody+"}")
}

func TestSessionModelSnapshotRoutesEachConversation(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())

	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"fast\",\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 201 {
		t.Fatalf("fast session status=%d body=%s", w.Code, w.Body.String())
	}
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"deep\",\"modelSource\":\"selected\",\"modelId\":\"deep\"}"); w.Code != 201 {
		t.Fatalf("deep session status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "fast", "fast-turn"); w.Code != 200 {
		t.Fatalf("fast reply status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "deep", "deep-turn"); w.Code != 200 {
		t.Fatalf("deep reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 2 || got[0] != "fast-model" || got[1] != "deep-model" {
		t.Fatalf("routed models=%v", got)
	}
}

func TestLegacySessionKeepsRoleModelAndDefaultSourceUsesServerDefault(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())

	// No model fields: the legacy session follows the role model (deep).
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"legacy\",\"botId\":\"leaf\"}"); w.Code != 201 {
		t.Fatalf("legacy session status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "leaf", "legacy", "legacy-turn"); w.Code != 200 {
		t.Fatalf("legacy reply status=%d body=%s", w.Code, w.Body.String())
	}
	// Explicit follow-default relies on the server default, not the role model.
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"follow\",\"botId\":\"leaf\",\"modelSource\":\"default\"}"); w.Code != 201 {
		t.Fatalf("follow session status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "leaf", "follow", "follow-turn"); w.Code != 200 {
		t.Fatalf("follow reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 2 || got[0] != "deep-model" || got[1] != "server-default" {
		t.Fatalf("routed models=%v", got)
	}
}

func TestSessionModelSnapshotFailsClosedAfterCatalogRemoval(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	dir := t.TempDir()
	botsPath := filepath.Join(dir, "bots.json")
	chatPath := filepath.Join(dir, "messages.json")
	bots, err := NewBots(botsPath, testToken)
	if err != nil {
		t.Fatal(err)
	}
	provider, err := model.NewOpenAI(model.Config{BaseURL: upstream.server.URL, APIKey: "loopback-test",
		Model: "server-default", Catalog: defaultCatalogJSON()})
	if err != nil {
		t.Fatal(err)
	}
	h, err := NewChatHandlerWithBots(chatPath, testToken, provider, bots)
	if err != nil {
		t.Fatal(err)
	}
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"pinned\",\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 201 {
		t.Fatalf("pinned session status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "pinned", "pinned-turn"); w.Code != 200 {
		t.Fatalf("pinned reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 1 || got[0] != "fast-model" {
		t.Fatalf("first routed models=%v", got)
	}

	// Restart with a catalog that no longer contains the pinned entry.
	narrow, err := model.NewOpenAI(model.Config{BaseURL: upstream.server.URL, APIKey: "loopback-test",
		Model: "server-default", Catalog: "[{\"id\":\"deep\",\"name\":\"Deep\",\"model\":\"deep-model\"}]"})
	if err != nil {
		t.Fatal(err)
	}
	restarted, err := NewChatHandlerWithBots(chatPath, testToken, narrow, bots)
	if err != nil {
		t.Fatal(err)
	}
	var listed struct {
		Sessions []Session `json:"sessions"`
	}
	if w := chatRequest(restarted, "GET", "/api/chat/sessions", ""); w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &listed) != nil {
		t.Fatalf("sessions after restart status=%d body=%s", w.Code, w.Body.String())
	}
	persisted := false
	for _, session := range listed.Sessions {
		if session.ID == "pinned" && session.ModelSource == sessionModelSourceSelected && session.ModelID == "fast" {
			persisted = true
		}
	}
	if !persisted {
		t.Fatalf("session snapshot lost: %s", wBody(listed))
	}
	// The identical snapshot request stays idempotent even after the model left the catalog.
	if w := chatRequest(restarted, "PUT", "/api/chat/sessions/pinned/model", "{\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 200 {
		t.Fatalf("idempotent removed snapshot status=%d body=%s", w.Code, w.Body.String())
	}
	w := sessionReply(t, restarted, "", "pinned", "pinned-turn-2")
	if w.Code != 409 || !strings.Contains(w.Body.String(), "session_model_unavailable") {
		t.Fatalf("removed snapshot status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 1 {
		t.Fatalf("removed snapshot made a model call: %v", got)
	}
}

func wBody(v any) string {
	raw, _ := json.Marshal(v)
	return string(raw)
}

func TestSetDefaultSessionModelPersistsAndRoutes(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	if w := chatRequest(h, "PUT", "/api/chat/sessions/default/model", "{\"modelSource\":\"selected\",\"modelId\":\"deep\"}"); w.Code != 200 {
		t.Fatalf("set default model status=%d body=%s", w.Code, w.Body.String())
	}
	// Idempotent retry.
	if w := chatRequest(h, "PUT", "/api/chat/sessions/default/model", "{\"modelSource\":\"selected\",\"modelId\":\"deep\"}"); w.Code != 200 {
		t.Fatalf("idempotent set status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "default", "default-turn"); w.Code != 200 {
		t.Fatalf("default reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 1 || got[0] != "deep-model" {
		t.Fatalf("routed models=%v", got)
	}
}

func TestCreateSessionRejectsUnknownModelAndConflictingRetry(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	for _, body := range []string{
		"{\"id\":\"ghost\",\"modelSource\":\"selected\",\"modelId\":\"missing\"}",
		"{\"id\":\"bad\",\"modelSource\":\"selected\"}",
		"{\"id\":\"bad\",\"modelSource\":\"unknown\",\"modelId\":\"\"}",
		"{\"id\":\"bad\",\"modelSource\":\"default\",\"modelId\":\"fast\"}",
	} {
		if w := chatRequest(h, "POST", "/api/chat/sessions", body); w.Code < 400 {
			t.Fatalf("invalid model choice accepted: %s -> %d %s", body, w.Code, w.Body.String())
		}
	}
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"stable\",\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 201 {
		t.Fatalf("first create status=%d body=%s", w.Code, w.Body.String())
	}
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"stable\",\"modelSource\":\"selected\",\"modelId\":\"deep\"}"); w.Code != 409 {
		t.Fatalf("conflicting retry status=%d body=%s", w.Code, w.Body.String())
	}
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"stable\",\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 200 {
		t.Fatalf("same retry status=%d body=%s", w.Code, w.Body.String())
	}
}

func TestMaterialValidationUsesSessionModelSnapshot(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, bots, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"pics\",\"modelSource\":\"selected\",\"modelId\":\"vision\"}"); w.Code != 201 {
		t.Fatalf("vision session status=%d body=%s", w.Code, w.Body.String())
	}
	var img bytes.Buffer
	png.Encode(&img, image.NewRGBA(image.Rect(0, 0, 2, 2)))
	encoded := base64.StdEncoding.EncodeToString(img.Bytes())
	visionStamp := modelStamp(t, bots, "vision")
	deepStamp := modelStamp(t, bots, "deep")

	body := fmt.Sprintf("{\"id\":\"photo\",\"content\":\"看图\",\"sessionId\":\"pics\",\"material\":{\"name\":\"pic.png\",\"mime\":\"image/png\",\"modelId\":\"vision\",\"destinationId\":%q,\"data\":%q}}", visionStamp, encoded)
	if w := chatRequest(h, "POST", "/api/chat/messages", body); w.Code != 201 {
		t.Fatalf("session model material status=%d body=%s", w.Code, w.Body.String())
	}
	wrong := strings.Replace(body, visionStamp, deepStamp, 1)
	if w := chatRequest(h, "POST", "/api/chat/messages", strings.Replace(wrong, "photo", "photo-2", 1)); w.Code != 409 {
		t.Fatalf("stale material status=%d body=%s", w.Code, w.Body.String())
	}
	if w := reply(h, "{\"messageId\":\"photo\",\"sessionId\":\"pics\"}"); w.Code != 200 {
		t.Fatalf("material reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 1 || got[0] != "vision-model" {
		t.Fatalf("material routed models=%v", got)
	}
}

func TestExistingSessionSnapshotIsImmutable(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"pinned\",\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 201 {
		t.Fatalf("create status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "pinned", "pinned-1"); w.Code != 200 {
		t.Fatalf("first reply status=%d body=%s", w.Code, w.Body.String())
	}
	// Changing routing after messages exist must be refused, not silently applied.
	if w := chatRequest(h, "PUT", "/api/chat/sessions/pinned/model", "{\"modelSource\":\"selected\",\"modelId\":\"deep\"}"); w.Code != 409 {
		t.Fatalf("override status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "pinned", "pinned-2"); w.Code != 200 {
		t.Fatalf("second reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 2 || got[0] != "fast-model" || got[1] != "fast-model" {
		t.Fatalf("routing changed after refused override: %v", got)
	}
	// The identical request stays idempotent.
	if w := chatRequest(h, "PUT", "/api/chat/sessions/pinned/model", "{\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 200 {
		t.Fatalf("same snapshot status=%d body=%s", w.Code, w.Body.String())
	}
}

func TestLegacySessionWithHistoryCannotGainSnapshot(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	// The implicit default session follows the role model and already has a turn.
	if w := sessionReply(t, h, "", "default", "legacy-turn"); w.Code != 200 {
		t.Fatalf("legacy reply status=%d body=%s", w.Code, w.Body.String())
	}
	if w := chatRequest(h, "PUT", "/api/chat/sessions/default/model", "{\"modelSource\":\"selected\",\"modelId\":\"fast\"}"); w.Code != 409 {
		t.Fatalf("legacy write status=%d body=%s", w.Code, w.Body.String())
	}
	if w := sessionReply(t, h, "", "default", "legacy-turn-2"); w.Code != 200 {
		t.Fatalf("legacy second reply status=%d body=%s", w.Code, w.Body.String())
	}
	if got := upstream.called(); len(got) != 2 || got[0] != "server-default" || got[1] != "server-default" {
		t.Fatalf("legacy routing changed: %v", got)
	}
}

func TestConcurrentSnapshotWritesKeepOneChoice(t *testing.T) {
	upstream := newRecordingModelUpstream(t)
	h, _, _ := sessionModelFixture(t, upstream, defaultCatalogJSON())
	if w := chatRequest(h, "POST", "/api/chat/sessions", "{\"id\":\"race\",\"title\":\"并发\"}"); w.Code != 201 {
		t.Fatalf("create status=%d body=%s", w.Code, w.Body.String())
	}
	codes := make(chan int, 2)
	for _, modelID := range []string{"fast", "deep"} {
		modelID := modelID
		go func() {
			w := chatRequest(h, "PUT", "/api/chat/sessions/race/model",
				fmt.Sprintf("{\"modelSource\":\"selected\",\"modelId\":%q}", modelID))
			codes <- w.Code
		}()
	}
	first, second := <-codes, <-codes
	if !((first == 200 && second == 409) || (first == 409 && second == 200)) {
		t.Fatalf("concurrent codes=%d,%d", first, second)
	}
	var listed struct {
		Sessions []Session `json:"sessions"`
	}
	if w := chatRequest(h, "GET", "/api/chat/sessions", ""); w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &listed) != nil {
		t.Fatal(w.Body.String())
	}
	var chosen string
	for _, session := range listed.Sessions {
		if session.ID == "race" {
			chosen = session.ModelID
		}
	}
	if chosen != "fast" && chosen != "deep" {
		t.Fatalf("chosen=%q", chosen)
	}
}
