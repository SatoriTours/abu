package httpapi

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
)

// The byte budget is the canonical legacy snapshot size, including its newline,
// array separators and 128 bytes reserved per unfinished job. Jobs maintain their
// contribution incrementally; summing the <=15 scalar app charges never reads bundles.
const generatedSchema = `
DROP TABLE records;
CREATE TABLE gen_jobs(
 seq INTEGER PRIMARY KEY AUTOINCREMENT,
 payload TEXT NOT NULL CHECK(json_valid(payload)),
 id TEXT GENERATED ALWAYS AS(json_extract(payload,'$.id')) STORED NOT NULL UNIQUE,
 bot TEXT GENERATED ALWAYS AS(json_extract(payload,'$.botId')) STORED NOT NULL,
 app TEXT GENERATED ALWAYS AS(json_extract(payload,'$.appId')) STORED NOT NULL,
 kind TEXT GENERATED ALWAYS AS(json_extract(payload,'$.kind')) STORED NOT NULL,
 status TEXT GENERATED ALWAYS AS(json_extract(payload,'$.status')) STORED NOT NULL,
 name TEXT GENERATED ALWAYS AS(coalesce(json_extract(payload,'$.name'),'')) STORED NOT NULL,
 charge INTEGER GENERATED ALWAYS AS (length(cast(payload AS BLOB))+1+CASE WHEN status IN ('queued','running') THEN 128 ELSE 0 END) STORED
);
CREATE INDEX gen_owner ON gen_jobs(bot);
CREATE INDEX gen_pending ON gen_jobs(status,seq);
CREATE INDEX gen_listing ON gen_jobs(seq,id,bot,app,kind,status,name);
CREATE TABLE gen_usage(singleton INTEGER PRIMARY KEY CHECK(singleton=1), bytes INTEGER NOT NULL CHECK(bytes>=0));
INSERT INTO gen_usage VALUES(1,0);
CREATE TRIGGER job_insert AFTER INSERT ON gen_jobs BEGIN UPDATE gen_usage SET bytes=bytes+new.charge WHERE singleton=1; END;
CREATE TRIGGER job_update AFTER UPDATE ON gen_jobs BEGIN UPDATE gen_usage SET bytes=bytes+new.charge-old.charge WHERE singleton=1; END;
CREATE TABLE gen_apps(
 id TEXT PRIMARY KEY NOT NULL,
 meta TEXT NOT NULL CHECK(json_valid(meta) AND id=json_extract(meta,'$.id')),
 doc TEXT NOT NULL CHECK(json_valid(doc)),
 charge INTEGER GENERATED ALWAYS AS(length(cast(meta AS BLOB))+length(cast(doc AS BLOB))+1-length('{"revision":0,"document":null}')) STORED
);
CREATE INDEX gen_app_charges ON gen_apps(charge);
`

// The meta row contains the fixed {"revision":0,"document":null} (30 bytes)
// placeholder for genData; the separately encoded actual data replaces it in the quota.
const genBudgetSQL = `SELECT length('{"apps":[],"jobs":[]}')+1
 + max(0,bytes-1)
 + max(0,(SELECT coalesce(sum(charge),0) FROM gen_apps INDEXED BY gen_app_charges)-1)
 FROM gen_usage WHERE singleton=1`

var errGenQuota = errors.New("generated storage byte quota exceeded")

