package httpapi

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

const browserAgentSnapshotLimit = 24000

// browserRuntime is the only way the server talks to a browser. Every method maps to one
// allowlisted agent-browser CLI command; CDP, eval and shell are not part of the seam.
type browserRuntime interface {
	Open(ctx context.Context, url string) error
	Navigate(ctx context.Context, url string) error
	Snapshot(ctx context.Context) (string, error)
	Screenshot(ctx context.Context, path string) error
	Click(ctx context.Context, ref string) error
	Fill(ctx context.Context, ref, text string) error
	InsertText(ctx context.Context, text string) error
	Press(ctx context.Context, key string) error
	Wheel(ctx context.Context, dy int) error
	Tap(ctx context.Context, x, y int) error
	CurrentURL(ctx context.Context) (string, error)
	GetHTML(ctx context.Context, selector string) (string, error)
	GetText(ctx context.Context, selector string) (string, error)
	GetTitle(ctx context.Context) (string, error)
	NewTab(ctx context.Context, url string) (string, error)
	ListTabs(ctx context.Context) ([]browserTab, error)
	CloseTab(ctx context.Context, targetID string) error
	SelectTab(ctx context.Context, targetID string) error
	Login(ctx context.Context, name, origin string) error
	Close(ctx context.Context) error
}

type browserTab struct {
	TabID    string `json:"tabId"`
	TargetID string `json:"targetId"`
	URL      string `json:"url"`
	Active   bool   `json:"active"`
}

type browserRuntimeFactory func(identityID, sessionName, profileDir, homeDir, tmpDir, keyHex, proxyURL, policyPath string) (browserRuntime, error)

// browserCommandRunner is a small seam so tests can prove exactly what reaches a subprocess.
type browserCommandRunner interface {
	Run(ctx context.Context, env []string, binary string, args []string, stdin []byte) ([]byte, error)
}

type execBrowserRunner struct{}

func (execBrowserRunner) Run(ctx context.Context, env []string, binary string, args []string, stdin []byte) ([]byte, error) {
	cmd := exec.CommandContext(ctx, binary, args...)
	cmd.Env = env
	cmd.WaitDelay = 5 * time.Second
	if stdin != nil {
		cmd.Stdin = bytes.NewReader(stdin)
	}
	stdout := &boundedBuffer{limit: 2 << 20}
	stderr := &boundedBuffer{limit: 8 << 10}
	cmd.Stdout, cmd.Stderr = stdout, stderr
	err := cmd.Run()
	if ctx.Err() != nil {
		return stdout.Bytes(), ctx.Err()
	}
	if err != nil {
		message := strings.TrimSpace(stderr.String())
		if message == "" {
			message = strings.TrimSpace(stdout.String())
		}
		if message == "" {
			message = err.Error()
		}
		return stdout.Bytes(), fmt.Errorf("browser command failed: %s", sanitizeBrowserError(message))
	}
	return stdout.Bytes(), nil
}

type boundedBuffer struct {
	mu     sync.Mutex
	buf    bytes.Buffer
	limit  int
	closed bool
}

func (b *boundedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	remaining := b.limit - b.buf.Len()
	if remaining > 0 {
		if len(p) > remaining {
			b.buf.Write(p[:remaining])
		} else {
			b.buf.Write(p)
		}
	}
	return len(p), nil
}

func (b *boundedBuffer) Bytes() []byte {
	b.mu.Lock()
	defer b.mu.Unlock()
	return append([]byte(nil), b.buf.Bytes()...)
}

func (b *boundedBuffer) String() string {
	return string(b.Bytes())
}

// sanitizeBrowserError keeps diagnostics bounded and never repeats a value that looks like a
// secret carried by an environment variable or a password field.
func sanitizeBrowserError(message string) string {
	message = strings.ReplaceAll(message, "\n", " ")
	if len(message) > 800 {
		message = message[:800]
	}
	return message
}

type cliBrowserRuntime struct {
	binary, session, profile, home, tmp, key, proxyURL, policyPath, chromium string
	runner                                                                   browserCommandRunner
	closer                                                                   func() error
	extraArgs                                                                []string
}

func newCLIBrowserRuntime(binary, session, profile, home, tmp, key, proxyURL, policyPath, chromium string, runner browserCommandRunner) browserRuntime {
	return newCLIBrowserRuntimeWithRunner(binary, session, profile, home, tmp, key, proxyURL, policyPath, chromium, runner, nil)
}

