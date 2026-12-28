// Command abu runs the local development server.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/httpapi"
	"abu.local/backend/internal/model"
)

const (
	// defaultListenAddr keeps the development server on the loopback interface unless the
	// operator asks for another address.
	defaultListenAddr = "127.0.0.1:8080"
	defaultDataDir    = "data"
	// householdDir keeps account snapshots and account spaces away from the pre-account data of
	// the same data directory, so no account ever claims the old root snapshots.
	householdDir = "household"
	// minInviteBytes keeps a household invite code from being guessed from a handful of tries.
	minInviteBytes = 12
)

func main() {
	if len(os.Args) > 1 && os.Args[1] == "--browser-sandbox-helper" {
		os.Exit(httpapi.RunBrowserSandboxHelper(os.Args[2:]))
	}
	gmailFile := flag.String("gmail-config", "", "owner-private Gmail OAuth configuration JSON")
	modelEnv := flag.String("model-env", "", "private model configuration file")
	listen := flag.String("listen", "", "listen address, e.g. 127.0.0.1:8080 (default: ABU_LISTEN_ADDR or 127.0.0.1:8080)")
	pdfLicenses := flag.Bool("pdf-licenses", false, "print embedded PDF extraction dependency notices and exit")
	flag.Parse()
	if *pdfLicenses {
		if err := printPDFLicenses(os.Stdout); err != nil {
			log.Fatal(err)
		}
		return
	}
	// Refuse an unusable address before any store is opened, so a typo cannot look like a
	// running service on a different interface.
	addr, err := listenAddress(*listen)
	if err != nil {
		log.Fatal(err)
	}
	tls, err := tlsFiles(os.Getenv("ABU_TLS_CERT"), os.Getenv("ABU_TLS_KEY"))
	if err != nil {
		log.Fatal(err)
	}
	gmail, gmailErr := httpapi.LoadGmailConfig(*gmailFile)
	if gmailErr != nil {
		log.Print("Gmail integration disabled: check the private Gmail configuration")
	}
	browserCfg := httpapi.LoadBrowserConfig()
	if browserCfg.Enabled {
		log.Print("browser feature enabled")
	} else if browserCfg.Reason != "browser_not_configured" {
		log.Printf("browser feature disabled: %s", browserCfg.Reason)
	}
	srv, err := newServer(serverConfig{
		gmail:      gmail,
		browser:    browserCfg,
		devToken:   os.Getenv("ABU_DEV_TOKEN"),
		dataDir:    os.Getenv("ABU_DATA_DIR"),
		invite:     os.Getenv("ABU_HOUSEHOLD_INVITE"),
		modelEnv:   modelEnv,
		modelAdmin: os.Getenv("ABU_MODEL_ADMIN"),
		tls:        tls,
	})
	if err != nil {
		log.Fatal(err)
	}
	server := &http.Server{
		Addr:              addr,
		Handler:           srv.handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      65 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	if err := serve(server, srv); err != nil {
		log.Fatal(err)
	}
}

// listenAddress resolves the listen address from the flag, then ABU_LISTEN_ADDR, then the
// development default. Anything that is not a valid host:port is refused.
func listenAddress(flagValue string) (string, error) {
	addr := strings.TrimSpace(flagValue)
	if addr == "" {
		addr = strings.TrimSpace(os.Getenv("ABU_LISTEN_ADDR"))
	}
	if addr == "" {
		addr = defaultListenAddr
	}
	_, port, err := net.SplitHostPort(addr)
	if err != nil {
		return "", fmt.Errorf("invalid listen address %q: %w", addr, err)
	}
	number, convErr := strconv.Atoi(port)
	if convErr != nil || number < 1 || number > 65535 {
		return "", fmt.Errorf("invalid listen address %q: port must be 1-65535", addr)
	}
	return addr, nil
}

// tlsFiles validates the optional certificate pair. Production serves HTTPS directly; without the
// pair the server keeps the plain development listener behind a trusted TLS terminator.
func tlsFiles(certFile, keyFile string) (*tlsFilesPair, error) {
	certFile, keyFile = strings.TrimSpace(certFile), strings.TrimSpace(keyFile)
	if certFile == "" && keyFile == "" {
		return nil, nil
	}
	if certFile == "" || keyFile == "" {
		return nil, errors.New("ABU_TLS_CERT and ABU_TLS_KEY must be set together")
	}
	for _, path := range []string{certFile, keyFile} {
		info, err := os.Stat(path)
		if err != nil || !info.Mode().IsRegular() {
			return nil, fmt.Errorf("cannot read TLS file %s", path)
		}
	}
	return &tlsFilesPair{certFile: certFile, keyFile: keyFile}, nil
}

type tlsFilesPair struct {
	certFile string
	keyFile  string
}

type serverConfig struct {
	gmail      *httpapi.GmailConfig
	devToken   string
	dataDir    string
	invite     string
	provider   model.Completer
	modelEnv   *string
	modelAdmin string
	now        func() time.Time
	tls        *tlsFilesPair
	browser    *httpapi.BrowserConfig
}

// server is the assembled HTTP surface: the legacy development space (only with a token) and the
// household accounts with one isolated space per member.
type server struct {
	handler     http.Handler
	household   *httpapi.Household
	legacySpace *httpapi.Space
	tls         *tlsFilesPair
}

func newServer(cfg serverConfig) (*server, error) {
	dir := dataDir(cfg.dataDir)
	now := cfg.now
	if now == nil {
		now = time.Now
	}
	invite := strings.TrimSpace(cfg.invite)
	if invite != "" && len(invite) < minInviteBytes {
		return nil, fmt.Errorf("ABU_HOUSEHOLD_INVITE must contain at least %d bytes", minInviteBytes)
	}
	// Open the account snapshot first: a damaged file must stop the start before the legacy
	// space starts a task worker for a server that is about to exit.
	accounts, err := auth.Open(filepath.Join(dir, householdDir, "accounts.json"), auth.Options{
		Invite: invite, Now: now, SpaceRoot: filepath.Join(dir, householdDir),
	})
	if err != nil {
		return nil, err
	}
	settings, err := httpapi.OpenModelSettings(dir, accounts, cfg.modelAdmin, cfg.modelEnv, cfg.provider)
	if err != nil {
		return nil, err
	}
	provider := &settings.Provider
	if model.Snapshot(provider) != nil {
		log.Print("model configured")
	}
	var legacy http.Handler
	var legacySpace *httpapi.Space
	var legacyTasks *httpapi.TaskAPI
	var legacyRecoveryBlocked bool
	if strings.TrimSpace(cfg.devToken) != "" {
		space, err := httpapi.NewSpaceWithBrowser(dir, cfg.devToken, provider, cfg.browser, true)
		switch {
		case errors.Is(err, httpapi.ErrPendingDeleteWithoutTasks):
			// This root's private writes are unsafe. Independent account directories
			// can still be served; no legacy worker or app-token signer exists.
			log.Print("development space unavailable: pending role deletion requires healthy task storage; restore it and restart")
			legacyRecoveryBlocked = true
		case err != nil:
			return nil, err
		default:
			legacy, legacySpace = space.Handler, space
			legacyTasks = space.Tasks
		}
	}
	household, private, err := httpapi.NewHousehold(httpapi.HouseholdConfig{
		Gmail: cfg.gmail, Dir: dir, Now: now, Accounts: accounts, Provider: provider, ModelSettings: settings,
		Legacy: legacy, LegacyTasks: legacyTasks, DevToken: cfg.devToken, LegacyRecoveryBlocked: legacyRecoveryBlocked, Browser: cfg.browser,
	})
	if err != nil {
		return nil, err
	}
	if invite == "" {
		log.Print("household registration closed: ABU_HOUSEHOLD_INVITE is not configured; existing accounts can still sign in")
	}
	if legs := strings.TrimSpace(cfg.devToken); legs == "" {
		log.Print("development space disabled: ABU_DEV_TOKEN is not configured; household accounts stay available")
	}
	root := http.NewServeMux()
	root.Handle("/", httpapi.NewHandler())
	root.Handle("/api/auth/", household.AuthAPI())
	root.HandleFunc("GET /oauth/gmail/callback", household.GmailCallback)
	root.Handle("/api/", private)
	return &server{handler: root, household: household, legacySpace: legacySpace, tls: cfg.tls}, nil
}

func dataDir(dir string) string {
	if trimmed := strings.TrimSpace(dir); trimmed != "" {
		return trimmed
	}
	return defaultDataDir
}

// newDevHandler keeps the original development entry point used by the tests: healthz stays
// public and every /api route of the pre-account space requires the development token. A member
// space is neither built nor reachable here.
func newDevHandler(token, dir string, provider model.Completer) (http.Handler, *httpapi.TaskAPI, error) {
	mux := http.NewServeMux()
	mux.Handle("/", httpapi.NewHandler())
	if token == "" {
		log.Print("chat, tasks, apps and bots disabled: ABU_DEV_TOKEN is not configured")
		return mux, nil, nil
	}
	space, err := httpapi.NewSpace(dataDir(dir), token, provider)
	if err != nil {
		return nil, nil, err
	}
	// healthz is answered here; every other path goes straight to the space so a dot segment in
	// an application asset URL is never normalized by an outer mux.
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/healthz" {
			mux.ServeHTTP(w, r)
			return
		}
		space.Handler.ServeHTTP(w, r)
	}), space.Tasks, nil
}

func serve(server *http.Server, srv *server) error {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	serverDone := make(chan error, 1)
	go func() {
		if srv.tls != nil {
			log.Printf("server listening on https://%s", server.Addr)
			serverDone <- server.ListenAndServeTLS(srv.tls.certFile, srv.tls.keyFile)
			return
		}
		log.Printf("development server listening on http://%s", server.Addr)
		serverDone <- server.ListenAndServe()
	}()

	var runErr error
	select {
	case <-ctx.Done():
		stop() // A second signal can force exit.
	case runErr = <-serverDone:
		if errors.Is(runErr, http.ErrServerClosed) {
			runErr = nil
		}
	}

	runErr = errors.Join(runErr, shutdownStores(srv))
	httpCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return errors.Join(runErr, server.Shutdown(httpCtx))
}

// shutdownStores stops the task workers of the legacy space and of every opened account space.
func shutdownStores(srv *server) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var errs []error
	if srv.household != nil {
		errs = append(errs, srv.household.Shutdown(ctx))
	}
	if srv.legacySpace != nil {
		errs = append(errs, srv.legacySpace.Shutdown(ctx))
	}
	return errors.Join(errs...)
}
