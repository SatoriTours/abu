package httpapi

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

var browserHexKey = regexp.MustCompile(`^[0-9a-f]{64}$`)

func browserKeyFile(profileRoot, root, identityID string) string {
	return filepath.Join(profileRoot, "keys", "k-"+browserIdentityHash("key|", root, identityID)+".key")
}

// loadOrCreateBrowserKey keeps the vault key outside the persistent profile directory. The
// key file is owner-only and its seat is a separate subtree, so a profile backup never
// contains the material that decrypts saved credentials.
func loadOrCreateBrowserKey(profileRoot, root, identityID string) (string, error) {
	if err := ensureOwnerDir(filepath.Join(profileRoot, "keys")); err != nil {
		return "", err
	}
	path := browserKeyFile(profileRoot, root, identityID)
	info, err := os.Lstat(path)
	if err == nil {
		if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() > 128 {
			return "", errors.New("browser key file is not owner-only")
		}
		raw, err := os.ReadFile(path)
		if err != nil {
			return "", err
		}
		key := strings.TrimSpace(string(raw))
		if !browserHexKey.MatchString(key) {
			return "", errors.New("invalid browser key file")
		}
		return key, nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	var raw [32]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", err
	}
	key := hex.EncodeToString(raw[:])
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return "", err
	}
	if _, err = f.WriteString(key + "\n"); err != nil {
		f.Close()
		return "", err
	}
	if err = f.Sync(); err != nil {
		f.Close()
		return "", err
	}
	if err = f.Close(); err != nil {
		return "", err
	}
	return key, nil
}

// ensureBrowserPolicy writes the static action policy. Page code cannot call eval, download,
// upload or network control through this server, and the policy enforces it below the server.
func ensureBrowserPolicy(root string) (string, error) {
	path := filepath.Join(root, "policy.json")
	body := `{"default":"allow","deny":["eval","download","upload","network"]}` + "\n"
	if err := writeOwnerFile(path, []byte(body)); err != nil {
		return "", err
	}
	return path, nil
}

// ensureBrowserInitScript disables WebRTC peer connections in page JavaScript. The egress proxy
// remains the authoritative boundary; this closes a cheap UDP path around it.
func ensureBrowserInitScript(root string) (string, error) {
	path := filepath.Join(root, "no-webrtc.js")
	body := `(() => { try { Object.defineProperty(window, 'RTCPeerConnection', { value: undefined, configurable: false }); Object.defineProperty(window, 'webkitRTCPeerConnection', { value: undefined, configurable: false }); } catch (e) {} })();` + "\n"
	if err := writeOwnerFile(path, []byte(body)); err != nil {
		return "", err
	}
	return path, nil
}

func writeOwnerFile(path string, body []byte) error {
	if err := ensureOwnerDir(filepath.Dir(path)); err != nil {
		return err
	}
	info, err := os.Lstat(path)
	if err == nil {
		if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
			return errors.New("browser support file is not owner-only")
		}
		raw, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if string(raw) == string(body) {
			return nil
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0600)
	if err != nil {
		return err
	}
	if _, err = f.Write(body); err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	return err
}

func (b *Browser) vaultEnv(identityID string) ([]string, string, error) {
	if err := ensureBrowserDirs(b.root, identityID); err != nil {
		return nil, "", err
	}
	home, err := browserHomeLocation(b.profileRoot, b.root, identityID)
	if err != nil {
		return nil, "", err
	}
	key, err := loadOrCreateBrowserKey(b.profileRoot, b.root, identityID)
	if err != nil {
		return nil, "", err
	}
	return []string{
		"HOME=" + home,
		"TMPDIR=" + browserTmpDir(b.root, identityID),
		"AGENT_BROWSER_ENCRYPTION_KEY=" + key,
		"AGENT_BROWSER_NO_VERSION_CHECK=1",
		"LANG=C.UTF-8", "LC_ALL=C.UTF-8", "TZ=UTC",
		"PATH=/usr/local/bin:/usr/bin:/bin",
	}, key, nil
}

// saveUpstreamCredential writes the password only to the upstream vault over stdin. The
// password never appears in argv, logs, task snapshots, screenshots or chat records.
func (b *Browser) saveUpstreamCredential(ctx context.Context, identityID, name, loginURL, username, password string) error {
	env, _, err := b.vaultEnv(identityID)
	if err != nil {
		return err
	}
	// The batch payload carries the account name and password over stdin only. The command
	// array is omitted from upstream output, and no credential value enters argv.
	return runBrowserBatch(ctx, b.runner, env, b.cfg.Binary, nil, [][]string{{
		"auth", "save", name,
		"--url", loginURL,
		"--username", username,
		"--password", password,
	}})
}

func (b *Browser) deleteUpstreamCredential(ctx context.Context, identityID, name string) error {
	env, _, err := b.vaultEnv(identityID)
	if err != nil {
		return err
	}
	_, err = b.runner.Run(ctx, env, b.cfg.Binary, []string{"--json", "auth", "delete", name}, nil)
	return err
}