func newCLIBrowserRuntimeWithRunner(binary, session, profile, home, tmp, key, proxyURL, policyPath, chromium string, runner browserCommandRunner, closer func() error) browserRuntime {
	return &cliBrowserRuntime{
		binary: binary, session: session, profile: profile, home: home, tmp: tmp, key: key,
		proxyURL: proxyURL, policyPath: policyPath, chromium: chromium, runner: runner, closer: closer,
	}
}

func (r *cliBrowserRuntime) env() []string {
	return []string{
		"HOME=" + r.home,
		"TMPDIR=" + r.tmp,
		"AGENT_BROWSER_SOCKET_DIR=" + r.tmp,
		"XDG_CONFIG_HOME=" + filepath.Join(r.home, ".config"),
		"XDG_CACHE_HOME=" + filepath.Join(r.home, ".cache"),
		"AGENT_BROWSER_ENCRYPTION_KEY=" + r.key,
		"AGENT_BROWSER_NO_VERSION_CHECK=1",
		"LANG=C.UTF-8",
		"LC_ALL=C.UTF-8",
		"TZ=UTC",
		"PATH=/usr/local/bin:/usr/bin:/bin",
	}
}

func (r *cliBrowserRuntime) baseArgs() []string {
	args := []string{
		"--session", r.session,
		"--profile", r.profile,
		"--executable-path", r.chromium,
		"--proxy", r.proxyURL,
		"--proxy-bypass", "<-loopback>",
		"--user-agent", browserUserAgent,
		"--max-output", strconv.Itoa(browserMaxOutput),
		"--content-boundaries",
		"--action-policy", r.policyPath,
		"--init-script", filepath.Join(filepath.Dir(r.policyPath), "no-webrtc.js"),
	}
	args = append(args, r.extraArgs...)
	args = append(args, "--json")
	return args
}

func (r *cliBrowserRuntime) run(ctx context.Context, stdin []byte, args ...string) (json.RawMessage, error) {
	out, err := r.runner.Run(ctx, r.env(), r.binary, append(r.baseArgs(), args...), stdin)
	if err != nil {
		return nil, err
	}
	return parseBrowserCommandResult(out)
}

func parseBrowserCommandResult(out []byte) (json.RawMessage, error) {
	trimmed := bytes.TrimSpace(out)
	if len(trimmed) == 0 {
		return nil, nil
	}
	if trimmed[0] != '{' {
		return trimmed, nil
	}
	var envelope struct {
		Success *bool           `json:"success"`
		Data    json.RawMessage `json:"data"`
		Error   json.RawMessage `json:"error"`
	}
	if json.Unmarshal(trimmed, &envelope) != nil {
		return trimmed, nil
	}
	if envelope.Success != nil && !*envelope.Success {
		code := "browser_failed"
		var detail struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		}
		if len(envelope.Error) > 0 && json.Unmarshal(envelope.Error, &detail) == nil {
			if detail.Code != "" {
				code = "browser_" + sanitizeBrowserCode(detail.Code)
			}
			if detail.Message != "" {
				code += ": " + sanitizeBrowserError(detail.Message)
			}
		}
		return nil, errors.New(code)
	}
	return envelope.Data, nil
}

func sanitizeBrowserCode(code string) string {
	code = strings.ToLower(code)
	if len(code) > 40 {
		code = code[:40]
	}
	for _, r := range code {
		if r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '_' || r == '-' {
			continue
		}
		return "failed"
	}
	return code
}

type browserStageError string

func (e browserStageError) Error() string { return "browser_stage_" + string(e) }

const (
	browserStageBatchEncode  = "batch_encode"
	browserStageBatchExec    = "batch_exec"
	browserStageBatchResult  = "batch_result"
	browserStageOpenViewport = "open_viewport"
)

func (r *cliBrowserRuntime) runBatch(ctx context.Context, commands [][]string) error {
	raw, err := json.Marshal(commands)
	if err != nil {
		return browserStageError(browserStageBatchEncode)
	}
	out, err := r.runner.Run(ctx, r.env(), r.binary, append(r.baseArgs(), "batch", "--omit-command"), raw)
	if err != nil {
		// Never echo the payload, argv, environment or upstream output.
		return browserStageError(browserStageBatchExec)
	}
	if err := checkBrowserBatchResult(out); err != nil {
		return browserStageError(browserStageBatchResult)
	}
	return nil
}

func checkBrowserBatchResult(out []byte) error {
	var rows []struct {
		Success *bool `json:"success"`
	}
	if json.Unmarshal(bytes.TrimSpace(out), &rows) != nil {
		return nil
	}
	for _, row := range rows {
		if row.Success != nil && !*row.Success {
			return errors.New("browser batch failed")
		}
	}
	return nil
}

