package httpapi

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/mail"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

const (
	gmailCallbackPath = "/oauth/gmail/callback"
	gmailScope        = "https://www.googleapis.com/auth/gmail.readonly"
	googleAuthorize   = "https://accounts.google.com/o/oauth2/v2/auth"
	googleToken       = "https://oauth2.googleapis.com/token"
	googleRevoke      = "https://oauth2.googleapis.com/revoke"
	gmailMe           = "https://gmail.googleapis.com/gmail/v1/users/me/"
)

type GmailConfig struct {
	transport                        http.RoundTripper // internal transport seam; never decoded from administrator configuration
	clientID, secret, redirect, host string
	aead                             cipher.AEAD
}

var gmailClientID = regexp.MustCompile(`^[A-Za-z0-9._-]{1,512}$`)
var badGmailConfig = errors.New("invalid private Gmail configuration")

func readPrivateFile(path string, max int64) ([]byte, error) {
	invalid := errors.New("invalid private file")
	info, e := os.Lstat(path)
	if e != nil {
		return nil, e
	}
	if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() > max {
		return nil, invalid
	}
	f, e := os.Open(path)
	if e != nil {
		return nil, e
	}
	defer f.Close()
	actual, e := f.Stat()
	if e != nil || !os.SameFile(info, actual) {
		return nil, invalid
	}
	raw, e := io.ReadAll(io.LimitReader(f, max+1))
	if e != nil || int64(len(raw)) > max {
		return nil, invalid
	}
	return raw, nil
}

// LoadGmailConfig has no configurable provider/token URL. Only an explicitly selected
// owner-private local config enables the integration; other household features don't need it.
func LoadGmailConfig(path string) (*GmailConfig, error) {
	if path == "" {
		return nil, nil
	}
	raw, e := readPrivateFile(path, 8192)
	if e != nil || exactTodoObject(raw, "clientId", "clientSecret", "redirectUri", "encryptionKey") == nil {
		return nil, badGmailConfig
	}
	var f struct{ ClientID, ClientSecret, RedirectURI, EncryptionKey string }
	if json.Unmarshal(raw, &f) != nil || !gmailClientID.MatchString(f.ClientID) || !gmailOpaque(f.ClientSecret, 2048) {
		return nil, badGmailConfig
	}
	u, e := url.Parse(f.RedirectURI)
	if e != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.Path != gmailCallbackPath || u.RawPath != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || strings.ContainsAny(f.RedirectURI, "#\\") {
		return nil, badGmailConfig
	}
	if p := u.Port(); p != "" {
		n, e := strconv.Atoi(p)
		if e != nil || n < 1 || n > 65535 {
			return nil, badGmailConfig
		}
	}
	key, e := base64.StdEncoding.Strict().DecodeString(f.EncryptionKey)
	if e != nil || len(key) != 32 {
		return nil, badGmailConfig
	}
	block, e := aes.NewCipher(key)
	if e != nil {
		return nil, badGmailConfig
	}
	aead, e := cipher.NewGCM(block)
	if e != nil {
		return nil, badGmailConfig
	}
	return &GmailConfig{clientID: f.ClientID, secret: f.ClientSecret, redirect: f.RedirectURI, host: u.Host, aead: aead}, nil
}
func gmailOpaque(s string, max int) bool {
	if len(s) == 0 || len(s) > max {
		return false
	}
	for _, r := range s {
		if r < 0x21 || r > 0x7e {
			return false
		}
	}
	return true
}
func gmailEmail(s string) bool {
	if len(s) > 254 || strings.ContainsAny(s, "\r\n") || !gmailOpaque(s, 254) {
		return false
	}
	a, e := mail.ParseAddress(s)
	return e == nil && a.Address == s && a.Name == ""
}
func gmailRandom() string {
	var raw [32]byte
	rand.Read(raw[:])
	return base64.RawURLEncoding.EncodeToString(raw[:])
}
func (c *GmailConfig) seal(aad string, raw []byte) string {
	nonce := make([]byte, c.aead.NonceSize())
	rand.Read(nonce)
	return base64.RawURLEncoding.EncodeToString(c.aead.Seal(nonce, nonce, raw, []byte(aad)))
}
func (c *GmailConfig) open(aad, s string) ([]byte, error) {
	b, e := base64.RawURLEncoding.DecodeString(s)
	n := c.aead.NonceSize()
	if e != nil || len(b) < n+c.aead.Overhead() {
		return nil, badGmailConfig
	}
	return c.aead.Open(nil, b[:n], b[n:], []byte(aad))
}

type gmailCredential struct {
	Email     string `json:"email"`
	Refresh   string `json:"refresh,omitempty"`
	ID        string `json:"id"`
	Reconnect bool   `json:"reconnect,omitempty"`
}

func (g *gmailService) vaultPath(name string) (string, error) {
	parent := filepath.Join(g.h.dir, "household")
	for _, dir := range []string{parent, filepath.Join(parent, name)} {
		info, e := os.Lstat(dir)
		if os.IsNotExist(e) {
			continue
		}
		if e != nil || !info.IsDir() {
			return "", badGmailConfig
		}
	}
	return filepath.Join(parent, name, "gmail.enc"), nil
}
func (g *gmailService) load(name string) (gmailCredential, error) {
	var v gmailCredential
	path, e := g.vaultPath(name)
	if e != nil {
		return v, e
	}
	b, e := readPrivateFile(path, 16384)
	if errors.Is(e, os.ErrNotExist) {
		return v, nil
	}
	if e != nil {
		return v, e
	}
	var sealed string
	if json.Unmarshal(bytes.TrimSpace(b), &sealed) != nil {
		return v, badGmailConfig
	}
	raw, e := g.cfg.open("abu:gmail:v1:"+name, sealed)
	if e != nil || json.Unmarshal(raw, &v) != nil || !gmailEmail(v.Email) || len(v.ID) != 43 || !gmailOpaque(v.Refresh, 4096) {
		return gmailCredential{}, badGmailConfig
	}
	return v, nil
}
func (g *gmailService) save(name string, v gmailCredential) error {
	path, e := g.vaultPath(name)
	if e != nil {
		return e
	}
	raw, e := json.Marshal(v)
	if e != nil {
		return e
	}
	if e = saveJSONSnapshot(path, ".gmail-*", g.cfg.seal("abu:gmail:v1:"+name, raw)); e != nil {
		return e
	}
	if e = syncDirectory(filepath.Dir(path)); e != nil {
		return e
	}
	return syncDirectory(filepath.Dir(filepath.Dir(path)))
}
func (g *gmailService) unlink(name string) error {
	path, e := g.vaultPath(name)
	if e != nil {
		return e
	}
	e = os.Remove(path)
	if errors.Is(e, os.ErrNotExist) {
		return nil
	}
	if e != nil {
		return e
	}
	return syncDirectory(filepath.Dir(path))
}
