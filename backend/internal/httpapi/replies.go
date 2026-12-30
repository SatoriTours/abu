package httpapi

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

// replyTextLimit is the maximum stored reply length, shared with the model contract.
const replyTextLimit = model.MaxReplyRunes

func rolePrompt(instructions string) []model.Message {
	if strings.TrimSpace(instructions) == "" {
		return nil
	}
	return []model.Message{{Role: "system", Content: instructions}}
}

// validReplyText rejects blank, malformed or oversized model output before it is stored.
func validReplyText(text string) bool {
	return utf8.ValidString(text) && strings.TrimSpace(text) != "" && utf8.RuneCountInString(text) <= replyTextLimit
}

// optionalRunID accepts an omitted round identifier and otherwise requires the shared
// short ASCII task id shape. A present but empty or malformed value is a request error.
func optionalRunID(fields map[string]json.RawMessage, runID string) bool {
	if fields["runId"] == nil {
		return true
	}
	return taskIDPattern.MatchString(runID)
}

// replyPlan is the result of the shared precondition stage of both reply variants.
type replyPlan struct {
	actualModel  string
	attemptRoute string
	fallback     bool
	autoLookup   bool
	resume       *lookupHandoff
	resumeTool   string
	provider     model.Completer
	bot          Bot
	messageID    string
	sessionID    string
	key          [2]string
	alreadyDone  bool
	message      Message
	context      []model.Message
	ctx          context.Context
	cancel       context.CancelFunc
	active       *activeReply
	autoRevision int64
	previous     *Message
	login        context.Context
}

