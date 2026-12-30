package httpapi

import (
	"crypto/rand"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"abu.local/backend/internal/auth"
	"abu.local/backend/internal/model"
)

const modelConfigPath = "/api/admin/model-config"
const modelConfigLimit = 384 << 10
const additionalProviderLimit = 7

type storedModelProvider struct {
	ID      string               `json:"id"`
	Name    string               `json:"name"`
	BaseURL string               `json:"baseUrl"`
	APIKey  string               `json:"apiKey"`
	Catalog []model.CatalogEntry `json:"catalog"`
}

type storedModelConfig struct {
	BaseURL   string                `json:"baseUrl"`
	Model     string                `json:"model"`
	APIKey    string                `json:"apiKey"`
	Catalog   []model.CatalogEntry  `json:"catalog"`
	Providers []storedModelProvider `json:"providers"`
}

func (c storedModelConfig) adapter() (*model.OpenAI, error) {
	root, err := model.NewManagedOpenAI(model.Config{BaseURL: c.BaseURL, Model: c.Model, APIKey: c.APIKey}, c.Catalog)
	if err != nil {
		return nil, err
	}
	invalid := errors.New("invalid additional model provider")
	seen := make(map[string]bool, len(c.Providers))
	for _, p := range c.Providers {
		if seen[p.ID] || strings.TrimSpace(p.Name) == "" || utf8.RuneCountInString(p.Name) > 60 || len(p.Catalog) == 0 {
			return nil, invalid
		}
		adapter, err := model.NewManagedOpenAI(model.Config{BaseURL: p.BaseURL, Model: p.Catalog[0].Model, APIKey: p.APIKey}, p.Catalog)
		if err != nil || root.AddCatalogProvider(p.ID, adapter) != nil {
			return nil, invalid
		}
		seen[p.ID] = true
	}
	return root, nil
}

func (c storedModelConfig) keyAtOtherURL(url, key string) bool {
	if key == "" {
		return false
	}
	if c.BaseURL != url && c.APIKey == key {
		return true
	}
	for _, p := range c.Providers {
		if p.BaseURL != url && p.APIKey == key {
			return true
		}
	}
	return false
}

func (c *storedModelConfig) retainKeys(previous storedModelConfig) bool {
	retain := func(key *string, url, oldURL, oldKey string) bool {
		same := url == oldURL
		if *key != "" {
			if (!same || *key != oldKey) && previous.keyAtOtherURL(url, *key) {
				*key = "validation-placeholder"
				return false
			}
			return true
		}
		if same && oldKey != "" {
			*key = oldKey
			return true
		}
		// Validate the whole submitted configuration before reporting a missing key.
		*key = "validation-placeholder"
		return false
	}
	ok := retain(&c.APIKey, c.BaseURL, previous.BaseURL, previous.APIKey)
	if c.Providers == nil {
		// An older client editing the default provider leaves the additional ones intact.
		c.Providers = append([]storedModelProvider{}, previous.Providers...)
	}
	old := make(map[string]storedModelProvider, len(previous.Providers))
	for _, p := range previous.Providers {
		old[p.ID] = p
	}
	for i := range c.Providers {
		p := &c.Providers[i]
		prior := old[p.ID]
		ok = retain(&p.APIKey, p.BaseURL, prior.BaseURL, prior.APIKey) && ok
	}
	return ok
}

type ModelSettings struct {
	meter    *modelMeter
	probing  bool
	Provider model.Live
	path     string
	admin    string
	birth    time.Time
	mu       sync.Mutex
	config   storedModelConfig
	revision string
}

