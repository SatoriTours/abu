package httpapi

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"abu.local/backend/internal/model"
)

type genJob struct {
	ID            string           `json:"id"`
	BotID         string           `json:"botId"`
	AppID         string           `json:"appId"`
	Kind          string           `json:"kind"`
	Name          string           `json:"name,omitempty"`
	Request       string           `json:"request"`
	BaseVersion   int              `json:"baseVersion,omitempty"`
	RepairOf      string           `json:"repairOf,omitempty"`
	RepairReason  string           `json:"repairReason,omitempty"`
	BaseRevision  int64            `json:"baseRevision,omitempty"`
	Instructions  string           `json:"instructions,omitempty"`
	InputDocument json.RawMessage  `json:"inputDocument,omitempty"`
	Status        string           `json:"status"`
	Error         string           `json:"error,omitempty"`
	Bundle        *generatedBundle `json:"bundle,omitempty"`
	Proposal      json.RawMessage  `json:"proposal,omitempty"`
	Publication   *genPublication  `json:"publication,omitempty"`
}

type genProposal struct {
	BaseRevision int64           `json:"baseRevision"`
	Document     json.RawMessage `json:"document"`
}

type generatedJobView struct {
	ID               string             `json:"id"`
	BotID            string             `json:"botId"`
	AppID            string             `json:"appId"`
	Kind             string             `json:"kind"`
	Name             string             `json:"name,omitempty"`
	Request          string             `json:"request"`
	BaseVersion      int                `json:"baseVersion"`
	Status           string             `json:"status"`
	Error            string             `json:"error,omitempty"`
	Hash             string             `json:"hash,omitempty"`
	Manifest         *generatedManifest `json:"manifest,omitempty"`
	Proposal         *genProposal       `json:"proposal,omitempty"`
	PublishedVersion int                `json:"publishedVersion,omitempty"`
}

func (j genJob) view() generatedJobView {
	v := generatedJobView{ID: j.ID, BotID: j.BotID, AppID: j.AppID, Kind: j.Kind, Name: j.Name, Request: j.Request, BaseVersion: j.BaseVersion, Status: j.Status, Error: j.Error}
	if strings.HasPrefix(v.Error, "invalid_generated_output_") {
		v.Error = "invalid_generated_output"
	}
	if j.Bundle != nil {
		m := j.Bundle.manifest(j.AppID, 0)
		v.Hash, v.Manifest = m.Hash, &m
	}
	if j.Proposal != nil {
		v.Proposal = &genProposal{j.BaseRevision, j.Proposal}
	}
	if j.Publication != nil {
		v.PublishedVersion = j.Publication.Result.Version
	}
	return v
}

// Progress phases are the only content of the draft progress stream. The endpoint observes one
// job; it never runs, retries or cancels generation, and every event carries a phase only.
const (
	genProgressStreams  = 32
	genProgressLifetime = 3 * time.Minute
	genProgressWrite    = 10 * time.Second
)

// progressGate bounds the progress streams of every space in this process. Each account opens
// its own generated store, so a per-store counter would multiply the documented process bound.
var progressGate = make(chan struct{}, genProgressStreams)

// genPhase is the in-memory progress of one running draft. It is never persisted: a restart
// turns running jobs into interrupted, so no stale phase can survive.
type genPhase struct {
	receiving  bool
	validating bool
}

type genApp struct {
	ID         string         `json:"id"`
	Active     int            `json:"active"`
	Revision   int64          `json:"revision"` // resource activation epoch (not data revision)
	Versions   []string       `json:"versions"` // links into immutable ready draft results
	Data       genData        `json:"data"`
	Activation *genActivation `json:"activation,omitempty"`
}

type genState struct {
	Apps []genApp `json:"apps"`
	Jobs []genJob `json:"jobs"`
}

func (s genState) job(id string) int {
	return slices.IndexFunc(s.Jobs, func(j genJob) bool { return j.ID == id })
}
func (s genState) app(id string) int {
	return slices.IndexFunc(s.Apps, func(a genApp) bool { return a.ID == id })
}
func (s genState) version(app genApp, v int) *genJob {
	if v < 1 || v > len(app.Versions) {
		return nil
	}
	i := s.job(app.Versions[v-1])
	if i < 0 {
		return nil
	}
	return &s.Jobs[i]
}