// planReply validates one reply request and marks the message as running. Every failure is
// reported as the regular JSON error response before any stream header is written.
func (s *chatStore) planReply(w http.ResponseWriter, r *http.Request) (*replyPlan, bool) {
	if rejectBotQuery(w, r) {
		return nil, false
	}
	var input struct {
		MessageID  string `json:"messageId"`
		AutoLookup bool   `json:"autoLookup"`
		Resume     string `json:"resumeLookup"`
		Retry      bool   `json:"retry"`
		// Regenerate requests another answer on the newest turn.
		Regenerate      bool           `json:"regenerate"`
		RunID           string         `json:"runId"`
		SessionID       string         `json:"sessionId"`
		RoutingRevision string         `json:"routingRevision"`
		Fallback        *replyFallback `json:"fallback"`
	}
	preview := r.URL.Path == replyFallbackPath
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	fields, valid := scopedBody(raw, []string{"messageId"}, []string{"retry", "regenerate", "runId", "sessionId", "autoLookup", "resumeLookup", "routingRevision", "fallback"})
	if err != nil || !valid || json.Unmarshal(raw, &input) != nil || input.MessageID == "" ||
		(fields["autoLookup"] != nil && (r.URL.Path != "/api/chat/replies/stream" || string(fields["autoLookup"]) == "null")) || len(input.MessageID) > 128 || !optionalRunID(fields, input.RunID) {
		apiError(w, 400, "invalid_reply_request")
		return nil, false
	}
	if (preview || fields["fallback"] != nil) &&
		(input.Fallback == nil || input.RunID == "" || input.AutoLookup || fields["resumeLookup"] != nil ||
			input.Regenerate || !input.Fallback.valid(preview) || !preview && !input.Retry) {
		apiError(w, 400, "invalid_reply_fallback")
		return nil, false
	}
	sessionID, sessionOK := optionalSessionID(fields)
	if !sessionOK {
		apiError(w, 400, "invalid_session_id")
		return nil, false
	}
	// The role read lock covers the existence check, the message state switch and its snapshot
	// write, and the in-flight marker. Publishing that marker under the read lock is what keeps
	// a concurrent DELETE refused as bot_busy instead of racing this run. The model call itself
	// happens after the lock is released, so no network wait blocks a role deletion.
	var plan *replyPlan
	var recall *chatRecall
	var recalledTurn Message
	var recalledModel, recalledDestination, summary string
	prepare := func(bot Bot) {
		p := &replyPlan{bot: bot, messageID: input.MessageID, sessionID: sessionID,
			key: [2]string{bot.ID, sessionID}, login: syncLogin(r)}
		s.mu.Lock()
		defer s.mu.Unlock()
		if syncLogin(r).Err() != nil {
			apiError(w, 401, "unauthorized")
			return
		}
		if r.Context().Err() != nil {
			return
		}
		if s.closing {
			apiError(w, 503, "shutting_down")
			return
		}
		if !s.hasSessionLocked(bot.ID, sessionID) {
			apiError(w, 404, "session_not_found")
			return
		}
		var provider model.Completer
		var vision bool
		var dest string
		if input.Fallback == nil {
			var modelCode string
			var modelStatus int
			provider, vision, dest, modelCode, modelStatus = s.resolveSessionModelLocked(bot, sessionID)
			if modelCode != "" {
				apiError(w, modelStatus, modelCode)
				return
			}
		}
		sessionModelID := s.sessionModelIDLocked(bot, sessionID)
		message, ok := s.message(w, bot.ID, sessionID, input.MessageID)
		if !ok {
			return
		}
		if recall != nil && (message.Content != recall.question || message.CreatedAt != recalledTurn.CreatedAt) {
			apiError(w, 409, "reply_context_changed")
			return
		}
		if message.Document != nil && (input.AutoLookup || fields["resumeLookup"] != nil) {
			apiError(w, 400, "document_source_conflict")
			return
		}
		if input.AutoLookup && !message.lookupTextAllowed() {
			apiError(w, 400, "lookup_requires_plain_text")
			return
		}
		if fields["resumeLookup"] != nil {
			h := message.handoff(input.Resume)
			if !input.AutoLookup || !input.Regenerate || input.RunID == "" || input.RunID == message.RunID || !h.valid(s.browser, bot.ID) || !h.Opened {
				apiError(w, 409, "stale_lookup_handoff")
				return
			}
			p.resume = h
			last := message.Lookup[len(message.Lookup)-1]
			p.resumeTool = last.Tool
			if last.Status == "manual" {
				p.resumeTool = "read"
			}
		}
		if !preview && (input.RunID != "" && input.RunID == message.RunID ||
			input.Fallback == nil && !input.Regenerate && message.ReplyStatus == "completed") {
			p.alreadyDone = true
			p.message = message
			plan = p
			return
		}
		if message.Forwarded {
			apiError(w, 409, "forwarded_message_has_no_reply")
			return
		}
		if !s.checkSessionSend(w, bot.ID, sessionID, input.RoutingRevision) {
			return
		}
		if input.Fallback == nil && message.RoutingRevision != input.RoutingRevision {
			apiError(w, 409, "reply_model_changed")
			return
		}
		if input.Regenerate && message.ReplyStatus == "completed" {
			if len(message.Answers) >= maxChatAnswers {
				apiError(w, 409, "answer_version_limit")
				return
			}
			previous := message
			p.previous = &previous
		}
		if recall != nil && (message.RunID != recalledTurn.RunID || message.ReplyStatus != recalledTurn.ReplyStatus ||
			sessionModelID != recalledModel || dest != recalledDestination) {
			apiError(w, 409, "reply_context_changed")
			return
		}
		// Keep spent round IDs even when the latest round is superseded.
		receipt := fmt.Sprintf("%x", sha256.Sum256(eventJSON([]string{input.MessageID, input.RunID})))
		if input.RunID != "" && !preview {
			var used bool
			if err := s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='reply_receipt' AND bot=? AND session=? AND id=?)", bot.ID, sessionID, receipt).Scan(&used); err != nil {
				apiError(w, 500, "storage_failed")
				return
			}
			if used {
				apiError(w, 409, "run_already_used")
				return
			}
		}
		history, e := scopedPage[Message](s.rowStore, "message", bot.ID, sessionID, "", chatRecentTurnLimit)
		if e != nil || len(history) == 0 {
			apiError(w, 500, "storage_failed")
			return
		}
		if s.generating[p.key] || history[len(history)-1].ID != input.MessageID {
			apiError(w, 409, "reply_in_progress_or_not_latest")
			return
		}
		if len(s.active) >= 8 {
			apiError(w, http.StatusTooManyRequests, "reply_limit")
			return
		}
		// Regenerate is an explicit, always allowed replacement of any stored reply on the
		// newest turn, including a completed one, so it needs no separate retry flag.
		if !preview && !input.Regenerate && message.ReplyStatus != "" && !input.Retry {
			apiError(w, 409, "explicit_retry_required")
			return
		}
		var contextMessages []model.Message
		p.autoLookup = input.AutoLookup
		if input.Fallback != nil {
			provider = s.prepareFallback(w, message, *input.Fallback, sessionModelID, input.RoutingRevision, input.RunID, preview)
			if provider == nil {
				return
			}
			p.fallback = true
			message.FallbackFrom = message.ReplyModel
			contextMessages = []model.Message{{Role: "user", Content: message.Content}}
		} else if message.Document != nil {
			groups, ok := s.resolveDocumentSelection(w, message, sessionModelID, dest, model.PreviewID(provider, dest), true)
			if !ok {
				return
			}
			contextMessages, ok = documentPrompt(groups, message.Document.Mode, message.Content)
			if !ok {
				apiError(w, 422, "document_summary_limit")
				return
			}
			message.UsesSource = true
			message.DocumentSources = nil
			for _, group := range groups {
				for _, part := range group.Segments {
					message.DocumentSources = append(message.DocumentSources, group.Document.cite(part))
				}
			}
		} else {
			chatPlan := planChatContext(history)
			if chatPlan.boundary != "" || recall != nil {
				rev, e := s.revision(s, bot.ID, sessionID)
				if e != nil {
					apiError(w, 503, "storage_unavailable")
					return
				}
				if recall == nil {
					recall = &chatRecall{bot.ID, sessionID, rev.Version, chatPlan.boundary, message.Content}
					recalledTurn, recalledModel, recalledDestination = message, sessionModelID, dest
					return
				}
				if rev.Version != recall.version || chatPlan.boundary != recall.boundary {
					summary = ""
				}
			}
			var memory []model.Message
			if !s.isTemporarySession(bot.ID, sessionID) {
				memory, e = s.memoryContext(bot.ID)
				if e != nil {
					apiError(w, 500, "storage_failed")
					return
				}
			}
			sources, sensitive, ok := s.replySources(w, bot, history, summary, sessionModelID, dest, vision)
			if !ok {
				return
			}
			message.UsesSource = sensitive || p.autoLookup
			contextMessages = append(rolePrompt(bot.Instructions), memory...)
			contextMessages = append(contextMessages, sources...)
			for _, m := range chatPlan.previous {
				if m.Document != nil || m.Forwarded {
					continue
				}
				contextMessages = append(contextMessages, model.Message{Role: "user", Content: m.Content})
				if m.ReplyStatus == "completed" && !m.UsesSource {
					contextMessages = append(contextMessages, model.Message{Role: "assistant", Content: m.Reply})
				}
			}
			contextMessages = append(contextMessages, model.Message{Role: "user", Content: message.Content})
		}
		if syncLogin(r).Err() != nil {
			apiError(w, 401, "unauthorized")
			return
		}
		if r.Context().Err() != nil {
			return
		}
		next := message
		next.ReplyStatus = "running"
		next.Reply, next.RunID, next.Lookup = "", input.RunID, nil
		next.FallbackRoute = ""
		next.AnswerID = ""
		next.ReplyModel = model.DefaultDisplayName(provider)
		if next.ReplyModel == "" {
			next.ReplyModel = sessionModelID
		}
		history[len(history)-1] = next
		if e = s.writeTurn(bot.ID, sessionID, next.CreatedAt, func(tx *sql.Tx) error {
			if input.RunID != "" {
				if e := putRow(tx, "reply_receipt", map[string]string{"botId": bot.ID, "sessionId": sessionID, "id": receipt}); e != nil {
					return e
				}
			}
			if p.previous != nil {
				return nil
			}
			return putRow(tx, "message", next)
		}); e != nil {
			apiError(w, 500, "storage_failed")
			return
		}
		if candidate := s.autoArmed[p.key]; candidate.id == message.ID {
			delete(s.autoArmed, p.key)
			if !input.Retry && !input.Regenerate && message.ReplyStatus == "" {
				p.autoRevision = candidate.revision
			}
		}
		if input.Regenerate {
			s.cancelAutoMemoryLocked(bot.ID, sessionID, message.ID, "")
		}
		s.generating[p.key] = true
		parent := r.Context()
		timeout := model.DefaultCompletionTimeout
		if r.URL.Path == "/api/chat/replies/stream" {
			parent = context.Background()
			if login, ok := r.Context().Value(replyLoginKey{}).(context.Context); ok {
				parent = login
			}
			if p.autoLookup {
				timeout = 2 * time.Minute
				p.autoRevision = 0
			}
		}
		purpose := "chat"
		switch {
		case p.autoLookup:
			purpose = "lookup"
		case input.Regenerate:
			purpose = "regenerate"
		case p.fallback:
			purpose = "fallback_retry"
		case input.Retry:
			purpose = "retry"
		case next.Document != nil:
			purpose = "document"
		}
		parent = model.WithCall(parent, model.CallScope{Owner: s.meterOwner, Role: bot.ID, Session: sessionID, Kind: purpose, Inference: bot.tuning()})
		parent = model.ObserveUsage(parent, func(u model.Usage) {
			if u.Model != "" {
				p.actualModel = u.Model
			}
		})
		ctx, stopModel := context.WithTimeout(parent, timeout)
		cancel := stopModel
		if login, ok := r.Context().Value(replyLoginKey{}).(context.Context); ok && r.URL.Path != "/api/chat/replies/stream" {
			stopLogin := context.AfterFunc(login, stopModel)
			cancel = func() {
				stopLogin()
				stopModel()
			}
		}
		active := &activeReply{messageID: input.MessageID, runID: input.RunID, cancel: cancel}
		if next.Document != nil {
			active.documentIDs = next.Document.ids()
			p.autoRevision = 0
		}
		s.workersDone.Add(1)
		s.active[p.key] = active
		p.provider, p.attemptRoute = provider, fallbackRoute(provider)
		p.message, p.context = next, contextMessages
		p.ctx, p.cancel, p.active = ctx, cancel, active
		plan = p
	}
	scopedPrepare := func() {
		if status, code := s.bots.withBotReadLock(bodyBotID(fields), prepare); code != "" {
			apiError(w, status, code)
		}
	}
	scopedPrepare()
	if recall != nil && plan == nil {
		ctx, finish := recallContext(r)
		var err error
		summary, err = s.earlySummary(ctx, *recall)
		finish()
		if syncLogin(r).Err() != nil {
			apiError(w, 401, "unauthorized")
			return nil, false
		}
		if r.Context().Err() != nil {
			return nil, false
		}
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return nil, false
		}
		scopedPrepare()
	}
	// Every failure inside the scoped callback already wrote its response and left no plan.
	if plan == nil {
		return nil, false
	}
	return plan, true
}