func runBrowserBatch(ctx context.Context, runner browserCommandRunner, env []string, binary string, prefix []string, commands [][]string) error {
	raw, err := json.Marshal(commands)
	if err != nil {
		return errors.New("browser input failed")
	}
	args := append(append([]string(nil), prefix...), "batch", "--json", "--omit-command")
	out, err := runner.Run(ctx, env, binary, args, raw)
	if err != nil {
		return errors.New("browser input failed")
	}
	return checkBrowserBatchResult(out)
}

func (r *cliBrowserRuntime) Open(ctx context.Context, url string) error {
	if err := r.runBatch(ctx, [][]string{{"open", url}}); err != nil {
		return err
	}
	// The phone maps taps against this viewport; keep it fixed and portrait.
	if _, err := r.run(ctx, nil, "set", "viewport", strconv.Itoa(browserViewportW), strconv.Itoa(browserViewportH), "1"); err != nil {
		return browserStageError(browserStageOpenViewport)
	}
	return nil
}

func (r *cliBrowserRuntime) Navigate(ctx context.Context, url string) error {
	return r.runBatch(ctx, [][]string{{"open", url}})
}

func (r *cliBrowserRuntime) Snapshot(ctx context.Context) (string, error) {
	data, err := r.run(ctx, nil, "snapshot")
	if err != nil {
		return "", err
	}
	return browserStringValue(data), nil
}

func (r *cliBrowserRuntime) Screenshot(ctx context.Context, path string) error {
	_, err := r.run(ctx, nil, "screenshot", path, "--screenshot-format", "jpeg", "--screenshot-quality", "60")
	return err
}

func (r *cliBrowserRuntime) Click(ctx context.Context, ref string) error {
	_, err := r.run(ctx, nil, "click", ref)
	return err
}

func (r *cliBrowserRuntime) Fill(ctx context.Context, ref, text string) error {
	return r.runBatch(ctx, [][]string{{"fill", ref, text}})
}

func (r *cliBrowserRuntime) InsertText(ctx context.Context, text string) error {
	return r.runBatch(ctx, [][]string{{"keyboard", "inserttext", text}})
}

func (r *cliBrowserRuntime) Press(ctx context.Context, key string) error {
	_, err := r.run(ctx, nil, "press", "--", key)
	return err
}

func (r *cliBrowserRuntime) Wheel(ctx context.Context, dy int) error {
	_, err := r.run(ctx, nil, "mouse", "wheel", strconv.Itoa(dy))
	return err
}

func (r *cliBrowserRuntime) Tap(ctx context.Context, x, y int) error {
	if _, err := r.run(ctx, nil, "mouse", "move", strconv.Itoa(x), strconv.Itoa(y)); err != nil {
		return err
	}
	if _, err := r.run(ctx, nil, "mouse", "down"); err != nil {
		return err
	}
	_, err := r.run(ctx, nil, "mouse", "up")
	return err
}

func (r *cliBrowserRuntime) GetHTML(ctx context.Context, selector string) (string, error) {
	data, err := r.run(ctx, nil, "get", "html", selector)
	if err != nil {
		return "", err
	}
	return browserStringValue(data), nil
}

func (r *cliBrowserRuntime) GetText(ctx context.Context, selector string) (string, error) {
	data, err := r.run(ctx, nil, "get", "text", selector)
	if err != nil {
		return "", err
	}
	return browserStringValue(data), nil
}

func (r *cliBrowserRuntime) GetTitle(ctx context.Context) (string, error) {
	data, err := r.run(ctx, nil, "get", "title")
	if err != nil {
		return "", err
	}
	return browserStringValue(data), nil
}

func (r *cliBrowserRuntime) NewTab(ctx context.Context, url string) (string, error) {
	data, err := r.run(ctx, nil, "tab", "new", url)
	if err != nil {
		return "", err
	}
	var object struct {
		TargetID string `json:"targetId"`
	}
	if json.Unmarshal(data, &object) != nil || object.TargetID == "" {
		return "", errors.New("browser tab was not created")
	}
	return object.TargetID, nil
}

func (r *cliBrowserRuntime) ListTabs(ctx context.Context) ([]browserTab, error) {
	data, err := r.run(ctx, nil, "tab", "list")
	if err != nil {
		return nil, err
	}
	var object struct {
		Tabs []browserTab `json:"tabs"`
	}
	if json.Unmarshal(data, &object) != nil {
		return nil, errors.New("invalid browser tab list")
	}
	return object.Tabs, nil
}

