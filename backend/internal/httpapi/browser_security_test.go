package httpapi

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

func TestBrowserURLValidationRejectsPrivateAndOffListTargets(t *testing.T) {
	cfg := fakeBrowserConfig()
	allowed := []string{"https://app.example.org/login", "https://sub.example.org/page"}
	for _, raw := range allowed {
		if _, err := cfg.resolveBrowserURL(raw); err != nil {
			t.Fatalf("allowed URL refused %s: %v", raw, err)
		}
	}
	refused := []string{
		"http://127.0.0.1/", "https://localhost/", "https://169.254.169.254/latest/meta-data",
		"https://10.0.0.1/", "https://[::1]/", "https://198.18.1.2/", "file:///etc/passwd", "javascript:alert(1)",
		"https://evil.example.net/", "https://app.example.org:8443/", "https://user:pw@app.example.org/",
		"https://service.internal/", "https://printer.local/",
	}
	for _, raw := range refused {
		if _, err := cfg.resolveBrowserURL(raw); err == nil {
			t.Fatalf("unsafe URL accepted: %s", raw)
		}
	}
}

func TestBrowserDomainRulesRefuseWeakWildcards(t *testing.T) {
	for _, values := range [][]string{{"*"}, {"*.com"}, {"localhost"}, {"127.0.0.1"}, {""}} {
		if _, err := parseDomainRules(values); err == nil {
			t.Fatalf("weak allowlist accepted: %v", values)
		}
	}
}

func TestBrowserCredentialOriginRequiresHTTPSDefaultPort(t *testing.T) {
	if _, _, err := normalizeBrowserLoginURL("http://app.example.org/login"); err == nil {
		t.Fatal("http credential URL accepted")
	}
	if _, _, err := normalizeBrowserLoginURL("https://app.example.org:8443/login"); err == nil {
		t.Fatal("non-default credential port accepted")
	}
	if _, _, err := normalizeBrowserLoginURL("https://app.example.org/login?next=1"); err == nil {
		t.Fatal("query-bearing credential URL accepted")
	}
	origin, url, err := normalizeBrowserLoginURL("https://App.Example/login")
	if err != nil || origin != "https://app.example" || url != "https://App.Example/login" {
		t.Fatalf("unexpected normalisation: %q %q %v", origin, url, err)
	}
}

func TestBrowserProxyRejectsPrivateResolutionAndChecksAllowlist(t *testing.T) {
	rules, _ := parseDomainRules([]string{"example.com"})
	p := &browserProxy{rules: rules, closed: make(chan struct{})}
	p.dialer = func(context.Context, string, string) (net.Conn, error) {
		t.Fatal("private destination was dialed")
		return nil, nil
	}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("10.0.0.5")}, nil
	}
	if _, err := p.dialTarget(context.Background(), "example.com", "443", "https"); err == nil {
		t.Fatal("private address accepted")
	}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("169.254.169.254")}, nil
	}
	if _, err := p.dialTarget(context.Background(), "example.com", "443", "https"); err == nil {
		t.Fatal("metadata address accepted")
	}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("93.184.216.34")}, nil
	}
	if _, err := p.dialTarget(context.Background(), "other.example.org", "443", "https"); err == nil {
		t.Fatal("off-list host accepted")
	}
	if _, err := p.dialTarget(context.Background(), "example.com", "22", "https"); err == nil {
		t.Fatal("non-web port accepted")
	}
}

func TestBrowserFakeIPRangeBoundaries(t *testing.T) {
	inside := []string{"198.18.0.0", "198.18.255.255", "198.19.0.0", "198.19.255.255"}
	for _, raw := range inside {
		if !browserFakeIP(net.ParseIP(raw)) {
			t.Fatalf("%s should be in 198.18.0.0/15", raw)
		}
		if browserPrivateIP(net.ParseIP(raw)) {
			t.Fatalf("%s should not be a private/forbidden address", raw)
		}
	}
	for _, raw := range []string{"198.17.255.255", "198.20.0.0", "100.64.0.1", "127.0.0.1"} {
		if browserFakeIP(net.ParseIP(raw)) {
			t.Fatalf("%s should not be Fake IP", raw)
		}
	}
}