// settleReply stores the final state of one generation and releases its in-flight
// registration inside a single lock critical section. The cancel verdict therefore shares the
// critical section that cancelReply writes the flag in, and once a generation is settled a
// later cancelReply can only see "no active generation". It returns the stored snapshot and
// one of "completed", "interrupted", "failed" or "storage_failed".
func (s *chatStore) settleReply(plan *replyPlan, result, partial string, callErr error) (Message, string) {
	defer s.workersDone.Done()
	defer plan.cancel()
	s.mu.Lock()
	defer s.mu.Unlock()
	// A cancel always wins over a result that arrived at the same moment.
	wasCancelled := plan.active.cancelled || plan.ctx.Err() != nil
	// Unregister before unlocking so a later cancelReply sees no active generation at all.
	if current := s.active[plan.key]; current == plan.active {
		delete(s.active, plan.key)
	}
	delete(s.generating, plan.key)
	next := plan.message
	if plan.actualModel != "" {
		next.ReplyModel = plan.actualModel
	}
	outcome := "completed"
	switch {
	case wasCancelled:
		// Keep whatever already reached the user instead of discarding a partial answer.
		next.ReplyStatus = "interrupted"
		if strings.TrimSpace(partial) != "" {
			next.Reply = partial
		} else {
			next.Reply = ""
		}
		outcome = "interrupted"
	case callErr == nil && validReplyText(result):
		next.Reply = result
		next.ReplyStatus = "completed"
	default:
		next.Reply = ""
		next.ReplyStatus = "failed"
		// Older failures and failures after any streamed delta have no safe retry proof.
		if partial == "" && !plan.fallback && next.fallbackPlain() {
			next.FallbackRoute = plan.attemptRoute
		}
		outcome = "failed"
	}
	if plan.previous != nil {
		if outcome != "completed" {
			preserved := *plan.previous
			preserved.RunID = plan.active.runID
			return preserved, outcome
		}
		if len(next.Answers) == 0 {
			next.Answers = append(next.Answers, plan.previous.answer())
		}
		answer := next.answer()
		next.AnswerID = answer.ID
		next.Answers = append(next.Answers, answer)
	}
	if err := s.saveReply(next); err != nil {
		if plan.previous != nil {
			return *plan.previous, "storage_failed"
		}
		m := plan.message
		m.ReplyStatus = "interrupted"
		return m, "storage_failed"
	}
	if outcome == "completed" && !plan.fallback {
		s.startAutoMemoryLocked(plan, next)
		s.startChatTitleLocked(plan, next)
	}
	return next, outcome
}

