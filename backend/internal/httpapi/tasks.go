package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

const (
	taskLimit     = 200
	taskTextLimit = 4000
	taskBodyLimit = 64 * 1024
)

var taskIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

type task struct {
	WebMonitor bool   `json:"webMonitor,omitempty"`
	ID         string `json:"id"`
	BotID      string `json:"botId"`
	// SessionID is set only for plan occurrences started from one conversation; the result is
	// delivered back into that same session by the chat store.
	SessionID string `json:"sessionId,omitempty"`
	// DeliveryState exposes the chat handoff outcome separately from execution success.
	DeliveryState string    `json:"deliveryState,omitempty"`
	DeliveryError string    `json:"deliveryError,omitempty"`
	Content       string    `json:"content"`
	Status        string    `json:"status"`
	Result        string    `json:"result,omitempty"`
	Error         string    `json:"error,omitempty"`
	CreatedAt     time.Time `json:"createdAt"`
	UpdatedAt     time.Time `json:"updatedAt"`
}

type storedTask struct {
	MonitorBirth string `json:"monitorBirth,omitempty"`
	PlanID       string `json:"planId,omitempty"`
	task
	Instructions string `json:"instructionsSnapshot"`
}

type taskAvailability struct {
	ModelConfigured  bool `json:"modelConfigured"`
	StorageAvailable bool `json:"storageAvailable"`
}

type taskResponse struct {
	taskAvailability
	Task task `json:"task"`
}

// One physical model call can outlive its cancelled row (and even a recreated
// role with the same IDs). seq identifies the original durable generation.
type taskFlight struct {
	seq               int64
	bot, id           string
	cancel            context.CancelFunc
	cancelled, purged bool
}

// TaskAPI owns the dev-only local task store and its single model worker.
type TaskAPI struct {
	browser *Browser
	chat    *chatStore
	mu      sync.Mutex
	plans   *planRuntime
	*rowStore
	bots              *Bots
	provider          model.Completer
	timeout           time.Duration
	draftTimeout      time.Duration
	handler           http.Handler
	wake              chan struct{}
	planWake          chan struct{}
	done              chan struct{}
	workerCtx         context.Context
	stop              context.CancelFunc
	flight            *taskFlight
	storageFailed     bool
	generated         *Generated
	resultSink        taskResultSink
	sessionExists     func(botID, sessionID string) bool
	deliveryCursor    int64
	deliveryScanLimit int
	// deliveryMu serializes sweeps so two callers never share and advance one cursor.
	deliveryMu sync.Mutex
}

// setDeliveryScanLimitForTest bounds one delivery batch; the sweep continues across batches.
func (s *TaskAPI) setDeliveryScanLimitForTest(n int) {
	if n < 1 {
		n = 1
	}
	s.mu.Lock()
	s.deliveryScanLimit = n
	s.mu.Unlock()
}

const deliverySweepCap = 1024

// taskResultSink lets the scheduler hand a finished occurrence back to the conversation that
// created it without coupling the task store to chat storage internals.
type taskResultSink interface {
	DeliverTaskResult(botID, sessionID, taskID, content string) error
}

func (s *TaskAPI) resultSinkSnapshot() taskResultSink {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.resultSink
}

func (s *TaskAPI) SetResultSink(sink taskResultSink) {
	s.mu.Lock()
	s.resultSink = sink
	s.mu.Unlock()
	// A restart re-inherits finished runs whose handoff never committed; retry via the existing
	// worker wake-up instead of adding a polling process.
	s.notify()
}

// SetSessionLookup binds plan validation to the chat store of the same private space.
func (s *TaskAPI) SetSessionLookup(exists func(botID, sessionID string) bool) {
	s.sessionExists = exists
}

func NewTaskAPI(path, token string, provider model.Completer, timeout time.Duration) (*TaskAPI, error) {
	return NewTaskAPIWithBots(path, token, provider, timeout, nil)
}

func NewTaskAPIWithBots(path, token string, provider model.Completer, timeout time.Duration, bots *Bots) (*TaskAPI, error) {
	return newTaskAPI(path, token, provider, timeout, timeout, bots, nil)
}

