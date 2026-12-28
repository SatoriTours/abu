package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/model"
)

func genBody(w http.ResponseWriter, r *http.Request) ([]byte, bool) {
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, genBodyLimit))
	if err == nil && validRoleJSON(raw) {
		return raw, true
	}
	var excess *http.MaxBytesError
	if errors.As(err, &excess) {
		apiError(w, 413, "body_too_large")
	} else {
		genBad(w)
	}
	return nil, false
}

func genDecode[T any](w http.ResponseWriter, r *http.Request, dest *T, keys ...string) bool {
	raw, ok := genBody(w, r)
	if !ok {
		return false
	}
	if exactTodoObject(raw, keys...) == nil || json.Unmarshal(raw, dest) != nil {
		genBad(w)
		return false
	}
	return true
}

func validGenName(name string) bool {
	return strings.TrimSpace(name) != "" && utf8.ValidString(name) && utf8.RuneCountInString(name) <= 80
}

func (g *Generated) repairSource(w http.ResponseWriter, id string) (genJob, bool) {
	if !taskIDPattern.MatchString(id) {
		genBad(w)
		return genJob{}, false
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return genJob{}, false
	}
	source, ok := g.jobByID(id)
	if !ok {
		g.missing(w)
		return genJob{}, false
	}
	if source.Kind != "draft" || source.Status != "failed" || draftRepairHint(source.Error) == "" {
		apiError(w, 409, "draft_not_repairable")
		return genJob{}, false
	}
	return source, true
}

func (g *Generated) repairDetails(w http.ResponseWriter, r *http.Request) {
	if source, ok := g.repairSource(w, r.PathValue("id")); ok {
		writeJSON(w, 200, map[string]string{"code": source.Error, "hint": draftRepairHint(source.Error)})
	}
}

func (g *Generated) createJob(w http.ResponseWriter, r *http.Request) {
	var j genJob
	switch {
	case r.PathValue("id") != "":
		sourceID := r.PathValue("id")
		var in struct {
			ID string `json:"id"`
		}
		if !genDecode(w, r, &in, "id") {
			return
		}
		if !taskIDPattern.MatchString(in.ID) || sourceID == in.ID {
			genBad(w)
			return
		}
		// Terminal jobs are immutable. Release the store lock before acquiring the role lock.
		source, ok := g.repairSource(w, sourceID)
		if !ok {
			return
		}
		j = genJob{ID: in.ID, Kind: "draft", AppID: source.AppID, BotID: source.BotID,
			Name: source.Name, Request: source.Request, BaseVersion: source.BaseVersion,
			RepairOf: source.ID, RepairReason: source.Error}
	case r.PathValue("app") != "":
		j.Kind, j.AppID = "proposal", r.PathValue("app")
		if !genDecode(w, r, &j, "id", "botId", "request", "baseRevision") {
			return
		}
	default:
		j.Kind = "draft"
		if !genDecode(w, r, &j, "id", "botId", "appId", "name", "request", "baseVersion") {
			return
		}
	}
	if !taskIDPattern.MatchString(j.ID) || !generatedID.MatchString(j.AppID) || !validTaskText(j.Request) ||
		(j.Kind == "draft" && (!validGenName(j.Name) || j.BaseVersion < 0 || j.BaseVersion > genMaxVersions)) ||
		j.BaseRevision < 0 || j.BaseRevision > todoMaxRevision {
		genBad(w)
		return
	}
	// The role read lock is held across the persisted job, so a concurrent role deletion cannot
	// remove the role between the existence check and this write.
	if status, code := g.bots.withBotReadLock(j.BotID, func(bot Bot) {
		j.Instructions, j.Status = bot.Instructions, "queued"
		g.mu.Lock()
		defer g.mu.Unlock()
		if g.broken {
			genUnavailable(w)
			return
		}
		if old, ok := g.jobByID(j.ID); ok {
			if old.Kind != j.Kind || old.BotID != j.BotID || old.AppID != j.AppID || old.Request != j.Request ||
				old.Name != j.Name || old.BaseVersion != j.BaseVersion || old.BaseRevision != j.BaseRevision ||
				old.RepairOf != j.RepairOf {
				apiError(w, 409, "id_conflict")
				return
			}
			writeJSON(w, 200, old.view())
			return
		}
		if g.broken {
			genUnavailable(w)
			return
		}
		if g.worker == nil || g.worker.workerCtx.Err() != nil || model.Snapshot(g.worker.provider) == nil {
			apiError(w, 503, "generation_unavailable")
			return
		}
		var pending int
		if e := g.db.QueryRow("SELECT count(*) FROM gen_jobs WHERE status IN ('queued','running')").Scan(&pending); e != nil {
			g.fail()
			genUnavailable(w)
			return
		}
		if pending >= genMaxJobs {
			apiError(w, 409, "generated_job_limit")
			return
		}
		a, exists := g.appByID(j.AppID)
		if g.broken {
			genUnavailable(w)
			return
		}
		switch {
		case j.Kind == "proposal":
			if !exists {
				genMissing(w)
				return
			}
			record := a.Data
			if record.Revision != j.BaseRevision {
				apiError(w, 409, "revision_conflict")
				return
			}
			j.InputDocument = record.Document
		case j.BaseVersion == 0:
			if exists {
				apiError(w, 409, "version_conflict")
				return
			}
		case !exists || j.BaseVersion > len(a.Versions):
			genMissing(w)
			return
		}
		if code := g.setJob(j); code != "" {
			genSaveError(w, code)
			return
		}
		g.worker.notify()
		writeJSON(w, 201, j.view())
	}); code != "" {
		apiError(w, status, code)
	}
}

