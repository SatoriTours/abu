package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

func strictPlanBody(w http.ResponseWriter, r *http.Request, value any) bool {
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, taskBodyLimit))
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		apiError(w, 413, "body_too_large")
		return false
	}
	ok := false
	if err == nil {
		switch value.(type) {
		case *planInput:
			fields, valid := scopedBody(raw, []string{"id", "botId", "content", "kind", "frequency", "timeZone"}, []string{"runAt", "weekday", "localTime"})
			if valid {
				var freq string
				if json.Unmarshal(fields["frequency"], &freq) == nil {
					ok = freq == "once" && fields["runAt"] != nil && fields["localTime"] == nil && fields["weekday"] == nil || freq == "weekly" && fields["runAt"] == nil && fields["localTime"] != nil && fields["weekday"] != nil
				}
			}
		default:
			ok = validRoleJSON(raw) && exactTodoObject(raw, "paused") != nil
		}
	}
	if !ok || json.Unmarshal(raw, value) != nil {
		apiError(w, 400, "invalid_plan")
		return false
	}
	return true
}
func planQuery(r *http.Request, keys ...string) (url.Values, bool) {
	q, e := url.ParseQuery(r.URL.RawQuery)
	if e != nil {
		return nil, false
	}
	for k, v := range q {
		allowed := false
		for _, key := range keys {
			if k == key {
				allowed = true
				break
			}
		}
		if !allowed || len(v) != 1 || v[0] == "" {
			return nil, false
		}
	}
	return q, true
}
func cursorInt(s string) (int64, bool) {
	n, e := strconv.ParseInt(s, 10, 64)
	return n, e == nil && n >= 0 && strconv.FormatInt(n, 10) == s
}

func (s *TaskAPI) withPlanBot(w http.ResponseWriter, id string, work func(Bot, http.ResponseWriter)) {
	buffer := &bufferedResponse{header: http.Header{}}
	if status, code := s.bots.withBotReadLock(id, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.storageFailed || s.workerCtx.Err() != nil || !s.plans.active() || s.bots != nil && s.bots.pendingDeleteID == bot.ID {
			apiError(buffer, 503, "storage_unavailable")
			return
		}
		work(bot, buffer)
	}); code != "" {
		apiError(w, status, code)
		return
	}
	buffer.flush(w)
}
func (s *TaskAPI) createPlan(w http.ResponseWriter, r *http.Request) {
	if r.URL.RawQuery != "" {
		apiError(w, 400, "invalid_plan")
		return
	}
	var input planInput
	if !strictPlanBody(w, r, &input) {
		return
	}
	if _, e := input.validate(); e != nil {
		apiError(w, 400, "invalid_plan")
		return
	}
	s.withPlanBot(w, input.BotID, func(bot Bot, w http.ResponseWriter) {
		var raw []byte
		var state string
		e := s.QueryRow("SELECT data,state FROM records WHERE kind='plan' AND bot=? AND session='' AND id=?", bot.ID, input.ID).Scan(&raw, &state)
		if e == nil {
			var old taskPlan
			if json.Unmarshal(raw, &old) != nil {
				apiError(w, 503, "storage_unavailable")
				return
			}
			if state == "deleted" || old.planInput != input {
				apiError(w, 409, "id_conflict")
				return
			}
			writeJSON(w, 200, map[string]any{"plan": old})
			return
		}
		if !errors.Is(e, sql.ErrNoRows) {
			apiError(w, 503, "storage_unavailable")
			return
		}
		next, e := input.first(s.plans.now())
		if e != nil {
			apiError(w, 400, "invalid_plan")
			return
		}
		if input.Kind == "ai_task" && s.provider == nil {
			apiError(w, 503, "model_not_configured")
			return
		}
		var count int
		if e := s.QueryRow("SELECT count(*) FROM records INDEXED BY live_plans WHERE kind='plan' AND state IN ('active','paused') AND bot=?", bot.ID).Scan(&count); e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if count >= 100 {
			apiError(w, 409, "plan_limit")
			return
		}
		p := taskPlan{planInput: input, Status: "active", NextAt: stamp(next)}
		if putRow(s, "plan", p) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		s.notifyPlans()
		writeJSON(w, 201, map[string]any{"plan": p})
	})
}
func (s *TaskAPI) listPlans(w http.ResponseWriter, r *http.Request) {
	q, ok := planQuery(r, "botId", "history", "before")
	if !ok || q.Has("history") && q.Get("history") != "true" || q.Has("before") && !q.Has("history") {
		apiError(w, 400, "invalid_plan")
		return
	}
	var before int64
	if q.Has("before") {
		before, ok = cursorInt(q.Get("before"))
		if !ok || before == 0 {
			apiError(w, 400, "invalid_cursor")
			return
		}
	}
	s.withPlanBot(w, q.Get("botId"), func(bot Bot, w http.ResponseWriter) {
		cond := "state IN ('active','paused')"
		index := "live_plans"
		limit := 100
		args := []any{bot.ID}
		if q.Has("history") {
			index = "finished_plans"
			cond = "state='finished'"
			limit = 50
			if before > 0 {
				cond += " AND seq<?"
				args = append(args, before)
			}
		}
		rs, e := s.Query("SELECT seq,data FROM records INDEXED BY "+index+" WHERE kind='plan' AND bot=? AND "+cond+" ORDER BY seq DESC LIMIT ?", append(args, limit+1)...)
		if e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		defer rs.Close()
		list := []taskPlan{}
		var seq int64
		cursor := ""
		for rs.Next() {
			if len(list) == limit {
				cursor = strconv.FormatInt(seq, 10)
				break
			}
			var raw []byte
			var p taskPlan
			if e = rs.Scan(&seq, &raw); e != nil {
				break
			}
			if e = json.Unmarshal(raw, &p); e != nil {
				break
			}
			list = append(list, p)
		}
		if e != nil || rs.Err() != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		writeJSON(w, 200, struct {
			Plans      []taskPlan `json:"plans"`
			NextBefore string     `json:"nextBefore,omitempty"`
		}{list, cursor})
	})
}