func TestBrowserProxyFakeIPRequiresExplicitDeploymentFlag(t *testing.T) {
	rules, _ := parseDomainRules([]string{"example.com"})
	dialed := ""
	p := &browserProxy{rules: rules, closed: make(chan struct{})}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("198.18.1.2")}, nil
	}
	p.dialer = func(_ context.Context, _, address string) (net.Conn, error) {
		dialed = address
		client, server := net.Pipe()
		server.Close()
		return client, nil
	}
	if _, err := p.dialTarget(context.Background(), "example.com", "443", "https"); err == nil {
		t.Fatal("Fake IP accepted without deployment flag")
	}
	p.allowFakeIP = true
	conn, err := p.dialTarget(context.Background(), "example.com", "443", "https")
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if dialed != "198.18.1.2:443" {
		t.Fatalf("dialed %q", dialed)
	}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("198.18.1.2"), net.ParseIP("127.0.0.1")}, nil
	}
	if _, err := p.dialTarget(context.Background(), "example.com", "443", "https"); err == nil {
		t.Fatal("mixed answer containing loopback accepted")
	}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("198.18.1.2"), net.ParseIP("10.0.0.1")}, nil
	}
	if _, err := p.dialTarget(context.Background(), "example.com", "443", "https"); err == nil {
		t.Fatal("mixed answer containing private address accepted")
	}
	if _, err := p.dialTarget(context.Background(), "other.example", "443", "https"); err == nil || dialed != "198.18.1.2:443" {
		t.Fatal("non-allowlisted Fake IP host accepted")
	}
}

func TestBrowserProxyDialsTheCheckedIP(t *testing.T) {
	rules, _ := parseDomainRules([]string{"example.com"})
	p := &browserProxy{rules: rules, closed: make(chan struct{})}
	p.resolver = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("93.184.216.34")}, nil
	}
	var dialed string
	p.dialer = func(_ context.Context, network, address string) (net.Conn, error) {
		dialed = address
		client, server := net.Pipe()
		server.Close()
		return client, nil
	}
	conn, err := p.dialTarget(context.Background(), "example.com", "443", "https")
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if dialed != "93.184.216.34:443" {
		t.Fatalf("dialed %q instead of the checked IP", dialed)
	}
}

func TestBrowserDisabledKeepsOtherRoutesAvailable(t *testing.T) {
	dir := t.TempDir()
	bots, err := NewBots(dir+"/bots.json", "")
	if err != nil {
		t.Fatal(err)
	}
	b := newBrowser(dir, "", bots, nil, &BrowserConfig{Enabled: false, Reason: "browser_not_configured"}, false)
	defer b.Shutdown(context.Background())
	status, body := browserDo(t, b, "GET", "/api/browser", nil)
	if status != 503 || !strings.Contains(string(body), "browser_disabled") {
		t.Fatalf("disabled browser did not report clearly: %d %s", status, body)
	}
}

func TestBrowserHandoverExpiryUnblocksTheQueue(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	browserGrant(t, b, "default", defaultBotID, true)
	b.handoverTTL = 50 * time.Millisecond
	status, body := browserTaskCreate(t, b, "default", "task-a", defaultBotID, "needs a person")
	if status != 201 {
		t.Fatalf("task a: %d %s", status, body)
	}
	status, body = browserTaskCreate(t, b, "default", "task-c", defaultBotID, "queued behind a")
	if status != 201 {
		t.Fatalf("task c: %d %s", status, body)
	}
	browserWait(t, "task a waiting", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskWaiting
	})
	second, _ := b.store.task("task-c")
	if second.Status != browserTaskQueued {
		t.Fatalf("queued task ran during handover: %s", second.Status)
	}
	browserWait(t, "task a expired", func() bool {
		task, ok := b.store.task("task-a")
		return ok && task.Status == browserTaskInterrupted && task.Error == "handover_expired"
	})
	browserWait(t, "task c takes its turn", func() bool {
		task, ok := b.store.task("task-c")
		return ok && task.Status == browserTaskWaiting
	})
}
