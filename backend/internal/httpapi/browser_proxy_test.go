package httpapi

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

func TestBrowserProxyConnectHandshake(t *testing.T) {
	rules, _ := parseDomainRules([]string{"example.com"})
	server, client := net.Pipe()
	p, err := newBrowserProxyWith(rules, func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("93.184.216.34")}, nil
	}, func(context.Context, string, string) (net.Conn, error) {
		server.Close()
		return client, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer p.close()
	conn, err := net.DialTimeout("tcp", p.ln.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := fmt.Fprintf(conn, "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n"); err != nil {
		t.Fatal(err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	line, err := bufio.NewReader(conn).ReadString('\n')
	if err != nil || !strings.Contains(line, "200") {
		t.Fatalf("CONNECT failed: %q %v", line, err)
	}
}
