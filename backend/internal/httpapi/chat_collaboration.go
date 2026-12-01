package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"time"

	"abu.local/backend/internal/model"
)

const (
	maxCollabHops     = 3
	maxSessionRuns    = 32
	maxAccountRuns    = 256
	maxAccountWorkers = 2
	maxCollabText     = 1600
)

// The one Go process shares this non-queuing admission limit across household and dev spaces.
var dispatchSlots = make(chan struct{}, 8)

type CollaborationStep struct {
	From        string `json:"fromBotId"`
	To          string `json:"toBotId"`
	Instruction string `json:"instruction"`
}
type CollaborationRun struct {
	ID        string              `json:"id"`
	BotID     string              `json:"botId"`
	SessionID string              `json:"sessionId"`
	Task      string              `json:"task"`
	Status    string              `json:"status"`
	Result    string              `json:"result"`
	Error     string              `json:"error"`
	Steps     []CollaborationStep `json:"steps"`
}
type collabGrant struct {
	BotID     string `json:"botId"`
	SessionID string `json:"sessionId"`
	Enabled   bool   `json:"enabled"`
	Revision  int64  `json:"revision"`
}
type runKey struct{ bot, session, id string }

func (r CollaborationRun) key() runKey { return runKey{r.BotID, r.SessionID, r.ID} }
func (x *chatExtras) runIndex(k runKey) int {
	return slices.IndexFunc(x.Runs, func(r CollaborationRun) bool { return r.key() == k })
}
func (x *chatExtras) grant(bot, session string) (int, collabGrant) {
	for i, g := range x.Grants {
		if g.BotID == bot && g.SessionID == session {
			return i, g
		}
	}
	return -1, collabGrant{BotID: bot, SessionID: session}
}
func (s *chatStore) sessionWorker(bot, session string) bool {
	for k := range s.workers {
		if k.bot == bot && k.session == session {
			return true
		}
	}
	return false
}
func (x *chatExtras) state(bot, session string) any {
	_, g := x.grant(bot, session)
	runs := []CollaborationRun{}
	for _, r := range x.Runs {
		if r.BotID == bot && r.SessionID == session {
			runs = append(runs, r)
		}
	}
	return struct {
		collabGrant
		Runs []CollaborationRun `json:"runs"`
	}{g, runs}
}

// Do not let a failed revoke/cancel (or a failed worker checkpoint) issue another order.
func (s *chatStore) blockDispatch() {
	s.collabStorageFailed = true
	for _, cancel := range s.workers {
		cancel()
	}
}
func (s *chatStore) saveCollaboration(w http.ResponseWriter, next chatExtras) bool {
	if !s.saveExtras(w, next) {
		s.blockDispatch()
		return false
	}
	return true
}
func (s *chatStore) collabAvailable(w http.ResponseWriter) bool {
	if s.closing || s.collabStorageFailed {
		apiError(w, 503, "storage_unavailable")
		return false
	}
	return true
}
func (s *chatStore) collaboration(w http.ResponseWriter, r *http.Request) {
	if r.Method == "GET" {
		bot, session, status, code := queryScope(r)
		if code != "" {
			apiError(w, status, code)
			return
		}
		s.scoped(w, bot, session, func(Bot) {
			if s.collabAvailable(w) {
				writeJSON(w, 200, s.extras.state(bot, session))
			}
		})
		return
	}
	in, ok := extensionBody(w, r, "botId", "sessionId", "revision", "enabled")
	if !ok {
		return
	}
	s.scoped(w, in.BotID, in.SessionID, func(Bot) {
		if !s.collabAvailable(w) {
			return
		}
		next := s.extras
		i, g := next.grant(in.BotID, in.SessionID)
		if in.Revision != g.Revision || g.Revision >= maxBotRevision {
			apiError(w, 409, "revision_conflict")
			return
		}
		if in.Enabled != g.Enabled {
			g.Enabled, g.Revision = in.Enabled, g.Revision+1
			next.Grants = slices.Clone(next.Grants)
			if i < 0 {
				next.Grants = append(next.Grants, g)
			} else {
				next.Grants[i] = g
			}
			if !g.Enabled {
				next.Runs = slices.Clone(next.Runs)
				for i, r := range next.Runs {
					if r.BotID == g.BotID && r.SessionID == g.SessionID && r.Status == "running" {
						next.Runs[i].Status = "cancelled"
						next.Runs[i].Error = "grant_revoked"
					}
				}
			}
			if !s.saveCollaboration(w, next) {
				return
			}
			if !g.Enabled {
				for k, cancel := range s.workers {
					if k.bot == g.BotID && k.session == g.SessionID {
						cancel()
					}
				}
			}
		}
		writeJSON(w, 200, next.state(g.BotID, g.SessionID))
	})
}