// OpenModelSettings loads the shared snapshot before consulting any startup model settings.
func OpenModelSettings(dir string, accounts *auth.Store, admin string, modelEnv *string, fallback model.Completer) (*ModelSettings, error) {
	m := &ModelSettings{
		path: filepath.Join(dir, "model-config.json"), revision: rand.Text(),
		config: storedModelConfig{Catalog: []model.CatalogEntry{}},
	}
	raw, err := readPrivateFile(m.path, modelConfigLimit)
	switch {
	case err == nil:
		config, _, code := parseModelConfig(raw, false)
		if code != "" {
			return nil, errors.New("invalid private model configuration")
		}
		m.config = config
		provider, err := m.config.adapter()
		if err != nil {
			return nil, errors.New("invalid private model configuration")
		}
		fallback = provider
	case !errors.Is(err, os.ErrNotExist):
		return nil, errors.New("cannot read private model configuration")
	case modelEnv != nil:
		cfg, enabled, err := model.LoadConfig(*modelEnv)
		if err != nil {
			return nil, err
		}
		if enabled {
			provider, err := model.NewOpenAI(cfg)
			if err != nil {
				return nil, err
			}
			entries, err := model.ParseCatalog(cfg.Catalog)
			if err != nil {
				return nil, err
			}
			m.config = storedModelConfig{BaseURL: cfg.BaseURL, Model: cfg.Model, APIKey: cfg.APIKey, Catalog: append([]model.CatalogEntry{}, entries...)}
			fallback = provider
		}
	}
	if admin != "" {
		if err := m.bindAdmin(dir, accounts, admin); err != nil {
			return nil, err
		}
	}
	meter, err := openModelMeter(dir)
	if err != nil {
		return nil, err
	}
	m.meter = meter
	if provider, ok := fallback.(*model.OpenAI); ok {
		fallback = provider.WithMeter(meter, "")
	}
	m.Provider.Store(fallback)
	return m, nil
}

func (m *ModelSettings) bindAdmin(dir string, accounts *auth.Store, admin string) error {
	name, birth := accounts.AccountBirth(admin)
	if name == "" {
		return errors.New("ABU_MODEL_ADMIN must name an existing household account")
	}
	path := filepath.Join(dir, "model-admin-"+name+".json")
	raw, err := readPrivateFile(path, 1024)
	switch {
	case errors.Is(err, os.ErrNotExist):
		if birth.IsZero() {
			return errors.New("ABU_MODEL_ADMIN must name an existing household account")
		}
		if saveJSONSnapshot(path, ".model-admin-*", birth) != nil || syncDirectory(dir) != nil {
			return errors.New("cannot save private model administrator binding")
		}
	case err != nil:
		return errors.New("cannot read private model administrator binding")
	default:
		var bound time.Time
		if json.Unmarshal(raw, &bound) != nil || bound.IsZero() {
			return errors.New("invalid private model administrator binding")
		}
		if !birth.Equal(bound) {
			log.Print("model management disabled: administrator identity no longer matches the saved binding")
			return nil
		}
	}
	m.admin, m.birth = name, birth
	return nil
}

func (m *ModelSettings) view() any {
	type providerView struct {
		ID            string               `json:"id"`
		Name          string               `json:"name"`
		BaseURL       string               `json:"baseUrl"`
		KeyConfigured bool                 `json:"keyConfigured"`
		Catalog       []model.CatalogEntry `json:"catalog"`
	}
	providers := make([]providerView, 0, len(m.config.Providers))
	for _, p := range m.config.Providers {
		providers = append(providers, providerView{p.ID, p.Name, p.BaseURL, p.APIKey != "", p.Catalog})
	}
	return struct {
		BaseURL       string               `json:"baseUrl"`
		Model         string               `json:"model"`
		KeyConfigured bool                 `json:"keyConfigured"`
		Revision      string               `json:"revision"`
		Catalog       []model.CatalogEntry `json:"catalog"`
		Providers     []providerView       `json:"providers"`
	}{m.config.BaseURL, m.config.Model, m.config.APIKey != "", m.revision, m.config.Catalog, providers}
}

func (h *Household) modelAdminStatus(token string) int {
	name, birth := h.accounts.AuthenticatedAccount(token)
	if name == "" {
		return http.StatusUnauthorized
	}
	if m := h.modelSettings; m == nil || name != m.admin || !birth.Equal(m.birth) {
		return http.StatusForbidden
	}
	return http.StatusOK
}