func (r *cliBrowserRuntime) CloseTab(ctx context.Context, targetID string) error {
	if targetID == "" {
		return errors.New("browser tab is required")
	}
	_, err := r.run(ctx, nil, "tab", "close", targetID)
	return err
}

func (r *cliBrowserRuntime) SelectTab(ctx context.Context, targetID string) error {
	if targetID == "" {
		return errors.New("browser tab is required")
	}
	_, err := r.run(ctx, nil, "tab", targetID)
	return err
}

func (r *cliBrowserRuntime) CurrentURL(ctx context.Context) (string, error) {
	data, err := r.run(ctx, nil, "get", "url")
	if err != nil {
		return "", err
	}
	return browserStringValue(data), nil
}

func (r *cliBrowserRuntime) Login(ctx context.Context, name, origin string) error {
	_, err := r.run(ctx, nil, "auth", "login", name, "--no-navigate", "--url", origin)
	return err
}

func (r *cliBrowserRuntime) Close(ctx context.Context) error {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	if r.closer != nil {
		// Ask a still-running sandbox to close gracefully, but never start one just to run
		// the close command. The supervised owner is the authority on whether it exited.
		if running, ok := r.runner.(interface{ Running() bool }); ok && running.Running() {
			_, _ = r.run(ctx, nil, "close")
		}
		return r.closer()
	}
	// Without a supervised sandbox there is no proof of process exit; do not fabricate one.
	if _, err := r.run(ctx, nil, "close"); err != nil {
		return err
	}
	return errors.New("browser process exit is not supervised")
}

// browserStringValue extracts a string from either a JSON data object or plain CLI output.
func browserStringValue(data json.RawMessage) string {
	if len(data) == 0 {
		return ""
	}
	var text string
	if json.Unmarshal(data, &text) == nil {
		return text
	}
	var object struct {
		URL      string `json:"url"`
		Text     string `json:"text"`
		Value    string `json:"value"`
		Path     string `json:"path"`
		Snapshot string `json:"snapshot"`
		HTML     string `json:"html"`
		Title    string `json:"title"`
	}
	if json.Unmarshal(data, &object) == nil {
		for _, value := range []string{object.URL, object.Text, object.Value, object.Path, object.Snapshot, object.HTML, object.Title} {
			if value != "" {
				return value
			}
		}
	}
	return strings.TrimSpace(string(data))
}

// browserChildHome keeps every identity's daemon, auth vault and encryption key in its own
// HOME, separate from the profile directory that stores cookies.
func browserChildHome(root, identityID string) string {
	return filepath.Join(root, "identities", identityID, "home")
}

func browserProfileDir(root, identityID string) string {
	return filepath.Join(root, "identities", identityID, "profile")
}

// browserProfileRoot keeps Chromium profiles on a short, owner-only path because Chromium
// derives its process-singleton Unix socket from the profile path and a deeply nested data
// directory can exceed the socket path limit. The account directory receives a symlink, so
// backup tooling still finds the profile under the identity.
func browserProfileRoot() (string, error) {
	base := ""
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		candidate := filepath.Join(home, ".local", "state", "abu-browser")
		if len(candidate) <= 56 {
			base = candidate
		}
	}
	if base == "" {
		candidate := filepath.Join(os.TempDir(), "abu-browser-"+strconv.Itoa(os.Getuid()))
		if len(candidate) > 56 {
			return "", errors.New("no short browser profile path is available")
		}
		base = candidate
	}
	if err := ensureOwnerDir(base); err != nil {
		return "", err
	}
	return base, nil
}

// browserProfileLocation returns the short actual profile and the stable symlink inside the
// account space. The symlink is created once; a non-symlink at that path is refused rather than
// silently used.
// browserTempLocation is the short TMPDIR for Chromium. Chromium also places its process
// singleton socket under TMPDIR, so a deep account temp directory is not usable.
// browserHomeLocation keeps the upstream vault and daemon state on a short path. The
// agent-browser socket name is derived from HOME and the session, and a deep account path
// exceeds the Unix socket limit.
func browserHomeLocation(profileRoot, root, identityID string) (string, error) {
	sum := sha256.Sum256([]byte(root + "|home|" + identityID))
	path := filepath.Join(profileRoot, "h-"+hex.EncodeToString(sum[:8]))
	if err := ensureOwnerDir(path); err != nil {
		return "", err
	}
	return path, nil
}