type Generated struct {
	mu       sync.Mutex
	path     string
	bots     *Bots
	db       *rowStore
	broken   bool
	worker   *TaskAPI
	activeID string
	cancel   context.CancelFunc
	tokens   appsAPI // independent signing key from the legacy Todo sessions
	dev      http.Handler
	// watch is closed and replaced whenever a job phase may have changed. A progress stream
	// waits on the channel it read together with the phase, so no polling or timer is needed.
	watch chan struct{}
	// phases holds live draft progress only; terminal phases come from the stored job.
	phases map[string]genPhase
	// progressLifetime and progressWrite are this stream's own bounds; tests shorten them.
	progressLifetime time.Duration
	progressWrite    time.Duration
}

func NewGenerated(path, token string, bots *Bots) *Generated {
	g := &Generated{path: path, bots: bots, tokens: appsAPI{now: time.Now},
		watch: make(chan struct{}), phases: map[string]genPhase{},
		progressLifetime: genProgressLifetime, progressWrite: genProgressWrite}
	_, err := rand.Read(g.tokens.key[:])
	if err == nil {
		err = g.openStore()
	}
	if err != nil {
		if g.db != nil {
			g.db.Close()
		}
		g.fail()
	}
	if bots != nil {
		bots.RegisterDeleteHook(g)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/app-drafts", g.jobs)
	mux.HandleFunc("POST /api/app-drafts", g.createJob)
	mux.HandleFunc("GET /api/app-drafts/{id}", g.job)
	mux.HandleFunc("GET /api/app-drafts/{id}/progress", g.progress)
	mux.HandleFunc("POST /api/app-drafts/{id}/cancel", g.cancelJob)
	mux.HandleFunc("GET /api/app-drafts/{id}/repair", g.repairDetails)
	mux.HandleFunc("POST /api/app-drafts/{id}/repair", g.createJob)
	mux.HandleFunc("GET /api/app-drafts/{id}/assets/{asset}", g.draftAsset)
	mux.HandleFunc("POST /api/app-drafts/{id}/publish", g.publish)
	mux.HandleFunc("GET /api/generated-apps", g.catalog)
	mux.HandleFunc("GET /api/generated-apps/{app}/versions/{version}", g.versionResource)
	mux.HandleFunc("GET /api/generated-apps/{app}/versions/{version}/assets/{asset}", g.versionResource)
	mux.HandleFunc("PUT /api/generated-apps/{app}/active", g.activate)
	mux.HandleFunc("POST /api/generated-apps/{app}/proposals", g.createJob)
	mux.HandleFunc("POST /api/generated-apps/{app}/session", g.session)
	g.dev = spaceGuard(token, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !genPathOK(r) {
			genMissing(w)
			return
		}
		mux.ServeHTTP(w, r)
	}))
	return g
}

func (g *Generated) readLegacy() (genState, error) {
	info, err := os.Lstat(g.path)
	if errors.Is(err, os.ErrNotExist) {
		return genState{[]genApp{}, []genJob{}}, nil
	}
	if err != nil || !info.Mode().IsRegular() || info.Size() > genStoreLimit {
		return genState{}, errors.New("invalid generated snapshot")
	}
	f, err := os.Open(g.path)
	if err != nil {
		return genState{}, errors.New("invalid generated snapshot")
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, genStoreLimit+1))
	var s genState
	if err != nil || len(raw) > genStoreLimit || !validRoleJSON(raw) || json.Unmarshal(raw, &s) != nil {
		return genState{}, errors.New("invalid generated snapshot")
	}
	canonical, err := json.Marshal(s)
	// The snapshot is written by this process only. Reject unknown/duplicate or noncanonical fields.
	if err != nil || !bytes.Equal(raw, append(canonical, '\n')) || !g.validState(s) {
		return genState{}, errors.New("invalid generated snapshot")
	}
	return s, nil
}

