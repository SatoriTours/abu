package httpapi

import (
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"net/url"
	"path"
	"slices"
	"strconv"
	"strings"
)

const (
	documentTemporary   = "temporary"
	documentLibrary     = "library"
	maxLiveDocuments    = 32
	maxSessionDocuments = 8
	maxDocumentReceipts = 4096
)

type documentInfo struct {
	ID           string `json:"id"`
	Name         string `json:"name"`
	Format       string `json:"format"`
	Scope        string `json:"scope"`
	CreatedAt    string `json:"createdAt"`
	SegmentCount int    `json:"segmentCount"`
	TextBytes    int    `json:"textBytes"`
	FolderID     string `json:"folderId,omitempty"`
}
type savedDocument struct {
	documentInfo
	BotID       string         `json:"botId"`
	SessionID   string         `json:"sessionId,omitempty"`
	Fingerprint string         `json:"fingerprint"`
	Parts       []documentPart `json:"parts,omitempty"`
}
type documentScope struct{ bot, session string }

func (s documentScope) name() string {
	if s.bot == "" {
		return documentLibrary
	}
	return documentTemporary
}

type documentReceipt struct {
	BotID      string `json:"botId"`
	ID         string `json:"id"`
	DocumentID string `json:"documentId"`
}

var documentWorkSlots = make(chan struct{}, 4)

func startDocumentWork(w http.ResponseWriter) bool {
	select {
	case documentWorkSlots <- struct{}{}:
		return true
	default:
		apiError(w, 429, "document_busy")
		return false
	}
}

func (s *chatStore) registerDocuments(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/chat/documents/folders", s.documentFolders)
	mux.HandleFunc("POST /api/chat/documents/folders", s.documentFolders)
	mux.HandleFunc("PUT /api/chat/documents/folders/{id}", s.documentFolders)
	mux.HandleFunc("DELETE /api/chat/documents/folders/{id}", s.documentFolders)
	mux.HandleFunc("PUT /api/chat/documents/folder-moves/{id}", s.moveDocument)
	mux.HandleFunc("GET /api/chat/documents", s.listDocuments)
	mux.HandleFunc("POST /api/chat/documents", s.importDocument)
	mux.HandleFunc("GET /api/chat/documents/search", s.searchDocuments)
	mux.HandleFunc("GET /api/chat/documents/{id}", s.readDocument)
	mux.HandleFunc("DELETE /api/chat/documents/{id}", s.deleteDocument)
	mux.HandleFunc("POST /api/chat/documents/{id}/library", s.copyDocumentToLibrary)
	mux.HandleFunc("POST /api/chat/documents/preview", s.previewDocument)
	mux.HandleFunc("POST /api/chat/documents/{id}/preview", s.previewDocument)
}

func documentQuery(w http.ResponseWriter, r *http.Request, extra ...string) (documentScope, url.Values, bool) {
	var scope documentScope
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil || len(r.URL.RawQuery) > 4096 {
		apiError(w, 400, "invalid_document_query")
		return scope, nil, false
	}
	for k, v := range q {
		if len(v) != 1 || v[0] == "" || (!slices.Contains(extra, k) && k != "scope" && k != "botId" && k != "sessionId") {
			apiError(w, 400, "invalid_document_query")
			return scope, nil, false
		}
	}
	switch q.Get("scope") {
	case documentLibrary:
		if !q.Has("botId") && !q.Has("sessionId") {
			return scope, q, true
		}
	case documentTemporary, "":
		scope = documentScope{defaultBotID, defaultSessionID}
		if q.Has("botId") {
			scope.bot = q.Get("botId")
		}
		if q.Has("sessionId") {
			scope.session = q.Get("sessionId")
		}
		if taskIDPattern.MatchString(scope.bot) && taskIDPattern.MatchString(scope.session) {
			return scope, q, true
		}
	}
	apiError(w, 400, "invalid_document_scope")
	return scope, nil, false
}

