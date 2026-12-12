package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/auth"
)

func TestRealFixtureHouseholdOpenLongTmpDir(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	if binary == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN to run the household open check")
	}
	root := t.TempDir()
	longHome := filepath.Join(root, "h-long-home-path-for-browser-acceptance")
	shortTmp := filepath.Join("/tmp", strings.Repeat("t", 30))
	for _, dir := range []string{longHome, shortTmp} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	t.Cleanup(func() { _ = os.RemoveAll(shortTmp) })
	t.Setenv("HOME", longHome)
	t.Setenv("TMPDIR", shortTmp)

	site := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write([]byte("<html><head><title>Fixture</title></head><body>fixture</body></html>"))
	}))
	defer site.Close()
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: "/usr/bin/chromium",
		AllowedDomains: []string{"fixture.example.org"}, Timeout: 28 * time.Second,
		sandbox: testBrowserSandboxConfig(t), allowPrivate: true,
		proxyTestPort: fmt.Sprint(site.Listener.Addr().(*net.TCPAddr).Port),
		extraArgs:     []string{"--ignore-https-errors"}, googleSearchURL: "https://fixture.example.org/search",
		resolver: func(_ context.Context, host string) ([]net.IP, error) {
			if host != "fixture.example.org" {
				return nil, fmt.Errorf("outside fixture")
			}
			return []net.IP{net.ParseIP("127.0.0.1")}, nil
		},
	}
	data := filepath.Join(root, "data")
	accounts, err := auth.Open(filepath.Join(data, "household", "accounts.json"), auth.Options{Invite: householdTestInvite, Iterations: 1000, SpaceRoot: filepath.Join(data, "household")})
	if err != nil {
		t.Fatal("fixture accounts")
	}
	h, private, err := NewHousehold(HouseholdConfig{Dir: data, Accounts: accounts, Browser: cfg})
	if err != nil {
		t.Fatal("fixture household")
	}
	defer h.Shutdown(context.Background())
	mux := http.NewServeMux()
	mux.Handle("/api/auth/", h.AuthAPI())
	mux.Handle("/api/", private)
	mux.Handle("/", NewHandler())
	web := httptest.NewServer(mux)
	defer web.Close()
	web.Client().Timeout = 20 * time.Second
	token := registerMember(t, &householdEnv{server: web}, "qa_browser_fixture", "temporary isolated browser fixture")
	code, raw, err := householdCall(web.Client(), web.URL, "POST", "/api/browser/identities/ensure", token, "{\"botId\":\"abu\"}")
	if err != nil {
		t.Fatalf("ensure transport: %T", err)
	}
	var identity browserIdentityView
	if code != 200 || json.Unmarshal([]byte(raw), &identity) != nil || identity.ID == "" {
		t.Fatalf("fixture ensure HTTP %d", code)
	}
	code, raw, err = householdCall(web.Client(), web.URL, "POST", "/api/browser/identities/"+identity.ID+"/sessions", token, "{}")
	if err != nil {
		t.Fatalf("open transport: %T", err)
	}
	if code != 201 {
		t.Fatalf("fixture local Open HTTP %d", code)
	}
	var view browserSessionView
	if json.Unmarshal([]byte(raw), &view) != nil || !view.Open {
		t.Fatal("open view invalid")
	}
	h.mu.Lock()
	b := h.spaces["qa_browser_fixture"].space.Browser
	h.mu.Unlock()
	b.mu.Lock()
	runtime := b.sessions[identity.ID].runtime.(*cliBrowserRuntime)
	b.mu.Unlock()
	shared := len(filepath.Join(runtime.tmp, runtime.session+".sock"))
	chrome := len(filepath.Join(runtime.tmp, "org.chromium.Chromium.123456", "SingletonSocket"))
	if shared > 103 || chrome > 103 {
		t.Fatalf("socket path still too long: agent=%d chromium=%d", shared, chrome)
	}
	t.Logf("household open 201; agent_socket=%d chromium_socket=%d", shared, chrome)
}
