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
	Handler http.Handler
	Tasks   *TaskAPI
	chat    *chatHandler
}

// NewSpace opens every private store under dir.
//
// token is the development token every private request must present. An empty token marks a space
// whose caller has already authenticated the request (a household account), so the stores do not
// check credentials themselves; the owner of the space decides who may use it.
//
// A damaged role, chat or application store fails the whole space, because serving it would
// silently drop records. A damaged task store only disables tasks: the other endpoints keep the
// preserved snapshot untouched, and role deletion is refused until a healthy restart loads it.
func NewSpace(dir, token string, provider model.Completer) (*Space, error) {
	if strings.TrimSpace(dir) == "" {
		return nil, errors.New("space directory is required")
	}
	mux := http.NewServeMux()
	bots, err := NewBots(filepath.Join(dir, "bots.json"), token)
	if err != nil {
		return nil, err
	}
	chat, err := NewChatHandlerWithBots(filepath.Join(dir, "messages.json"), token, provider, bots)
	if err != nil {
		return nil, err
	}
	apps, err := NewAppsHandler(dir, token)
	if err != nil {
		return nil, err
	}
	generated := NewGenerated(filepath.Join(dir, "generated.json"), token, bots)
	tasks, err := NewTaskAPIWithGenerated(filepath.Join(dir, "tasks.json"), token, provider, model.DefaultCompletionTimeout, 90*time.Second, bots, generated)
	var taskHandler http.Handler = tasks
	if err != nil {
		log.Print("tasks disabled: task storage could not be initialized; restore the snapshot and restart")
		taskHandler = NewUnavailableTaskHandler(token)
		bots.DisableDelete()
		// The unloadable store has no delete hook, so a role delete would silently skip the
		// tasks it owns and could overwrite a pending intent. Refuse deletes until a healthy
		// restart loads every store.
	}
	// Roll an interrupted role deletion forward now that every child store has loaded. With the
	// task store unavailable the intent stays on disk for the next healthy start, so no child
	// snapshot is left pointing at a removed role.
	if err == nil {
		if err := bots.RecoverPendingDelete(); err != nil {
			return nil, err
		}
	}
	mux.Handle("/api/bots", bots)
	mux.Handle("/api/bots/", bots)
	mux.Handle("/api/chat/", chat)
	mux.Handle("/api/tasks", taskHandler)
	mux.Handle("/api/tasks/", taskHandler)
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
	return &Space{Handler: handler, Tasks: tasks, chat: chat.(*chatHandler)}, nil
}

func (s *Space) Shutdown(ctx context.Context) error {
	var err error
	if s.chat != nil {
		err = s.chat.shutdown(ctx)
	}
	if s.Tasks != nil {
		err = errors.Join(err, s.Tasks.Shutdown(ctx))
	}
	return err
}
