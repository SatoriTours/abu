package httpapi

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// browserProxy is a loopback HTTP proxy that the isolated Chromium profile uses for every
// request. It enforces the same domain allowlist as navigation and resolves each name once,
// rejecting private, loopback, link-local and metadata addresses before dialing the checked IP.
// It is an HTTP proxy, not an operating-system firewall, so it is one layer of the boundary.
type browserProxy struct {
	ln           net.Listener
	rules        []domainRule
	resolver     func(context.Context, string) ([]net.IP, error)
	dialer       func(context.Context, string, string) (net.Conn, error)
	closed       chan struct{}
	once         sync.Once
	wg           sync.WaitGroup
	connMu       sync.Mutex
	conns        map[net.Conn]struct{}
	unixPath     string
	allowPrivate bool
	allowFakeIP  bool
	testPort     string
}

const maxBrowserProxyConnections = 64

func newBrowserProxy(rules []domainRule) (*browserProxy, error) {
	return newBrowserProxyWith(rules, nil, nil)
}

func newBrowserProxyWith(rules []domainRule, resolver func(context.Context, string) ([]net.IP, error), dialer func(context.Context, string, string) (net.Conn, error)) (*browserProxy, error) {
	if len(rules) == 0 {
		return nil, errors.New("browser proxy requires an allowlist")
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	return startBrowserProxy(ln, rules, resolver, dialer, "")
}

// newBrowserUnixProxy serves the same HTTP proxy protocol over a Unix socket that a sandboxed
// network namespace reaches through a local relay. Only the owner may connect to the socket.
func newBrowserUnixProxy(path string, rules []domainRule, resolver func(context.Context, string) ([]net.IP, error)) (*browserProxy, error) {
	if len(rules) == 0 {
		return nil, errors.New("browser proxy requires an allowlist")
	}
	_ = os.Remove(path)
	ln, err := net.Listen("unix", path)
	if err != nil {
		return nil, err
	}
	if err := os.Chmod(path, 0600); err != nil {
		ln.Close()
		return nil, err
	}
	return startBrowserProxy(ln, rules, resolver, nil, path)
}

func startBrowserProxy(ln net.Listener, rules []domainRule, resolver func(context.Context, string) ([]net.IP, error), dialer func(context.Context, string, string) (net.Conn, error), unixPath string) (*browserProxy, error) {
	if resolver == nil {
		resolver = func(ctx context.Context, host string) ([]net.IP, error) {
			addrs, err := net.DefaultResolver.LookupIPAddr(ctx, host)
			if err != nil {
				return nil, err
			}
			ips := make([]net.IP, 0, len(addrs))
			for _, addr := range addrs {
				ips = append(ips, addr.IP)
			}
			return ips, nil
		}
	}
	if dialer == nil {
		dialer = (&net.Dialer{Timeout: 10 * time.Second}).DialContext
	}
	p := &browserProxy{
		ln: ln, rules: rules, closed: make(chan struct{}), conns: map[net.Conn]struct{}{},
		resolver: resolver, dialer: dialer, unixPath: unixPath,
	}
	p.wg.Add(1)
	go p.serve()
	return p, nil
}

func (p *browserProxy) url() string {
	return "http://" + p.ln.Addr().String()
}

func (p *browserProxy) close() {
	p.once.Do(func() {
		close(p.closed)
		_ = p.ln.Close()
		p.connMu.Lock()
		for conn := range p.conns {
			_ = conn.Close()
		}
		p.connMu.Unlock()
		if p.unixPath != "" {
			_ = os.Remove(p.unixPath)
		}
	})
	p.wg.Wait()
}

func (p *browserProxy) serve() {
	defer p.wg.Done()
	for {
		conn, err := p.ln.Accept()
		if err != nil {
			return
		}
		p.connMu.Lock()
		if len(p.conns) >= maxBrowserProxyConnections {
			p.connMu.Unlock()
			_ = conn.Close()
			continue
		}
		p.conns[conn] = struct{}{}
		p.connMu.Unlock()
		p.wg.Add(1)
		go func() {
			defer p.wg.Done()
			defer func() {
				p.connMu.Lock()
				delete(p.conns, conn)
				p.connMu.Unlock()
			}()
			p.handle(conn)
		}()
	}
}

func (p *browserProxy) handle(client net.Conn) {
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(30 * time.Second))
	reader := bufio.NewReaderSize(client, 32*1024)
	req, err := http.ReadRequest(reader)
	if err != nil {
		return
	}
	if req.Method == http.MethodConnect {
		p.handleConnect(client, req)
		return
	}
	p.handleHTTP(client, req)
}

