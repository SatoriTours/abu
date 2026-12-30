package httpapi

import (
	"encoding/json"
	"io"
	"net/http"
	"slices"

	"abu.local/backend/internal/model"
)

func (b Bot) tuning() model.Inference {
	if b.Inference != nil {
		return *b.Inference
	}
	return model.Inference{}
}

func (s *Bots) roleInference(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if !taskIDPattern.MatchString(id) {
		apiError(w, 400, "invalid_bot_id")
		return
	}
	if r.Method == http.MethodGet {
		if bot, ok := s.resolve(w, id); ok {
			writeJSON(w, 200, bot.tuning())
		}
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
	fields, ok := scopedBody(raw, nil, []string{"temperature", "maxOutput", "reasoning"})
	var input model.Inference
	if err != nil || !ok || fields["botId"] != nil || json.Unmarshal(raw, &input) != nil || !input.Valid() {
		apiError(w, 400, "invalid_inference")
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	i := slices.IndexFunc(s.records, func(row storedBot) bool { return row.ID == id })
	if i < 0 || s.pendingDeleteID == id {
		apiError(w, 404, "bot_not_found")
		return
	}
	rows := slices.Clone(s.records)
	rows[i].Inference = &input
	if saveJSONSnapshot(s.path, ".bots-*", rows) != nil {
		apiError(w, 503, "storage_unavailable")
		return
	}
	s.records = rows
	writeJSON(w, 200, input)
}
