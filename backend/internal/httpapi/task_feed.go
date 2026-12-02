package httpapi

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
)

// Never create/import a store, repair a marker, or start a model worker for a read-only
// notification poll or boot probe. Missing pairs with surviving generation evidence fail closed.
func existingTaskDB(dir string, recoverJournal bool) (*sql.DB, error) {
	info, e := os.Lstat(dir)
	if os.IsNotExist(e) {
		return nil, nil
	}
	if e != nil || !info.IsDir() {
		return nil, errors.New("invalid space directory")
	}
	path := filepath.Join(dir, "tasks.json.sqlite")
	seal, se := readGeneration(path + ".ready")
	ledger, le := readGeneration(filepath.Join(dir, ".abu-generations", "tasks.json"))
	info, e = os.Lstat(path)
	if os.IsNotExist(e) && os.IsNotExist(se) && os.IsNotExist(le) {
		return nil, nil
	}
	if e != nil || se != nil || le != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || !bytes.Equal(seal, ledger) {
		return nil, errors.New("invalid task generation")
	}
	abs, e := filepath.Abs(path)
	if e != nil {
		return nil, e
	}
	mode := "ro"
	if journal, e := os.Lstat(path + "-journal"); recoverJournal && e == nil && journal.Mode().IsRegular() && journal.Size() > 0 {
		mode = "rw"
	} // SQLite may have to roll back an uncommitted hot journal on boot.
	u := url.URL{Scheme: "file", Path: abs, RawQuery: "mode=" + mode + "&_pragma=busy_timeout(2000)"}
	db, e := sql.Open("sqlite", u.String())
	if e != nil {
		return nil, e
	}
	db.SetMaxOpenConns(1)
	var format, id string
	if e = db.QueryRow("SELECT format,identity FROM meta").Scan(&format, &id); e != nil || format != "abu-tasks-v1" || string(seal) != id {
		db.Close()
		return nil, errors.New("invalid task generation")
	}
	return db, nil
}

func hasBackgroundWork(dir string) (bool, error) {
	db, e := existingTaskDB(dir, true)
	if e != nil || db == nil {
		return false, e
	}
	defer db.Close()
	var needed bool
	e = db.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='plan' AND state='active') OR EXISTS(SELECT 1 FROM records WHERE kind='task' AND state IN ('queued','running'))").Scan(&needed)
	return needed, e
}

type taskEventPage struct {
	Events     []taskEvent `json:"events"`
	NextCursor string      `json:"nextCursor"`
	HasMore    bool        `json:"hasMore"`
}

func readEvents(w http.ResponseWriter, r *http.Request, db *sql.DB) {
	q, ok := planQuery(r, "after", "limit")
	after := q.Get("after")
	limit := int64(50)
	if q.Has("limit") {
		var good bool
		limit, good = cursorInt(q.Get("limit"))
		ok = ok && good && limit >= 1 && limit <= 50
	}
	n, parsed := cursorInt(after)
	if !ok || after != "latest" && !parsed {
		apiError(w, 400, "invalid_cursor")
		return
	}
	page := taskEventPage{Events: []taskEvent{}, NextCursor: strconv.FormatInt(n, 10)}
	if db == nil {
		writeJSON(w, 200, page)
		return
	}
	if after == "latest" {
		var head int64
		if e := db.QueryRow("SELECT coalesce(max(seq),0) FROM records WHERE kind='event'").Scan(&head); e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		page.NextCursor = strconv.FormatInt(head, 10)
	} else {
		rs, e := db.Query("SELECT seq,data FROM records WHERE kind='event' AND seq>? ORDER BY seq LIMIT ?", n, limit+1)
		if e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		defer rs.Close()
		for rs.Next() {
			if int64(len(page.Events)) == limit {
				page.HasMore = true
				break
			}
			var seq int64
			var raw []byte
			var ev taskEvent
			if e = rs.Scan(&seq, &raw); e != nil {
				break
			}
			if e = json.Unmarshal(raw, &ev); e != nil {
				break
			}
			ev.Cursor = strconv.FormatInt(seq, 10)
			page.NextCursor = ev.Cursor
			page.Events = append(page.Events, ev)
		}
		if e != nil || rs.Err() != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
	}
	writeJSON(w, 200, page)
}

func (h *Household) taskEvents(w http.ResponseWriter, r *http.Request, name string) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		apiError(w, 405, "method_not_allowed")
		return
	}
	// Capture the bounded page before writing to the network; a slow client must not delay
	// account retirement. Serialize directory reads with unlink/close, not with model calls.
	buffer := &bufferedResponse{header: http.Header{}}
	func() {
		h.retire.RLock()
		defer h.retire.RUnlock()
		if !h.accounts.ActiveAccount(name) {
			apiError(buffer, 401, "unauthorized")
			return
		}
		h.mu.Lock()
		closed := h.closed
		entry := h.spaces[name]
		if entry == nil {
			defer h.mu.Unlock()
		} else {
			h.mu.Unlock()
		} // no concurrent cold-to-open role purge during this short read
		if closed {
			apiError(buffer, 503, "storage_unavailable")
			return
		}
		if entry != nil {
			if entry.err != nil || entry.space == nil || entry.space.Tasks == nil {
				apiError(buffer, 503, "storage_unavailable")
				return
			}
			tasks := entry.space.Tasks
			tasks.bots.mu.RLock()
			defer tasks.bots.mu.RUnlock()
			if tasks.bots.pendingDeleteID != "" {
				apiError(buffer, 503, "storage_unavailable")
				return
			}
			readEvents(buffer, r, tasks.DB)
			return
		}
		dir := filepath.Join(h.dir, "household", name)
		if deleteIntentExists(filepath.Join(dir, "bots.json")) {
			apiError(buffer, 503, "storage_unavailable")
			return
		}
		db, e := existingTaskDB(dir, false)
		if e != nil {
			apiError(buffer, 503, "storage_unavailable")
			return
		}
		if db != nil {
			defer db.Close()
		}
		readEvents(buffer, r, db)
	}()
	buffer.flush(w)
}