func (p *browserProxy) handleConnect(client net.Conn, req *http.Request) {
	if req.URL == nil || req.URL.Host == "" {
		writeProxyError(client, 400)
		return
	}
	host, port := splitProxyHost(req.URL.Host, "443")
	upstream, err := p.dialTarget(req.Context(), host, port, "https")
	if err != nil {
		writeProxyError(client, 403)
		return
	}
	defer upstream.Close()
	if _, err := io.WriteString(client, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
		return
	}
	_ = client.SetDeadline(time.Time{})
	_ = upstream.SetDeadline(time.Time{})
	copyBoth(client, upstream)
}

func (p *browserProxy) handleHTTP(client net.Conn, req *http.Request) {
	if req.URL == nil || req.URL.Host == "" || req.URL.Scheme != "http" {
		writeProxyError(client, 400)
		return
	}
	host, port := splitProxyHost(req.URL.Host, "80")
	upstream, err := p.dialTarget(req.Context(), host, port, "http")
	if err != nil {
		writeProxyError(client, 403)
		return
	}
	defer upstream.Close()
	req.RequestURI = ""
	req.URL.Scheme = ""
	req.URL.Host = ""
	req.Header.Del("Proxy-Connection")
	req.Header.Del("Proxy-Authorization")
	req.Close = true
	if err := req.Write(upstream); err != nil {
		return
	}
	_ = client.SetDeadline(time.Time{})
	_ = upstream.SetDeadline(time.Time{})
	if _, err := io.Copy(client, upstream); err != nil {
		return
	}
}

func splitProxyHost(authority, fallbackPort string) (string, string) {
	host, port, err := net.SplitHostPort(authority)
	if err != nil {
		return authority, fallbackPort
	}
	return host, port
}

// dialTarget validates the destination twice: once against the allowlist, then against the
// resolved addresses. The connection goes to the checked IP, so a later DNS answer cannot move
// the request into a private network (DNS rebinding).
func (p *browserProxy) dialTarget(ctx context.Context, host, port, scheme string) (net.Conn, error) {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if !validBrowserHost(host) || !browserPortAllowed(scheme, port) || !browserHostAllowed(p.rules, host) {
		return nil, errors.New("browser destination not allowed")
	}
	number, err := strconv.Atoi(port)
	if err != nil || number < 1 || number > 65535 {
		return nil, errors.New("browser destination not allowed")
	}
	lookupCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	ips, err := p.resolver(lookupCtx, host)
	if err != nil || len(ips) == 0 {
		return nil, errors.New("browser destination unresolved")
	}
	public := make([]net.IP, 0, len(ips))
	for _, ip := range ips {
		if browserPrivateIP(ip) && !p.allowPrivate {
			return nil, errors.New("browser destination is private")
		}
		if browserFakeIP(ip) && !p.allowFakeIP && !p.allowPrivate {
			return nil, errors.New("browser destination is fake-ip but not enabled")
		}
		public = append(public, ip)
	}
	if len(public) == 0 {
		return nil, errors.New("browser destination unresolved")
	}
	var lastErr error
	dialPort := strconv.Itoa(number)
	if p.testPort != "" {
		dialPort = p.testPort
	}
	for _, ip := range public {
		conn, err := p.dialer(ctx, "tcp", net.JoinHostPort(ip.String(), dialPort))
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	return nil, lastErr
}

func browserHostAllowed(rules []domainRule, host string) bool {
	for _, rule := range rules {
		if rule.matches(host) {
			return true
		}
	}
	return false
}

func writeProxyError(conn net.Conn, status int) {
	_, _ = fmt.Fprintf(conn, "HTTP/1.1 %d %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", status, http.StatusText(status))
}

func copyBoth(a, b net.Conn) {
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(a, b); done <- struct{}{} }()
	go func() { _, _ = io.Copy(b, a); done <- struct{}{} }()
	<-done
	_ = a.Close()
	_ = b.Close()
}