func (s *chatStore) reply(w http.ResponseWriter, r *http.Request) {
	plan, ok := s.planReply(w, r)
	if !ok {
		return
	}
	if plan.alreadyDone {
		writeJSON(w, 200, publicChatMessage(plan.message))
		return
	}
	var result string
	callErr := plan.ctx.Err()
	if callErr == nil {
		callErr = syncLogin(r).Err()
	}
	if callErr == nil {
		result, callErr = plan.provider.Complete(plan.ctx, plan.context)
	} else {
		plan.cancel()
	}
	message, outcome := s.settleReply(plan, result, "", callErr)
	switch outcome {
	case "storage_failed":
		apiError(w, 500, "reply_storage_failed")
	case "failed":
		apiError(w, http.StatusBadGateway, "model_reply_failed")
	default:
		writeJSON(w, 200, publicChatMessage(message))
	}
}

func (s *chatStore) replyStream(w http.ResponseWriter, r *http.Request) {
	plan, ok := s.planReply(w, r)
	if !ok {
		return
	}
	if plan.alreadyDone {
		startEventStream(w)
		_ = writeEvent(w, "done", eventJSON(publicChatMessage(plan.message)))
		return
	}
	// Unlike a normal resumable completion, never leave a browsing task
	// making external requests after its subscriber disconnects.
	if plan.autoLookup {
		defer plan.cancel()
	}
	// Only the subscriber touches w. A slow or disconnected reader cannot
	// hold the model or the space worker open.
	type frame struct {
		name string
		data []byte
	}
	events := make(chan frame, 64)
	type terminal struct {
		message Message
		outcome string
	}
	finished := make(chan terminal, 1)
	go func() {
		var partial strings.Builder
		var last time.Time
		count := 0
		var pending strings.Builder
		emit := func(delta string) error {
			if delta == "" {
				return nil
			}
			count += utf8.RuneCountInString(delta)
			if !utf8.ValidString(delta) || count > replyTextLimit {
				return errors.New("invalid streamed delta")
			}
			partial.WriteString(delta)
			pending.WriteString(delta)
			// A disconnected subscriber leaves at most the bounded channel and one aggregate.
			if len(events) < cap(events) {
				events <- frame{"delta", eventJSON(map[string]string{"delta": pending.String()})}
				pending.Reset()
			}
			s.mu.Lock()
			defer s.mu.Unlock()
			if err := plan.ctx.Err(); err != nil {
				return err
			}
			plan.active.partial = partial.String()
			if last.IsZero() || time.Since(last) >= 400*time.Millisecond {
				plan.message.Reply = plan.active.partial
				last = time.Now()
				if plan.previous == nil {
					return s.saveReply(plan.message)
				}
				return nil
			}
			return nil
		}
		var result string
		err := plan.ctx.Err()
		if err == nil {
			if plan.autoLookup {
				result, err = s.lookupReply(plan, func() {
					events <- frame{"lookup", eventJSON(plan.message.Lookup)}
				})
				if err == nil {
					err = emit(result)
				}
			} else if streamer, ok := plan.provider.(model.StreamCompleter); ok {
				result, err = streamer.CompleteStream(plan.ctx, plan.context, emit)
			} else {
				result, err = plan.provider.Complete(plan.ctx, plan.context)
				if err == nil && validReplyText(result) {
					err = emit(result)
				}
			}
		}
		m, outcome := s.settleReply(plan, result, partial.String(), err)
		finished <- terminal{m, outcome}
		close(events)
	}()
	startEventStream(w)
	for {
		select {
		case <-r.Context().Done():
			return
		case event, ok := <-events:
			if !ok {
				end := <-finished
				writeReplyResult(w, publicChatMessage(end.message), end.outcome)
				return
			}
			if writeEvent(w, event.name, event.data) != nil {
				return
			}
		}
	}
}

