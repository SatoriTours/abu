package httpapi

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"time"

	"abu.local/backend/internal/model"
)

func (h *Household) probeModel(w http.ResponseWriter, r *http.Request, token string) {
	if status := h.modelAdminStatus(token); status != http.StatusOK {
		writeModelAdminError(w, status)
		return
	}
	if r.Method != http.MethodPost {
		apiError(w, 405, "method_not_allowed")
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 12<<10))
	var input struct {
		Revision, ProviderID, BaseURL, Model, APIKey, Operation string
		Confirm                                                 bool
	}
	if err != nil || !validRoleJSON(raw) || exactTodoObject(raw, "revision", "providerId", "baseUrl", "model", "apiKey", "operation", "confirm") == nil ||
		json.Unmarshal(raw, &input) != nil || !input.Confirm || input.Operation != "test" && input.Operation != "discover" {
		apiError(w, 400, "invalid_request")
		return
	}
	m := h.modelSettings
	m.mu.Lock()
	if input.Revision != m.revision {
		m.mu.Unlock()
		apiError(w, 409, "model_config_changed")
		return
	}
	if m.probing {
		m.mu.Unlock()
		apiError(w, 429, "model_probe_busy")
		return
	}
	key := input.APIKey
	savedURL, savedKey := m.config.BaseURL, m.config.APIKey
	if input.ProviderID != "" {
		savedURL, savedKey = "", ""
		for _, p := range m.config.Providers {
			if input.ProviderID == p.ID {
				savedURL, savedKey = p.BaseURL, p.APIKey
				break
			}
		}
	}
	if input.BaseURL == savedURL && key == "" {
		key = savedKey
	}
	if (input.BaseURL != savedURL || key != savedKey) && m.config.keyAtOtherURL(input.BaseURL, key) {
		key = ""
	}
	if key == "" {
		m.mu.Unlock()
		apiError(w, 400, "model_key_required")
		return
	}
	m.probing = true
	m.mu.Unlock()
	defer func() {
		m.mu.Lock()
		m.probing = false
		m.mu.Unlock()
	}()
	name := input.Model
	if input.Operation == "discover" {
		name = "discovery"
	}
	client, err := model.NewManagedOpenAI(model.Config{BaseURL: input.BaseURL, APIKey: key, Model: name}, []model.CatalogEntry{})
	if err != nil {
		apiError(w, 400, "invalid_model_config")
		return
	}
	login, ok := h.accounts.SessionContext(token, m.admin)
	if !ok {
		apiError(w, 401, "unauthorized")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 18*time.Second)
	defer cancel()
	stop := context.AfterFunc(login, cancel)
	defer stop()
	if login.Err() != nil {
		apiError(w, 401, "unauthorized")
		return
	}
	var candidates []string
	if input.Operation == "discover" {
		candidates, err = client.Discover(ctx)
	} else {
		ctx = model.WithCall(ctx, model.CallScope{Owner: meterOwner(m.admin, m.birth), Kind: "test"})
		client = client.WithMeter(m.meter, "")
		_, err = client.CompleteLimited(ctx, []model.Message{{Role: "user", Content: model.ConnectionTestPrompt}}, 16)
	}
	if status := h.modelAdminStatus(token); status != http.StatusOK {
		writeModelAdminError(w, status)
	} else if err != nil {
		apiError(w, 502, "model_probe_failed")
	} else {
		writeJSON(w, 200, struct {
			OK     bool     `json:"ok"`
			Models []string `json:"models,omitempty"`
		}{true, candidates})
	}
}
