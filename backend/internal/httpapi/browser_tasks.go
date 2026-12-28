package httpapi

import (
	"context"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

const browserTaskGoogleFirstResult = "google_first_result"

const browserTaskQueryLimit = 512

type browserTaskView struct {
	browserTask
	QueuePosition int `json:"queuePosition,omitempty"`
}

func (b *Browser) taskView(task browserTask) browserTaskView {
	view := browserTaskView{browserTask: task}
	tasks := b.store.tasksFor(task.IdentityID)
	position := 0
	for _, candidate := range tasks {
		if candidate.Status != browserTaskQueued {
			continue
		}
		position++
		if candidate.ID == task.ID {
			view.QueuePosition = position
			break
		}
	}
	return view
}

func (b *Browser) createBrowserTask(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	identity, status, code := b.ensureIdentity(r.PathValue("id"))
	if code != "" {
		apiError(w, status, code)
		return
	}
	var input struct {
		ID        string `json:"id"`
		BotID     string `json:"botId"`
		SessionID string `json:"sessionId,omitempty"`
		Content   string `json:"content"`
		Kind      string `json:"kind,omitempty"`
	}
	if !readBrowserJSON(w, r, &input) || !taskIDPattern.MatchString(input.ID) || !taskIDPattern.MatchString(input.BotID) ||
		!validTaskText(input.Content) || (input.SessionID != "" && !taskIDPattern.MatchString(input.SessionID)) ||
		(input.Kind != "" && input.Kind != browserTaskGoogleFirstResult && input.Kind != browserTaskPublicPageRead) {
		apiError(w, http.StatusBadRequest, "invalid_browser_task")
		return
	}
	if input.Kind == browserTaskPublicPageRead {
		target, targetErr := b.validatePublicPageURL(input.Content)
		if targetErr != nil {
			apiError(w, http.StatusBadRequest, "browser_url_not_allowed")
			return
		}
		input.Content = target
	}
	if input.Kind == browserTaskGoogleFirstResult && utf8.RuneCountInString(strings.TrimSpace(input.Content)) > browserTaskQueryLimit {
		apiError(w, http.StatusBadRequest, "invalid_browser_task")
		return
	}
	b.mu.Lock()
	sessionExists := b.sessionExists
	b.mu.Unlock()
	if input.SessionID != "" && sessionExists != nil && !sessionExists(input.BotID, input.SessionID) {
		apiError(w, http.StatusNotFound, "session_not_found")
		return
	}
	if input.Kind != browserTaskGoogleFirstResult && input.Kind != browserTaskPublicPageRead && model.Snapshot(b.provider) == nil {
		apiError(w, http.StatusServiceUnavailable, "model_not_configured")
		return
	}
	if b.bots == nil {
		apiError(w, http.StatusNotFound, "bot_not_found")
		return
	}
	if _, ok := b.bots.lookup(input.BotID); !ok {
		apiError(w, http.StatusNotFound, "bot_not_found")
		return
	}
	// Serialize authorization, duplicate admission and persistence with grant revocation and
	// identity close. The gate is per identity and never spans browser/network work.
	gate := b.identityGate(identity.ID)
	gate.Lock()
	defer gate.Unlock()
	if !b.store.authorized(identity.ID, input.BotID) {
		apiError(w, http.StatusForbidden, "browser_bot_not_authorized")
		return
	}
	if existing, ok := b.store.task(input.ID); ok {
		if existing.IdentityID != identity.ID || existing.BotID != input.BotID || existing.Content != input.Content ||
			existing.SessionID != input.SessionID || existing.Kind != input.Kind {
			apiError(w, http.StatusConflict, "id_conflict")
			return
		}
		writeJSON(w, http.StatusOK, b.taskView(existing))
		return
	}
	b.mu.Lock()
	session := b.sessions[identity.ID]
	quarantined := session != nil && (session.pageError != "" || session.closing)
	b.mu.Unlock()
	if quarantined {
		apiError(w, http.StatusConflict, "browser_quarantined")
		return
	}
	active := 0
	for _, task := range b.store.tasksFor(identity.ID) {
		switch task.Status {
		case browserTaskQueued, browserTaskRunning, browserTaskWaiting:
			active++
		}
	}
	if active >= browserQueueLimit {
		apiError(w, http.StatusConflict, "browser_queue_full")
		return
	}
	task, err := b.store.addTask(browserTask{
		ID: input.ID, IdentityID: identity.ID, BotID: input.BotID, SessionID: input.SessionID,
		Content: input.Content, Kind: input.Kind, Status: browserTaskQueued, CreatedAt: b.now().UTC(),
	})
	if err != nil {
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	if task.Kind == browserTaskPublicPageRead {
		b.startPublicPageRead(task)
	} else {
		b.mu.Lock()
		b.ensureWorkerLocked(identity.ID)
		b.mu.Unlock()
		b.notifyWorker(identity.ID)
	}
	writeJSON(w, http.StatusCreated, b.taskView(task))
}

func (b *Browser) listBrowserTasks(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	identity, status, code := b.ensureIdentity(r.PathValue("id"))
	if code != "" {
		apiError(w, status, code)
		return
	}
	tasks := b.store.tasksFor(identity.ID)
	if len(tasks) > 100 {
		tasks = tasks[len(tasks)-100:]
	}
	views := make([]browserTaskView, 0, len(tasks))
	for _, task := range tasks {
		views = append(views, b.taskView(task))
	}
	slices.Reverse(views)
	writeJSON(w, http.StatusOK, map[string]any{"tasks": views})
}

func (b *Browser) getBrowserTask(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	task, ok := b.store.task(r.PathValue("id"))
	if !ok {
		apiError(w, http.StatusNotFound, "browser_task_not_found")
		return
	}
	writeJSON(w, http.StatusOK, b.taskView(task))
}

func (b *Browser) cancelBrowserTask(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	taskID := r.PathValue("id")
	gate := b.taskGate(taskID)
	gate.Lock()
	defer gate.Unlock()
	task, previous, changed, err := b.store.cancelTask(taskID, "cancelled")
	if errors.Is(err, errBrowserNotFound) {
		apiError(w, http.StatusNotFound, "browser_task_not_found")
		return
	}
	if err != nil {
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	if changed {
		switch previous {
		case browserTaskWaiting:
			b.releaseReservation(task.IdentityID, task.ID)
		case browserTaskRunning:
			b.mu.Lock()
			s := b.sessions[task.IdentityID]
			if s != nil && s.taskID == task.ID && s.taskCancel != nil {
				s.taskCancel()
			}
			b.mu.Unlock()
		}
		if task.Kind == browserTaskPublicPageRead {
			b.cancelPublicPageRead(task.ID)
		}
	}
	writeJSON(w, http.StatusOK, b.taskView(task))
}

func (b *Browser) resumeBrowserTask(w http.ResponseWriter, r *http.Request) {
	if !b.available() {
		b.disabledResponse(w)
		return
	}
	var input struct {
		Generation int64  `json:"generation"`
		Token      string `json:"token"`
	}
	if !readBrowserJSON(w, r, &input) {
		return
	}
	task, ok := b.store.task(r.PathValue("id"))
	if !ok {
		apiError(w, http.StatusNotFound, "browser_task_not_found")
		return
	}
	if task.Status != browserTaskWaiting {
		apiError(w, http.StatusConflict, "browser_task_not_waiting")
		return
	}
	b.mu.Lock()
	s := b.sessions[task.IdentityID]
	b.mu.Unlock()
	if s == nil {
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	s.opMu.Lock()
	defer s.opMu.Unlock()
	b.mu.Lock()
	if b.sessions[task.IdentityID] != s || s.holder != "manual" || s.generation != input.Generation || !browserTokenEqual(s.token, input.Token) {
		b.mu.Unlock()
		apiError(w, http.StatusConflict, "stale_generation")
		return
	}
	if task.Kind == browserTaskGoogleFirstResult && task.Stage != "" {
		updated, err := b.store.updateTask(task.ID, func(t *browserTask) {
			if t.Status == browserTaskWaiting {
				t.Status = browserTaskQueued
				t.Error = ""
			}
		})
		if err != nil || updated.Status != browserTaskQueued {
			b.mu.Unlock()
			apiError(w, http.StatusConflict, "browser_task_not_waiting")
			return
		}
		b.stopHandoverTimerLocked(s)
		s.holder = "bot"
		s.token = ""
		s.generation++
		b.mu.Unlock()
		b.notifyWorker(task.IdentityID)
		writeJSON(w, http.StatusOK, b.taskView(updated))
		return
	}
	updated, err := b.store.updateTask(task.ID, func(t *browserTask) {
		// The person finished the page action. Do not copy page content, form values or URLs
		// back into the task, chat or model; only the explicit completion marker is stored.
		t.Status = browserTaskCompleted
		t.Result = "completed_manually"
		t.Error = ""
	})
	if err != nil {
		b.mu.Unlock()
		apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
		return
	}
	b.stopHandoverTimerLocked(s)
	s.token = ""
	s.generation++
	b.mu.Unlock()
	cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
	cleanupErr := b.cleanupTaskPage(cleanupCtx, s)
	cleanupCancel()
	if cleanupErr != nil {
		writeJSON(w, http.StatusConflict, map[string]string{"error": "browser_page_quarantined"})
		return
	}
	b.mu.Lock()
	if b.sessions[task.IdentityID] == s && s.holder != "quarantined" {
		s.holder = "none"
	}
	b.mu.Unlock()
	b.notifyWorker(task.IdentityID)
	writeJSON(w, http.StatusOK, b.taskView(updated))
}

func (b *Browser) nextQueuedTask(identityID string) (browserTask, bool) {
	for _, task := range b.store.tasksFor(identityID) {
		if task.Kind == browserTaskPublicPageRead {
			continue
		}
		if task.Status == browserTaskQueued {
			return task, true
		}
	}
	return browserTask{}, false
}

func (b *Browser) runBrowserWorker(identityID string, worker *browserWorker) {
	defer close(worker.done)
	for {
		select {
		case <-b.closeCh:
			return
		default:
		}
		task, ok := b.nextQueuedTask(identityID)
		if !ok {
			select {
			case <-worker.wake:
				continue
			case <-b.closeCh:
				return
			}
		}
		session, ok := b.takeBotTurn(identityID)
		if !ok {
			select {
			case <-worker.wake:
				continue
			case <-b.closeCh:
				return
			}
		}
		b.dispatchBrowserTask(session, task)
	}
}

// takeBotTurn gives the single operator slot to the queue only while no person holds it.
func (b *Browser) takeBotTurn(identityID string) (*browserSession, bool) {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return nil, false
	}
	session := b.sessions[identityID]
	if session != nil {
		if !session.open {
			b.mu.Unlock()
			return nil, false
		}
		if session.holder == "bot" && session.taskID == "" {
			b.mu.Unlock()
			return session, true
		}
		if session.holder != "none" {
			b.mu.Unlock()
			return nil, false
		}
		session.holder = "bot"
		session.token = ""
		session.generation++
		b.mu.Unlock()
		return session, true
	}
	b.mu.Unlock()
	v, status, code := b.open(identityID, "", "bot")
	if code != "" {
		_ = status
		return nil, false
	}
	if v.IdentityID != identityID {
		return nil, false
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	session = b.sessions[identityID]
	if session == nil || !session.open || session.holder != "bot" || session.taskID != "" {
		return nil, false
	}
	return session, true
}

func (b *Browser) dispatchBrowserTask(session *browserSession, task browserTask) {
	b.mu.Lock()
	if b.closed || b.sessions[session.identityID] != session || session.holder != "bot" {
		b.mu.Unlock()
		return
	}
	done := make(chan struct{})
	ctx, cancel := context.WithTimeout(context.Background(), b.cfg.Timeout)
	session.taskID = task.ID
	session.taskCancel = cancel
	session.taskDone = done
	b.touchSessionLocked(session.identityID, session)
	generation := session.generation
	b.mu.Unlock()

	if err := b.prepareTaskPage(ctx, session, task.ID); err != nil {
		cancel()
		_, _ = b.store.updateTask(task.ID, func(t *browserTask) {
			t.Status = browserTaskFailed
			t.Error = "page_cleanup_failed"
		})
		close(done)
		return
	}

	current, err := b.store.updateTask(task.ID, func(t *browserTask) {
		if t.Status == browserTaskQueued {
			t.Status = browserTaskRunning
			t.Generation = generation
			t.Steps = 0
			t.Error = ""
		}
	})
	if err != nil || current.Status != browserTaskRunning {
		cancel()
		cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
		cleanupErr := b.cleanupTaskPage(cleanupCtx, session)
		cleanupCancel()
		if cleanupErr == nil {
			b.finishBotTurn(session, done)
		} else {
			close(done)
		}
		return
	}

	step := func(steps int) {
		_, _ = b.store.updateTask(task.ID, func(t *browserTask) { t.Steps = steps })
	}
	var result, stage, targetHost string
	var handover bool
	var runErr error
	if current.Kind == browserTaskGoogleFirstResult {
		result, stage, targetHost, runErr = b.runGoogleFirstResultTask(ctx, session, current.ID, generation, current, step)
		handover = stage != "" && runErr == nil
	} else {
		result, handover, runErr = b.runAgentTask(ctx, session, current, step)
	}
	timeout := errors.Is(ctx.Err(), context.DeadlineExceeded)
	cancelled := errors.Is(ctx.Err(), context.Canceled)
	cancel()

	b.mu.Lock()
	stillMine := b.sessions[session.identityID] == session
	b.mu.Unlock()
	latest, _ := b.store.task(task.ID)
	handoverReserved := false
	updateTerminal := func(fn func(*browserTask)) browserTask {
		gate := b.taskGate(task.ID)
		gate.Lock()
		defer gate.Unlock()
		updated, _ := b.store.updateTask(task.ID, fn)
		return updated
	}
	switch {
	case latest.Status == browserTaskCancelled:
		// The operator cancelled; the stored status is authoritative.
	case handover && runErr == nil:
		updated := updateTerminal(func(t *browserTask) {
			if t.Status != browserTaskRunning {
				return
			}
			t.Status = browserTaskWaiting
			t.Stage = stage
			t.TargetHost = targetHost
			if stage != "" {
				t.Result = "google_verification_required"
			} else {
				t.Result = "manual_required"
			}
			t.Error = ""
		})
		handoverReserved = updated.Status == browserTaskWaiting
	case runErr == nil:
		b.completeAndDeliverBrowserTask(task, result)
	case timeout:
		updateTerminal(func(t *browserTask) {
			if t.Status != browserTaskRunning {
				return
			}
			t.Status = browserTaskFailed
			t.Error = "browser_timeout"
		})
	case cancelled:
		// A takeover or shutdown stopped the run mid-step. The page outcome is unknown, so
		// the task is interrupted and never replayed automatically. A cancel/takeover that
		// already wrote a terminal status wins.
		updateTerminal(func(t *browserTask) {
			if t.Status != browserTaskRunning {
				return
			}
			t.Status = browserTaskInterrupted
			t.Error = "interrupted"
		})
	default:
		errorCode := "browser_failed"
		if current.Kind == browserTaskGoogleFirstResult {
			if code := browserFlowErrorCode(runErr); code != "" {
				errorCode = code
			}
		}
		updateTerminal(func(t *browserTask) {
			if t.Status != browserTaskRunning {
				return
			}
			t.Status = browserTaskFailed
			t.Error = errorCode
		})
	}
	if stillMine && handoverReserved {
		b.finishBotHandover(session, done, task.ID)
	} else if stillMine {
		cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
		cleanupErr := b.cleanupTaskPage(cleanupCtx, session)
		cleanupCancel()
		if cleanupErr != nil {
			// quarantineSessionLocked already refused further work; keep the identity closed.
			close(done)
			return
		}
		b.finishBotTurn(session, done)
	} else {
		close(done)
	}
	if !handoverReserved || !stillMine {
		b.forgetGoogleTarget(task.ID)
	}
	if !handoverReserved {
		b.notifyWorker(task.IdentityID)
	}
}

// finishBotHandover keeps the identity reserved for the task that needs a person. Queued work
// for the same identity waits; other identities keep their own workers.
func (b *Browser) finishBotHandover(session *browserSession, done chan struct{}, taskID string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.sessions[session.identityID] == session {
		session.holder = "handover"
		session.token = ""
		session.taskID = ""
		session.taskCancel = nil
		session.taskDone = nil
		session.reservedTask = taskID
		session.reservedUntil = b.now().Add(b.handoverTTL)
		session.generation++
		b.touchSessionLocked(session.identityID, session)
		b.armHandoverLocked(session.identityID, session, taskID, session.reservedUntil)
	}
	select {
	case <-done:
	default:
		close(done)
	}
}

func (b *Browser) armHandoverLocked(identityID string, session *browserSession, taskID string, until time.Time) {
	if session.handoverTimer != nil {
		session.handoverTimer.Stop()
	}
	delay := time.Until(until)
	if delay < 0 {
		delay = 0
	}
	session.handoverTimer = time.AfterFunc(delay, func() {
		b.expireHandover(identityID, session, taskID, until)
	})
}

// expireHandover interrupts a page that has waited too long. The outcome is unknown, so it is
// never replayed; the reserved identity becomes available to the queue.
func (b *Browser) expireHandover(identityID string, session *browserSession, taskID string, until time.Time) {
	b.mu.Lock()
	if b.closed || b.sessions[identityID] != session || session.reservedTask != taskID || b.now().Before(until) {
		b.mu.Unlock()
		return
	}
	b.mu.Unlock()
	session.opMu.Lock()
	b.mu.Lock()
	if b.closed || b.sessions[identityID] != session || session.reservedTask != taskID || b.now().Before(until) {
		b.mu.Unlock()
		session.opMu.Unlock()
		return
	}
	b.mu.Unlock()
	_, _ = b.store.updateTask(taskID, func(t *browserTask) {
		if t.Status == browserTaskWaiting {
			t.Status = browserTaskInterrupted
			t.Error = "handover_expired"
		}
	})
	cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
	cleanupErr := b.cleanupTaskPage(cleanupCtx, session)
	cleanupCancel()
	b.mu.Lock()
	if b.sessions[identityID] == session && session.reservedTask == taskID {
		b.stopHandoverTimerLocked(session)
		if cleanupErr == nil {
			session.holder = "none"
			session.token = ""
			session.generation++
			session.lastUsed = b.now()
		}
	}
	b.mu.Unlock()
	session.opMu.Unlock()
	if cleanupErr == nil {
		b.notifyWorker(identityID)
	}
}

// finishBotTurn releases the single operator slot after a run. A page left mid-form is kept;
// the task outcome is recorded, never replayed.
func (b *Browser) finishBotTurn(session *browserSession, done chan struct{}) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.sessions[session.identityID] == session && session.holder != "quarantined" {
		b.stopHandoverTimerLocked(session)
		session.holder = "none"
		session.token = ""
		session.taskID = ""
		session.taskCancel = nil
		if session.taskDone == done {
			session.taskDone = nil
		}
		session.generation++
		b.touchSessionLocked(session.identityID, session)
	}
	select {
	case <-done:
	default:
		close(done)
	}
}

func truncateBrowserText(text string) string {
	if len([]rune(text)) <= browserTaskContentMax {
		return text
	}
	runes := []rune(text)
	return string(runes[:browserTaskContentMax])
}

// releaseReservation clears a waiting page's hold and invalidates its control token. The
// queue may then start the next task for that identity.
func (b *Browser) releaseReservation(identityID, taskID string) {
	b.mu.Lock()
	s := b.sessions[identityID]
	b.mu.Unlock()
	if s == nil {
		return
	}
	s.opMu.Lock()
	b.mu.Lock()
	reserved := b.sessions[identityID] == s && s.reservedTask == taskID
	b.mu.Unlock()
	if !reserved {
		s.opMu.Unlock()
		return
	}
	cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
	cleanupErr := b.cleanupTaskPage(cleanupCtx, s)
	cleanupCancel()
	b.mu.Lock()
	if b.sessions[identityID] == s && s.reservedTask == taskID {
		b.stopHandoverTimerLocked(s)
		if cleanupErr == nil && (s.holder == "handover" || s.holder == "manual") {
			s.holder = "none"
			s.token = ""
			s.generation++
		}
	}
	b.mu.Unlock()
	s.opMu.Unlock()
	if cleanupErr == nil {
		b.notifyWorker(identityID)
	}
}

func (b *Browser) cancelTasksForBot(identityID, botID string) error {
	// The identity gate is held by the caller (grant change). Task transitions are one durable
	// store pass; completed tasks are untouched. Wait for deliveries that already won, so the
	// revoke response cannot race a sink write that was started by an earlier completion.
	defer func() { waitDeliveries(b.deliveryWaits(identityID, botID)) }()
	previous, err := b.store.cancelTasksForBot(identityID, botID, "grant_revoked")
	if err != nil {
		return err
	}
	affected := map[string]bool{}
	for taskID, prior := range previous {
		task, _ := b.store.task(taskID)
		if task.Kind == browserTaskPublicPageRead {
			b.cancelPublicPageRead(taskID)
		}
		if prior == browserTaskWaiting || prior == browserTaskRunning {
			affected[taskID] = true
		}
	}
	b.mu.Lock()
	s := b.sessions[identityID]
	b.mu.Unlock()
	if s != nil {
		b.mu.Lock()
		affectedRunning := affected[s.taskID]
		affectedWaiting := affected[s.reservedTask]
		if s.taskCancel != nil && affectedRunning {
			s.taskCancel()
			s.token = ""
			s.generation++
		}
		b.mu.Unlock()
		if affectedWaiting {
			s.opMu.Lock()
			cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 15*time.Second)
			cleanupErr := b.cleanupTaskPage(cleanupCtx, s)
			cleanupCancel()
			b.mu.Lock()
			if b.sessions[identityID] == s && s.reservedTask != "" && cleanupErr == nil {
				b.stopHandoverTimerLocked(s)
				s.holder = "none"
				s.token = ""
				s.generation++
			}
			b.mu.Unlock()
			s.opMu.Unlock()
			if cleanupErr == nil {
				b.notifyWorker(identityID)
			}
			return nil
		}
	}
	b.notifyWorker(identityID)
	return nil
}

// completeAndDeliverBrowserTask makes completion and delivery one task-gated boundary.
// A cancel or revoke that wins the gate first leaves the task non-completed, so its late result
// cannot be sent. If completion/delivery wins first, the result is already sent and a later
// cancel/revoke cannot pretend to retract it.
func (b *Browser) completeAndDeliverBrowserTask(task browserTask, result string) {
	gate := b.taskGate(task.ID)
	gate.Lock()
	done := b.beginDelivery(task)
	defer func() {
		b.endDelivery(task.ID, done)
		gate.Unlock()
	}()
	updated, completed, err := b.store.completeTaskIfRunning(task.ID, result)
	if err == nil && completed {
		b.deliverBrowserTask(updated)
	}
}

// deliverBrowserTask hands the result to the originating conversation. A failed delivery is
// recorded on the task; the page result itself is already durable and is not replayed.
func (b *Browser) deliverBrowserTask(task browserTask) {
	if task.SessionID == "" {
		return
	}
	b.mu.Lock()
	sink := b.resultSink
	b.mu.Unlock()
	if sink == nil {
		return
	}
	err := sink.DeliverTaskResult(task.BotID, task.SessionID, "browser-"+task.ID, task.Result)
	_, _ = b.store.updateTask(task.ID, func(t *browserTask) {
		if err == nil {
			t.DeliveryState, t.DeliveryError = "delivered", ""
		} else {
			t.DeliveryState, t.DeliveryError = "failed", "temporary"
		}
	})
}

func (b *Browser) finishSessionTasks(identityID, taskID, reason string) error {
	defer func() { waitDeliveries(b.deliveryWaits(identityID, "")) }()
	var finishErr error
	if taskID != "" {
		_, _, _, finishErr = b.store.cancelTask(taskID, reason)
	} else {
		finishErr = b.store.finishTasks(identityID, reason)
	}
	for _, task := range b.store.tasksFor(identityID) {
		if task.Kind == browserTaskPublicPageRead && (task.Status == browserTaskCancelled || task.Status == browserTaskInterrupted) {
			b.cancelPublicPageRead(task.ID)
		}
	}
	return finishErr
}

func (b *Browser) CheckBotDeletable(botID string) (int, string) {
	if b.cfg == nil || !b.cfg.Enabled || b.store == nil {
		return 0, ""
	}
	for _, identity := range b.store.identities() {
		for _, task := range b.store.tasksFor(identity.ID) {
			if task.BotID == botID && (task.Status == browserTaskQueued || task.Status == browserTaskRunning || task.Status == browserTaskWaiting) {
				return http.StatusConflict, "bot_busy"
			}
		}
	}
	return 0, ""
}

func (b *Browser) PurgeBot(botID string) (func() error, int, string) {
	if b.cfg == nil || !b.cfg.Enabled || b.store == nil {
		return nil, 0, ""
	}
	rollback, err := b.store.purgeBot(botID)
	if err != nil {
		return nil, http.StatusServiceUnavailable, "storage_unavailable"
	}
	b.mu.Lock()
	for _, session := range b.sessions {
		if session.taskID != "" {
			if task, ok := b.store.task(session.taskID); !ok || task.BotID == botID {
				if session.taskCancel != nil {
					session.taskCancel()
				}
			}
		}
	}
	b.mu.Unlock()
	return rollback, 0, ""
}