func (g *Generated) jobs(w http.ResponseWriter, r *http.Request) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	out, e := g.jobPage(strings.TrimPrefix(r.URL.RawQuery, "before="))
	if !g.found(e) {
		g.missing(w)
		return
	}
	writeJSON(w, 200, map[string]any{"jobs": out, "modelConfigured": g.worker != nil && model.Snapshot(g.worker.provider) != nil && g.worker.workerCtx.Err() == nil})
}

func (g *Generated) job(w http.ResponseWriter, r *http.Request) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	if j, ok := g.jobByID(r.PathValue("id")); ok {
		writeJSON(w, 200, j.view())
		return
	}
	g.missing(w)
}

func genEmpty(w http.ResponseWriter, r *http.Request) bool {
	body, ok := genBody(w, r)
	if ok && len(body) != 0 {
		genBad(w)
		return false
	}
	return ok
}

func (g *Generated) cancelJob(w http.ResponseWriter, r *http.Request) {
	if !genEmpty(w, r) {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	j, ok := g.jobByID(r.PathValue("id"))
	if !ok {
		g.missing(w)
		return
	}

	if j.Status == "running" || j.Status == "queued" {
		j.Status = "cancelled"
		if code := g.setJob(j); code != "" {
			genSaveError(w, code)
			return
		}
		if g.activeID == j.ID && g.cancel != nil {
			g.cancel()
		}
		g.notifyLocked()
	}
	writeJSON(w, 200, j.view())
}

type genPublicationInput struct {
	Hash             string `json:"hash"`
	ExpectedVersion  int    `json:"expectedVersion"`
	ExpectedRevision int64  `json:"expectedRevision"`
}
type genPublicationResult struct {
	AppID    string `json:"appId"`
	Version  int    `json:"version"`
	Revision int64  `json:"revision"`
}
type genPublication struct {
	genPublicationInput
	Result genPublicationResult `json:"result"`
}

func validGenExpectation(version int, revision int64) bool {
	return version >= 0 && version <= genMaxVersions && revision >= 0 && revision < todoMaxRevision
}

func (g *Generated) publish(w http.ResponseWriter, r *http.Request) {
	var in genPublicationInput
	if !genDecode(w, r, &in, "hash", "expectedVersion", "expectedRevision") {
		return
	}
	if !validCreationHash(in.Hash) || !validGenExpectation(in.ExpectedVersion, in.ExpectedRevision) {
		genBad(w)
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	j, ok := g.jobByID(r.PathValue("id"))
	if !ok {
		g.missing(w)
		return
	}

	if j.Status != "ready" || j.Bundle == nil {
		apiError(w, 409, "draft_not_ready")
		return
	}
	if j.Publication != nil {
		if in != j.Publication.genPublicationInput {
			apiError(w, 409, "publication_conflict")
			return
		}
		writeJSON(w, 200, j.Publication.Result)
		return
	}
	if in.Hash != j.Bundle.manifest(j.AppID, 0).Hash {
		apiError(w, 409, "draft_hash_conflict")
		return
	}
	a, exists := g.appByID(j.AppID)
	if g.broken {
		genUnavailable(w)
		return
	}
	if !exists {
		a = genApp{ID: j.AppID, Data: genData{Document: json.RawMessage("{}")}}
	}
	if a.Active != in.ExpectedVersion || a.Revision != in.ExpectedRevision ||
		j.BaseVersion != in.ExpectedVersion {
		apiError(w, 409, "version_conflict")
		return
	}
	if len(a.Versions) >= genMaxVersions {
		apiError(w, 409, "version_limit")
		return
	}
	var count int
	if e := g.db.QueryRow("SELECT count(*) FROM gen_apps").Scan(&count); e != nil {
		g.fail()
		genUnavailable(w)
		return
	}
	if !exists && count >= genMaxApps {
		apiError(w, 409, "generated_app_limit")
		return
	}
	a.Versions = append(slices.Clone(a.Versions), j.ID)
	a.Active = len(a.Versions)
	a.Revision++
	receipt := genPublicationResult{a.ID, a.Active, a.Revision}
	j.Publication = &genPublication{in, receipt}
	if code := g.write(func(tx *sql.Tx) error {
		if e := storeJob(tx, j); e != nil {
			return e
		}
		if exists {
			return updateMeta(tx, a)
		}
		return insertGenApp(tx, a)
	}); code != "" {
		genSaveError(w, code)
		return
	}
	writeJSON(w, 200, receipt)
}

type genActivationInput struct {
	ID               string `json:"id"`
	Version          int    `json:"version"`
	ExpectedRevision int64  `json:"expectedRevision"`
}
type genActivation struct {
	genActivationInput
	Result genPublicationResult `json:"result"`
}

func (g *Generated) activate(w http.ResponseWriter, r *http.Request) {
	var in genActivationInput
	if !genDecode(w, r, &in, "id", "version", "expectedRevision") {
		return
	}
	if !taskIDPattern.MatchString(in.ID) || in.Version < 1 || !validGenExpectation(in.Version, in.ExpectedRevision) {
		genBad(w)
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	a, ok := g.appByID(r.PathValue("app"))
	if !ok {
		g.missing(w)
		return
	}

	if a.Activation != nil && a.Activation.ID == in.ID {
		if a.Activation.genActivationInput != in {
			apiError(w, 409, "id_conflict")
			return
		}
		writeJSON(w, 200, a.Activation.Result)
		return
	}
	if in.ExpectedRevision != a.Revision {
		apiError(w, 409, "version_conflict")
		return
	}
	if _, ok := g.version(a, in.Version); !ok {
		g.missing(w)
		return
	}
	a.Active, a.Revision = in.Version, a.Revision+1
	result := genPublicationResult{a.ID, a.Active, a.Revision}
	a.Activation = &genActivation{in, result}
	if code := g.write(func(tx *sql.Tx) error { return updateMeta(tx, a) }); code != "" {
		genSaveError(w, code)
		return
	}
	writeJSON(w, 200, result)
}

func (g *Generated) catalog(w http.ResponseWriter, _ *http.Request) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	out, e := readCatalog(g.db)
	if e != nil {
		g.fail()
		genUnavailable(w)
		return
	}
	writeJSON(w, 200, map[string]any{"apps": out})
}

func (g *Generated) draftAsset(w http.ResponseWriter, r *http.Request) {
	g.mu.Lock()
	if g.broken {
		g.mu.Unlock()
		genUnavailable(w)
		return
	}
	j, ok := g.jobByID(r.PathValue("id"))
	if !ok {
		g.missing(w)
		g.mu.Unlock()
		return
	}
	bundle := j.Bundle
	g.mu.Unlock()
	generatedResource(w, bundle, r.PathValue("asset"))
}

func (g *Generated) versionResource(w http.ResponseWriter, r *http.Request) {
	version, err := strconv.Atoi(r.PathValue("version"))
	if err != nil || strconv.Itoa(version) != r.PathValue("version") {
		genMissing(w)
		return
	}
	id := r.PathValue("app")
	g.mu.Lock()
	if g.broken {
		g.mu.Unlock()
		genUnavailable(w)
		return
	}
	a, ok := g.appByID(id)
	if !ok {
		g.missing(w)
		g.mu.Unlock()
		return
	}
	j, ok := g.version(a, version)
	if !ok {
		g.missing(w)
		g.mu.Unlock()
		return
	}
	bundle := j.Bundle
	g.mu.Unlock()
	if asset := r.PathValue("asset"); asset != "" {
		generatedResource(w, bundle, asset)
		return
	}
	if bundle == nil {
		genMissing(w)
		return
	}
	writeJSON(w, 200, bundle.manifest(id, version))
}

func generatedResource(w http.ResponseWriter, bundle *generatedBundle, path string) {
	i := slices.Index(generatedFiles[:], path)
	if bundle == nil || i < 0 {
		genMissing(w)
		return
	}
	w.Header().Set("Content-Type", appAssetMime(path))
	w.Header().Set("Content-Security-Policy", "default-src 'none'; sandbox")
	_, _ = io.WriteString(w, bundle[i])
}

func (g *Generated) session(w http.ResponseWriter, r *http.Request) {
	if !genEmpty(w, r) {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	id := r.PathValue("app")
	if _, ok := g.appByID(id); !ok {
		g.missing(w)
		return
	}
	expires := time.Now().UTC().Add(appSessionTTL).Truncate(time.Second)
	writeJSON(w, 200, map[string]any{"appToken": g.tokens.signToken(id, expires), "expiresAt": expires})
}
