package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

const browserSandboxProxyPort = "18080"

type browserSandboxConfig struct {
	bwrap  string
	socat  string
	helper string
	probe  string
}

type browserSandboxRequest struct {
	Args     []string
	Env      []string
	Stdin    []byte
	Shutdown bool
}

type browserSandboxResponse struct {
	Stdout   []byte
	Stderr   string
	ExitCode int
	Error    string
}

// sandboxRunner starts one bwrap network namespace per browser session and forwards every
// agent-browser command to a helper inside it. The helper starts a loopback relay to the host
// Unix-socket proxy, so the sandbox has no direct egress and Chromium is also covered when the
// daemon relaunches or spawns child processes.
type sandboxRunner struct {
	cfg         *browserSandboxConfig
	session     string
	agentBinary string
	proxySocket string
	dir         string
	control     string

	mu      sync.Mutex
	cmd     *exec.Cmd
	stderr  *boundedBuffer
	started bool
	exited  chan struct{}
	exitErr error
	runErr  error
}

func newSandboxRunner(cfg *browserSandboxConfig, session, agentBinary, proxySocket, root string) (*sandboxRunner, error) {
	if cfg == nil || cfg.bwrap == "" || cfg.socat == "" || cfg.helper == "" {
		return nil, errors.New("browser sandbox is not configured")
	}
	if err := ensureOwnerDir(root); err != nil {
		return nil, err
	}
	dir, err := os.MkdirTemp(root, "s-")
	if err != nil {
		return nil, err
	}
	if err := os.Chmod(dir, 0700); err != nil {
		os.RemoveAll(dir)
		return nil, err
	}
	return &sandboxRunner{
		cfg: cfg, session: session, agentBinary: agentBinary, proxySocket: proxySocket,
		dir: dir, control: filepath.Join(dir, "control.sock"),
	}, nil
}

func (s *sandboxRunner) start(ctx context.Context) error {
	if s.started {
		return s.runErr
	}
	s.started = true
	args := []string{
		"--unshare-net",
		"--unshare-pid",
		"--bind", "/", "/",
		"--dev", "/dev",
		"--proc", "/proc",
		"--die-with-parent",
		"--",
		s.cfg.helper,
		"--browser-sandbox-helper",
		s.control,
		s.proxySocket,
		s.agentBinary,
		s.cfg.socat,
		s.cfg.probe,
		browserSandboxProxyPort,
	}
	cmd := exec.Command(s.cfg.bwrap, args...)
	cmd.WaitDelay = 5 * time.Second
	stderr := &boundedBuffer{limit: 8 << 10}
	cmd.Stderr = stderr
	if err := cmd.Start(); err != nil {
		s.runErr = errors.New("browser sandbox could not start")
		os.RemoveAll(s.dir)
		return s.runErr
	}
	s.cmd = cmd
	s.stderr = stderr
	s.exited = make(chan struct{})
	go func() {
		s.exitErr = cmd.Wait()
		close(s.exited)
	}()

	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case <-ctx.Done():
			s.stop()
			return ctx.Err()
		case <-s.exited:
			if s.exitErr != nil {
				s.runErr = fmt.Errorf("browser sandbox exited: %s", sanitizeBrowserError(stderr.String()))
				return s.runErr
			}
			s.runErr = errors.New("browser sandbox exited")
			return s.runErr
		default:
		}
		conn, err := net.DialTimeout("unix", s.control, 100*time.Millisecond)
		if err == nil {
			conn.Close()
			return nil
		}
		time.Sleep(50 * time.Millisecond)
	}
	s.stop()
	s.runErr = fmt.Errorf("browser sandbox did not become ready: %s", sanitizeBrowserError(stderr.String()))
	return s.runErr
}

func (s *sandboxRunner) Run(ctx context.Context, env []string, binary string, args []string, stdin []byte) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if binary != s.agentBinary {
		return nil, errors.New("browser binary is not the configured one")
	}
	if len(args) > 64 || len(env) > 64 || len(stdin) > 4<<20 {
		return nil, errors.New("browser request exceeds its bounds")
	}
	for _, value := range append(append([]string(nil), args...), env...) {
		if len(value) > 16<<10 || strings.ContainsRune(value, 0) {
			return nil, errors.New("invalid browser request")
		}
	}
	if err := s.start(ctx); err != nil {
		return nil, err
	}
	conn, err := net.DialTimeout("unix", s.control, 3*time.Second)
	if err != nil {
		return nil, errors.New("browser sandbox is unavailable")
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(120 * time.Second))
	payload, err := json.Marshal(browserSandboxRequest{Args: args, Env: env, Stdin: stdin})
	if err != nil {
		return nil, errors.New("invalid browser request")
	}
	if _, err := conn.Write(append(payload, '\n')); err != nil {
		return nil, errors.New("browser sandbox is unavailable")
	}
	line, err := bufio.NewReaderSize(conn, 4<<20).ReadBytes('\n')
	if err != nil {
		return nil, errors.New("browser sandbox is unavailable")
	}
	var response browserSandboxResponse
	if json.Unmarshal(line, &response) != nil {
		return nil, errors.New("browser sandbox returned an invalid response")
	}
	if response.Error != "" {
		return nil, errors.New("browser command failed")
	}
	if response.ExitCode != 0 {
		return nil, errors.New("browser command failed")
	}
	return response.Stdout, nil
}

func (s *sandboxRunner) Running() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.started || s.exited == nil {
		return false
	}
	select {
	case <-s.exited:
		return false
	default:
		return true
	}
}

