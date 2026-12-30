package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sync"
	"time"

	"abu.local/backend/internal/model"
)

const financePath = "/api/admin/model-finance"
const usagePath = "/api/model-usage"

var currencyCode = regexp.MustCompile(`^[A-Z]{3}$`)

type modelRate struct {
	ModelID string `json:"modelId"`
	Input   *int64 `json:"input,omitempty"`
	Output  *int64 `json:"output,omitempty"`
	Context int    `json:"context"`
	model.CallPolicy
	Service  string `json:"service,omitempty"`
	Upstream string `json:"upstream,omitempty"`
}

type financeConfig struct {
	Revision string      `json:"revision"`
	Currency string      `json:"currency"`
	Daily    int64       `json:"daily"`
	Monthly  int64       `json:"monthly"`
	Rates    []modelRate `json:"rates"`
}

type modelMeter struct {
	now    func() time.Time
	db     *rowStore
	path   string
	mu     sync.Mutex
	config financeConfig
}

func openModelMeter(dir string) (*modelMeter, error) {
	m := &modelMeter{now: time.Now, path: filepath.Join(dir, "model-finance.json"), config: financeConfig{Revision: newSyncVersion(), Currency: "CNY", Rates: []modelRate{}}}
	raw, err := readPrivateFile(m.path, 48<<10)
	if err == nil {
		if json.Unmarshal(raw, &m.config) != nil || !validFinance(m.config) {
			return nil, errors.New("invalid model finance configuration")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, errors.New("cannot load model finance")
	}
	db, err := openRows(filepath.Join(dir, "model-meter.json"), "abu-model-meter-v1", func(*sql.Tx) error { return nil })
	if err != nil {
		return nil, err
	}
	m.db = db
	if _, err := db.Exec(`CREATE TABLE IF NOT EXISTS model_calls (
		id INTEGER PRIMARY KEY, owner TEXT NOT NULL, role TEXT NOT NULL, session TEXT NOT NULL,
		room TEXT NOT NULL, purpose TEXT NOT NULL, slot TEXT NOT NULL, upstream TEXT NOT NULL,
		started TEXT NOT NULL, state TEXT NOT NULL, currency TEXT NOT NULL,
		in_rate INTEGER, out_rate INTEGER, capacity INTEGER NOT NULL, estimate INTEGER NOT NULL,
		image INTEGER NOT NULL, in_tokens INTEGER, out_tokens INTEGER, amount INTEGER);
		CREATE INDEX IF NOT EXISTS calls_owner ON model_calls(owner,started);
		CREATE INDEX IF NOT EXISTS calls_time ON model_calls(started);
		UPDATE model_calls SET state='unknown' WHERE state='running';`); err != nil {
		db.Close()
		return nil, err
	}
	return m, nil
}

func validFinance(c financeConfig) bool {
	if c.Revision == "" || !currencyCode.MatchString(c.Currency) || c.Daily < 0 || c.Monthly < 0 ||
		c.Daily > 1e12 || c.Monthly > 1e12 || c.Rates == nil || len(c.Rates) > 17 {
		return false
	}
	seen := map[string]bool{}
	for _, r := range c.Rates {
		if seen[r.ModelID] || r.ModelID != "" && !taskIDPattern.MatchString(r.ModelID) ||
			r.Context < 0 || r.Context > 10000000 || (r.Input == nil) != (r.Output == nil) ||
			r.Input != nil && (*r.Input < 0 || *r.Input > 1e9 || *r.Output < 0 || *r.Output > 1e9) {
			return false
		}
		seen[r.ModelID] = true
	}
	return true
}

func meterOwner(name string, birth time.Time) string {
	return documentFingerprint(name, birth.UTC().Format(time.RFC3339Nano))
}

func (m *modelMeter) snapshot() financeConfig {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.config
}

func (m *modelMeter) Begin(info model.CallInfo) (model.CallPolicy, func(model.Usage, string), error) {
	cfg := m.snapshot()
	var rate modelRate
	if info.Kind != "test" {
		for _, r := range cfg.Rates {
			if r.ModelID == info.ModelID && r.Service == info.Service && r.Upstream == info.Model {
				rate = r
				break
			}
		}
	}
	record, err := m.db.Exec(`INSERT INTO model_calls(owner,role,session,room,purpose,slot,upstream,started,state,currency,
		in_rate,out_rate,capacity,estimate,image) VALUES(?,?,?,?,?,?,?,?,'running',?,?,?,?,?,?)`,
		info.Owner, info.Role, info.Session, info.Group, info.Kind, info.ModelID, info.Model,
		m.now().UTC().Format(time.RFC3339Nano), cfg.Currency, rate.Input, rate.Output, rate.Context, info.EstimatedInput, info.HasImage)
	if err != nil {
		return model.CallPolicy{}, nil, errors.New("could not record model call")
	}
	id, err := record.LastInsertId()
	if err != nil {
		return model.CallPolicy{}, nil, err
	}
	return rate.CallPolicy, func(u model.Usage, state string) {
		upstream := info.Model
		if u.Model != "" {
			upstream = u.Model
		}
		var charge *int64
		if u.Input != nil && u.Output != nil && rate.Input != nil && upstream == info.Model {
			value := (*u.Input**rate.Input + *u.Output**rate.Output + 999999) / 1000000
			charge = &value
		}
		capacity := rate.Context
		if upstream != info.Model {
			capacity = 0
		}
		if _, err := m.db.Exec(`UPDATE model_calls SET upstream=?,state=?,in_tokens=?,out_tokens=?,amount=?,capacity=? WHERE id=?`,
			upstream, state, u.Input, u.Output, charge, capacity, id); err != nil {
			log.Print("model usage completion could not be recorded")
		}
	}, nil
}

type usageRollup struct {
	Model         string `json:"model"`
	Role          string `json:"role"`
	Group         string `json:"group"`
	Purpose       string `json:"purpose"`
	State         string `json:"state"`
	Currency      string `json:"currency"`
	Calls         int64  `json:"calls"`
	Input         int64  `json:"input"`
	Output        int64  `json:"output"`
	Micros        int64  `json:"micros"`
	Unknown       int64  `json:"unknown"`
	MissingTokens int64  `json:"missingTokens"`
}

type budgetPeriod struct {
	Budget   int64 `json:"budget"`
	Used     int64 `json:"used"`
	Unknown  int64 `json:"unknown"`
	Exceeded bool  `json:"exceeded"`
}

func modelBudgetPeriod(db sqlReader, owner, start, currency string, budget int64) (budgetPeriod, error) {
	var p budgetPeriod
	p.Budget = budget
	err := db.QueryRow(`SELECT coalesce(sum(amount),0),count(*)-count(amount)
		FROM model_calls WHERE started>=? AND currency=? AND (?='' OR owner=?)`, start, currency, owner, owner).
		Scan(&p.Used, &p.Unknown)
	p.Exceeded = budget > 0 && p.Used > budget
	return p, err
}

func (m *modelMeter) report(w http.ResponseWriter, r *http.Request, owner string) {
	cfg := m.snapshot()
	now := m.now().UTC()
	day, month := now.Format("2006-01-02"), now.Format("2006-01")+"-01"
	tx, err := m.db.BeginTx(r.Context(), &sql.TxOptions{ReadOnly: true})
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	defer tx.Rollback()
	daily, err := modelBudgetPeriod(tx, "", day, cfg.Currency, cfg.Daily)
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	monthly, err := modelBudgetPeriod(tx, "", month, cfg.Currency, cfg.Monthly)
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	rows, err := tx.QueryContext(r.Context(), `SELECT upstream,role,room,purpose,state,currency,count(*),
		coalesce(sum(in_tokens),0),coalesce(sum(out_tokens),0),coalesce(sum(amount),0),
		count(*)-count(amount),coalesce(sum(in_tokens IS NULL OR out_tokens IS NULL),0)
		FROM model_calls WHERE started>=? AND (?='' OR owner=?)
		GROUP BY upstream,role,room,purpose,state,currency ORDER BY count(*) DESC LIMIT 501`, month, owner, owner)
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	defer rows.Close()
	rollups := make([]usageRollup, 0)
	for rows.Next() {
		var x usageRollup
		if err := rows.Scan(&x.Model, &x.Role, &x.Group, &x.Purpose, &x.State, &x.Currency, &x.Calls, &x.Input, &x.Output, &x.Micros, &x.Unknown, &x.MissingTokens); err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		rollups = append(rollups, x)
	}
	if rows.Err() != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	rows.Close()
	truncated := len(rollups) > 500
	if truncated {
		rollups = rollups[:500]
	}
	out := map[string]any{"currency": cfg.Currency, "monthStart": month, "rows": rollups, "truncated": truncated}
	if owner == "" {
		out["daily"], out["monthly"] = daily, monthly
	} else {
		// Only the household administrator sees other members' budget totals.
		out["dailyExceeded"], out["monthlyExceeded"] = daily.Exceeded, monthly.Exceeded
		bot, session := r.URL.Query().Get("botId"), r.URL.Query().Get("sessionId")
		if bot != "" && session != "" && taskIDPattern.MatchString(bot) && taskIDPattern.MatchString(session) {
			var actual sql.NullInt64
			var upstream, when string
			var capacity, estimate int
			var image bool
			err := tx.QueryRow(`SELECT upstream,started,capacity,estimate,image,in_tokens FROM model_calls
			WHERE owner=? AND role=? AND session=? AND purpose IN ('chat','retry','fallback_retry','regenerate','lookup','document')
			ORDER BY id DESC LIMIT 1`, owner, bot, session).Scan(&upstream, &when, &capacity, &estimate, &image, &actual)
			if err == nil {
				source := "estimated"
				used := int64(estimate)
				var remaining *int64
				if actual.Valid {
					source, used = "provider", actual.Int64
				} else if image {
					source = "unavailable"
				}
				if capacity > 0 && source != "unavailable" {
					v := max(int64(0), int64(capacity)-used)
					remaining = &v
				}
				out["context"] = map[string]any{"model": upstream, "at": when, "capacity": capacity, "used": used, "source": source, "remaining": remaining}
			} else if !errors.Is(err, sql.ErrNoRows) {
				apiError(w, 503, "storage_unavailable")
				return
			}
		}
	}
	if err := tx.Commit(); err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	writeJSON(w, 200, out)
}

func (m *ModelSettings) financeView(config financeConfig) financeConfig {
	config.Revision += "/" + m.revision
	provider := model.Snapshot(&m.Provider)
	active := make([]modelRate, 0, len(config.Rates))
	for _, rate := range config.Rates {
		p, _, _ := model.Resolve(provider, rate.ModelID)
		service, name := model.RouteDetails(p)
		if service == rate.Service && name == rate.Upstream {
			active = append(active, rate)
		}
	}
	config.Rates = active
	return config
}

func (h *Household) modelFinance(w http.ResponseWriter, r *http.Request, token string) {
	if status := h.modelAdminStatus(token); status != http.StatusOK {
		writeModelAdminError(w, status)
		return
	}
	settings := h.modelSettings
	m := settings.meter
	switch r.Method {
	case http.MethodGet:
		settings.mu.Lock()
		view := settings.financeView(m.snapshot())
		settings.mu.Unlock()
		writeJSON(w, 200, view)
	case http.MethodPut:
		raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 48<<10))
		var input financeConfig
		if err != nil || exactTodoObject(raw, "revision", "currency", "daily", "monthly", "rates") == nil ||
			json.Unmarshal(raw, &input) != nil || !validFinance(input) {
			apiError(w, 400, "invalid_request")
			return
		}
		settings.mu.Lock()
		defer settings.mu.Unlock()
		m.mu.Lock()
		defer m.mu.Unlock()
		if status := h.modelAdminStatus(token); status != http.StatusOK {
			writeModelAdminError(w, status)
			return
		}
		if m.config.Revision+"/"+settings.revision != input.Revision {
			apiError(w, 409, "model_config_changed")
			return
		}
		provider := model.Snapshot(&settings.Provider)
		for i := range input.Rates {
			rate := &input.Rates[i]
			resolved, _, _ := model.Resolve(provider, rate.ModelID)
			rate.Service, rate.Upstream = model.RouteDetails(resolved)
			if rate.Upstream == "" {
				apiError(w, 409, "model_unavailable")
				return
			}
		}
		input.Revision = newSyncVersion()
		if saveBoundedSnapshot(m.path, ".model-finance-*", input, 48<<10) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		m.config = input
		if syncDirectory(filepath.Dir(m.path)) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		writeJSON(w, 200, settings.financeView(input))
	default:
		apiError(w, 405, "method_not_allowed")
	}
}
