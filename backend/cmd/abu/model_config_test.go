package main

import (
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const adminModelPath = "/api/admin/model-config"

type modelConfigView struct {
	BaseURL       string
	Model         string
	KeyConfigured bool
	Revision      string
	Catalog       []struct {
		ID, Name, Model string
		Vision          bool
	}
	Providers []struct {
		ID, Name, BaseURL string
		KeyConfigured     bool
		Catalog           []struct {
			ID, Name, Model string
			Vision          bool
		}
	}
}

func readModelView(t *testing.T, raw string) modelConfigView {
	t.Helper()
	var view modelConfigView
	var fields map[string]json.RawMessage
	if json.Unmarshal([]byte(raw), &fields) != nil || len(fields) != 6 ||
		json.Unmarshal([]byte(raw), &view) != nil || view.Revision == "" ||
		view.Catalog == nil || view.Providers == nil {
		t.Fatal("invalid model configuration response")
	}
	if strings.Contains(raw, `"apiKey"`) {
		t.Fatal("configuration response includes a secret field")
	}
	return view
}

func withModelProviders(body string, entries ...string) string {
	return strings.TrimSuffix(body, "}") + `,"providers":[` + strings.Join(entries, ",") + "]}"
}

func modelProvider(id, name, url, key, catalog string) string {
	return fmt.Sprintf(`{"id":%q,"name":%q,"baseUrl":%q,"apiKey":%q,"catalog":%s}`, id, name, url, key, catalog)
}

func modelUpdate(baseURL, name, key, revision, catalog string) string {
	return fmt.Sprintf(`{"baseUrl":%q,"model":%q,"apiKey":%q,"revision":%q,"catalog":%s}`, baseURL, name, key, revision, catalog)
}

func TestHouseholdModelConfigurationLive(t *testing.T) {
	const firstKey, secondKey = "synthetic-upstream-key-one", "synthetic-upstream-key-two"
	const catalog = `[{"id":"vision","name":"读图","model":"read-model","vision":true}]`
	const alternateCatalog = `[{"id":"side","name":"辅助模型","model":"side-model","vision":true}]`
	cfg := serverConfig{dataDir: t.TempDir(), invite: householdInviteFixture, devToken: fixtureToken}
	path := filepath.Join(cfg.dataDir, "model-config.json")
	var alice, bob, savedRevision string
	t.Run("register before enabling administration", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		alice = registerMemberViaServer(t, web, "alice", "correct horse")
		bob = registerMemberViaServer(t, web, "bob", "battery staple")
		devRequest(t, web, "GET", adminModelPath, alice, "", 403)
		devRequest(t, web, "PUT", adminModelPath, bob, "", 403)
		if _, err := os.Lstat(path); !os.IsNotExist(err) {
			t.Fatal("unconfigured server created a model snapshot")
		}
	})
	if t.Failed() {
		return
	}

	var redirected atomic.Int32
	sink := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		redirected.Add(1)
		w.WriteHeader(500)
	}))
	t.Cleanup(sink.Close)
	entered := make(chan struct{}, 1)
	resume := make(chan struct{})
	makeUpstream := func(key string) *httptest.Server {
		web := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			var request struct {
				Model    string
				Stream   bool
				Messages []struct{ Content string }
			}
			if r.URL.Path != "/v1/chat/completions" || r.Header.Get("Authorization") != "Bearer "+key ||
				json.NewDecoder(r.Body).Decode(&request) != nil || len(request.Messages) == 0 {
				t.Error("unexpected synthetic model request or credential")
				w.WriteHeader(400)
				return
			}
			switch request.Messages[len(request.Messages)-1].Content {
			case "hold reply":
				entered <- struct{}{}
				select {
				case <-resume:
				case <-r.Context().Done():
					return
				}
			case "redirect reply":
				http.Redirect(w, r, sink.URL+"/redirected", http.StatusTemporaryRedirect)
				return
			case "broken reply":
				w.WriteHeader(400)
				fmt.Fprint(w, key)
				return
			}
			if request.Stream {
				w.Header().Set("Content-Type", "text/event-stream")
				fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":{\"content\":%q},\"finish_reason\":null}]}\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", request.Model)
				return
			}
			fmt.Fprintf(w, `{"choices":[{"message":{"role":"assistant","content":%q},"finish_reason":"stop"}]}`, request.Model)
		}))
		t.Cleanup(web.Close)
		return web
	}
	first := makeUpstream(firstKey)
	second := makeUpstream(secondKey)
	firstURL, secondURL := first.URL+"/v1", second.URL+"/v1"
	oldTransport := http.DefaultTransport
	transport := oldTransport.(*http.Transport).Clone()
	transport.TLSClientConfig = first.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	transport.TLSClientConfig.RootCAs = x509.NewCertPool()
	for _, web := range []*httptest.Server{first, second, sink} {
		transport.TLSClientConfig.RootCAs.AddCert(web.Certificate())
	}
	http.DefaultTransport = transport
	t.Cleanup(func() {
		http.DefaultTransport = oldTransport
		transport.CloseIdleConnections()
	})

	turn := func(t *testing.T, web *httptest.Server, token, message, content string) {
		t.Helper()
		devRequest(t, web, "POST", "/api/chat/messages", token, fmt.Sprintf(`{"id":%q,"content":%q}`, message, content), 201)
	}
	reply := func(t *testing.T, web *httptest.Server, token, message string, status int, expected string) {
		t.Helper()
		raw := devRequest(t, web, "POST", "/api/chat/replies", token, fmt.Sprintf(`{"messageId":%q}`, message), status)
		if !strings.Contains(raw, expected) || strings.Contains(raw, firstKey) || strings.Contains(raw, secondKey) {
			t.Fatal("unexpected chat response")
		}
	}

	cfg.modelAdmin = "Alice"
	t.Run("authorization strict inputs and first configuration", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		devRequest(t, web, "GET", adminModelPath, "", "", 401)
		devRequest(t, web, "GET", adminModelPath, fixtureToken, "", 401)
		devRequest(t, web, "PUT", adminModelPath, fixtureToken, "", 401)
		devRequest(t, web, "GET", adminModelPath, bob, "", 403)
		devRequest(t, web, "PUT", adminModelPath, bob, "", 403)
		for _, method := range []string{"GET", "PUT"} {
			if status := callStatus(t, web, method, "/api/model-config", bob, ""); status != 404 {
				t.Fatalf("personal model endpoint returned %d", status)
			}
		}
		var app struct{ AppToken string }
		if json.Unmarshal([]byte(devRequest(t, web, "POST", "/api/apps/personal-todo/session", alice, "", 200)), &app) != nil || app.AppToken == "" {
			t.Fatal("could not issue synthetic application token")
		}
		devRequest(t, web, "GET", adminModelPath, app.AppToken, "", 401)
		devRequest(t, web, "PUT", adminModelPath, app.AppToken, "", 401)
		turn(t, web, bob, "first", "hi")
		reply(t, web, bob, "first", 503, "model_not_configured")
		devRequest(t, web, "POST", "/api/tasks", bob, `{"id":"unconfigured","content":"no model"}`, 503)
		devRequest(t, web, "POST", adminModelPath, alice, "", 405)
		initial := readModelView(t, devRequest(t, web, "GET", adminModelPath, alice, "", 200))
		if initial.KeyConfigured || initial.BaseURL != "" || initial.Model != "" || len(initial.Catalog) != 0 || len(initial.Providers) != 0 {
			t.Fatal("unexpected initial model settings")
		}
		valid := modelUpdate(firstURL, "initial-model", firstKey, initial.Revision, catalog)
		for _, tc := range []struct{ body, code string }{
			{strings.Replace(valid, `"baseUrl":`, `"extra":0,"baseUrl":`, 1), "invalid_request"},
			{strings.Replace(valid, `"baseUrl":`, `"baseUrl":"duplicate","baseUrl":`, 1), "invalid_request"},
			{valid + "{}", "invalid_request"},
			{modelUpdate("http://127.0.0.1/v1", "default", firstKey, initial.Revision, "[]"), "invalid_model_config"},
			{modelUpdate("https://user:pass@example.invalid/v1", "default", firstKey, initial.Revision, "[]"), "invalid_model_config"},
			{modelUpdate(firstURL+"#", "default", firstKey, initial.Revision, "[]"), "invalid_model_config"},
			{modelUpdate(firstURL+strings.Repeat("a", 2048), "default", firstKey, initial.Revision, "[]"), "invalid_model_config"},
			{modelUpdate(firstURL, strings.Repeat("界", 86), firstKey, initial.Revision, "[]"), "invalid_model_config"},
			{modelUpdate(firstURL, "default", strings.Repeat("a", 4097), initial.Revision, "[]"), "invalid_model_config"},
			{modelUpdate(firstURL, "default", firstKey, initial.Revision, strings.Replace(catalog, "true", "null", 1)), "invalid_model_config"},
			{modelUpdate(firstURL, "default", firstKey, initial.Revision, strings.Replace(catalog, `,"vision":true`, "", 1)), "invalid_model_config"},
			{modelUpdate(firstURL, "default", firstKey, initial.Revision, "["+catalog[1:len(catalog)-1]+","+catalog[1:]), "invalid_model_config"},
			{modelUpdate(firstURL, "default", "", initial.Revision, "[]"), "model_key_required"},
		} {
			if raw := devRequest(t, web, "PUT", adminModelPath, alice, tc.body, 400); raw != fmt.Sprintf(`{"error":%q}`, tc.code) {
				t.Fatalf("wrong validation code, expected %s", tc.code)
			}
		}
		if err := os.Mkdir(path, 0700); err != nil {
			t.Fatal(err)
		}
		devRequest(t, web, "PUT", adminModelPath, alice, valid, 503)
		rejected := readModelView(t, devRequest(t, web, "GET", adminModelPath, alice, "", 200))
		if rejected.Revision != initial.Revision || rejected.KeyConfigured {
			t.Fatal("failed rename published the model configuration")
		}
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
		raw := devRequest(t, web, "PUT", adminModelPath, alice, valid, 200)
		current := readModelView(t, raw)
		if strings.Contains(raw, firstKey) || !current.KeyConfigured || current.Revision == initial.Revision ||
			current.Model != "initial-model" || current.BaseURL != firstURL || len(current.Catalog) != 1 ||
			current.Catalog[0].ID != "vision" || current.Catalog[0].Name != "读图" ||
			current.Catalog[0].Model != "read-model" || !current.Catalog[0].Vision {
			t.Fatal("invalid saved settings")
		}
		devRequest(t, web, "PUT", adminModelPath, alice, valid, 409)
		reply(t, web, bob, "first", 200, `"reply":"initial-model"`)
		devRequest(t, web, "POST", "/api/tasks", bob, `{"id":"hot-task","content":"default model task"}`, 201)
		deadline := time.Now().Add(3 * time.Second)
		for {
			raw := devRequest(t, web, "GET", "/api/tasks/hot-task", bob, "", 200)
			if strings.Contains(raw, `"status":"completed"`) && strings.Contains(raw, `"result":"initial-model"`) {
				break
			}
			if time.Now().After(deadline) {
				t.Fatal("already open task worker did not use the new default model")
			}
			time.Sleep(10 * time.Millisecond)
		}
		charlie := registerMemberViaServer(t, web, "charlie", "a synthetic password")
		turn(t, web, charlie, "new", "hello")
		reply(t, web, charlie, "new", 200, `"reply":"initial-model"`)
		devRequest(t, web, "POST", "/api/chat/sessions", bob, `{"id":"selected","modelSource":"selected","modelId":"vision"}`, 201)
		devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"selected","sessionId":"selected","content":"read"}`, 201)
		if raw := devRequest(t, web, "POST", "/api/chat/replies", bob, `{"messageId":"selected","sessionId":"selected"}`, 200); !strings.Contains(raw, `"reply":"read-model"`) {
			t.Fatal("catalog model was not selected")
		}
		update := modelUpdate(firstURL, "initial-model", "", current.Revision, catalog)
		p := modelProvider("p1", "另一个提供商", secondURL, secondKey, alternateCatalog)
		var tooManyProviders, tooManyModels []string
		for i := 0; i < 16; i++ {
			tooManyModels = append(tooManyModels, fmt.Sprintf(`{"id":"m%d","name":"模型","model":"alternate","vision":false}`, i))
			if i < 8 {
				tooManyProviders = append(tooManyProviders, modelProvider(fmt.Sprintf("p%d", i), "另一个提供商", secondURL, secondKey, alternateCatalog))
			}
		}
		for _, invalid := range []string{
			withModelProviders(update, modelProvider("p1", "另一个提供商", secondURL, secondKey, catalog)),
			withModelProviders(update, p, modelProvider("p1", "重名 ID", secondURL, secondKey, strings.ReplaceAll(alternateCatalog, "side", "different"))),
			withModelProviders(update, modelProvider("p.1", "非法 ID", secondURL, secondKey, alternateCatalog)),
			withModelProviders(update, modelProvider("p1", " ", secondURL, secondKey, alternateCatalog)),
			withModelProviders(update, modelProvider("p1", strings.Repeat("界", 61), secondURL, secondKey, alternateCatalog)),
			withModelProviders(update, modelProvider("p1", "空目录", secondURL, secondKey, "[]")),
			withModelProviders(update, modelProvider("p1", "非法地址", "http://127.0.0.1/v1", secondKey, alternateCatalog)),
			withModelProviders(update, modelProvider("p1", "过多模型", secondURL, secondKey, "["+strings.Join(tooManyModels, ",")+"]")),
			withModelProviders(update, tooManyProviders...),
		} {
			raw := devRequest(t, web, "PUT", adminModelPath, alice, invalid, 400)
			if raw != `{"error":"invalid_model_config"}` {
				t.Fatalf("unexpected additional provider validation result: %s", raw)
			}
		}
		raw = devRequest(t, web, "PUT", adminModelPath, alice, withModelProviders(update, p), 200)
		current = readModelView(t, raw)
		if len(current.Catalog) != 1 || len(current.Providers) != 1 || current.Providers[0].ID != "p1" ||
			current.Providers[0].Name != "另一个提供商" || current.Providers[0].BaseURL != secondURL ||
			!current.Providers[0].KeyConfigured || len(current.Providers[0].Catalog) != 1 ||
			current.Providers[0].Catalog[0].Model != "side-model" || strings.Contains(raw, secondKey) || strings.Contains(raw, firstKey) {
			t.Fatal("additional provider view is incomplete or exposed credentials")
		}
		raw = devRequest(t, web, "GET", "/api/bots/models", bob, "", 200)
		if !strings.Contains(raw, `"id":"side"`) || !strings.Contains(raw, `"id":"vision"`) ||
			strings.Contains(raw, "side-model") || strings.Contains(raw, firstKey) || strings.Contains(raw, secondKey) ||
			strings.Contains(raw, secondURL) || strings.Contains(raw, "另一个提供商") {
			t.Fatal("public catalog was not flattened or exposed upstream details")
		}
		devRequest(t, web, "POST", "/api/chat/sessions", bob, `{"id":"external","modelSource":"selected","modelId":"side"}`, 201)
		devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"external","sessionId":"external","content":"other provider"}`, 201)
		if raw := devRequest(t, web, "POST", "/api/chat/replies", bob, `{"messageId":"external","sessionId":"external"}`, 200); !strings.Contains(raw, `"reply":"side-model"`) {
			t.Fatal("extra catalog model did not route to its provider")
		}
	})

	t.Run("retain key rotate upstream and finish in-flight reply", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		current := readModelView(t, devRequest(t, web, "GET", adminModelPath, alice, "", 200))
		current = readModelView(t, devRequest(t, web, "PUT", adminModelPath, alice,
			modelUpdate(firstURL, "retained-model", "", current.Revision, catalog), 200))
		if len(current.Providers) != 1 || !current.Providers[0].KeyConfigured {
			t.Fatal("omitting providers dropped an existing provider")
		}
		update := modelUpdate(firstURL, "retained-model", "", current.Revision, catalog)
		for _, p := range []string{
			modelProvider("p2", "新提供商", secondURL, "", alternateCatalog),
			modelProvider("p1", "地址已变", firstURL, "", alternateCatalog),
		} {
			if raw := devRequest(t, web, "PUT", adminModelPath, alice, withModelProviders(update, p), 400); raw != `{"error":"model_key_required"}` {
				t.Fatal("an additional provider retained a key from another ID or URL")
			}
		}
		current = readModelView(t, devRequest(t, web, "PUT", adminModelPath, alice, withModelProviders(update,
			modelProvider("p1", "允许改名", secondURL, "", alternateCatalog)), 200))
		turn(t, web, bob, "hold", "hold reply")
		req, err := http.NewRequest("POST", web.URL+"/api/chat/replies", strings.NewReader(`{"messageId":"hold"}`))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+bob)
		type response struct {
			status int
			body   string
			err    error
		}
		finished := make(chan response, 1)
		go func() {
			resp, err := web.Client().Do(req)
			if err != nil {
				finished <- response{err: err}
				return
			}
			defer resp.Body.Close()
			raw, err := io.ReadAll(resp.Body)
			finished <- response{resp.StatusCode, string(raw), err}
		}()
		defer func() {
			close(resume)
			select {
			case resp := <-finished:
				if resp.err != nil || resp.status != 200 || !strings.Contains(resp.body, `"reply":"retained-model"`) {
					t.Error("in-flight reply failed to finish on its original model")
				}
			case <-time.After(5 * time.Second):
				t.Error("in-flight reply did not finish")
			}
		}()
		select {
		case <-entered:
		case <-time.After(3 * time.Second):
			t.Fatal("upstream did not receive in-flight reply")
		}
		devRequest(t, web, "PUT", adminModelPath, alice, modelUpdate(secondURL, "rotated-model", "", current.Revision, "[]"), 400)
		current = readModelView(t, devRequest(t, web, "PUT", adminModelPath, alice,
			withModelProviders(modelUpdate(secondURL, "rotated-model", secondKey, current.Revision, "[]"),
				modelProvider("p1", "已换址", firstURL, firstKey, strings.ReplaceAll(alternateCatalog, "side-model", "side-model-v2"))), 200))
		savedRevision = current.Revision
		turn(t, web, alice, "stream", "stream reply")
		status, stream, err := householdStream(web, alice, `{"messageId":"stream"}`)
		if err != nil || status != 200 || !strings.Contains(stream, "rotated-model") ||
			!strings.Contains(stream, "event: done") || strings.Contains(stream, secondKey) {
			t.Fatal("stream did not complete on the new model")
		}
		devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"external-stream","sessionId":"external","content":"swapped provider"}`, 201)
		status, extraStream, err := householdStream(web, bob, `{"messageId":"external-stream","sessionId":"external"}`)
		if err != nil || status != 200 || !strings.Contains(extraStream, "side-model-v2") || !strings.Contains(extraStream, "event: done") ||
			strings.Contains(extraStream, firstKey) || strings.Contains(extraStream, secondKey) {
			t.Fatal("extra provider did not stream with its new route")
		}
		devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"removed","sessionId":"selected","content":"read again"}`, 201)
		if raw := devRequest(t, web, "POST", "/api/chat/replies", bob, `{"messageId":"removed","sessionId":"selected"}`, 409); !strings.Contains(raw, "session_model_unavailable") {
			t.Fatal("locked session silently changed model")
		}
		for _, item := range []string{"redirect", "broken"} {
			turn(t, web, alice, item, item+" reply")
			reply(t, web, alice, item, 502, "model_reply_failed")
		}
		if redirected.Load() != 0 {
			t.Fatal("upstream redirect was followed")
		}
		info, err := os.Lstat(path)
		if err != nil || !info.Mode().IsRegular() || info.Mode().Perm() != 0600 {
			t.Fatal("model snapshot is not a mode 0600 regular file")
		}
		raw, err := os.ReadFile(path)
		if err != nil || !strings.Contains(string(raw), secondKey) || !strings.Contains(string(raw), firstKey) {
			t.Fatal("snapshot did not persist both keys")
		}
	})

	t.Run("saved configuration overrides startup and survives disabling management", func(t *testing.T) {
		// Any attempt to read the old startup file would fail.
		missing := filepath.Join(t.TempDir(), "missing.env")
		cfg.modelEnv = &missing
		_, web := startHouseholdServer(t, cfg)
		current := readModelView(t, devRequest(t, web, "GET", adminModelPath, alice, "", 200))
		if !current.KeyConfigured || current.Model != "rotated-model" || current.Revision == savedRevision ||
			len(current.Providers) != 1 || current.Providers[0].ID != "p1" || current.Providers[0].BaseURL != firstURL {
			t.Fatal("restart did not restore the model with a fresh opaque version")
		}
		devRequest(t, web, "PUT", adminModelPath, alice, modelUpdate(secondURL, "stale", "", savedRevision, "[]"), 409)
		turn(t, web, bob, "restart", "after restart")
		reply(t, web, bob, "restart", 200, `"reply":"rotated-model"`)
		devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"external-restart","sessionId":"external","content":"other provider after restart"}`, 201)
		if raw := devRequest(t, web, "POST", "/api/chat/replies", bob, `{"messageId":"external-restart","sessionId":"external"}`, 200); !strings.Contains(raw, `"reply":"side-model-v2"`) {
			t.Fatal("extra provider was not restored")
		}
		update := modelUpdate(secondURL, "rotated-model", "", current.Revision, "[]")
		current = readModelView(t, devRequest(t, web, "PUT", adminModelPath, alice, withModelProviders(update), 200))
		if len(current.Providers) != 0 {
			t.Fatal("removed provider is still present")
		}
		devRequest(t, web, "POST", "/api/chat/messages", bob, `{"id":"external-removed","sessionId":"external","content":"removed provider"}`, 201)
		if raw := devRequest(t, web, "POST", "/api/chat/replies", bob, `{"messageId":"external-removed","sessionId":"external"}`, 409); !strings.Contains(raw, "session_model_unavailable") {
			t.Fatal("a removed additional provider silently fell back to the default")
		}
		update = modelUpdate(secondURL, "rotated-model", "", current.Revision, "[]")
		if raw := devRequest(t, web, "PUT", adminModelPath, alice, withModelProviders(update,
			modelProvider("p1", "重新创建", firstURL, "", alternateCatalog)), 400); raw != `{"error":"model_key_required"}` {
			t.Fatal("deleted provider's key was reused")
		}
		if file, err := os.ReadFile(path); err != nil || strings.Contains(string(file), firstKey) {
			t.Fatal("deleted provider key remained on disk")
		}
		for _, name := range []string{"alice", "bob"} {
			if _, err := os.Lstat(filepath.Join(cfg.dataDir, "household", name, "model-config.json")); !os.IsNotExist(err) {
				t.Fatal("personal model file exists")
			}
		}
		if status := callStatus(t, web, "POST", "/api/auth/logout", alice, ""); status != 204 {
			t.Fatalf("logout returned %d", status)
		}
		devRequest(t, web, "GET", adminModelPath, alice, "", 401)
		devRequest(t, web, "PUT", adminModelPath, alice, "", 401)
	})
	t.Run("disable management only", func(t *testing.T) {
		cfg.modelAdmin = ""
		_, web := startHouseholdServer(t, cfg)
		devRequest(t, web, "GET", adminModelPath, bob, "", 403)
		turn(t, web, bob, "still-routed", "while administration is disabled")
		reply(t, web, bob, "still-routed", 200, `"reply":"rotated-model"`)
	})
}

func householdStream(web *httptest.Server, token, body string) (int, string, error) {
	req, err := http.NewRequest("POST", web.URL+"/api/chat/replies/stream", strings.NewReader(body))
	if err != nil {
		return 0, "", err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := web.Client().Do(req)
	if err != nil {
		return 0, "", err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	return resp.StatusCode, string(raw), err
}

func TestHouseholdModelConfigurationStartupFallback(t *testing.T) {
	dir := t.TempDir()
	envPath := filepath.Join(t.TempDir(), "model.env")
	t.Setenv("ABU_MODEL_API_KEY", "")
	t.Setenv("ABU_MODEL_BASE_URL", "")
	t.Setenv("ABU_MODEL_NAME", "env-model")
	t.Setenv("ABU_MODEL_CATALOG", "")
	if err := os.WriteFile(envPath, []byte("ABU_MODEL_BASE_URL=https://fixture.invalid/v1\nABU_MODEL_API_KEY=synthetic-startup-key\nABU_MODEL_NAME=file-model\n"), 0600); err != nil {
		t.Fatal(err)
	}
	cfg := serverConfig{dataDir: dir, invite: householdInviteFixture, modelEnv: &envPath}
	var alice string
	t.Run("register", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		alice = registerMemberViaServer(t, web, "alice", "a synthetic password")
	})
	t.Run("retain key from startup configuration", func(t *testing.T) {
		cfg.modelAdmin = "alice"
		_, web := startHouseholdServer(t, cfg)
		raw := devRequest(t, web, "GET", adminModelPath, alice, "", 200)
		current := readModelView(t, raw)
		if current.Model != "env-model" || !current.KeyConfigured || strings.Contains(raw, "synthetic-startup-key") {
			t.Fatal("unexpected startup configuration")
		}
		raw = devRequest(t, web, "PUT", adminModelPath, alice, modelUpdate(current.BaseURL, "saved-model", "", current.Revision, "[]"), 200)
		if !readModelView(t, raw).KeyConfigured || strings.Contains(raw, "synthetic-startup-key") {
			t.Fatal("startup key was exposed or lost")
		}
	})
	t.Run("read original single-provider snapshot", func(t *testing.T) {
		path := filepath.Join(dir, "model-config.json")
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(raw, &fields); err != nil {
			t.Fatal(err)
		}
		delete(fields, "providers")
		raw, err = json.Marshal(fields)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, raw, 0600); err != nil {
			t.Fatal(err)
		}
		_, web := startHouseholdServer(t, cfg)
		current := readModelView(t, devRequest(t, web, "GET", adminModelPath, alice, "", 200))
		if current.Model != "saved-model" || !current.KeyConfigured || len(current.Providers) != 0 {
			t.Fatal("single-provider snapshot did not migrate")
		}
	})
	t.Run("reject exposed or linked snapshot", func(t *testing.T) {
		path := filepath.Join(dir, "model-config.json")
		if err := os.Chmod(path, 0644); err != nil {
			t.Fatal(err)
		}
		if _, err := newServer(cfg); err == nil {
			t.Fatal("server loaded a non-private configuration")
		}
		target := filepath.Join(dir, "snapshot.json")
		if err := os.Rename(path, target); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(target, 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(target, path); err != nil {
			t.Fatal(err)
		}
		if _, err := newServer(cfg); err == nil {
			t.Fatal("server followed a configuration symlink")
		}
	})
}

func TestHouseholdModelAdministratorIdentitySurvivesRestart(t *testing.T) {
	cfg := serverConfig{dataDir: t.TempDir(), invite: householdInviteFixture, modelAdmin: "alice"}
	if _, err := newServer(cfg); err == nil {
		t.Fatal("server accepted an administrator who had not registered")
	}

	cfg.modelAdmin = ""
	accountPath := filepath.Join(cfg.dataDir, "household", "accounts.json")
	var before []byte
	var original, recreated string
	t.Run("register original identity", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		registerMemberViaServer(t, web, "anchor", "backup member password")
		var err error
		before, err = os.ReadFile(accountPath)
		if err != nil {
			t.Fatal(err)
		}
		original = registerMemberViaServer(t, web, "alice", "a first synthetic password")
	})
	t.Run("bind original identity", func(t *testing.T) {
		cfg.modelAdmin = "alice"
		_, web := startHouseholdServer(t, cfg)
		devRequest(t, web, "GET", adminModelPath, original, "", 200)
	})
	t.Run("recreate name after restoring older account snapshot", func(t *testing.T) {
		if err := os.WriteFile(accountPath, before, 0600); err != nil {
			t.Fatal(err)
		}
		cfg.modelAdmin = ""
		_, web := startHouseholdServer(t, cfg)
		recreated = registerMemberViaServer(t, web, "alice", "a second synthetic password")
	})
	t.Run("deny recreated identity even at startup", func(t *testing.T) {
		cfg.modelAdmin = "alice"
		_, web := startHouseholdServer(t, cfg)
		devRequest(t, web, "GET", adminModelPath, recreated, "", 403)
		devRequest(t, web, "PUT", adminModelPath, recreated, "", 403)
		devRequest(t, web, "GET", adminModelPath, original, "", 401)
	})
}
