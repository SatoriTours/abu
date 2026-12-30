package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"

	"abu.local/backend/internal/model"
)

type comparisonTarget struct {
	ID          string `json:"id"`
	Destination string `json:"destinationId"`
}

type comparisonAnswer struct {
	Model string `json:"model"`
	State string `json:"state"`
	Text  string `json:"text,omitempty"`
}

type comparisonRecord struct {
	ID          string             `json:"id"`
	BotID       string             `json:"botId"`
	SessionID   string             `json:"sessionId"`
	Fingerprint string             `json:"fingerprint"`
	State       string             `json:"state"`
	Results     []comparisonAnswer `json:"results"`
}

func compareResponse(w http.ResponseWriter, row comparisonRecord) {
	writeJSON(w, 200, map[string]any{"state": row.State, "results": row.Results})
}

func (s *chatStore) compareModels(w http.ResponseWriter, r *http.Request) {
	if rejectBotQuery(w, r) {
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 32<<10))
	fields, ok := scopedBody(raw, []string{"id", "question", "targets", "confirm"}, []string{"sessionId"})
	var input struct {
		ID, Question string
		Targets      []comparisonTarget
		Confirm      bool
	}
	if err != nil || !ok || json.Unmarshal(raw, &input) != nil || !input.Confirm ||
		!taskIDPattern.MatchString(input.ID) || !validTaskText(input.Question) || len(input.Targets) < 2 || len(input.Targets) > 4 {
		apiError(w, 400, "invalid_comparison")
		return
	}
	botID := bodyBotID(fields)
	session, ok := optionalSessionID(fields)
	if !ok {
		apiError(w, 400, "invalid_session_id")
		return
	}
	var jobs []model.Completer
	var row comparisonRecord
	var started bool
	fingerprint := documentFingerprint(input.Question, string(eventJSON(input.Targets)))
	key := [2]string{botID, session}
	var tuning model.Inference
	if status, code := s.bots.withBotReadLock(botID, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if !s.hasSessionLocked(bot.ID, session) {
			apiError(w, 404, "session_not_found")
			return
		}
		prior, err := readOne[comparisonRecord](s, "kind='model_comparison' AND bot=? AND session=? AND id=?", bot.ID, session, input.ID)
		switch {
		case err == nil:
			if prior.Fingerprint != fingerprint {
				apiError(w, 409, "id_conflict")
				return
			}
			if prior.State == "running" && !s.generating[key] {
				prior.State = "interrupted"
				for i := range prior.Results {
					if prior.Results[i].State == "pending" {
						prior.Results[i].State = "unknown"
					}
				}
			}
			compareResponse(w, prior)
			return
		case !errors.Is(err, sql.ErrNoRows):
			apiError(w, 503, "storage_unavailable")
			return
		}
		if s.closing || s.generating[key] || s.comparisons >= 2 {
			apiError(w, 409, "reply_in_progress")
			return
		}
		var used int
		if err = s.QueryRow("SELECT count(*) FROM records WHERE kind='model_comparison' AND bot=? AND session=?", bot.ID, session).Scan(&used); err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if used >= 100 {
			apiError(w, 409, "comparison_limit")
			return
		}
		row = comparisonRecord{ID: input.ID, BotID: bot.ID, SessionID: session, Fingerprint: fingerprint, State: "running"}
		directory := model.Snapshot(s.provider)
		seen := map[string]bool{}
		for _, target := range input.Targets {
			p, _, dest := model.Resolve(directory, target.ID)
			display := model.DefaultDisplayName(p)
			if p == nil || target.Destination == "" || model.PreviewID(p, dest) != target.Destination || seen[dest] || display == "" {
				apiError(w, 409, "comparison_target_changed")
				return
			}
			seen[dest] = true
			jobs = append(jobs, p)
			row.Results = append(row.Results, comparisonAnswer{Model: display, State: "pending"})
		}
		if syncLogin(r).Err() != nil || r.Context().Err() != nil {
			return
		}
		receipt := documentFingerprint("comparison", session, input.ID)
		var spent bool
		if e := s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='comparison_receipt' AND bot=? AND id=?)", bot.ID, receipt).Scan(&spent); e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if spent {
			apiError(w, 409, "run_already_used")
			return
		}
		if transaction(s.DB, func(tx *sql.Tx) error {
			if err := putRow(tx, "comparison_receipt", map[string]string{"botId": bot.ID, "id": receipt}); err != nil {
				return err
			}
			return putRow(tx, "model_comparison", row)
		}) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		tuning = bot.tuning()
		s.generating[key], started = true, true
		s.comparisons++
		s.workersDone.Add(1)
	}); code != "" {
		apiError(w, status, code)
	}
	if !started {
		return
	}
	defer s.workersDone.Done()
	defer func() { s.mu.Lock(); delete(s.generating, key); s.comparisons--; s.mu.Unlock() }()
	ctx, cancel := context.WithTimeout(r.Context(), 90*time.Second)
	defer cancel()
	stop := context.AfterFunc(syncLogin(r), cancel)
	defer stop()
	ctx = model.WithCall(ctx, model.CallScope{Owner: s.meterOwner, Role: botID, Session: session, Kind: "comparison", Inference: tuning})
	type outcome struct {
		index         int
		state, answer string
	}
	finished := make(chan outcome, len(jobs))
	for i, p := range jobs {
		go func() {
			call, done := context.WithTimeout(ctx, model.DefaultCompletionTimeout)
			defer done()
			result := outcome{index: i, state: "cancelled"}
			if call.Err() == nil {
				answer, err := p.Complete(call, []model.Message{{Role: "user", Content: input.Question}})
				switch {
				case call.Err() != nil:
				case err != nil || !validReplyText(answer):
					result.state = "failed"
				default:
					result.state, result.answer = "completed", strings.TrimSpace(answer)
				}
			}
			finished <- result
		}()
	}
	var saveError error
	for range jobs {
		result := <-finished
		row.Results[result.index].State, row.Results[result.index].Text = result.state, result.answer
		s.mu.Lock()
		if saveError == nil {
			saveError = putRow(s, "model_comparison", row)
		}
		s.mu.Unlock()
	}
	if saveError != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}

	row.State = "completed"
	s.mu.Lock()
	err = putRow(s, "model_comparison", row)
	s.mu.Unlock()
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	compareResponse(w, row)
}
