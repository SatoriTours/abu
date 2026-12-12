package httpapi

import (
	"bytes"
	"context"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRealBrowserCredentialVaultEncryptsAndDeletes(t *testing.T) {
	binary := strings.TrimSpace(os.Getenv("ABU_BROWSER_REAL_BIN"))
	chromium := strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if binary == "" || chromium == "" {
		t.Skip("set ABU_BROWSER_REAL_BIN and ABU_BROWSER_CHROMIUM to run the real vault check")
	}
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	bots, err := NewBots(filepath.Join(dir, "bots.json"), "")
	if err != nil {
		t.Fatal(err)
	}
	rules, err := parseDomainRules([]string{"example.com"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := &BrowserConfig{
		Enabled: true, Binary: binary, Chromium: chromium,
		AllowedDomains: []string{"example.com"}, rules: rules,
		MaxSteps: 1, Timeout: 30 * time.Second,
	}
	b := newBrowser(dir, "", bots, nil, cfg, false)
	if b.disabledReason != "" {
		t.Fatalf("browser disabled: %s", b.disabledReason)
	}
	defer b.Shutdown(context.Background())
	if status, body := browserDo(t, b, http.MethodPost, "/api/browser/identities", map[string]any{"id": "default", "name": "默认"}); status != http.StatusCreated {
		t.Fatalf("identity: %d %s", status, body)
	}
	browserGrant(t, b, "default", defaultBotID, true)

	const password = "real-vault-secret-42"
	status, body := browserDo(t, b, http.MethodPost, "/api/browser/credentials", map[string]any{
		"identityId": "default", "name": "realvault", "url": "https://example.com/login",
		"username": "person@example.com", "password": password, "bots": []string{defaultBotID},
	})
	if status != http.StatusCreated {
		t.Fatalf("save: %d %s", status, body)
	}
	if bytes.Contains(body, []byte(password)) || bytes.Contains(body, []byte("person@example.com")) {
		t.Fatalf("credential leaked in response: %s", body)
	}
	home, err := browserHomeLocation(b.profileRoot, b.root, "default")
	if err != nil {
		t.Fatal(err)
	}
	authDir := filepath.Join(home, ".agent-browser", "auth")
	files, err := filepath.Glob(filepath.Join(authDir, "*.json"))
	if err != nil || len(files) == 0 {
		t.Fatalf("upstream vault file missing: %v %v", files, err)
	}
	for _, file := range files {
		raw, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		if bytes.Contains(raw, []byte(password)) || bytes.Contains(raw, []byte("person@example.com")) {
			t.Fatalf("upstream vault stored plaintext: %s", file)
		}
	}
	keyPath := browserKeyFile(b.profileRoot, b.root, "default")
	info, err := os.Stat(keyPath)
	if err != nil || info.Mode().Perm() != 0600 || strings.HasPrefix(keyPath, b.root) {
		t.Fatalf("vault key is not separated and owner-only: %s %v", keyPath, err)
	}
	if status, body := browserDo(t, b, http.MethodDelete, "/api/browser/credentials/realvault?identityId=default", nil); status != http.StatusOK {
		t.Fatalf("delete: %d %s", status, body)
	}
	if files, _ := filepath.Glob(filepath.Join(authDir, "*.json")); len(files) != 0 {
		t.Fatalf("upstream vault entry remained after delete: %v", files)
	}
}