// Apply the same payload/receipt restrictions during import and when reading
// one SQLite job, without decoding other jobs or their packages.
func (j genJob) validRecord() bool {
	if !taskIDPattern.MatchString(j.BotID) || !taskIDPattern.MatchString(j.ID) || !generatedID.MatchString(j.AppID) ||
		!validTaskText(j.Request) || !validBotInstructions(j.Instructions) {
		return false
	}
	switch j.Kind {
	case "draft":
		if !validGenName(j.Name) || j.BaseVersion < 0 || j.BaseVersion > genMaxVersions ||
			j.InputDocument != nil || j.Proposal != nil {
			return false
		}
		if j.RepairOf != "" || j.RepairReason != "" {
			if !taskIDPattern.MatchString(j.RepairOf) || j.RepairOf == j.ID || draftRepairHint(j.RepairReason) == "" {
				return false
			}
		}
	case "proposal":
		if !validGeneratedDocument(j.InputDocument) || j.BaseRevision < 0 ||
			j.BaseRevision > todoMaxRevision || j.Bundle != nil || j.Publication != nil ||
			j.RepairOf != "" || j.RepairReason != "" {
			return false
		}
	default:
		return false
	}
	switch j.Status {
	case "queued", "running", "cancelled":
		if j.Error != "" || j.Bundle != nil || j.Proposal != nil || j.Publication != nil {
			return false
		}
	case "failed", "interrupted":
		if j.Error == "" || j.Bundle != nil || j.Proposal != nil || j.Publication != nil {
			return false
		}
	case "ready":
		if j.Error != "" || (j.Kind == "draft" && (j.Bundle == nil || !j.Bundle.valid())) ||
			(j.Kind == "proposal" && !validGeneratedDocument(j.Proposal)) {
			return false
		}
	default:
		return false
	}

	if p := j.Publication; p != nil {
		if j.Bundle == nil || p.Result.AppID != j.AppID || p.Result.Version < 1 || p.Result.Version > genMaxVersions || p.ExpectedVersion != j.BaseVersion || p.Result.Revision != p.ExpectedRevision+1 || p.Hash != j.Bundle.manifest(j.AppID, 0).Hash {
			return false
		}
	}
	return true
}

func (a genApp) validRecord() bool { return a.Data.valid() && a.validMetadata() }

func (a genApp) validMetadata() bool {
	if !generatedID.MatchString(a.ID) || a.Revision < 1 || a.Revision > todoMaxRevision ||
		len(a.Versions) > genMaxVersions || a.Active < 1 || a.Active > len(a.Versions) {
		return false
	}
	if a.Activation != nil {
		r := a.Activation.Result
		if !taskIDPattern.MatchString(a.Activation.ID) || r.AppID != a.ID || r.Version != a.Activation.Version ||
			(r.Version < 1 || r.Version > len(a.Versions)) || r.Revision != a.Activation.ExpectedRevision+1 || r.Revision > a.Revision {
			return false
		}
	}
	return true
}
func (g *Generated) validState(s genState) bool {
	if s.Apps == nil || len(s.Apps) > genMaxApps || s.Jobs == nil || len(s.Jobs) > genMaxJobs {
		return false
	}
	for i, j := range s.Jobs {
		if s.job(j.ID) != i || !j.validRecord() {
			return false
		}
		if _, ok := g.bots.lookup(j.BotID); !ok {
			return false
		}
		if j.Kind == "proposal" && s.app(j.AppID) < 0 {
			return false
		}
		if j.Kind == "draft" && j.BaseVersion > 0 && (s.app(j.AppID) < 0 || s.version(s.Apps[s.app(j.AppID)], j.BaseVersion) == nil) {
			return false
		}
		if j.Publication != nil {
			idx := s.app(j.AppID)
			if idx < 0 {
				return false
			}
			v := j.Publication.Result.Version
			if v < 1 || s.version(s.Apps[idx], v) == nil || s.Apps[idx].Versions[v-1] != j.ID {
				return false
			}
		}
	}
	for i, a := range s.Apps {
		if s.app(a.ID) != i || !a.validRecord() {
			return false
		}
		for v := range a.Versions {
			j := s.version(a, v+1)
			if j == nil || j.AppID != a.ID || j.Status != "ready" || j.Bundle == nil || j.Publication == nil ||
				j.Publication.Result.Version != v+1 || j.Publication.Result.AppID != a.ID ||
				j.Publication.ExpectedVersion != j.BaseVersion ||
				j.Publication.Result.Revision != j.Publication.ExpectedRevision+1 || j.Publication.Result.Revision > a.Revision {
				return false
			}
		}
	}
	return true
}

func (g *Generated) fail() {
	if g.broken {
		return
	}
	g.broken = true
	if g.cancel != nil {
		g.cancel()
	}
	g.notifyLocked()
	log.Print("generated application storage unavailable; existing chat, tasks and built-in apps are unaffected")
}