func (s *chatStore) checkpoint(plan *replyPlan) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if plan.ctx.Err() != nil || s.active[plan.key] != plan.active {
		return context.Canceled
	}
	if plan.previous != nil {
		return nil
	}
	return s.saveReply(plan.message)
}

func writeReplyResult(w http.ResponseWriter, message Message, outcome string) {
	switch outcome {
	case "storage_failed":
		_ = writeEvent(w, "error", eventJSON(map[string]any{"error": "reply_storage_failed"}))
	case "failed":
		_ = writeEvent(w, "error", eventJSON(map[string]any{"error": "model_reply_failed", "message": message}))
	default:
		_ = writeEvent(w, "done", eventJSON(message))
	}
}

// cancelReply stops the in-flight generation of one message. It is idempotent.
func (s *chatStore) cancelReply(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	var input struct {
		MessageID string `json:"messageId"`
		RunID     string `json:"runId"`
		SessionID string `json:"sessionId"`
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	fields, valid := scopedBody(raw, []string{"messageId"}, []string{"runId", "sessionId"})
	if err != nil || !valid || json.Unmarshal(raw, &input) != nil || input.MessageID == "" ||
		len(input.MessageID) > 128 || !optionalRunID(fields, input.RunID) {
		apiError(w, 400, "invalid_reply_request")
		return
	}
	sessionID, sessionOK := optionalSessionID(fields)
	if !sessionOK {
		apiError(w, 400, "invalid_session_id")
		return
	}
	bot, ok := s.bots.resolve(w, bodyBotID(fields))
	if !ok {
		return
	}
	s.mu.Lock()
	key := [2]string{bot.ID, sessionID}
	if _, ok := s.message(w, bot.ID, sessionID, input.MessageID); !ok {
		s.mu.Unlock()
		return
	}
	cancelled := false
	// A cancel that names a round must only stop that round: a late stop from a finished
	// attempt may never interrupt the retry that replaced it.
	if active := s.active[key]; active != nil && active.messageID == input.MessageID &&
		active.runID == input.RunID {
		active.cancelled = true
		active.cancel()
		cancelled = true
	}
	if s.cancelAutoMemoryLocked(bot.ID, sessionID, input.MessageID, input.RunID) {
		cancelled = true
	}
	s.mu.Unlock()
	writeJSON(w, 200, map[string]any{"cancelled": cancelled, "messageId": input.MessageID, "botId": bot.ID})
}

func startEventStream(w http.ResponseWriter) {
	h := w.Header()
	h.Set("Content-Type", "text/event-stream; charset=utf-8")
	h.Set("Cache-Control", "no-store")
	h.Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	_ = http.NewResponseController(w).Flush()
}

func writeEvent(w http.ResponseWriter, event string, data []byte) error {
	if _, err := fmt.Fprintf(w, "event: %s\ndata: %s\n\n", event, data); err != nil {
		return err
	}
	return http.NewResponseController(w).Flush()
}

func eventJSON(value any) []byte {
	data, err := json.Marshal(value)
	if err != nil {
		return []byte("{}")
	}
	return data
}