func (s *sandboxRunner) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.started {
		os.RemoveAll(s.dir)
		return nil
	}
	if s.cmd != nil && s.cmd.Process != nil {
		if s.exited == nil {
			os.RemoveAll(s.dir)
			return nil
		}
		conn, err := net.DialTimeout("unix", s.control, time.Second)
		if err == nil {
			payload, _ := json.Marshal(browserSandboxRequest{Shutdown: true})
			_, _ = conn.Write(append(payload, '\n'))
			conn.Close()
		}
		select {
		case <-s.exited:
		case <-time.After(2 * time.Second):
			_ = s.cmd.Process.Kill()
			select {
			case <-s.exited:
			case <-time.After(2 * time.Second):
				return errors.New("browser sandbox did not exit")
			}
		}
	}
	os.RemoveAll(s.dir)
	return nil
}

func (s *sandboxRunner) stop() {
	if s.cmd != nil && s.cmd.Process != nil {
		_ = s.cmd.Process.Kill()
	}
}

// RunBrowserSandboxHelper is the process that runs inside bwrap --unshare-net. It verifies
// that direct egress is blocked, starts the loopback relay to the host proxy and executes
// agent-browser commands for this one session.
func RunBrowserSandboxHelper(args []string) int {
	if len(args) < 6 {
		return 2
	}
	control, proxySocket, agentBinary, socat, probe, port := args[0], args[1], args[2], args[3], args[4], args[5]
	if !absoluteExecutable(agentBinary) || !absoluteExecutable(socat) {
		return 2
	}
	if !sandboxHasOnlyLoopback() {
		return 4
	}
	if !applyBrowserSandboxLimits() {
		return 6
	}
	relay := exec.Command(socat, "TCP-LISTEN:"+port+",fork,max-children=64,bind=127.0.0.1", "UNIX-CONNECT:"+proxySocket)
	if err := relay.Start(); err != nil {
		return 3
	}
	defer func() {
		_ = relay.Process.Kill()
		_ = relay.Wait()
	}()
	ready := false
	for i := 0; i < 100; i++ {
		conn, err := net.DialTimeout("tcp", "127.0.0.1:"+port, 50*time.Millisecond)
		if err == nil {
			conn.Close()
			ready = true
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if !ready {
		return 3
	}
	// Prove the namespace has no direct outbound path. A reachable probe means the sandbox is
	// not a network boundary and the feature must fail closed.
	if probe != "" {
		conn, err := net.DialTimeout("tcp", probe, 1500*time.Millisecond)
		if err == nil {
			conn.Close()
			return 4
		}
	}
	_ = os.Remove(control)
	listener, err := net.Listen("unix", control)
	if err != nil {
		return 5
	}
	defer listener.Close()
	if err := os.Chmod(control, 0600); err != nil {
		return 5
	}
	for {
		conn, err := listener.Accept()
		if err != nil {
			return 0
		}
		go serveBrowserSandboxCommand(conn, agentBinary, func() { _ = listener.Close() })
	}
}

func serveBrowserSandboxCommand(conn net.Conn, agentBinary string, shutdown func()) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(180 * time.Second))
	line, err := bufio.NewReaderSize(conn, 4<<20).ReadBytes('\n')
	if err != nil {
		return
	}
	var request browserSandboxRequest
	if json.Unmarshal(line, &request) != nil {
		writeSandboxResponse(conn, browserSandboxResponse{Error: "invalid request"})
		return
	}
	if request.Shutdown {
		writeSandboxResponse(conn, browserSandboxResponse{})
		if shutdown != nil {
			shutdown()
		}
		return
	}
	if len(request.Args) > 64 || len(request.Env) > 64 || len(request.Stdin) > 4<<20 {
		writeSandboxResponse(conn, browserSandboxResponse{Error: "request too large"})
		return
	}
	cmd := exec.Command(agentBinary, request.Args...)
	cmd.Env = request.Env
	cmd.WaitDelay = 5 * time.Second
	if request.Stdin != nil {
		cmd.Stdin = bytes.NewReader(request.Stdin)
	}
	stdout := &boundedBuffer{limit: 2 << 20}
	stderr := &boundedBuffer{limit: 8 << 10}
	cmd.Stdout, cmd.Stderr = stdout, stderr
	runErr := cmd.Run()
	code := 0
	if runErr != nil {
		code = 1
		if exit, ok := runErr.(*exec.ExitError); ok {
			code = exit.ExitCode()
		}
	}
	writeSandboxResponse(conn, browserSandboxResponse{Stdout: stdout.Bytes(), Stderr: sanitizeBrowserError(stderr.String()), ExitCode: code})
}

// sandboxHasOnlyLoopback rejects an environment that still has a non-loopback interface or a
// default route. This is checked inside the namespace and does not trust operator configuration.
func sandboxHasOnlyLoopback() bool {
	interfaces, err := net.Interfaces()
	if err != nil {
		return false
	}
	for _, iface := range interfaces {
		if iface.Flags&net.FlagUp == 0 || iface.Name == "lo" {
			continue
		}
		return false
	}
	raw, err := os.ReadFile("/proc/net/route")
	if err != nil {
		return true
	}
	for _, line := range strings.Split(string(raw), "\n") {
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[1] == "00000000" {
			return false
		}
	}
	return true
}

func applyBrowserSandboxLimits() bool {
	limits := []struct {
		resource int
		value    uint64
	}{
		{syscall.RLIMIT_CPU, 1800},
		{syscall.RLIMIT_NOFILE, 4096},
	}
	for _, limit := range limits {
		if err := syscall.Setrlimit(limit.resource, &syscall.Rlimit{Cur: limit.value, Max: limit.value}); err != nil {
			return false
		}
	}
	return true
}

func writeSandboxResponse(conn net.Conn, response browserSandboxResponse) {
	raw, _ := json.Marshal(response)
	_, _ = conn.Write(append(raw, '\n'))
}