func (h *Household) serveModelConfig(w http.ResponseWriter, r *http.Request, token string) {
	if status := h.modelAdminStatus(token); status != http.StatusOK {
		writeModelAdminError(w, status)
		return
	}
	m := h.modelSettings
	switch r.Method {
	case http.MethodGet:
		m.mu.Lock()
		view := m.view()
		m.mu.Unlock()
		writeJSON(w, 200, view)
	case http.MethodPut:
		raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, modelConfigLimit))
		if err != nil {
			apiError(w, 400, "invalid_request")
			return
		}
		config, revision, code := parseModelConfig(raw, true)
		if code != "" {
			apiError(w, 400, code)
			return
		}
		m.mu.Lock()
		defer m.mu.Unlock()
		if status := h.modelAdminStatus(token); status != http.StatusOK {
			writeModelAdminError(w, status)
			return
		}
		if revision != m.revision {
			apiError(w, 409, "model_config_changed")
			return
		}
		hasKeys := config.retainKeys(m.config)
		provider, err := config.adapter()
		if err != nil {
			apiError(w, 400, "invalid_model_config")
			return
		}
		if !hasKeys {
			apiError(w, 400, "model_key_required")
			return
		}
		if saveBoundedSnapshot(m.path, ".model-config-*", config, modelConfigLimit) != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		// Rename is the commit point. Even if the durability barrier fails, keep the
		// active revision aligned with the file now visible to the next process.
		syncErr := syncDirectory(filepath.Dir(m.path))
		m.config, m.revision = config, rand.Text()
		m.Provider.Store(provider.WithMeter(m.meter, ""))
		h.wakeModelWorkers()
		if syncErr != nil {
			apiError(w, 503, "storage_unavailable")
			return
		}
		writeJSON(w, 200, m.view())
	default:
		w.Header().Set("Allow", "GET, PUT")
		apiError(w, 405, "method_not_allowed")
	}
}

func writeModelAdminError(w http.ResponseWriter, status int) {
	if status == http.StatusUnauthorized {
		apiError(w, status, "unauthorized")
		return
	}
	apiError(w, status, "forbidden")
}

func parseModelConfig(raw []byte, update bool) (config storedModelConfig, revision, code string) {
	keys := []string{"baseUrl", "model", "apiKey", "catalog"}
	if update {
		keys = append(keys, "revision")
	}
	if !validRoleJSON(raw) ||
		(exactTodoObject(raw, append(keys, "providers")...) == nil && exactTodoObject(raw, keys...) == nil) {
		return config, "", "invalid_request"
	}
	var input struct {
		storedModelConfig
		Revision  string            `json:"revision"`
		Catalog   []json.RawMessage `json:"catalog"`
		Providers []json.RawMessage `json:"providers"`
	}
	if json.Unmarshal(raw, &input) != nil || update && input.Revision == "" {
		return config, "", "invalid_request"
	}
	config = input.storedModelConfig
	entries, ok := parseManagedCatalog(input.Catalog)
	if !ok || len(input.Providers) > additionalProviderLimit {
		return config, "", "invalid_model_config"
	}
	config.Catalog = entries
	if input.Providers != nil {
		config.Providers = make([]storedModelProvider, 0, len(input.Providers))
	}
	for _, raw := range input.Providers {
		var p struct {
			storedModelProvider
			Catalog []json.RawMessage `json:"catalog"`
		}
		if exactTodoObject(raw, "id", "name", "baseUrl", "apiKey", "catalog") == nil || json.Unmarshal(raw, &p) != nil {
			return config, "", "invalid_model_config"
		}
		entries, ok := parseManagedCatalog(p.Catalog)
		if !ok || len(entries) == 0 {
			return config, "", "invalid_model_config"
		}
		p.storedModelProvider.Catalog = entries
		config.Providers = append(config.Providers, p.storedModelProvider)
	}
	return config, input.Revision, ""
}

func parseManagedCatalog(rawEntries []json.RawMessage) ([]model.CatalogEntry, bool) {
	if len(rawEntries) > 16 {
		return nil, false
	}
	entries := make([]model.CatalogEntry, 0, len(rawEntries))
	for _, raw := range rawEntries {
		var entry model.CatalogEntry
		if exactTodoObject(raw, "id", "name", "model", "vision") == nil || json.Unmarshal(raw, &entry) != nil {
			return nil, false
		}
		entries = append(entries, entry)
	}
	return entries, true
}