func NewTaskAPIWithGenerated(path, token string, provider model.Completer, timeout, draftTimeout time.Duration, bots *Bots, generated *Generated) (*TaskAPI, error) {
	return newTaskAPI(path, token, provider, timeout, draftTimeout, bots, generated)
}

func newTaskAPI(path, token string, provider model.Completer, timeout, draftTimeout time.Duration, bots *Bots, generated *Generated) (*TaskAPI, error) {
	api, e := openTaskStore(path, token, timeout, draftTimeout, bots, generated, nil)
	if e == nil {
		api.startWorker(provider)
	}
	return api, e
}

// openTaskStore restores durable state and registers delete hooks. Its owner
// starts the worker (or explicitly chooses none) once before exposing the API.
func openTaskStore(path, token string, timeout, draftTimeout time.Duration, bots *Bots, generated *Generated, plans *planRuntime) (*TaskAPI, error) {
	if token != "" && len(token) < 32 {
		return nil, errors.New("ABU_DEV_TOKEN must contain at least 32 bytes")
	}
	if timeout <= 0 || draftTimeout <= 0 {
		return nil, errors.New("task timeout must be positive")
	}
	db, err := openRows(path, "abu-tasks-v1", func(tx *sql.Tx) error {
		rows, e := loadTaskSnapshot(path, bots)
		if e != nil {
			return e
		}
		return insertRows(tx, "task", rows)
	})
	if err != nil {
		return nil, err
	}
	if err = db.checkOwners(bots); err != nil {
		db.Close()
		return nil, err
	}
	if plans != nil {
		if _, err := db.Exec(planSchema); err != nil {
			db.Close()
			return nil, err
		}
	}
	if err = db.recoverRows("task", func(raw []byte) (any, error) {
		var v storedTask
		e := json.Unmarshal(raw, &v)
		v.transition("interrupted", "", "interrupted")
		return v, e
	}); err != nil {
		db.Close()
		return nil, err
	}
	ctx, stop := context.WithCancel(context.Background())
	api := &TaskAPI{
		plans: plans, rowStore: db, bots: bots, timeout: timeout, draftTimeout: draftTimeout,
		planWake: make(chan struct{}, 1), wake: make(chan struct{}, 1), done: make(chan struct{}),
		workerCtx: ctx, stop: stop, generated: generated,
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/tasks", api.list)
	mux.HandleFunc("POST /api/tasks", api.create)
	mux.HandleFunc("GET /api/tasks/{id}", api.record)
	mux.HandleFunc("POST /api/tasks/{id}/cancel", api.record)
	if plans != nil {
		mux.HandleFunc("GET /api/task-plans", api.listPlans)
		mux.HandleFunc("POST /api/task-plans", api.createPlan)
		mux.HandleFunc("GET /api/task-plans/{id}", api.getPlan)
		mux.HandleFunc("PUT /api/task-plans/{id}", api.updatePlan)
		mux.HandleFunc("DELETE /api/task-plans/{id}", api.updatePlan)
	}
	api.handler = spaceGuard(token, mux)

	if generated != nil {
		generated.worker = api
	}
	if bots != nil {
		bots.RegisterDeleteHook(api)
	}
	return api, nil
}
func (s *TaskAPI) startWorker(provider model.Completer) {
	s.provider = provider
	if provider == nil && s.plans == nil {
		close(s.done)
		return
	}
	go func() {
		defer close(s.done)
		var group sync.WaitGroup
		if s.plans != nil {
			group.Go(s.runPlans)
		}
		if provider != nil {
			s.run()
		}
		group.Wait()
	}()
	s.notify()
}

// NewUnavailableTaskHandler reports a startup storage fault without exposing it or starting a worker.
func NewUnavailableTaskHandler(token string) http.Handler {
	return spaceGuard(token, http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		taskError(w, http.StatusServiceUnavailable, "storage_unavailable")
	}))
}

func (s *TaskAPI) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.handler.ServeHTTP(w, r)
}