var errPlanFinished = errors.New("plan instance already started or finished")

func (s *TaskAPI) updatePlan(w http.ResponseWriter, r *http.Request) {
	q, ok := planQuery(r, "botId")
	id := r.PathValue("id")
	if !ok || !taskIDPattern.MatchString(id) {
		apiError(w, 400, "invalid_plan")
		return
	}
	var input struct {
		Paused *bool `json:"paused"`
	}
	del := r.Method == http.MethodDelete
	if del {
		raw, e := io.ReadAll(io.LimitReader(r.Body, 1))
		if e != nil || len(raw) != 0 {
			apiError(w, 400, "invalid_plan")
			return
		}
	} else {
		if !strictPlanBody(w, r, &input) {
			return
		}
		if input.Paused == nil {
			apiError(w, 400, "invalid_plan")
			return
		}
	}
	s.withPlanBot(w, q.Get("botId"), func(bot Bot, w http.ResponseWriter) {
		p, e := readOne[taskPlan](s, "kind='plan' AND bot=? AND session='' AND id=?", bot.ID, id)
		if errors.Is(e, sql.ErrNoRows) || e == nil && p.Status == "deleted" {
			apiError(w, 404, "plan_not_found")
			return
		}
		if e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		stopOnce := !del && p.Status == "finished"
		if stopOnce && (!*input.Paused || p.Frequency != "once" || p.Kind != "ai_task" || p.LastTaskID == "" || (p.LastStatus != "queued" && p.LastStatus != "cancelled")) {
			apiError(w, 409, "plan_finished")
			return
		}
		if !del && !stopOnce {
			if *input.Paused {
				p.Status = "paused"
				p.NextAt = ""
			} else if p.Status == "paused" {
				anchor := s.plans.now()
				if p.LastAt != "" {
					last, e := time.Parse(time.RFC3339, p.LastAt)
					if e != nil {
						apiError(w, 503, "storage_unavailable")
						return
					}
					if last.After(anchor) {
						anchor = last
					}
				}
				next, e := p.first(anchor)
				if e != nil {
					apiError(w, 409, "plan_finished")
					return
				}
				if p.Kind == "ai_task" && s.provider == nil {
					apiError(w, 503, "model_not_configured")
					return
				}
				p.Status = "active"
				p.NextAt = stamp(next)
			}
		}
		err := transaction(s.DB, func(tx *sql.Tx) error {
			if stopOnce {
				row, e := readOne[storedTask](tx, "kind='task' AND bot=? AND session='' AND id=?", bot.ID, p.LastTaskID)
				if e != nil {
					return e
				}
				if row.PlanID != id {
					return errors.New("unexpected plan occurrence")
				}
				// Only our own committed stop proves this instance never started. A
				// task cancelled elsewhere could already have made a paid call.
				if row.Status == "cancelled" && p.LastStatus == "cancelled" {
					return nil
				}
				if row.Status != "queued" || p.LastStatus != "queued" {
					return errPlanFinished
				}
				row.transition("cancelled", "", "")
				if e := putRow(tx, "task", row); e != nil {
					return e
				}
				p.LastStatus = "cancelled"
				return putRow(tx, "plan", p)
			}
			if del || *input.Paused {
				// Explicitly cancel previously queued occurrences; already-running calls are in flight.
				rows, e := readRows[storedTask](tx, "kind='task' AND state='queued' AND bot=? AND json_extract(data,'$.planId')=?", bot.ID, id)
				if e != nil {
					return e
				}
				for _, row := range rows {
					row.transition("cancelled", "", "")
					if e = putRow(tx, "task", row); e != nil {
						return e
					}
				}
			}
			if del {
				return putRow(tx, "plan", map[string]string{"botId": bot.ID, "id": id, "status": "deleted"})
			}
			return putRow(tx, "plan", p)
		})
		if errors.Is(err, errPlanFinished) {
			apiError(w, 409, "plan_finished")
			return
		}
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		s.notifyPlans()
		if del {
			w.WriteHeader(204)
		} else {
			writeJSON(w, 200, map[string]any{"plan": p})
		}
	})
}

func isPlanPath(path string) bool {
	return path == "/api/task-plans" || strings.HasPrefix(path, "/api/task-plans/")
}

// A deleted receipt remains distinguishable from an unknown create, including after restart.
func (s *TaskAPI) getPlan(w http.ResponseWriter, r *http.Request) {
	q, ok := planQuery(r, "botId")
	id := r.PathValue("id")
	if !ok || !taskIDPattern.MatchString(id) {
		apiError(w, 400, "invalid_plan")
		return
	}
	s.withPlanBot(w, q.Get("botId"), func(b Bot, w http.ResponseWriter) {
		p, e := readOne[taskPlan](s, "kind='plan' AND bot=? AND session='' AND id=?", b.ID, id)
		if errors.Is(e, sql.ErrNoRows) {
			apiError(w, 404, "plan_not_found")
			return
		}
		if e != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if p.Status == "deleted" {
			apiError(w, 410, "plan_deleted")
			return
		}
		writeJSON(w, 200, map[string]any{"plan": p})
	})
}
