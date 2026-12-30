package httpapi

import (
	"context"
	"errors"
	"log"
	"net/http"
	"path/filepath"
	"strings"
	"time"

	"abu.local/backend/internal/model"
)

// Space is the private /api surface of one data directory: roles, chat, tasks, mini applications
// and generated drafts. Every store of a space has its own files and locks, so two spaces may
// hold the same role, session, task and draft identifiers without ever seeing each other.
type Space struct {
	Handler   http.Handler
	Tasks     *TaskAPI
	Browser   *Browser
	chat      *chatHandler
	generated *Generated
}

// ErrPendingDeleteWithoutTasks means serving writes could acknowledge data that recovery must purge.
var ErrPendingDeleteWithoutTasks = errors.New("cannot recover pending bot deletion with unavailable task storage")

// NewSpace opens every private store under dir.
//
// token is the development token every private request must present. An empty token marks a space
// whose caller has already authenticated the request (a household account), so the stores do not
// check credentials themselves; the owner of the space decides who may use it.
//
// A damaged role, chat or application store fails the whole space, because serving it would
// silently drop records. A damaged task store only disables tasks: the other endpoints keep the
// preserved snapshot untouched, unless a pending role deletion makes it unsafe to serve at all.
func NewSpace(dir, token string, provider model.Completer) (*Space, error) {
	return newSpace(dir, token, provider, nil)
}

// NewSpaceWithBrowser opens a space whose browser feature uses the given configuration. The
// development (pre-account) space passes ephemeral=true so no unauthenticated browser identity
// or credential outlives the process.
func NewSpaceWithBrowser(dir, token string, provider model.Completer, cfg *BrowserConfig, ephemeral bool) (*Space, error) {
	return newSpaceWithBrowser(dir, token, provider, nil, cfg, ephemeral)
}

func newSpace(dir, token string, provider model.Completer, plans *planRuntime) (*Space, error) {
	return newSpaceWithBrowser(dir, token, provider, plans, nil, false)
}

func newSpaceWithBrowser(dir, token string, provider model.Completer, plans *planRuntime, browserCfg *BrowserConfig, ephemeral bool) (*Space, error) {
	if strings.TrimSpace(dir) == "" {
		return nil, errors.New("space directory is required")
	}
	mux := http.NewServeMux()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), token)
	if err != nil {
		return nil, err
	}
	browser := newBrowser(dir, token, bots, provider, browserCfg, ephemeral)
	chat, err := NewChatHandlerWithBots(filepath.Join(dir, "messages.json"), token, provider, bots)
	if err != nil {
		return nil, err
	}
	chat.(*chatHandler).store.browser = browser
	if plans != nil {
		chat.(*chatHandler).store.meterOwner = plans.meterOwner
		browser.meterOwner = plans.meterOwner
	}
	var opened bool
	defer func() {
		if !opened {
			chat.(*chatHandler).store.DB.Close()
		}
	}()
	apps, err := NewAppsHandler(dir, token)
	if err != nil {
		return nil, err
	}
	generated := NewGenerated(filepath.Join(dir, "generated.json"), token, bots)
	defer func() {
		if !opened {
			generated.closeDB()
		}
	}()
	tasks, err := openTaskStore(filepath.Join(dir, "tasks.json"), token, model.DefaultCompletionTimeout, 90*time.Second, bots, generated, plans)
	var taskHandler http.Handler = tasks
	if err != nil {
		// NewBots read the intent before any child workers or routes were started.
		// A healthy restart will purge this role, including any later writes we acknowledged.
		if bots.pendingDeleteID != "" {
			return nil, errors.Join(ErrPendingDeleteWithoutTasks, err)
		}
		log.Print("tasks disabled: task storage could not be initialized; restore the snapshot and restart")
		taskHandler = NewUnavailableTaskHandler(token)
		bots.DisableDelete()
		// The unloadable store has no delete hook, so a role delete would silently skip the
		// tasks it owns and could overwrite a pending intent. Refuse deletes until a healthy
		// restart loads every store.
	}
	if err == nil {
		// Finished scheduled occurrences write their result back into the originating conversation.
		tasks.chat, tasks.browser = chat.(*chatHandler).store, browser
		tasks.SetResultSink(tasks.chat)
		browser.SetResultSink(chat.(*chatHandler).store)
		browser.SetSessionLookup(func(botID, sessionID string) bool {
			store := chat.(*chatHandler).store
			store.mu.Lock()
			defer store.mu.Unlock()
			return store.hasSessionLocked(botID, sessionID)
		})
		tasks.SetSessionLookup(func(botID, sessionID string) bool {
			store := chat.(*chatHandler).store
			store.mu.Lock()
			defer store.mu.Unlock()
			return store.hasSessionLocked(botID, sessionID)
		})
	}
	// Roll an interrupted role deletion forward now that every child store has loaded. Never expose a
	// space until recovery is complete.
	if err == nil {
		if err := bots.RecoverPendingDelete(); err != nil {
			close(tasks.done) // recovery failed: neither scheduling nor model workers may start
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			return nil, errors.Join(err, tasks.Shutdown(ctx))
		}
		// Recovery may fail or purge queued work. Never dispatch a model request
		// for a space until all of its storage is ready to serve.
		tasks.startWorker(provider)
	}
	mux.Handle("/api/bots", bots)
	mux.Handle("/api/bots/", bots)
	mux.Handle("/api/chat/", chat)
	if plans != nil {
		mux.Handle("/api/task-plans", taskHandler)
		mux.Handle("/api/task-plans/", taskHandler)
	}
	mux.Handle("/api/tasks", taskHandler)
	mux.Handle("/api/tasks/", taskHandler)
	mux.Handle("/api/browser", browser.Handler())
	mux.Handle("/api/browser/", browser.Handler())
	// Keep the original path for the app asset allowlist; ServeMux can redirect dot segments.
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		for _, prefix := range []string{"/api/app-drafts", "/api/generated-apps"} {
			if r.URL.Path == prefix || strings.HasPrefix(r.URL.Path, prefix+"/") {
				generated.ServeHTTP(w, r)
				return
			}
		}
		if r.URL.Path == "/api/apps" || strings.HasPrefix(r.URL.Path, "/api/apps/") {
			apps.ServeHTTP(w, r)
			return
		}
		mux.ServeHTTP(w, r)
	})
	opened = true
	return &Space{Handler: handler, Tasks: tasks, Browser: browser, chat: chat.(*chatHandler), generated: generated}, nil
}

func (s *Space) Shutdown(ctx context.Context) error {
	var err error
	if s.chat != nil {
		err = s.chat.shutdown(ctx)
	}
	if s.Tasks != nil {
		if e := s.Tasks.Shutdown(ctx); e != nil {
			return errors.Join(err, e)
		}
	}
	if s.Browser != nil {
		if e := s.Browser.Shutdown(ctx); e != nil {
			return errors.Join(err, e)
		}
	}
	return errors.Join(err, s.generated.closeDB())
}
