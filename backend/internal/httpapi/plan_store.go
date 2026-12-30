package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
	_ "time/tzdata"

	"abu.local/backend/internal/model"
)

// Scheduling is enabled only inside an authenticated household space. Cold startup may
// dispatch explicitly submitted text tasks, never unrelated generated-app jobs.
type planRuntime struct {
	meterOwner string
	now        func() time.Time
	active     func() bool
	foreground atomic.Bool
}
type planInput struct {
	TargetURL string `json:"targetUrl,omitempty"`
	Confirmed bool   `json:"confirmed,omitempty"`
	ID        string `json:"id"`
	BotID     string `json:"botId"`
	Content   string `json:"content"`
	Kind      string `json:"kind"`
	Frequency string `json:"frequency"`
	TimeZone  string `json:"timeZone"`
	RunAt     string `json:"runAt,omitempty"`
	Weekday   int    `json:"weekday,omitempty"`
	LocalTime string `json:"localTime,omitempty"`
	// SessionID binds an occurrence to the conversation that requested it. Empty keeps the
	// historical behavior (task/reminder visible only through the plan and task surfaces).
	SessionID string `json:"sessionId,omitempty"`
}
type taskPlan struct {
	Failures int `json:"failures,omitempty"`
	planInput
	Status     string `json:"status"`
	NextAt     string `json:"nextAt,omitempty"`
	LastAt     string `json:"lastAt,omitempty"`
	LastStatus string `json:"lastStatus,omitempty"`
	LastTaskID string `json:"lastTaskId,omitempty"`
}
type taskEvent struct {
	Cursor  string `json:"cursor,omitempty"`
	ID      string `json:"id"`
	BotID   string `json:"botId"`
	Kind    string `json:"kind"`
	Status  string `json:"status"`
	At      string `json:"at"`
	Content string `json:"content,omitempty"`
	TaskID  string `json:"taskId,omitempty"`
	PlanID  string `json:"planId,omitempty"`
}

const planSchema = `
CREATE INDEX IF NOT EXISTS plan_by_id ON records(bot,id) WHERE kind='plan';
CREATE INDEX IF NOT EXISTS due_plans ON records(json_extract(data,'$.nextAt'),seq) WHERE kind='plan' AND state='active';
CREATE INDEX IF NOT EXISTS live_plans ON records(bot,seq) WHERE kind='plan' AND state IN ('active','paused');
CREATE INDEX IF NOT EXISTS finished_plans ON records(bot,seq) WHERE kind='plan' AND state='finished';
CREATE TRIGGER IF NOT EXISTS monitor_interrupted AFTER UPDATE OF data ON records
WHEN old.kind='task' AND old.state='running' AND new.state='interrupted' AND json_extract(old.data,'$.webMonitor')=1
BEGIN
 UPDATE records SET data=json_remove(json_set(data,'$.lastStatus','interrupted'),'$.lastTaskId')
 WHERE kind='plan' AND bot=old.bot AND session=old.session AND id=json_extract(old.data,'$.planId')
 AND json_extract(data,'$.lastTaskId')=old.id;
END;
CREATE TRIGGER IF NOT EXISTS task_outcome_event AFTER UPDATE OF data ON records
WHEN old.kind='task' AND old.state IN ('queued','running') AND new.state IN ('completed','failed','interrupted','cancelled')
BEGIN
 INSERT INTO records(kind,data) VALUES('event',json_object('id','task_'||new.seq,'botId',new.bot,'kind','task','taskId',new.id,
 'status',new.state,'at',json_extract(new.data,'$.updatedAt'),'planId',json_extract(new.data,'$.planId')));
END;
`