// Shutdown stops new runs, cancels the active call, and waits for its final write.
// Queued tasks are left on disk for the next start.
func (s *TaskAPI) Shutdown(ctx context.Context) error {
	if e := s.stopWorker(ctx); e != nil {
		return e
	}
	return s.DB.Close()
}
func (s *TaskAPI) stopWorker(ctx context.Context) error {
	s.mu.Lock()
	s.stop()
	s.mu.Unlock()
	select {
	case <-s.done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *TaskAPI) list(w http.ResponseWriter, r *http.Request) {
	q, e := url.ParseQuery(r.URL.RawQuery)
	if e != nil {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	var before int64
	if v, ok := q["before"]; ok {
		if len(v) != 1 {
			apiError(w, 400, "invalid_task")
			return
		}
		before, e = strconv.ParseInt(v[0], 10, 64)
		if e != nil || before < 1 {
			apiError(w, 400, "invalid_task")
			return
		}
		q.Del("before")
	}
	sessionID := q.Get("sessionId")
	legacy := q.Get("legacy") == "true"
	if q.Has("legacy") && q.Get("legacy") != "true" || q.Has("sessionId") && !taskIDPattern.MatchString(sessionID) ||
		sessionID != "" && q.Has("legacy") {
		apiError(w, 400, "invalid_task")
		return
	}
	q.Del("sessionId")
	q.Del("legacy")
	scope := r.Clone(r.Context())
	scope.URL.RawQuery = q.Encode()
	id, all, ok := queryBotID(scope, true)
	if !ok {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	if !all {
		if _, ok := s.bots.resolve(w, id); !ok {
			return
		}
	}
	s.mu.Lock()
	where := "kind='task'"
	args := []any{}
	if !all {
		where += " AND bot=?"
		args = append(args, id)
	}
	// Task rows carry their conversation in the scope column, so filtering happens before paging.
	if sessionID != "" {
		where += " AND session=?"
		args = append(args, sessionID)
	} else if legacy {
		where += " AND session=''"
	}
	if before > 0 {
		where += " AND seq<?"
		args = append(args, before)
	}
	rs, e := s.Query("SELECT seq,data FROM records WHERE "+where+" ORDER BY seq DESC LIMIT ?", append(args, taskLimit+1)...)
	if e != nil {
		s.mu.Unlock()
		apiError(w, 503, "storage_unavailable")
		return
	}
	tasks := []task{}
	var seq int64
	cursor := ""
	for rs.Next() {
		if len(tasks) == taskLimit {
			cursor = strconv.FormatInt(seq, 10)
			break
		}
		var raw []byte
		var row storedTask
		if e = rs.Scan(&seq, &raw); e != nil {
			break
		}
		if e = json.Unmarshal(raw, &row); e != nil {
			break
		}
		tasks = append(tasks, s.visible(row).task)
	}
	e = errors.Join(e, rs.Err(), rs.Close())
	if e != nil {
		s.mu.Unlock()
		apiError(w, 503, "storage_unavailable")
		return
	}
	slices.Reverse(tasks)
	response := struct {
		taskAvailability
		Tasks      []task `json:"tasks"`
		NextBefore string `json:"nextBefore,omitempty"`
	}{s.availability(), tasks, cursor}
	s.mu.Unlock()
	// Loading the task list also reconciles a finished occurrence whose chat handoff is pending.
	s.notify()
	writeJSON(w, http.StatusOK, response)
}

func (s *TaskAPI) create(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	if err != nil {
		badTaskBody(w, err)
		return
	}
	fields, ok := scopedBody(raw, []string{"id", "content"}, []string{"sessionId"})
	var input task
	if !ok || json.Unmarshal(raw, &input) != nil || !taskIDPattern.MatchString(input.ID) || !validTaskText(input.Content) ||
		(input.SessionID != "" && !taskIDPattern.MatchString(input.SessionID)) {
		taskError(w, http.StatusBadRequest, "invalid_task")
		return
	}
	if input.SessionID != "" && s.sessionExists != nil && !s.sessionExists(bodyBotID(fields), input.SessionID) {
		taskError(w, http.StatusNotFound, "session_not_found")
		return
	}
	// The role read lock is held across the persisted task row, so a concurrent role deletion
	// cannot remove the role between the existence check and this write.
	if status, code := s.bots.withBotReadLock(bodyBotID(fields), func(bot Bot) {
		response, status, code := s.submit(bot, input.ID, input.Content, input.SessionID)
		if code != "" {
			taskError(w, status, code)
			return
		}
		writeJSON(w, status, response)
	}); code != "" {
		taskError(w, status, code)
	}
}

func (s *TaskAPI) submit(bot Bot, id, content, sessionID string) (taskResponse, int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	row, e := readOne[storedTask](s, "kind='task' AND bot=? AND session=? AND id=?", bot.ID, sessionID, id)
	if errors.Is(e, sql.ErrNoRows) {
		// Older clients address tasks by role and ID. Do not introduce new
		// ambiguous IDs, but allow an exact retry of an existing duplicate.
		if _, err := s.get(bot.ID, id); !errors.Is(err, sql.ErrNoRows) {
			if err == nil || errors.Is(err, errAmbiguousTask) {
				return taskResponse{}, http.StatusConflict, "id_conflict"
			}
			return taskResponse{}, http.StatusServiceUnavailable, "storage_unavailable"
		}
	}
	if e == nil {
		if row.Content != content || row.SessionID != sessionID {
			return taskResponse{}, http.StatusConflict, "id_conflict"
		}
		return taskResponse{s.availability(), s.visible(row).task}, http.StatusOK, ""
	}
	switch {
	case s.storageFailed || !errors.Is(e, sql.ErrNoRows):
		return taskResponse{}, http.StatusServiceUnavailable, "storage_unavailable"
	case s.workerCtx.Err() != nil:
		return taskResponse{}, http.StatusServiceUnavailable, "shutting_down"
	case model.Snapshot(s.provider) == nil:
		return taskResponse{}, http.StatusServiceUnavailable, "model_not_configured"
	}
	var active int
	if e := s.QueryRow("SELECT count(*) FROM records WHERE kind='task' AND state IN ('running','queued')").Scan(&active); e != nil {
		return taskResponse{}, 503, "storage_unavailable"
	}
	if active >= taskLimit {
		return taskResponse{}, 409, "task_limit"
	}
	now := time.Now().UTC()
	entry := task{ID: id, BotID: bot.ID, SessionID: sessionID, Content: content, Status: "queued", CreatedAt: now, UpdatedAt: now}
	if !s.persist(storedTask{task: entry, Instructions: bot.Instructions}) {
		return taskResponse{}, http.StatusServiceUnavailable, "storage_unavailable"
	}
	s.notify()
	return taskResponse{s.availability(), entry}, http.StatusCreated, ""
}

func (s *TaskAPI) record(w http.ResponseWriter, r *http.Request) {
	q, ok := planQuery(r, "botId", "sessionId")
	sessionID := q.Get("sessionId")
	if !ok || q.Has("sessionId") && !taskIDPattern.MatchString(sessionID) {
		apiError(w, 400, "invalid_task")
		return
	}
	botID := q.Get("botId")
	if !q.Has("botId") {
		botID = defaultBotID
	}
	if !taskIDPattern.MatchString(botID) {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	if _, ok := s.bots.resolve(w, botID); !ok {
		return
	}
	id := r.PathValue("id")
	cancel := r.Method == http.MethodPost
	if cancel {
		raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
		if err != nil {
			badTaskBody(w, err)
			return
		}
		if len(raw) != 0 {
			taskError(w, http.StatusBadRequest, "invalid_task")
			return
		}
	}
	response, status, code := s.readOrCancel(botID, id, sessionID, cancel)
	if code != "" {
		taskError(w, status, code)
		return
	}
	writeJSON(w, status, response)
}

func (s *TaskAPI) readOrCancel(botID, id, sessionID string, cancel bool) (taskResponse, int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var current storedTask
	var e error
	if sessionID == "" {
		current, e = s.get(botID, id)
	} else {
		current, e = readOne[storedTask](s, "kind='task' AND bot=? AND session=? AND id=?", botID, sessionID, id)
	}
	if errors.Is(e, errAmbiguousTask) {
		return taskResponse{}, 409, "id_conflict"
	}
	if e != nil && !errors.Is(e, sql.ErrNoRows) {
		return taskResponse{}, 503, "storage_unavailable"
	}
	if e != nil {
		return taskResponse{}, http.StatusNotFound, "task_not_found"
	}
	wasRunning := current.Status == "running"
	if cancel && (current.Status == "queued" || current.Status == "running") {
		var seq int64
		if wasRunning {
			if err := s.QueryRow("SELECT seq FROM records WHERE kind='task' AND bot=? AND session=? AND id=?", botID, current.SessionID, id).Scan(&seq); err != nil {
				return taskResponse{}, 503, "storage_unavailable"
			}
		}
		if s.storageFailed || !s.change(&current, "cancelled", "", "") {
			return taskResponse{}, http.StatusServiceUnavailable, "storage_unavailable"
		}
		if f := s.flight; wasRunning && f != nil && f.seq == seq && f.bot == botID && f.id == id {
			f.cancelled = true
			f.cancel()
		}
	}
	return taskResponse{s.availability(), s.visible(current).task}, http.StatusOK, ""
}

func (s *TaskAPI) availability() taskAvailability {
	return taskAvailability{model.Snapshot(s.provider) != nil, !s.storageFailed}
}

// CheckBotDeletable refuses a role whose tasks are still queued or running, and reports a
// faulted task store instead of deleting against data that cannot be rewritten.
func (s *TaskAPI) CheckBotDeletable(botID string) (int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.storageFailed {
		return 503, "storage_unavailable"
	}
	var busy bool
	if e := s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='task' AND state IN ('queued','running') AND bot=?)", botID).Scan(&busy); e != nil {
		return 503, "storage_unavailable"
	}
	if busy {
		return 409, "bot_busy"
	}
	return 0, ""
}
func (s *TaskAPI) PurgeBot(botID string) (func() error, int, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.storageFailed {
		return nil, 503, "storage_unavailable"
	}
	f := s.flight
	if f == nil || f.bot != botID || f.purged {
		return s.purge(botID)
	}
	if !f.cancelled {
		return nil, 409, "bot_busy"
	}
	var seq int64
	if e := s.QueryRow("SELECT seq FROM records WHERE seq=? AND kind='task' AND bot=? AND id=? AND state='cancelled'", f.seq, botID, f.id).Scan(&seq); e != nil {
		s.freeze()
		return nil, 503, "storage_unavailable"
	}
	undo, status, code := s.purge(botID)
	if code != "" {
		return nil, status, code
	}
	f.purged = true
	return func() error {
		s.mu.Lock()
		defer s.mu.Unlock()
		if e := undo(); e != nil {
			return e
		}
		f.purged = false
		return nil
	}, 0, ""
}

var errAmbiguousTask = errors.New("task ID requires a session")

func (s *TaskAPI) get(bot, id string) (storedTask, error) {
	rows, err := readRows[storedTask](s, "kind='task' AND bot=? AND id=? LIMIT 2", bot, id)
	if err != nil {
		return storedTask{}, err
	}
	switch len(rows) {
	case 0:
		return storedTask{}, sql.ErrNoRows
	case 1:
		return rows[0], nil
	default:
		return storedTask{}, errAmbiguousTask
	}
}
func (s *TaskAPI) visible(v storedTask) storedTask {
	if s.storageFailed && v.Status == "running" {
		v.Status, v.Error = "interrupted", "storage_uncertain"
	}
	return v
}

func validTaskText(text string) bool {
	return utf8.ValidString(text) && strings.TrimSpace(text) != "" && utf8.RuneCountInString(text) <= taskTextLimit
}

// Reject unpaired surrogates before encoding/json can turn them into U+FFFD,
// which would make a different input appear idempotent.
func validUTF16Escapes(raw []byte) bool {
	for i := 0; i+1 < len(raw); i++ {
		if raw[i] != '\\' {
			continue
		}
		i++
		if raw[i] != 'u' {
			continue
		}
		if i+4 >= len(raw) {
			return false
		}
		code, err := strconv.ParseUint(string(raw[i+1:i+5]), 16, 16)
		if err != nil || (code >= 0xdc00 && code <= 0xdfff) {
			return false
		}
		i += 4
		if code >= 0xd800 && code <= 0xdbff {
			if i+6 >= len(raw) || raw[i+1] != '\\' || raw[i+2] != 'u' {
				return false
			}
			low, err := strconv.ParseUint(string(raw[i+3:i+7]), 16, 16)
			if err != nil || low < 0xdc00 || low > 0xdfff {
				return false
			}
			i += 6
		}
	}
	return true
}

func badTaskBody(w http.ResponseWriter, err error) {
	var excess *http.MaxBytesError
	if errors.As(err, &excess) {
		taskError(w, http.StatusRequestEntityTooLarge, "body_too_large")
		return
	}
	taskError(w, http.StatusBadRequest, "invalid_task")
}

func taskError(w http.ResponseWriter, status int, code string) {
	writeJSON(w, status, map[string]string{"error": code})
}

func (s *TaskAPI) notify() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

func (s *TaskAPI) run() {
	for s.workerCtx.Err() == nil && (s.plans == nil || s.plans.active()) {
		if provider := model.Snapshot(s.provider); provider != nil {
			text := s.runNext(provider)
			delivered := s.deliverPending()
			var owner string
			if s.plans != nil {
				owner = s.plans.meterOwner
			}
			parent := model.WithCall(s.workerCtx, model.CallScope{Owner: owner, Kind: "generated"})
			generated := (s.plans == nil || s.plans.foreground.Load() && s.plans.active()) && s.generated.runNext(parent, model.Snapshot(s.provider), s.timeout, s.draftTimeout)
			if text || delivered || generated {
				continue
			}
		}
		select {
		case <-s.workerCtx.Done():
			return
		case <-s.wake:
		}
	}
}

func (s *TaskAPI) runNext(provider model.Completer) bool {
	if provider == nil {
		return false
	}
	s.mu.Lock()
	if s.storageFailed || s.workerCtx.Err() != nil || s.plans != nil && !s.plans.active() {
		s.mu.Unlock()
		return false
	}
	var seq int64
	var raw []byte
	var row storedTask
	e := s.QueryRow("SELECT seq,data FROM records WHERE kind='task' AND state='queued' ORDER BY seq LIMIT 1").Scan(&seq, &raw)
	if e == nil {
		e = json.Unmarshal(raw, &row)
	}
	if e != nil && !errors.Is(e, sql.ErrNoRows) {
		s.freeze()
	}
	if e != nil || !s.change(&row, "running", "", "") {
		s.mu.Unlock()
		return false
	}
	var owner string
	if s.plans != nil {
		owner = s.plans.meterOwner
	}
	parent := model.WithCall(s.workerCtx, model.CallScope{Owner: owner, Role: row.BotID, Session: row.SessionID, Kind: "task"})
	ctx, cancel := context.WithTimeout(parent, s.timeout)
	f := &taskFlight{seq: seq, bot: row.BotID, id: row.ID, cancel: cancel}
	s.flight = f
	s.mu.Unlock()

	var output string
	var check monitorCheck
	err := ctx.Err()
	if err == nil && s.plans != nil && !s.plans.active() {
		err = context.Canceled
	}
	if row.WebMonitor || row.MonitorBirth != "" {
		check = s.checkMonitor(ctx, row, provider)
		if check.release != nil {
			defer check.release()
		}
	} else if err == nil {
		output, err = provider.Complete(ctx, append(rolePrompt(row.Instructions), model.Message{Role: "user", Content: row.Content}))
	}
	timedOut := errors.Is(ctx.Err(), context.DeadlineExceeded) || errors.Is(err, context.DeadlineExceeded)

	s.mu.Lock()
	var deliverBot, deliverSession, deliverTask, deliverText string
	defer func() {
		s.mu.Unlock()
		if deliverTask != "" {
			s.persistDelivery(deliverBot, deliverTask, deliverSession, deliverText)
		}
	}()
	defer cancel()
	defer func() { s.flight = nil }()
	row, e = readOne[storedTask](s, "kind='task' AND seq=? AND bot=? AND id=?", f.seq, f.bot, f.id)
	if errors.Is(e, sql.ErrNoRows) && f.cancelled && f.purged {
		return true
	}
	if e != nil {
		s.freeze()
		return true
	}
	if s.storageFailed || f.cancelled || row.Status != "running" {
		return true
	}
	if row.WebMonitor || row.MonitorBirth != "" {
		s.finishMonitor(ctx, row, check)
		return true
	}
	switch {
	case s.workerCtx.Err() != nil || s.plans != nil && !s.plans.active():
		s.change(&row, "interrupted", "", "interrupted")
	case timedOut:
		s.change(&row, "failed", "", "model_timeout")
	case err != nil, !utf8.ValidString(output):
		s.change(&row, "failed", "", "model_failed")
	default:
		// Slice on the first rune boundary beyond the limit without widening all the output.
		count := 0
		for offset := range output {
			if count == taskTextLimit {
				output = strings.Clone(output[:offset])
				break
			}
			count++
		}
		if strings.TrimSpace(output) == "" {
			s.change(&row, "failed", "", "model_failed")
		} else if s.change(&row, "completed", output, "") && row.SessionID != "" {
			deliverBot, deliverSession, deliverTask, deliverText = row.BotID, row.SessionID, row.ID, output
		}
	}
	return true
}

// persistDelivery writes the chat handoff and durably records its outcome. A temporary sink error
// keeps the completed result retryable; a permanent one is terminal so it cannot block others.
func (s *TaskAPI) persistDelivery(botID, taskID, sessionID, text string) {
	sink := s.resultSinkSnapshot()
	if sink == nil {
		return
	}
	s.recordDelivery(botID, taskID, sink.DeliverTaskResult(botID, sessionID, taskID, text))
}

// recordDelivery persists one handoff outcome without executing it.
func (s *TaskAPI) recordDelivery(botID, taskID string, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	row, e := readOne[storedTask](s, "kind='task' AND bot=? AND id=?", botID, taskID)
	if e != nil {
		return
	}
	switch {
	case err == nil:
		row.DeliveryState, row.DeliveryError = "delivered", ""
	case errors.Is(err, errTaskDeliveryPermanent):
		row.DeliveryState, row.DeliveryError = "undeliverable", "permanent"
	default:
		row.DeliveryState, row.DeliveryError = "failed", "temporary"
	}
	s.persist(row)
}

type pendingDelivery struct {
	seq int64
	row storedTask
}

func (s *TaskAPI) pendingDeliveryBatch(cursor int64) ([]pendingDelivery, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	limit := s.deliveryScanLimit
	if limit < 1 {
		limit = 64
	}
	rs, e := s.Query("SELECT seq,data FROM records WHERE kind='task' AND state='completed' AND session != '' "+
		"AND coalesce(json_extract(data,'$.deliveryState'),'') NOT IN ('delivered','undeliverable') "+
		"AND seq>? ORDER BY seq LIMIT ?", cursor, limit)
	if e != nil {
		return nil, e
	}
	defer rs.Close()
	out := []pendingDelivery{}
	for rs.Next() {
		var seq int64
		var raw []byte
		if e := rs.Scan(&seq, &raw); e != nil {
			return nil, e
		}
		var row storedTask
		if e := json.Unmarshal(raw, &row); e != nil {
			return nil, e
		}
		out = append(out, pendingDelivery{seq: seq, row: row})
	}
	return out, rs.Err()
}

// deliverPending sweeps finished occurrences whose handoff is not final. It advances a bounded
// cursor across batches, attempts each row at most once per call, marks permanent failures terminal,
// and leaves temporary ones retryable for the next wake (startup, task-list load, new work).
func (s *TaskAPI) deliverPending() bool {
	s.deliveryMu.Lock()
	defer s.deliveryMu.Unlock()
	sink := s.resultSinkSnapshot()
	if sink == nil {
		return false
	}
	s.mu.Lock()
	cursor := s.deliveryCursor
	disabled := s.storageFailed || s.workerCtx.Err() != nil
	s.mu.Unlock()
	if disabled {
		return false
	}
	attempted := 0
	deliveredAny := false
	reachedEnd := false
	for attempted < deliverySweepCap {
		rows, e := s.pendingDeliveryBatch(cursor)
		if e != nil {
			break
		}
		if len(rows) == 0 {
			reachedEnd = true
			break
		}
		for _, pending := range rows {
			row := pending.row
			var err error
			if row.MonitorBirth != "" {
				err = s.chat.deliverTaskResult(row.BotID, row.SessionID, row.ID, row.Result, row.MonitorBirth)
			} else {
				err = sink.DeliverTaskResult(row.BotID, row.SessionID, row.ID, row.Result)
			}
			if err == nil {
				deliveredAny = true
			}
			s.recordDelivery(pending.row.BotID, pending.row.ID, err)
			cursor = pending.seq
			attempted++
		}
	}
	s.mu.Lock()
	if reachedEnd {
		s.deliveryCursor = 0
	} else {
		s.deliveryCursor = cursor
	}
	s.mu.Unlock()
	return deliveredAny || attempted > 0 && !reachedEnd
}
