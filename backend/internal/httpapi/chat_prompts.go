package httpapi

import (
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
)

type chatPrompt struct {
	BotID    string `json:"botId"`
	ID       string `json:"id"`
	Name     string `json:"name"`
	Text     string `json:"text"`
	Revision int64  `json:"revision"`
}

func (s *chatStore) registerPrompts(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/chat/prompts", s.prompts)
	mux.HandleFunc("POST /api/chat/prompts", s.prompts)
	mux.HandleFunc("PUT /api/chat/prompts/{id}", s.prompts)
	mux.HandleFunc("DELETE /api/chat/prompts/{id}", s.prompts)
}

func (s *chatStore) prompts(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if r.Method == http.MethodGet {
		rows, err := readRows[chatPrompt](s, "kind='chat_prompt' AND json_extract(data,'$.text')!='' ORDER BY seq")
		if err != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if rows == nil {
			rows = []chatPrompt{}
		}
		writeJSON(w, 200, map[string]any{"prompts": rows})
		return
	}
	var draft chatPrompt
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 32*1024))
	if err != nil || json.Unmarshal(raw, &draft) != nil ||
		r.Method != http.MethodDelete && (!boundedText(draft.Name, 60) || !documentTextValid(draft.Name) ||
			!boundedText(draft.Text, 4000) || !documentTextValid(draft.Text)) {
		apiError(w, 400, "invalid_prompt")
		return
	}
	if r.Method != http.MethodPost {
		draft.ID = r.PathValue("id")
	}
	if !taskIDPattern.MatchString(draft.ID) {
		apiError(w, 400, "invalid_prompt")
		return
	}
	draft.BotID = ""
	prior, err := readOne[chatPrompt](s, "kind='chat_prompt' AND id=?", draft.ID)
	if r.Method == http.MethodPost {
		if err == nil && draft.Name == prior.Name && draft.Text == prior.Text {
			writeJSON(w, 200, prior)
			return
		}
		if !errors.Is(err, sql.ErrNoRows) {
			apiError(w, 409, "id_conflict")
			return
		}
		var active, total int
		if s.QueryRow("SELECT count(*) FILTER(WHERE json_extract(data,'$.text')!=''),count(*) FROM records WHERE kind='chat_prompt'").Scan(&active, &total) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		if active >= 32 || total >= 2048 {
			apiError(w, 409, "prompt_limit")
			return
		}
		draft.Revision = 1
	} else {
		if err != nil || prior.Text == "" || prior.Revision != draft.Revision || prior.Revision >= maxBotRevision {
			apiError(w, 409, "revision_conflict")
			return
		}
		draft.Revision++
		if r.Method == http.MethodDelete {
			draft.Name, draft.Text = "", ""
		}
	}
	if putRow(s, "chat_prompt", draft) != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	writeJSON(w, 200, draft)
}