func stamp(at time.Time) string { return at.UTC().Format(time.RFC3339) }
func (p planInput) validate() (*time.Location, error) {
	bad := errors.New("invalid plan")
	if p.Kind == "web_monitor" {
		if p.Frequency != "daily" || !p.Confirmed || p.SessionID == "" || p.TargetURL == "" || p.TargetURL != strings.TrimSpace(p.TargetURL) || len(p.TargetURL) > browserMaxURLLen || len([]rune(p.Content)) > 300 {
			return nil, bad
		}
	} else if p.Confirmed || p.TargetURL != "" || p.Frequency == "daily" {
		return nil, bad
	}
	if !taskIDPattern.MatchString(p.ID) || !taskIDPattern.MatchString(p.BotID) || !validTaskText(p.Content) || (p.Kind != "reminder" && p.Kind != "ai_task" && p.Kind != "web_monitor") || p.TimeZone == "" || p.TimeZone == "Local" || strings.Contains(p.TimeZone, "..") || len(p.TimeZone) > 128 || (p.SessionID != "" && !taskIDPattern.MatchString(p.SessionID)) {
		return nil, bad
	}
	loc, e := time.LoadLocation(p.TimeZone)
	if e != nil {
		return nil, bad
	}
	switch p.Frequency {
	case "once":
		t, e := time.Parse(time.RFC3339, p.RunAt)
		if e != nil || t.Nanosecond() != 0 || t.UTC().Year() < 1 || t.UTC().Year() > 9999 || p.LocalTime != "" || p.Weekday != 0 {
			return nil, bad
		}
	case "weekly", "daily":
		t, e := time.Parse("15:04", p.LocalTime)
		if e != nil || t.Format("15:04") != p.LocalTime || p.Frequency == "weekly" && (p.Weekday < 1 || p.Weekday > 7) || p.Frequency == "daily" && p.Weekday != 0 || p.RunAt != "" {
			return nil, bad
		}
	default:
		return nil, bad
	}
	return loc, nil
}

// A civil minute has zero, one or two possible UTC instants. Try the offsets on both
// sides of the date transition and keep the earliest exact match; never normalize a gap.
func (p planInput) weekly(anchor time.Time, loc *time.Location, forward bool) (time.Time, error) {
	local := anchor.In(loc)
	y, m, d := local.Date()
	hh, _ := strconv.Atoi(p.LocalTime[:2])
	mm, _ := strconv.Atoi(p.LocalTime[3:])
	delta := (p.Weekday - int(local.Weekday()) + 7) % 7
	if !forward && delta != 0 {
		delta -= 7
	}
	step := 7
	if p.Frequency == "daily" {
		delta, step = 0, 1
	}
	if !forward {
		step = -step
	}
	for i := 0; i < 3; i++ {
		wall := time.Date(y, m, d+delta+step*i, hh, mm, 0, 0, time.UTC)
		var first time.Time
		for _, offsetDay := range []int{-1, 0, 1} {
			_, offset := wall.AddDate(0, 0, offsetDay).In(loc).Zone()
			candidate := wall.Add(-time.Duration(offset) * time.Second)
			c := candidate.In(loc)
			if c.Year() == wall.Year() && c.YearDay() == wall.YearDay() && c.Hour() == hh && c.Minute() == mm && c.Second() == 0 && (first.IsZero() || candidate.Before(first)) {
				first = candidate
			}
		}
		if first.IsZero() {
			continue
		}
		if (forward && first.After(anchor)) || (!forward && !first.After(anchor)) {
			return first, nil
		}
	}
	return time.Time{}, errors.New("no weekly occurrence")
}
func (p planInput) first(now time.Time) (time.Time, error) {
	loc, e := p.validate()
	if e != nil {
		return time.Time{}, e
	}
	if p.Frequency == "weekly" || p.Frequency == "daily" {
		return p.weekly(now, loc, true)
	}
	t, e := time.Parse(time.RFC3339, p.RunAt)
	if !t.After(now) {
		return time.Time{}, errors.New("past occurrence")
	}
	return t, e
}

const nextPlanSQL = "SELECT seq,data FROM records INDEXED BY due_plans WHERE kind='plan' AND state='active' ORDER BY json_extract(data,'$.nextAt'),seq LIMIT 1"