func (s *chatStore) withDocumentScope(w http.ResponseWriter, scope documentScope, fn func()) {
	if scope.bot != "" {
		s.scoped(w, scope.bot, scope.session, func(Bot) { fn() })
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	fn()
}

func documentIDValid(id string) bool {
	return len(id) >= 30 && strings.HasPrefix(id, "doc-") && taskIDPattern.MatchString(id)
}

func documentNotFound(w http.ResponseWriter, err error) {
	if errors.Is(err, sql.ErrNoRows) {
		apiError(w, 404, "document_not_found")
	} else {
		apiError(w, 503, "storage_unavailable")
	}
}

const documentMetadataSQL = "SELECT json_remove(data,'$.parts') FROM records WHERE kind='document'"

func (s *chatStore) document(scope documentScope, id string, withParts bool) (savedDocument, error) {
	if withParts {
		return readOne[savedDocument](s, "kind='document' AND bot=? AND session=? AND id=?", scope.bot, scope.session, id)
	}
	rows, err := queryRows[savedDocument](s, documentMetadataSQL+" AND bot=? AND session=? AND id=?", scope.bot, scope.session, id)
	if err != nil {
		return savedDocument{}, err
	}
	if len(rows) == 0 {
		return savedDocument{}, sql.ErrNoRows
	}
	return rows[0], nil
}

func (s *chatStore) listDocuments(w http.ResponseWriter, r *http.Request) {
	scope, q, ok := documentQuery(w, r, "folder")
	if !ok {
		return
	}
	var out []documentInfo
	s.withDocumentScope(w, scope, func() {
		rows, err := queryRows[savedDocument](s, documentMetadataSQL+" AND bot=? AND session=? ORDER BY seq DESC", scope.bot, scope.session)
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		out = make([]documentInfo, 0, len(rows))
		for _, row := range rows {
			if folder := q.Get("folder"); folder != "" && row.FolderID != folder {
				continue
			}
			out = append(out, row.documentInfo)
		}
	})
	if out != nil {
		writeJSON(w, 200, map[string]any{"documents": out})
	}
}

func (s *chatStore) documentEpoch(scope documentScope, create bool) (string, error) {
	var epoch string
	err := s.QueryRow("SELECT id FROM records WHERE kind='document_epoch' AND bot=? AND session=?", scope.bot, scope.session).Scan(&epoch)
	if errors.Is(err, sql.ErrNoRows) && create {
		epoch = newSyncVersion()
		err = putRow(s, "document_epoch", map[string]string{"id": epoch, "botId": scope.bot, "sessionId": scope.session})
	}
	return epoch, err
}

func (s *chatStore) documentUploadReceipt(w http.ResponseWriter, key string, scope documentScope, fingerprint string) bool {
	receipt, err := readOne[documentReceipt](s, "kind='document_receipt' AND bot='' AND session='' AND id=?", key)
	if errors.Is(err, sql.ErrNoRows) {
		return false
	}
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return true
	}
	doc, err := s.document(scope, receipt.DocumentID, false)
	switch {
	case errors.Is(err, sql.ErrNoRows), err == nil && doc.Fingerprint != fingerprint:
		apiError(w, 409, "document_upload_conflict")
	case err != nil:
		apiError(w, 503, "storage_unavailable")
	default:
		writeJSON(w, 200, doc.documentInfo)
	}
	return true
}

func documentFingerprint(parts ...string) string {
	h := sha256.New()
	for _, p := range parts {
		// Metadata fields are size-prefixed since file data may contain any byte.
		io.WriteString(h, strconv.Itoa(len(p)))
		io.WriteString(h, ":")
		io.WriteString(h, p)
	}
	return hex.EncodeToString(h.Sum(nil))
}