// runNext is called by the existing worker, never by a second worker or an HTTP request.
func (g *Generated) runNext(parent context.Context, provider model.Completer, timeout, draftTimeout time.Duration) bool {
	if g == nil || provider == nil || parent.Err() != nil {
		return false
	}
	g.mu.Lock()
	if g.broken {
		g.mu.Unlock()
		return false
	}
	j, ok := g.readJob("SELECT payload FROM gen_jobs WHERE status='queued' ORDER BY seq LIMIT 1")
	if !ok {
		g.mu.Unlock()
		return false
	}
	j.Status = "running"
	if g.setJob(j) != "" {
		g.mu.Unlock()
		return false
	}
	g.phases[j.ID] = genPhase{}
	g.notifyLocked()
	var base *generatedBundle
	if j.BaseVersion > 0 {
		a, ok := g.appByID(j.AppID)
		if !ok {
			g.fail()
			g.mu.Unlock()
			return false
		}
		prior, ok := g.version(a, j.BaseVersion)
		if !ok {
			g.fail()
			g.mu.Unlock()
			return false
		}
		base = prior.Bundle
	}
	if j.Kind == "draft" {
		timeout = draftTimeout
	}
	ctx, cancel := context.WithTimeout(model.WithCall(parent, model.CallScope{Role: j.BotID, Kind: "generated_" + j.Kind}), timeout)
	g.activeID, g.cancel = j.ID, cancel
	g.mu.Unlock()
	defer cancel()

	var output string
	streamed := false
	err := ctx.Err()
	if err == nil {
		prompt := genPrompt(j, base)
		// A draft is the only call whose complete result can exceed one chat turn, and a
		// non-streaming reply may outlast an endpoint's patience for its first byte. Choose
		// the shape once, before any request: a failed stream is never replayed.
		if streamer, canStream := provider.(model.BoundedStreamCompleter); j.Kind == "draft" && canStream {
			// Only a real non-blank delta moves the phase to receiving; the callback takes the
			// lock once, on the first such delta, and never writes progress to disk.
			receiving := func(delta string) error {
				if strings.TrimSpace(delta) == "" {
					return nil
				}
				g.mu.Lock()
				defer g.mu.Unlock()
				if phase, ok := g.phases[j.ID]; ok && !phase.receiving && !phase.validating {
					phase.receiving = true
					g.phases[j.ID] = phase
					g.notifyLocked()
				}
				return nil
			}
			output, err = streamer.CompleteStreamBounded(ctx, prompt, genModelOutputLimit, receiving)
			streamed = true
		} else {
			output, err = provider.Complete(ctx, prompt)
		}
	}
	if j.Kind == "draft" && err == nil {
		// The complete reply is in hand; the same bytes still have to pass the strict parser.
		g.mu.Lock()
		if g.jobStatus(j.ID) == "running" {
			if phase, ok := g.phases[j.ID]; ok {
				phase.validating = true
				g.phases[j.ID] = phase
				g.notifyLocked()
			}
		}
		g.mu.Unlock()
	}
	timeoutHit := errors.Is(ctx.Err(), context.DeadlineExceeded) || errors.Is(err, context.DeadlineExceeded)
	j.Status = "failed"
	switch {
	case timeoutHit:
		j.Error = "model_timeout"
	case err != nil:
		j.Error = modelFailureReason(err)
	case j.Kind == "draft":
		if result, reason := parseDraftOutput(output); reason == "" {
			j.Status, j.Bundle = "ready", &result
		} else {
			j.Error = "invalid_generated_output_" + reason
			logDraftOutputRejected(reason)
		}
	default:
		fields := map[string]json.RawMessage(nil)
		if len(output) <= genModelOutputLimit && validRoleJSON([]byte(output)) {
			fields = exactTodoObject([]byte(output), "document")
		}
		if doc := canonicalGeneratedDocument(fields["document"]); doc != nil {
			j.Status, j.Proposal = "ready", doc
		} else {
			j.Error = "invalid_generated_output"
		}
	}

	if streamed && err != nil {
		logDraftModelStreamPhase(j.Error, err)
	}

	g.mu.Lock()
	defer g.mu.Unlock()
	g.activeID, g.cancel = "", nil
	if g.broken || g.jobStatus(j.ID) != "running" {
		delete(g.phases, j.ID)
		g.notifyLocked()
		return true
	}
	if parent.Err() != nil {
		j.Status, j.Error, j.Bundle, j.Proposal = "interrupted", "interrupted", nil, nil
	}
	if g.setJob(j) == "generated_storage_limit" {
		j.Status, j.Error, j.Bundle, j.Proposal = "failed", "generated_storage_limit", nil, nil
		if g.setJob(j) != "" {
			g.fail()
		}
	}
	delete(g.phases, j.ID)
	g.notifyLocked()
	return true
}