// due advances one occurrence. It holds the role and task locks in their normal order;
// the queue insert (or reminder/missed receipt) and plan advance commit together.
func (s *TaskAPI) due() (time.Duration, bool) {
	if s.plans == nil {
		return 0, false
	}
	s.mu.Lock()
	var seq int64
	var raw []byte
	err := s.QueryRow(nextPlanSQL).Scan(&seq, &raw)
	if errors.Is(err, sql.ErrNoRows) {
		s.mu.Unlock()
		return 0, false
	}
	var p taskPlan
	if err == nil {
		err = json.Unmarshal(raw, &p)
	}
	loc, e := p.validate()
	at, e2 := time.Parse(time.RFC3339, p.NextAt)
	if err != nil || e != nil || e2 != nil || p.Status != "active" || p.NextAt != stamp(at) {
		s.freeze()
		s.mu.Unlock()
		return 0, false
	}
	// NextAt is stored scheduler state, not authorization to dispatch at a different time.
	expected, e := p.first(at.Add(-time.Second))
	if e != nil || !expected.Equal(at) || p.LastAt != "" && p.LastAt >= p.NextAt {
		s.freeze()
		s.mu.Unlock()
		return 0, false
	}
	now := s.plans.now()
	if wait := at.Sub(now); wait > 0 {
		s.mu.Unlock()
		return wait, true
	}
	s.mu.Unlock()
	status, _ := s.bots.withBotReadLock(p.BotID, func(bot Bot) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if !s.plans.active() || s.workerCtx.Err() != nil {
			return
		}
		var check string
		e := s.QueryRow("SELECT data FROM records WHERE seq=? AND kind='plan'", seq).Scan(&check)
		if errors.Is(e, sql.ErrNoRows) || e == nil && check != string(raw) {
			return
		}
		if e != nil {
			s.freeze()
			return
		}
		// A failed multi-store role deletion will roll forward on restart. Do not act on its old grant.
		if s.bots != nil && s.bots.pendingDeleteID == bot.ID {
			s.freeze()
			return
		}
		if p.Frequency == "weekly" || p.Frequency == "daily" {
			last, err := p.weekly(now, loc, false)
			next, err2 := p.weekly(now, loc, true)
			if err != nil || err2 != nil || last.Before(at) {
				s.freeze()
				return
			}
			at = last
			p.NextAt = stamp(next)
		} else {
			p.Status = "finished"
			p.NextAt = ""
		}
		p.LastAt = stamp(at)
		p.LastTaskID = ""
		key := fmt.Sprintf("plan_%d_%d", seq, at.Unix())
		err := transaction(s.DB, func(tx *sql.Tx) error {
			ev := taskEvent{ID: key, BotID: bot.ID, PlanID: p.ID, Kind: "plan", At: stamp(now)}
			switch {
			case now.Sub(at) > 24*time.Hour:
				ev.Status = "missed"
			case p.Kind == "reminder":
				ev.Kind = "reminder"
				ev.Status = "reminded"
				ev.Content = p.Content
			case model.Snapshot(s.provider) == nil:
				ev.Status = "model_not_configured"
			default:
				var n int
				if e := tx.QueryRow("SELECT count(*) FROM records WHERE kind='task' AND state IN ('running','queued')").Scan(&n); e != nil {
					return e
				}
				var collision bool
				if e := tx.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='task' AND bot=? AND id=?)", bot.ID, key).Scan(&collision); e != nil {
					return e
				}
				if collision {
					ev.Status = "id_conflict"
				} else if n >= taskLimit {
					ev.Status = "task_limit"
				} else {
					taskRow := storedTask{task: task{ID: key, BotID: bot.ID, SessionID: p.SessionID, Content: p.Content, Status: "queued", CreatedAt: now.UTC(), UpdatedAt: now.UTC()}, Instructions: bot.Instructions, PlanID: p.ID}
					if p.Kind == "web_monitor" {
						state, e := readMonitor(tx, bot.ID, p.SessionID, p.ID)
						if e != nil {
							return e
						}
						if state.Birth == "" {
							return errors.New("missing monitor scope")
						}
						taskRow.WebMonitor = true
						taskRow.MonitorBirth = state.Birth
						taskRow.Instructions = ""
					}
					if e := putRow(tx, "task", taskRow); e != nil {
						return e
					}
					p.LastStatus = "queued"
					p.LastTaskID = key
					return putRow(tx, "plan", p)
				}
			}
			p.LastStatus = ev.Status
			if e := putRow(tx, "event", ev); e != nil {
				return e
			}
			return putRow(tx, "plan", p)
		})
		if err != nil {
			s.freeze()
		} else if p.LastStatus == "queued" {
			s.notify()
		}
	})
	// A concurrently purged role leaves no plan. An orphan on disk must not spin.
	if status != 0 {
		s.mu.Lock()
		var exists bool
		if e := s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='plan' AND seq=?)", seq).Scan(&exists); e != nil || exists {
			s.freeze()
		}
		s.mu.Unlock()
	}
	return 0, true
}

// The timer may commit a reminder while the single model worker is waiting on a remote
// completion. Both loops share cancellation; Shutdown waits for both before closing SQLite.
func (s *TaskAPI) runPlans() {
	for s.workerCtx.Err() == nil && s.plans.active() {
		wait, has := s.due()
		if has && wait == 0 {
			continue
		}
		var timer <-chan time.Time
		if has {
			timer = time.After(wait)
		}
		select {
		case <-s.workerCtx.Done():
			return
		case <-s.planWake:
		case <-timer:
		}
	}
}

func (s *TaskAPI) notifyPlans() {
	select {
	case s.planWake <- struct{}{}:
	default:
	}
}
