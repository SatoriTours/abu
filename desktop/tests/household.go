//go:build ignore

// Desktop regression harness. Build in a temporary abu.local/backend/desktoptest
// module with a local replace for the backend. No upstream, saved account or logs.
package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"time"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/httpapi"
	"abu.local/backend/internal/model"
)

type synthetic struct{}

func (synthetic) Complete(ctx context.Context, messages []model.Message) (string, error) {
	for _, m := range messages {
		if m.Content == "hold" {
			select {
			case <-ctx.Done():
				return "", ctx.Err()
			case <-time.After(3 * time.Second):
			}
		}
	}
	return "本地合成结果", nil
}
func (synthetic) WorkflowDestinationID() string { return "offline-test" }

func run() error {
	d, e := os.MkdirTemp("", "abu-local-")
	if e != nil {
		return e
	}
	defer os.RemoveAll(d)
	root := filepath.Join(d, "household")
	a, e := auth.Open(filepath.Join(root, "accounts.json"), auth.Options{Invite: "desktop-invite-00000000000000000000", Iterations: 1000, SpaceRoot: root})
	if e != nil {
		return e
	}
	for _, u := range []string{"family", "other"} {
		if _, e = a.Register(u, "test-only", "desktop-invite-00000000000000000000", "test"); e != nil {
			return e
		}
	}
	h, p, e := httpapi.NewHousehold(httpapi.HouseholdConfig{Accounts: a, Dir: d, Provider: synthetic{}})
	if e != nil {
		return e
	}
	defer h.Shutdown(context.Background())
	mux := http.NewServeMux()
	mux.Handle("/api/auth/", h.AuthAPI())
	mux.Handle("/api/", p)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" {
			fmt.Println(r.Method, r.URL.Path)
		}
		mux.ServeHTTP(w, r)
	}))
	defer server.Close()
	ctx, stop := context.WithTimeout(context.Background(), 90*time.Second)
	defer stop()
	c := exec.CommandContext(ctx, os.Args[1], append(os.Args[2:], server.URL)...)
	c.Stdout = os.Stdout
	c.Stderr = os.Stderr
	return c.Run()
}
func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
