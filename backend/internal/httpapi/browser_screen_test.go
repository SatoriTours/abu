package httpapi

import (
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestBrowserReopenDoesNotReuseControlIdentity(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	first := browserOpenSession(t, b, "default", "https://app.example.org/login")
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/close", map[string]any{
		"generation": first.Generation, "token": first.Token,
	})
	if status != http.StatusOK {
		t.Fatalf("close: %d %s", status, body)
	}
	second := browserOpenSession(t, b, "default", "https://app.example.org/login")
	if second.Generation <= first.Generation || second.Token == first.Token {
		t.Fatalf("reopen reused control identity: first=%+v second=%+v", first, second)
	}
	status, body = browserDo(t, b, http.MethodPost, "/api/browser/identities/default/input", map[string]any{
		"generation": first.Generation, "token": first.Token, "action": "type", "text": "stale",
	})
	if status != http.StatusConflict {
		t.Fatalf("old control accepted after reopen: %d %s", status, body)
	}
}

func TestBrowserScreenRequiresCurrentControlToken(t *testing.T) {
	b, _, _ := newFakeBrowser(t, &fakeBrowserModel{})
	defer b.Shutdown(context.Background())
	browserIdentityCreate(t, b, "default")
	view := browserOpenSession(t, b, "default", "https://app.example.org/login")
	base := "/api/browser/identities/default/screen?generation=" + itoa(view.Generation)
	if status, _ := browserDo(t, b, http.MethodGet, base, nil); status != http.StatusConflict {
		t.Fatalf("screen without token: %d", status)
	}
	if status, _ := browserDo(t, b, http.MethodGet, base+"&token="+view.Token, nil); status != http.StatusOK {
		t.Fatalf("screen with token: %d", status)
	}
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/release", map[string]any{
		"generation": view.Generation, "token": view.Token,
	}); status != http.StatusOK {
		t.Fatalf("release: %d %s", status, body)
	}
	if status, _ := browserDo(t, b, http.MethodGet, base+"&token="+view.Token, nil); status != http.StatusConflict {
		t.Fatalf("stale screen accepted: %d", status)
	}
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities/default/claim", map[string]any{"generation": view.Generation, "force": true})
	if status != http.StatusOK {
		t.Fatalf("claim: %d %s", status, body)
	}
	var claimed browserSessionJSON
	if err := jsonUnmarshal(body, &claimed); err != nil {
		t.Fatal(err)
	}
	if status, _ := browserDo(t, b, http.MethodGet, "/api/browser/identities/default/screen?generation="+itoa(view.Generation)+"&token="+view.Token, nil); status != http.StatusConflict {
		t.Fatalf("old screen accepted: %d", status)
	}
	if status, _ := browserDo(t, b, http.MethodGet, "/api/browser/identities/default/screen?generation="+itoa(claimed.Generation)+"&token="+claimed.Token, nil); status != http.StatusOK {
		t.Fatalf("fresh screen rejected: %d", status)
	}
}

func TestBrowserSandboxFailsClosedWhenEgressIsReachable(t *testing.T) {
	for _, path := range []string{"/usr/bin/bwrap", "/usr/bin/socat"} {
		if info, err := os.Stat(path); err != nil || info.Mode().Perm()&0111 == 0 {
			t.Skip("bwrap and socat are required")
		}
	}
	cfg := testBrowserSandboxConfig(t)
	cfg.probe = "127.0.0.1:18080"
	root := t.TempDir()
	if err := os.Chmod(root, 0700); err != nil {
		t.Fatal(err)
	}
	proxy := filepath.Join(t.TempDir(), "proxy.sock")
	runner, err := newSandboxRunner(cfg, "fail-closed", "/bin/true", proxy, root)
	if err != nil {
		t.Fatal(err)
	}
	defer runner.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if _, err := runner.Run(ctx, []string{}, "/bin/true", nil, nil); err == nil {
		t.Fatal("sandbox with reachable direct egress was accepted")
	}
}

func TestBrowserSandboxBlocksDirectEgress(t *testing.T) {
	for _, path := range []string{"/usr/bin/bwrap", "/usr/bin/socat"} {
		if info, err := os.Stat(path); err != nil || info.Mode().Perm()&0111 == 0 {
			t.Skip("bwrap and socat are required")
		}
	}
	cfg := testBrowserSandboxConfig(t)
	cfg.probe = "1.1.1.1:443"
	root := t.TempDir()
	if err := os.Chmod(root, 0700); err != nil {
		t.Fatal(err)
	}
	proxy := filepath.Join(t.TempDir(), "proxy.sock")
	runner, err := newSandboxRunner(cfg, "direct-egress", "/bin/true", proxy, root)
	if err != nil {
		t.Fatal(err)
	}
	defer runner.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if _, err := runner.Run(ctx, []string{}, "/bin/true", nil, nil); err != nil {
		t.Fatalf("sandbox failed its direct-egress check: %v", err)
	}
}

func jsonUnmarshal(raw []byte, value any) error {
	return json.Unmarshal(raw, value)
}