// persistDocument and receipt lookup are serialized by the space mutex; the
// receipt survives all scope purges without retaining a name, hash or body.
func (s *chatStore) persistDocument(w http.ResponseWriter, key string, scope documentScope, doc savedDocument) {
	if s.documentUploadReceipt(w, key, scope, doc.Fingerprint) {
		return
	}
	var live, scoped, receipts int
	if err := s.QueryRow(`SELECT count(*), count(*) FILTER (WHERE bot=? AND session=?)
		FROM records WHERE kind='document'`, scope.bot, scope.session).Scan(&live, &scoped); err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if err := s.QueryRow("SELECT count(*) FROM records WHERE kind='document_receipt'").Scan(&receipts); err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	if live >= maxLiveDocuments || scope.bot != "" && scoped >= maxSessionDocuments || receipts >= maxDocumentReceipts {
		apiError(w, 409, "document_quota")
		return
	}
	doc.ID, doc.BotID, doc.SessionID = "doc-"+newSyncVersion(), scope.bot, scope.session
	doc.Scope, doc.CreatedAt = scope.name(), nowStamp()
	err := transaction(s.DB, func(tx *sql.Tx) error {
		// Strict insert: even a random ID collision must not overwrite a document.
		var exists bool
		if err := tx.QueryRow(`SELECT EXISTS(
			SELECT 1 FROM records WHERE kind='document_receipt' AND json_extract(data,'$.documentId')=?)`, doc.ID).Scan(&exists); err != nil {
			return err
		}
		if exists {
			return errors.New("duplicate document identity")
		}
		if err := putRow(tx, "document", doc); err != nil {
			return err
		}
		return putRow(tx, "document_receipt", documentReceipt{ID: key, DocumentID: doc.ID})
	})
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	writeJSON(w, 201, doc.documentInfo)
}

func (s *chatStore) importDocument(w http.ResponseWriter, r *http.Request) {
	scope, q, ok := documentQuery(w, r, "uploadId", "name", "folder", "ocr")
	if !ok {
		return
	}
	name, key := q.Get("name"), q.Get("uploadId")
	if !taskIDPattern.MatchString(key) {
		apiError(w, 400, "invalid_document_upload_id")
		return
	}
	if !documentNameValid(name) {
		apiError(w, 400, "invalid_document_name")
		return
	}
	format := strings.ToLower(strings.TrimPrefix(path.Ext(name), "."))
	folder, ocr := q.Get("folder"), q.Get("ocr")
	if folder != "" && (scope.bot != "" || !taskIDPattern.MatchString(folder)) ||
		ocr != "" && (format != "pdf" || ocr != "eng" && ocr != "chi_sim" && ocr != "eng+chi_sim") {
		apiError(w, 400, "invalid_document_request")
		return
	}
	switch format {
	case "markdown":
		format = "md"
	case "txt", "md", "csv", "docx", "pdf":
	default:
		apiError(w, 415, "unsupported_document_format")
		return
	}
	if !startDocumentWork(w) {
		return
	}
	defer func() { <-documentWorkSlots }()
	var epoch string
	if scope.bot != "" {
		s.withDocumentScope(w, scope, func() {
			var err error
			epoch, err = s.documentEpoch(scope, true)
			if err != nil {
				epoch = ""
				apiError(w, 503, "storage_unavailable")
			}
		})
		if epoch == "" {
			return
		}
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxDocumentUpload))
	if err != nil {
		var size *http.MaxBytesError
		if errors.As(err, &size) {
			apiError(w, 413, string(documentLimit))
		} else {
			apiError(w, 400, string(invalidDocument))
		}
		return
	}
	fingerprint := documentFingerprint("upload", name, string(raw))
	if folder != "" || ocr != "" {
		fingerprint = documentFingerprint("library-intake", fingerprint, folder, ocr)
	}
	// Completed retries need not parse a file again (including across restarts).
	proceed := false
	s.withDocumentScope(w, scope, func() {
		proceed = !s.documentUploadReceipt(w, key, scope, fingerprint)
	})
	if !proceed {
		return
	}
	parts, err := parseDocumentOCR(r.Context(), format, raw, ocr)
	if err != nil {
		var reason documentError
		if !errors.As(err, &reason) {
			reason = invalidDocument
		}
		status := 422
		switch reason {
		case documentLimit:
			status = 413
		case documentBusy:
			status = 429
		}
		apiError(w, status, string(reason))
		return
	}
	s.withDocumentScope(w, scope, func() {
		if r.Context().Err() != nil || !s.checkDocumentFolder(w, folder) {
			return
		}
		if scope.bot != "" {
			live, err := s.documentEpoch(scope, false)
			if errors.Is(err, sql.ErrNoRows) || err == nil && live != epoch {
				apiError(w, 409, "document_scope_changed")
				return
			}
			if err != nil {
				apiError(w, 503, "storage_unavailable")
				return
			}
		}
		s.persistDocument(w, key, scope, savedDocument{documentInfo: documentInfo{
			Name: name, Format: format, SegmentCount: len(parts.parts), TextBytes: parts.bytes, FolderID: folder,
		}, Fingerprint: fingerprint, Parts: parts.parts})
	})
}

