package httpapi

import (
	"database/sql"
	"encoding/json"
	"net/http"
)

type genData struct {
	Revision    int64           `json:"revision"`
	Document    json.RawMessage `json:"document"`
	MutationID  string          `json:"mutationId,omitempty"`
	Fingerprint string          `json:"fingerprint,omitempty"`
}

type genUpdate struct {
	MutationID   string          `json:"mutationId"`
	BaseRevision int64           `json:"baseRevision"`
	Document     json.RawMessage `json:"document"`
}

func (d genData) valid() bool {
	if !validGeneratedDocument(d.Document) || d.Revision < 0 || d.Revision > todoMaxRevision {
		return false
	}
	if d.Revision == 0 {
		return string(d.Document) == "{}" && d.MutationID == "" && d.Fingerprint == ""
	}
	return taskIDPattern.MatchString(d.MutationID) && validCreationHash(d.Fingerprint)
}

func (d genData) respond(w http.ResponseWriter) {
	writeJSON(w, 200, struct {
		Revision int64           `json:"revision"`
		Document json.RawMessage `json:"document"`
	}{d.Revision, d.Document})
}

func canonicalGeneratedDocument(raw json.RawMessage) json.RawMessage {
	if !validGeneratedDocument(raw) {
		return nil
	}
	doc, err := json.Marshal(raw)
	if err != nil || len(doc) > genFileLimit {
		return nil
	}
	return doc
}

func (g *Generated) dataRoute(w http.ResponseWriter, r *http.Request, app string) {
	scope, ok := g.tokens.verifyToken(bearerAppToken(r.Header.Get("Authorization")))
	if !ok {
		apiError(w, 401, "invalid_app_token")
		return
	}
	if !genPathOK(r) {
		genMissing(w)
		return
	}
	if scope != app {
		apiError(w, 403, "app_scope_mismatch")
		return
	}

	var in genUpdate
	fingerprint := ""
	switch r.Method {
	case "GET":
	case "PUT":
		raw, ok := genBody(w, r)
		if !ok {
			return
		}
		if exactTodoObject(raw, "mutationId", "baseRevision", "document") == nil || json.Unmarshal(raw, &in) != nil ||
			!taskIDPattern.MatchString(in.MutationID) || in.BaseRevision < 0 || in.BaseRevision >= todoMaxRevision {
			genBad(w)
			return
		}
		in.Document = canonicalGeneratedDocument(in.Document)
		if in.Document == nil {
			genBad(w)
			return
		}
		fingerprint = shaHex(raw)
	default:
		genMissing(w)
		return
	}

	g.mu.Lock()
	defer g.mu.Unlock()
	if g.broken {
		genUnavailable(w)
		return
	}
	var d genData
	var raw []byte
	if e := g.db.QueryRow("SELECT doc FROM gen_apps WHERE id=?", app).Scan(&raw); !g.found(e) {
		g.missing(w)
		return
	}
	if json.Unmarshal(raw, &d) != nil || !d.valid() {
		g.fail()
		genUnavailable(w)
		return
	}
	if r.Method == "GET" {
		d.respond(w)
		return
	}
	if d.MutationID == in.MutationID {
		if d.Fingerprint == fingerprint {
			d.respond(w)
		} else {
			apiError(w, 409, "mutation_conflict")
		}
		return
	}
	if d.Revision != in.BaseRevision {
		apiError(w, 409, "revision_conflict")
		return
	}
	d = genData{d.Revision + 1, in.Document, in.MutationID, fingerprint}
	if code := g.write(func(tx *sql.Tx) error {
		b, e := json.Marshal(d)
		if e != nil {
			return e
		}
		_, e = tx.Exec("UPDATE gen_apps SET doc=? WHERE id=?", string(b), app)
		return e
	}); code != "" {
		genSaveError(w, code)
		return
	}
	d.respond(w)
}