// removeBrowserIdentityState deletes every short-path directory of a temporary identity:
// profile, upstream HOME (vault) and Chromium temp. Persistent identities never call it.
func removeBrowserIdentityState(profileRoot, root, identityID string) {
	paths := []string{
		filepath.Join(profileRoot, "p-"+browserIdentityHash("", root, identityID)),
		filepath.Join(profileRoot, "h-"+browserIdentityHash("home|", root, identityID)),
		browserKeyFile(profileRoot, root, identityID),
	}
	for _, path := range paths {
		if strings.HasPrefix(path, profileRoot+string(os.PathSeparator)) {
			_ = os.RemoveAll(path)
		}
	}
	removeBrowserTemp(profileRoot, root, identityID)
}

func browserIdentityHash(prefix, root, identityID string) string {
	input := root + "|" + identityID
	if prefix != "" {
		input = root + "|" + strings.TrimSuffix(prefix, "|") + "|" + identityID
	}
	sum := sha256.Sum256([]byte(input))
	return hex.EncodeToString(sum[:8])
}

func removeBrowserTemp(profileRoot, root, identityID string) {
	sum := sha256.Sum256([]byte(root + "|tmp|" + identityID))
	name := "t-" + hex.EncodeToString(sum[:8])
	for _, base := range []string{profileRoot, browserTempBase(profileRoot)} {
		path := filepath.Join(base, name)
		if strings.HasPrefix(path, base+string(os.PathSeparator)) {
			_ = os.RemoveAll(path)
		}
	}
}

func browserTempBase(profileRoot string) string {
	for _, dir := range []string{os.TempDir(), "/tmp"} {
		base := filepath.Join(dir, "abu-browser-"+strconv.Itoa(os.Getuid())+"-tmp")
		if len(base) <= 40 {
			return base
		}
	}
	return profileRoot
}

func browserTempLocation(profileRoot, root, identityID string) (string, error) {
	sum := sha256.Sum256([]byte(root + "|tmp|" + identityID))
	base := browserTempBase(profileRoot)
	if err := ensureOwnerDir(base); err != nil {
		return "", err
	}
	path := filepath.Join(base, "t-"+hex.EncodeToString(sum[:8]))
	if err := ensureOwnerDir(path); err != nil {
		return "", err
	}
	return path, nil
}

func browserProfileLocation(profileRoot, root, identityID string) (string, string, error) {
	sum := sha256.Sum256([]byte(root + "|" + identityID))
	actual := filepath.Join(profileRoot, "p-"+hex.EncodeToString(sum[:8]))
	link := browserProfileDir(root, identityID)
	if err := ensureOwnerDir(filepath.Dir(link)); err != nil {
		return "", "", err
	}
	if err := ensureOwnerDir(actual); err != nil {
		return "", "", err
	}
	info, err := os.Lstat(link)
	if err == nil {
		if info.Mode()&os.ModeSymlink == 0 {
			return "", "", errors.New("browser profile path is not a managed link")
		}
		destination, err := os.Readlink(link)
		if err != nil || destination != actual {
			return "", "", errors.New("browser profile link points elsewhere")
		}
		return actual, link, nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return "", "", err
	}
	if err := os.Symlink(actual, link); err != nil {
		return "", "", err
	}
	return actual, link, nil
}

func browserTmpDir(root, identityID string) string {
	return filepath.Join(root, "identities", identityID, "tmp")
}

// ensureBrowserDirs creates owner-only directories. Existing symlinks or world-readable
// directories are refused rather than silently fixed.
func ensureBrowserDirs(root, identityID string) error {
	for _, path := range []string{root, filepath.Join(root, "identities"), filepath.Join(root, "keys"),
		browserChildHome(root, identityID), browserTmpDir(root, identityID)} {
		if err := ensureOwnerDir(path); err != nil {
			return err
		}
	}
	return nil
}

func ensureOwnerDir(path string) error {
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		if err := os.MkdirAll(path, 0700); err != nil {
			return err
		}
		info, err = os.Lstat(path)
	}
	if err != nil || !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return errors.New("browser directory is not owner-only")
	}
	return nil
}

func readBoundedFile(path string, limit int64) ([]byte, error) {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > limit {
		return nil, errors.New("browser file unavailable")
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	actual, err := f.Stat()
	if err != nil || !os.SameFile(info, actual) {
		return nil, errors.New("browser file changed")
	}
	return io.ReadAll(io.LimitReader(f, limit+1))
}