func (g *Generated) openStore() error {
	db, e := openRows(g.path, "abu-generated-v1", func(tx *sql.Tx) error {
		if _, e := tx.Exec(generatedSchema); e != nil {
			return e
		}
		old, e := g.readLegacy()
		if e != nil {
			return e
		}
		for _, j := range old.Jobs {
			if e = storeJob(tx, j); e != nil {
				return e
			}
		}
		for _, a := range old.Apps {
			if e = insertGenApp(tx, a); e != nil {
				return e
			}
		}
		// Verify both counts, order and all typed payloads against the checked source.
		jobs, e := queryRows[genJob](tx, "SELECT payload FROM gen_jobs ORDER BY seq")
		if e != nil {
			return e
		}
		rs, e := tx.Query("SELECT meta,doc FROM gen_apps ORDER BY rowid")
		if e != nil {
			return e
		}
		defer rs.Close()
		apps := []genApp{}
		for rs.Next() {
			a, e := scanGenApp(rs)
			if e != nil {
				return e
			}
			apps = append(apps, a)
		}
		if e = rs.Err(); e != nil {
			return e
		}
		want, e := json.Marshal(old)
		if e != nil {
			return e
		}
		got, e := json.Marshal(genState{apps, jobs})
		if e != nil || !bytes.Equal(want, got) {
			return errors.New("generated migration mismatch")
		}
		var size int64
		if e = tx.QueryRow(genBudgetSQL).Scan(&size); e != nil {
			return e
		}
		expected := len(want) + 1
		for _, j := range old.Jobs {
			if j.Status == "running" || j.Status == "queued" {
				expected += 128
			}
		}
		if size != int64(expected) {
			return errors.New("generated quota migration mismatch")
		}
		return nil
	})
	if e != nil {
		return e
	}
	g.db = db
	// For an existing v1 database the new partial index is built once. Commit the
	// schema change only if both sides already agree; never reconstruct missing data.
	if e = transaction(db.DB, func(tx *sql.Tx) error {
		if _, err := tx.Exec(genPublicationIndex); err != nil {
			return err
		}
		_, err := readCatalog(tx)
		return err
	}); e != nil {
		return e
	}
	// Unknown roles must not silently inherit old jobs on ID reuse. Seek the next
	// distinct owner in an index, without reading every completed job at startup.
	last := ""
	for {
		var bot string
		e = db.QueryRow("SELECT bot FROM gen_jobs WHERE bot>? ORDER BY bot LIMIT 1", last).Scan(&bot)
		if errors.Is(e, sql.ErrNoRows) {
			break
		}
		if e != nil {
			return e
		}
		if _, ok := g.bots.lookup(bot); !ok {
			return errors.New("invalid generated job owner")
		}
		last = bot
	}
	_, e = db.Exec(`UPDATE gen_jobs SET payload=json_set(payload,'$.status','interrupted','$.error','interrupted') WHERE status='running'`)
	return e
}
func storeJob(w sqlWriter, j genJob) error {
	p, e := json.Marshal(j)
	if e != nil {
		return e
	}
	_, e = w.Exec("INSERT INTO gen_jobs(payload) VALUES(?) ON CONFLICT(id) DO UPDATE SET payload=excluded.payload", string(p))
	return e
}
func encodeMeta(a genApp) (string, error) {
	a.Data = genData{}
	p, e := json.Marshal(a)
	return string(p), e
}
func insertGenApp(w sqlWriter, a genApp) error {
	m, e := encodeMeta(a)
	if e != nil {
		return e
	}
	d, e := json.Marshal(a.Data)
	if e != nil {
		return e
	}
	_, e = w.Exec("INSERT INTO gen_apps(id,meta,doc) VALUES(?,?,?)", a.ID, m, string(d))
	return e
}
func updateMeta(w sqlWriter, a genApp) error {
	m, e := encodeMeta(a)
	if e != nil {
		return e
	}
	_, e = w.Exec("UPDATE gen_apps SET meta=? WHERE id=?", m, a.ID)
	return e
}
func (g *Generated) write(fn func(*sql.Tx) error) string {
	e := transaction(g.db.DB, func(tx *sql.Tx) error {
		if e := fn(tx); e != nil {
			return e
		}
		var size int64
		if e := tx.QueryRow(genBudgetSQL).Scan(&size); e != nil {
			return e
		}
		if size > genStoreLimit {
			return errGenQuota
		}
		return nil
	})
	if errors.Is(e, errGenQuota) {
		return "generated_storage_limit"
	}
	if e != nil {
		g.fail()
		return "storage_unavailable"
	}
	return ""
}
func (g *Generated) setJob(j genJob) string {
	return g.write(func(tx *sql.Tx) error { return storeJob(tx, j) })
}

type genScanner interface{ Scan(...any) error }

func scanGenApp(scan genScanner) (genApp, error) {
	var a genApp
	var m, d []byte
	e := scan.Scan(&m, &d)
	if e == nil {
		e = json.Unmarshal(m, &a)
	}
	if e == nil {
		e = json.Unmarshal(d, &a.Data)
	}
	if e == nil && !a.validRecord() {
		e = errors.New("invalid generated app")
	}
	return a, e
}
func (g *Generated) found(e error) bool {
	if e == nil {
		return true
	}
	if !errors.Is(e, sql.ErrNoRows) {
		g.fail()
	}
	return false
}
func (g *Generated) appByID(id string) (genApp, bool) {
	a, e := scanGenApp(g.db.QueryRow("SELECT meta,doc FROM gen_apps WHERE id=?", id))
	return a, g.found(e)
}
func (g *Generated) readJob(query string, args ...any) (genJob, bool) {
	var j genJob
	var b []byte
	e := g.db.QueryRow(query, args...).Scan(&b)
	if e == nil {
		e = json.Unmarshal(b, &j)
		if e == nil && !j.validRecord() {
			e = errors.New("invalid generated job")
		}
	}
	return j, g.found(e)
}
func (g *Generated) jobByID(id string) (genJob, bool) {
	return g.readJob("SELECT payload FROM gen_jobs WHERE id=?", id)
}
func (g *Generated) jobStatus(id string) string {
	var status string
	e := g.db.QueryRow("SELECT status FROM gen_jobs WHERE id=?", id).Scan(&status)
	g.found(e)
	return status
}
func (g *Generated) version(a genApp, v int) (*genJob, bool) {
	if v < 1 || v > len(a.Versions) {
		return nil, false
	}
	j, ok := g.jobByID(a.Versions[v-1])
	if !ok || j.Kind != "draft" || j.Status != "ready" || j.AppID != a.ID || j.Publication == nil || j.Publication.Result.Version != v || j.Publication.Result.AppID != a.ID || j.Publication.Result.Revision > a.Revision {
		g.fail()
		return nil, false
	}
	return &j, true
}