func (s *chatStore) startCollaboration(w http.ResponseWriter, r *http.Request) {
	in, ok := extensionBody(w, r, "botId", "sessionId", "id", "task", "revision")
	if !ok {
		return
	}
	if !taskIDPattern.MatchString(in.ID) || !boundedText(in.Task, maxCollabText) {
		apiError(w, 400, "invalid_request")
		return
	}
	s.scoped(w, in.BotID, in.SessionID, func(b Bot) {
		if !s.collabAvailable(w) {
			return
		}
		next := s.extras
		k := runKey{in.BotID, in.SessionID, in.ID}
		if i := next.runIndex(k); i >= 0 {
			record := next.Runs[i]
			if record.Task != in.Task {
				apiError(w, 409, "id_conflict")
				return
			}
			writeJSON(w, 200, record)
			return
		}
		_, g := next.grant(in.BotID, in.SessionID)
		if !g.Enabled {
			apiError(w, 403, "collaboration_disabled")
			return
		}
		if g.Revision != in.Revision {
			apiError(w, 409, "revision_conflict")
			return
		}
		if s.provider == nil {
			apiError(w, 503, "model_not_configured")
			return
		}
		if s.bots == nil || len(s.bots.records) < 2 {
			apiError(w, 409, "no_recipient")
			return
		}
		if s.sessionWorker(in.BotID, in.SessionID) || len(s.workers) >= maxAccountWorkers {
			apiError(w, 409, "collaboration_busy")
			return
		}
		count := 0
		for _, r := range next.Runs {
			if r.BotID == in.BotID && r.SessionID == in.SessionID {
				count++
			}
		}
		if count >= maxSessionRuns || len(next.Runs) >= maxAccountRuns {
			apiError(w, 409, "collaboration_limit")
			return
		}
		select {
		case dispatchSlots <- struct{}{}:
		default:
			apiError(w, 409, "collaboration_busy")
			return
		}
		run := CollaborationRun{ID: in.ID, BotID: b.ID, SessionID: in.SessionID, Task: in.Task, Status: "running", Steps: []CollaborationStep{}}
		next.Runs = append(slices.Clone(next.Runs), run)
		if !s.saveCollaboration(w, next) {
			<-dispatchSlots
			return
		}
		// Capture one stable roster under Bots' read lock. Deletion waits until workers exit.
		roster := make([]Bot, 0, len(s.bots.records))
		for _, row := range s.bots.records {
			roster = append(roster, row.Bot)
		}
		ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
		s.workers[k] = cancel
		s.workersDone.Add(1)
		go s.collaborate(ctx, cancel, run, roster)
		writeJSON(w, 201, run)
	})
}

func (s *chatStore) cancelCollaboration(w http.ResponseWriter, r *http.Request) {
	in, ok := extensionBody(w, r, "botId", "sessionId")
	if !ok {
		return
	}
	s.scoped(w, in.BotID, in.SessionID, func(Bot) {
		if !s.collabAvailable(w) {
			return
		}
		next := s.extras
		k := runKey{in.BotID, in.SessionID, r.PathValue("id")}
		i := next.runIndex(k)
		if i < 0 {
			apiError(w, 404, "run_not_found")
			return
		}
		if next.Runs[i].Status == "running" {
			next.Runs = slices.Clone(next.Runs)
			next.Runs[i].Status = "cancelled"
			if !s.saveCollaboration(w, next) {
				return
			}
			if cancel := s.workers[k]; cancel != nil {
				cancel()
			}
		}
		writeJSON(w, 200, next.Runs[i])
	})
}

