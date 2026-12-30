package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
)

type documentFolder struct {
	BotID    string `json:"botId"`
	ID       string `json:"id"`
	Name     string `json:"name"`
	Revision int64  `json:"revision"`
}

func (s *chatStore) checkDocumentFolder(w http.ResponseWriter, id string) bool {
	if id == "" {
		return true
	}
	_, err := readOne[documentFolder](s, "kind='document_folder' AND id=?", id)
	if err != nil {
		documentNotFound(w, err)
	}
	return err == nil
}

func (s *chatStore) documentFolders(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if r.Method == http.MethodGet {
		rows, err := readRows[documentFolder](s, "kind='document_folder' ORDER BY seq")
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if rows == nil {
			rows = []documentFolder{}
		}
		writeJSON(w, 200, map[string]any{"folders": rows})
		return
	}
	var input documentFolder
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	if err != nil || json.Unmarshal(raw, &input) != nil || input.Revision < 0 || input.Revision >= maxBotRevision ||
		r.Method != http.MethodDelete && (!documentNameValid(input.Name) || !boundedText(input.Name, 60)) {
		apiError(w, 400, "invalid_document_request")
		return
	}
	id := r.PathValue("id")
	if r.Method == http.MethodPost {
		id = input.ID
	}
	if !taskIDPattern.MatchString(id) {
		apiError(w, 400, "invalid_document_request")
		return
	}
	row, err := readOne[documentFolder](s, "kind='document_folder' AND id=?", id)
	if r.Method == http.MethodPost {
		if err == nil && row.Revision == 1 && row.Name == input.Name {
			writeJSON(w, 200, row)
			return
		}
		if !errors.Is(err, sql.ErrNoRows) {
			apiError(w, 409, "id_conflict")
			return
		}
		var used, spent int
		if s.QueryRow("SELECT count(*) FROM records WHERE kind='document_folder'").Scan(&used) != nil ||
			s.QueryRow("SELECT count(*) FROM records WHERE kind='folder_receipt'").Scan(&spent) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if used >= 32 || spent >= 2048 {
			apiError(w, 409, "document_quota")
			return
		}
		row = documentFolder{ID: id, Name: input.Name, Revision: 1}
		if err = transaction(s.DB, func(tx *sql.Tx) error {
			if e := putRow(tx, "document_folder", row); e != nil {
				return e
			}
			_, e := tx.Exec("INSERT INTO records(kind,data) VALUES('folder_receipt',json_object('botId','','id',?))", id)
			return e
		}); err != nil {
			apiError(w, 409, "id_conflict")
			return
		}
		writeJSON(w, 201, row)
		return
	}
	if err != nil {
		documentNotFound(w, err)
		return
	}
	if row.Revision != input.Revision {
		apiError(w, 409, "revision_conflict")
		return
	}
	if r.Method == http.MethodDelete {
		var used bool
		if s.QueryRow("SELECT EXISTS(SELECT 1 FROM records WHERE kind='document' AND json_extract(data,'$.folderId')=?)", id).Scan(&used) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if used {
			apiError(w, 409, "document_folder_in_use")
			return
		}
		if _, err := s.Exec("DELETE FROM records WHERE kind='document_folder' AND id=?", id); err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		writeJSON(w, 200, map[string]string{"id": id})
		return
	}
	row.Name, row.Revision = input.Name, row.Revision+1
	if putRow(s, "document_folder", row) != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	writeJSON(w, 200, row)
}

func (s *chatStore) moveDocument(w http.ResponseWriter, r *http.Request) {
	var input struct{ FolderID, Previous string }
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1024))
	if err != nil || exactTodoObject(raw, "folderId", "previous") == nil || json.Unmarshal(raw, &input) != nil {
		apiError(w, 400, "invalid_document_request")
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	doc, err := s.document(documentScope{}, r.PathValue("id"), true)
	if err != nil {
		documentNotFound(w, err)
		return
	}
	if doc.FolderID == input.FolderID {
		writeJSON(w, 200, doc.documentInfo)
		return
	}
	if doc.FolderID != input.Previous {
		apiError(w, 409, "revision_conflict")
		return
	}
	if !s.checkDocumentFolder(w, input.FolderID) {
		return
	}
	doc.FolderID = input.FolderID
	if putRow(s, "document", doc) != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	writeJSON(w, 200, doc.documentInfo)
}