type genSummary struct {
	ID     string `json:"id"`
	BotID  string `json:"botId"`
	AppID  string `json:"appId"`
	Kind   string `json:"kind"`
	Status string `json:"status"`
	Name   string `json:"name,omitempty"`
}

func (g *Generated) jobPage(before string) ([]genSummary, error) {
	q := "SELECT id,bot,app,kind,status,name FROM gen_jobs INDEXED BY gen_listing"
	var args []any
	if before != "" {
		var seq int64
		if e := g.db.QueryRow("SELECT seq FROM gen_jobs WHERE id=?", before).Scan(&seq); e != nil {
			return nil, e
		}
		q += " WHERE seq<?"
		args = append(args, seq)
	}
	rs, e := g.db.Query(q+" ORDER BY seq DESC LIMIT ?", append(args, genMaxJobs)...)
	if e != nil {
		return nil, e
	}
	defer rs.Close()
	out := []genSummary{}
	for rs.Next() {
		var j genSummary
		if e := rs.Scan(&j.ID, &j.BotID, &j.AppID, &j.Kind, &j.Status, &j.Name); e != nil {
			return nil, e
		}
		out = append(out, j)
	}
	slices.Reverse(out)
	return out, rs.Err()
}

// Only close after the shared worker has settled its final status. A shutdown
// timeout leaves the connection available to that worker and a later close.
func (g *Generated) closeDB() error {
	if g == nil {
		return nil
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.db == nil {
		return nil
	}
	e := g.db.Close()
	g.broken = true
	g.notifyLocked()
	return e
}

// Only the bounded receipt and summary fields are indexed, not the bundle.
// Every terminal job without a publication is absent from this index.
const publicationFields = `id,app,kind,status,name,json_extract(payload,'$.publication')`
const publishedOnly = `json_type(payload,'$.publication') IS NOT NULL`
const genPublicationIndex = "CREATE INDEX IF NOT EXISTS gen_published ON gen_jobs(" + publicationFields + ") WHERE " + publishedOnly
const genPublicationRows = "SELECT " + publicationFields + " FROM gen_jobs INDEXED BY gen_published WHERE " + publishedOnly + " LIMIT ?"

type catalogApp struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	CurrentVersion int    `json:"currentVersion"`
	Revision       int64  `json:"revision"`
	Versions       []int  `json:"versions"`
}

func readCatalog(r sqlReader) ([]catalogApp, error) {
	invalid := errors.New("inconsistent generated publication references")
	apps, err := queryRows[genApp](r, "SELECT meta FROM gen_apps ORDER BY rowid LIMIT ?", genMaxApps+1)
	if err != nil {
		return nil, err
	}
	if len(apps) > genMaxApps {
		return nil, invalid
	}
	byID := make(map[string]int, len(apps))
	catalog := make([]catalogApp, len(apps))
	remaining := 0
	for i, a := range apps {
		if !a.validMetadata() {
			return nil, invalid
		}
		byID[a.ID] = i
		versions := make([]int, len(a.Versions))
		for v := range versions {
			versions[v] = v + 1
		}
		catalog[i] = catalogApp{ID: a.ID, CurrentVersion: a.Active, Revision: a.Revision, Versions: versions}
		remaining += len(versions)
	}
	rows, err := r.Query(genPublicationRows, genMaxApps*genMaxVersions+1)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id, app, kind, status, name string
		var raw []byte
		if err := rows.Scan(&id, &app, &kind, &status, &name, &raw); err != nil {
			return nil, err
		}
		var receipt genPublication
		i, ok := byID[app]
		if !ok || kind != "draft" || status != "ready" || json.Unmarshal(raw, &receipt) != nil {
			return nil, invalid
		}
		a := apps[i]
		v := receipt.Result.Version
		if receipt.Result.AppID != app || v < 1 || v > len(a.Versions) || a.Versions[v-1] != id || receipt.Result.Revision != receipt.ExpectedRevision+1 || receipt.Result.Revision > a.Revision {
			return nil, invalid
		}
		if v == a.Active {
			catalog[i].Name = name
		}
		// id is unique, so each matching receipt consumes a distinct version slot.
		remaining--
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if remaining != 0 {
		return nil, invalid
	}
	return catalog, nil
}