// notifyLocked wakes every progress stream. It must be called with g.mu held (or before serving).
func (g *Generated) notifyLocked() {
	if g.watch != nil {
		close(g.watch)
	}
	g.watch = make(chan struct{})
}

// phaseOf reports the phase a draft progress stream shows for one stored job.
func (g *Generated) phaseOf(j genJob) string {
	switch j.Status {
	case "queued":
		return "queued"
	case "running":
		phase := g.phases[j.ID]
		if phase.validating {
			return "validating"
		}
		if phase.receiving {
			return "receiving"
		}
		return "waiting"
	default:
		return j.Status
	}
}

func genProgressTerminal(phase string) bool {
	switch phase {
	case "ready", "failed", "cancelled", "interrupted":
		return true
	}
	return false
}

// writeProgressPhase sends one frozen-shape event with a deadline for this write only. The
// deadline is cleared afterwards, so a long wait for the next phase is not a write that can be
// aborted; a write that does exceed its deadline is reported as a closed stream.
func writeProgressPhase(w http.ResponseWriter, rc *http.ResponseController, phase string, timeout time.Duration) bool {
	payload, err := json.Marshal(struct {
		Phase string `json:"phase"`
	}{phase})
	if err != nil {
		return false
	}
	_ = rc.SetWriteDeadline(time.Now().Add(timeout))
	defer func() { _ = rc.SetWriteDeadline(time.Time{}) }()
	if _, err := fmt.Fprintf(w, "data: %s\n\n", payload); err != nil {
		return false
	}
	return rc.Flush() == nil
}

// progress streams the phase of one draft job. It reports the current phase first, then only
// changes, and closes after a terminal phase. Every refusal happens before the stream opens.
func (g *Generated) progress(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	g.mu.Lock()
	if g.broken {
		g.mu.Unlock()
		genUnavailable(w)
		return
	}
	var kind string
	if e := g.db.QueryRow("SELECT kind FROM gen_jobs WHERE id=?", id).Scan(&kind); !g.found(e) {
		g.missing(w)
		g.mu.Unlock()
		return
	}
	if kind != "draft" {
		g.mu.Unlock()
		apiError(w, 409, "progress_unavailable")
		return
	}
	held := false
	select {
	case progressGate <- struct{}{}:
		held = true
	default:
	}
	g.mu.Unlock()
	if !held {
		apiError(w, 503, "progress_unavailable")
		return
	}
	defer func() { <-progressGate }()

	ctx, cancel := context.WithTimeout(r.Context(), g.progressLifetime)
	defer cancel()
	rc := http.NewResponseController(w)
	header := w.Header()
	header.Set("Content-Type", "text/event-stream; charset=utf-8")
	header.Set("Cache-Control", "no-store")
	header.Set("X-Accel-Buffering", "no")
	// Each real write carries a short deadline. The idle wait between phases must not keep one
	// armed: HTTP/2 can reset a stream whose write deadline expired while nothing was written.
	// The stream itself is bounded by its own lifetime and the request context.
	_ = rc.SetWriteDeadline(time.Now().Add(g.progressWrite))
	w.WriteHeader(http.StatusOK)
	flushErr := rc.Flush()
	_ = rc.SetWriteDeadline(time.Time{})
	if flushErr != nil {
		return
	}

	sent := ""
	for {
		g.mu.Lock()
		if g.broken {
			g.mu.Unlock()
			return
		}
		status := g.jobStatus(id)
		if status == "" {
			g.mu.Unlock()
			return
		}
		phase := g.phaseOf(genJob{ID: id, Kind: "draft", Status: status})
		changed := g.watch
		g.mu.Unlock()
		if phase != sent {
			if !writeProgressPhase(w, rc, phase, g.progressWrite) {
				return
			}
			sent = phase
		}
		if genProgressTerminal(phase) {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-changed:
		}
	}
}