func (s *chatStore) copyDocumentToLibrary(w http.ResponseWriter, r *http.Request) {
	scope, q, ok := documentQuery(w, r, "uploadId")
	if !ok {
		return
	}
	id, key := r.PathValue("id"), q.Get("uploadId")
	if scope.bot == "" || !taskIDPattern.MatchString(key) || !documentIDValid(id) {
		apiError(w, 400, "invalid_document_copy")
		return
	}
	fingerprint := documentFingerprint("copy", scope.bot, scope.session, id)
	target := documentScope{}
	s.withDocumentScope(w, scope, func() {
		if s.documentUploadReceipt(w, key, target, fingerprint) {
			return
		}
		doc, err := s.document(scope, id, true)
		if err != nil {
			documentNotFound(w, err)
			return
		}
		doc.Fingerprint = fingerprint
		s.persistDocument(w, key, target, doc)
	})
}

func (s *chatStore) readDocument(w http.ResponseWriter, r *http.Request) {
	scope, q, ok := documentQuery(w, r, "offset", "limit")
	if !ok {
		return
	}
	id := r.PathValue("id")
	offset, limit := 0, 20
	var err error
	if q.Has("offset") {
		offset, err = strconv.Atoi(q.Get("offset"))
	}
	if err == nil && q.Has("limit") {
		limit, err = strconv.Atoi(q.Get("limit"))
	}
	if err != nil || offset < 0 || offset > maxDocumentParts || limit < 1 || limit > 50 || !documentIDValid(id) {
		apiError(w, 400, "invalid_document_page")
		return
	}
	var doc savedDocument
	s.withDocumentScope(w, scope, func() {
		doc, err = s.document(scope, id, true)
		if err != nil {
			documentNotFound(w, err)
		}
	})
	if doc.ID == "" {
		return
	}
	start := min(offset, len(doc.Parts))
	end := min(start+limit, len(doc.Parts))
	var next *int
	if end < len(doc.Parts) {
		next = &end
	}
	writeJSON(w, 200, struct {
		documentInfo
		Segments   []documentPart `json:"segments"`
		NextOffset *int           `json:"nextOffset,omitempty"`
	}{doc.documentInfo, doc.Parts[start:end], next})
}

func (s *chatStore) deleteDocument(w http.ResponseWriter, r *http.Request) {
	scope, _, ok := documentQuery(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	if !documentIDValid(id) {
		apiError(w, 400, "invalid_document_id")
		return
	}
	s.withDocumentScope(w, scope, func() {
		if _, err := s.document(scope, id, false); err != nil {
			documentNotFound(w, err)
			return
		}
		for _, a := range s.active {
			if slices.Contains(a.documentIDs, id) {
				apiError(w, 409, "document_in_use")
				return
			}
		}
		row, err := s.Exec("DELETE FROM records WHERE kind='document' AND bot=? AND session=? AND id=?", scope.bot, scope.session, id)
		var n int64
		if err == nil {
			n, err = row.RowsAffected()
		}
		if n == 0 && err == nil {
			err = sql.ErrNoRows
		}
		if err != nil {
			documentNotFound(w, err)
			return
		}
		writeJSON(w, 200, map[string]any{"id": id, "deleted": true})
	})
}