// Only the active bot's own role, eligible IDs/names, and its directed text enter the model.
// No chat history, memories (including the sender's), bearer tokens, tools or execution API.
func dispatchPrompt(b Bot, roster []Bot, seen map[string]bool, text string, first bool) []model.Message {
	prompt := "你是文本协作角色。仅返回一个 JSON 对象，不要代码围栏、工具或附加字段。派发格式：{\"toBotId\":\"候选ID\",\"instruction\":\"具体定向任务\"}。"
	if first {
		prompt += "你是发起者，必须根据用户本次任务选择接收者并发出具体指令。"
	} else {
		prompt += "你是接收者。根据自己的职责完成指令，优先返回 {\"result\":\"最终成果\"}；确有需要时可以转交给未访问的候选。"
	}
	msgs := append([]model.Message{{Role: "system", Content: prompt}}, rolePrompt(b.Instructions)...)
	for _, candidate := range roster {
		if !seen[candidate.ID] {
			data, _ := json.Marshal(map[string]string{"id": candidate.ID, "name": candidate.Name})
			msgs = append(msgs, model.Message{Role: "user", Content: "候选角色资料：" + string(data)})
		}
	}
	return append(msgs, model.Message{Role: "user", Content: text})
}
func (s *chatStore) collaborate(ctx context.Context, cancel context.CancelFunc, run CollaborationRun, roster []Bot) {
	defer s.workersDone.Done()
	defer func() { <-dispatchSlots }()
	defer cancel()
	k := run.key()
	defer func() { s.mu.Lock(); delete(s.workers, k); s.mu.Unlock() }()
	roles := map[string]Bot{}
	for _, b := range roster {
		roles[b.ID] = b
	}
	actor, text := run.BotID, run.Task
	seen := map[string]bool{actor: true}
	for {
		// At most four calls (sender + three receivers), each bounded by the total deadline.
		var raw string
		var err error
		if ctx.Err() == nil {
			callCtx, stop := context.WithTimeout(ctx, model.DefaultCompletionTimeout)
			messages := dispatchPrompt(roles[actor], roster, seen, text, len(run.Steps) == 0)
			if bounded, ok := s.provider.(interface {
				CompleteLimited(context.Context, []model.Message, int) (string, error)
			}); ok {
				raw, err = bounded.CompleteLimited(callCtx, messages, 2400)
			} else {
				raw, err = s.provider.Complete(callCtx, messages)
			}
			if err == nil {
				err = callCtx.Err()
			}
			stop()
		}
		s.mu.Lock()
		i := s.extras.runIndex(k)
		if i < 0 || s.collabStorageFailed || s.extras.Runs[i].Status != "running" {
			s.mu.Unlock()
			return
		}
		run = s.extras.Runs[i]
		switch {
		case s.closing:
			run.Status = "interrupted"
		case ctx.Err() != nil || errors.Is(err, context.DeadlineExceeded):
			run.Status, run.Error = "failed", "time_limit"
		case err != nil:
			run.Status, run.Error = "failed", "model_failed"
		default:
			to, instruction, result, code := parseDispatch(raw)
			switch {
			case code != "":
				run.Status, run.Error = "failed", code
			case result != "":
				if len(run.Steps) == 0 {
					run.Status, run.Error = "failed", "dispatch_required"
				} else {
					run.Status, run.Result = "completed", result
				}
			case roles[to].ID == "":
				run.Status, run.Error = "failed", "invalid_recipient"
			case seen[to]:
				run.Status, run.Error = "failed", "dispatch_cycle"
			case len(run.Steps) >= maxCollabHops:
				run.Status, run.Error = "failed", "hop_limit"
			default:
				run.Steps = append(slices.Clone(run.Steps), CollaborationStep{actor, to, instruction})
				seen[to] = true
				actor, text = to, instruction
			}
		}
		old := s.extras.Runs[i]
		s.extras.Runs[i] = run
		if err := s.save(s.sessions, s.messages); err != nil {
			s.extras.Runs[i] = old
			s.blockDispatch()
			s.mu.Unlock()
			return
		}
		s.mu.Unlock()
		if run.Status != "running" {
			return
		}
	}
}
func parseDispatch(text string) (to, instruction, result, code string) {
	raw := []byte(text)
	if len(raw) > 16*1024 || !validRoleJSON(raw) {
		return "", "", "", "invalid_model_output"
	}
	if f := exactTodoObject(raw, "result"); f != nil && json.Unmarshal(f["result"], &result) == nil && boundedText(result, maxCollabText) {
		return "", "", result, ""
	}
	if f := exactTodoObject(raw, "toBotId", "instruction"); f != nil && json.Unmarshal(f["toBotId"], &to) == nil && taskIDPattern.MatchString(to) && json.Unmarshal(f["instruction"], &instruction) == nil && boundedText(instruction, maxCollabText) {
		return to, instruction, "", ""
	}
	return "", "", "", "invalid_model_output"
}