// logDraftModelStreamPhase writes one sanitized line for a failed streamed draft. It reports
// only the stored failure class, whether the Go adapter saw response headers and the first
// validated reply text, and milliseconds. Prompts, ids, addresses, model names, header values,
// reply text, tokens and provider error text are never included.
func logDraftModelStreamPhase(reason string, err error) {
	phases, ok := model.StreamPhasesOf(err)
	if !ok {
		return
	}
	log.Printf("generated draft model stream failed reason=%s headers=%s first_text=%s frames=%t aux=%t total_ms=%d",
		reason, phaseState(phases.HeadersSeen, phases.HeadersMS), phaseState(phases.TextSeen, phases.TextMS),
		phases.FramesSeen, phases.AuxSeen, phases.TotalMS)
}

// logDraftOutputRejected writes one sanitized line for a finished draft reply that was
// refused. It carries a fixed category only: no reply text, file path, key name or prompt.
func logDraftOutputRejected(reason string) {
	log.Printf("generated draft output rejected reason=%s", reason)
}

// phaseState renders a stage as absent or as the adapter-visible elapsed time.
func phaseState(seen bool, ms int64) string {
	if !seen {
		return "none"
	}
	return "seen@" + strconv.FormatInt(ms, 10)
}

// modelFailureReason maps a sanitized adapter failure class to the stored job reason.
// model_timeout and model_failed keep their meaning; the added reasons only separate an
// upstream HTTP status from a dropped connection, a truncated reply and an unusable body.
// No prompt, reply, endpoint or provider text is included.
func modelFailureReason(err error) string {
	class, status := model.FailureOf(err)
	switch class {
	case model.FailureTimeout:
		return "model_timeout"
	case model.FailureConnection:
		return "model_connection_failed"
	case model.FailureStatus:
		if status >= 100 && status <= 599 {
			return "model_http_" + strconv.Itoa(status)
		}
	case model.FailureTruncated:
		return "model_output_truncated"
	case model.FailureIncomplete:
		return "model_incomplete_output"
	case model.FailureInvalidResponse:
		return "model_invalid_response"
	}
	return "model_failed"
}

// CheckBotDeletable refuses a role that still owns a draft or proposal, so no generated
// record is ever left pointing at a removed role, and reports a faulted store instead of
// deleting against data that cannot be rewritten.
func (g *Generated) CheckBotDeletable(botID string) (int, string) {
	if g == nil {
		return 0, ""
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		return 503, "storage_unavailable"
	}
	var owned bool
	if e := g.db.QueryRow("SELECT EXISTS(SELECT 1 FROM gen_jobs WHERE bot=?)", botID).Scan(&owned); e != nil {
		g.fail()
		return 503, "storage_unavailable"
	}
	if owned {
		return 409, "bot_in_use"
	}
	return 0, ""
}

// PurgeBot removes nothing: a role that owns generated records is refused above, so this
// store never holds child data of a deletable role.
func (g *Generated) PurgeBot(string) (func() error, int, string) { return nil, 0, "" }

func (g *Generated) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	const prefix = "/api/generated-apps/"
	if tail, ok := strings.CutPrefix(r.URL.Path, prefix); ok {
		p := strings.Split(tail, "/")
		if len(p) == 2 && p[1] == "data" {
			g.dataRoute(w, r, p[0])
			return
		}
	}
	g.dev.ServeHTTP(w, r)
}

func genBad(w http.ResponseWriter)         { apiError(w, 400, "invalid_generated_request") }
func genUnavailable(w http.ResponseWriter) { apiError(w, 503, "storage_unavailable") }
func (g *Generated) missing(w http.ResponseWriter) {
	if g.broken {
		genUnavailable(w)
	} else {
		genMissing(w)
	}
}
func genMissing(w http.ResponseWriter) { apiError(w, 404, "generated_not_found") }
func genSaveError(w http.ResponseWriter, code string) {
	if code == "generated_storage_limit" {
		apiError(w, 409, code)
	} else {
		genUnavailable(w)
	}
}

func genPathOK(r *http.Request) bool {
	if r.Method == "GET" && r.URL.EscapedPath() == "/api/app-drafts" && strings.HasPrefix(r.URL.RawQuery, "before=") {
		return taskIDPattern.MatchString(strings.TrimPrefix(r.URL.RawQuery, "before="))
	}
	return canonicalAppRequest(r) && !strings.Contains(r.URL.Path, "//") &&
		!slices.Contains(strings.Split(r.URL.Path, "/"), ".") && !slices.Contains(strings.Split(r.URL.Path, "/"), "..")
}
