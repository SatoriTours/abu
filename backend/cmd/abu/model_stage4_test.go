package main

import (
	"crypto/x509"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestStage4AdminProbeAndUsage(t *testing.T) {
	const key = "fixture-admin-stage4-only"
	var requests atomic.Int32
	var fail atomic.Bool
	upstream := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("Authorization") != "Bearer "+key {
			t.Error("expected synthetic provider credential")
		}
		if r.Method == "GET" && r.URL.Path == "/v1/models" {
			fmt.Fprintf(w, `{"data":[{"id":"discovered"},{"id":%q}]}`, key)
			return
		}
		var body struct {
			Model    string
			Messages []struct{ Content string }
		}
		if r.URL.Path != "/v1/chat/completions" || json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) == 0 {
			t.Error("wrong synthetic request")
			w.WriteHeader(400)
			return
		}
		if body.Model == "unsaved" && body.Messages[0].Content != "Reply with the single word OK." {
			t.Error("connection test included non-fixture prompt")
		}
		if fail.Load() {
			w.WriteHeader(429)
			fmt.Fprint(w, key)
			return
		}
		fmt.Fprint(w, `{"usage":{"prompt_tokens":101,"completion_tokens":19},"choices":[{"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}`)
	}))
	t.Cleanup(upstream.Close)
	previous := http.DefaultTransport
	transport := previous.(*http.Transport).Clone()
	transport.TLSClientConfig = upstream.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	transport.TLSClientConfig.RootCAs = x509.NewCertPool()
	transport.TLSClientConfig.RootCAs.AddCert(upstream.Certificate())
	http.DefaultTransport = transport
	t.Cleanup(func() { http.DefaultTransport = previous; transport.CloseIdleConnections() })
	cfg := serverConfig{dataDir: t.TempDir(), invite: householdInviteFixture}
	var admin, member string
	t.Run("prepare synthetic accounts", func(t *testing.T) {
		_, web := startHouseholdServer(t, cfg)
		admin = registerMemberViaServer(t, web, "alice", "correct horse")
		member = registerMemberViaServer(t, web, "bob", "battery staple")
	})
	if t.Failed() {
		return
	}
	cfg.modelAdmin = "alice"
	_, web := startHouseholdServer(t, cfg)
	saved := readModelView(t, devRequest(t, web, "GET", adminModelPath, admin, "", 200))
	probe := func(url, secret, operation string, confirmed bool) string {
		return fmt.Sprintf(`{"revision":%q,"providerId":"","baseUrl":%q,"model":"unsaved","apiKey":%q,"operation":%q,"confirm":%t}`,
			saved.Revision, url, secret, operation, confirmed)
	}
	path := adminModelPath + "/probe"
	url := upstream.URL + "/v1"
	devRequest(t, web, "POST", path, member, probe(url, key, "test", true), 403)
	devRequest(t, web, "POST", path, admin, probe(url, key, "test", false), 400)
	if requests.Load() != 0 {
		t.Fatal("request before authorization and confirmation")
	}
	devRequest(t, web, "POST", path, admin, probe(url, key, "test", true), 200)
	out := devRequest(t, web, "POST", path, admin, probe(url, key, "discover", true), 200)
	if !strings.Contains(out, "discovered") || strings.Contains(out, key) {
		t.Fatalf("wrong discovery reply: %s", out)
	}
	if got := readModelView(t, devRequest(t, web, "GET", adminModelPath, admin, "", 200)); got.Revision != saved.Revision || got.KeyConfigured {
		t.Fatal("probe implicitly saved the draft")
	}
	saved = readModelView(t, devRequest(t, web, "PUT", adminModelPath, admin, modelUpdate(url, "alpha", key, saved.Revision, "[]"), 200))
	devRequest(t, web, "POST", path, admin, probe(url+"-changed", "", "test", true), 400)
	devRequest(t, web, "POST", path, admin, probe(url+"-changed", key, "test", true), 400)
	newProvider := strings.Replace(probe(url+"-changed", key, "test", true), `"providerId":""`, `"providerId":"new-provider"`, 1)
	devRequest(t, web, "POST", path, admin, newProvider, 400)
	withProvider := strings.TrimSuffix(modelUpdate(url, "alpha", "", saved.Revision, "[]"), "}") +
		fmt.Sprintf(`,"providers":[{"id":"new-provider","name":"Fixture","baseUrl":%q,"apiKey":%q,"catalog":[{"id":"extra","name":"Extra","model":"extra","vision":false}]}]}`, url+"-changed", key)
	if reply := devRequest(t, web, "PUT", adminModelPath, admin, withProvider, 400); !strings.Contains(reply, "model_key_required") {
		t.Fatal("saving a new provider with a different endpoint should reject the old key")
	}
	devRequest(t, web, "POST", path, admin, probe(url, "", "test", true), 200)
	fail.Store(true)
	out = devRequest(t, web, "POST", path, admin, probe(url, "", "test", true), 502)
	if strings.Contains(out, key) {
		t.Fatal("error echoed the key")
	}
	fail.Store(false)
	const finance = "/api/admin/model-finance"
	devRequest(t, web, "GET", finance, member, "", 403)
	var budget struct{ Revision string }
	if json.Unmarshal([]byte(devRequest(t, web, "GET", finance, admin, "", 200)), &budget) != nil {
		t.Fatal("bad budget fixture")
	}
	body := fmt.Sprintf(`{"revision":%q,"currency":"CNY","daily":100,"monthly":100,"rates":[{"modelId":"","input":1000000,"output":3000000,"context":2048}]}`, budget.Revision)
	devRequest(t, web, "PUT", finance, admin, body, 200)
	devRequest(t, web, "PUT", finance, admin, body, 409)
	devRequest(t, web, "POST", "/api/chat/messages", member, `{"id":"ordinary","content":"isolated plaintext"}`, 201)
	devRequest(t, web, "POST", "/api/chat/replies", member, `{"messageId":"ordinary"}`, 200)
	out = devRequest(t, web, "GET", "/api/model-usage?botId=abu&sessionId=default", member, "", 200)
	if !strings.Contains(out, `"dailyExceeded":true`) || !strings.Contains(out, `"micros":158`) ||
		!strings.Contains(out, `"remaining":1947`) || strings.Contains(out, "isolated plaintext") || strings.Contains(out, "unsaved") {
		t.Fatalf("wrong member usage: %s", out)
	}
	out = devRequest(t, web, "GET", finance+"/usage", admin, "", 200)
	if !strings.Contains(out, `"used":158`) || !strings.Contains(out, `"purpose":"test"`) || strings.Contains(out, key) {
		t.Fatalf("admin totals wrong: %s", out)
	}
	var latest struct{ Revision string }
	if json.Unmarshal([]byte(devRequest(t, web, "GET", finance, admin, "", 200)), &latest) != nil {
		t.Fatal("bad known finance fixture")
	}
	devRequest(t, web, "PUT", adminModelPath, admin, modelUpdate(url, "beta", "", saved.Revision, "[]"), 200)
	devRequest(t, web, "PUT", finance, admin, strings.Replace(body, budget.Revision, latest.Revision, 1), 409)
	out = devRequest(t, web, "GET", finance, admin, "", 200)
	if !strings.Contains(out, `"rates":[]`) {
		t.Fatalf("old destination fees are still shown: %s", out)
	}
	out = devRequest(t, web, "GET", finance+"/usage", admin, "", 200)
	if !strings.Contains(out, `"used":158`) {
		t.Fatal("historical fee changed with provider")
	}

}
