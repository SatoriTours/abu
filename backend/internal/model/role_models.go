package model

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strings"
	"unicode/utf8"
)

// RoleModel is the only part of a catalog entry visible to clients.
type RoleModel struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	Vision bool   `json:"vision"`
}
type CatalogEntry struct {
	RoleModel
	Model    string `json:"model"`
	provider *OpenAI
}

var modelKey = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,64}$`)

// AddCatalogProvider adds routes before the default adapter is published to callers.
func (c *OpenAI) AddCatalogProvider(id string, provider *OpenAI) error {
	invalid := errors.New("invalid additional model provider")
	if !modelKey.MatchString(id) || len(provider.catalog) == 0 || len(c.catalog)+len(provider.catalog) > 16 {
		return invalid
	}
	for _, incoming := range provider.catalog {
		for _, existing := range c.catalog {
			if existing.ID == incoming.ID {
				return invalid
			}
		}
	}
	routed := *provider
	routed.providerID = id
	for _, entry := range provider.catalog {
		entry.provider = &routed
		c.catalog = append(c.catalog, entry)
	}
	return nil
}

func ParseCatalog(raw string) ([]CatalogEntry, error) {
	if raw == "" {
		return nil, nil
	}
	invalid := errors.New("invalid role model catalog")
	if len(raw) > 8192 {
		return nil, invalid
	}
	var entries []CatalogEntry
	d := json.NewDecoder(strings.NewReader(raw))
	d.DisallowUnknownFields()
	if d.Decode(&entries) != nil || d.Decode(new(any)) != io.EOF || !validCatalog(entries) {
		return nil, invalid
	}
	return entries, nil
}

func validCatalog(entries []CatalogEntry) bool {
	if entries == nil || len(entries) > 16 {
		return false
	}
	seen := map[string]bool{}
	for _, v := range entries {
		if !modelKey.MatchString(v.ID) || seen[v.ID] || strings.TrimSpace(v.Name) == "" || utf8.RuneCountInString(v.Name) > 60 || strings.TrimSpace(v.Model) == "" || len(v.Model) > 256 {
			return false
		}
		seen[v.ID] = true
	}
	return true
}

type ModelOption struct {
	RoleModel
	DestinationID string `json:"destinationId"`
}

// Preview IDs are opaque, non-secret and valid for one configuration instance.
// Never publish the persistent routing identity or an upstream key verifier.
func PreviewID(selected Completer, identity string) string {
	if identity == "" || selected == nil {
		return ""
	}
	if c, ok := selected.(*OpenAI); ok {
		return fmt.Sprintf("%x", sha256.Sum256([]byte(c.previewEpoch+"\x00"+identity)))
	}
	return identity // custom adapters must explicitly opt in with an opaque, non-secret ID
}

// DefaultDisplayName exposes the configured model name without routing or credential details.
func RouteDetails(p Completer) (service, upstream string) {
	if c, ok := Snapshot(p).(*OpenAI); ok {
		return c.baseURL, c.model
	}
	return "", ""
}

func DefaultDisplayName(p Completer) string {
	if c, ok := Snapshot(p).(*OpenAI); ok {
		return c.model
	}
	return ""
}

func Options(p Completer) []ModelOption {
	p = Snapshot(p)
	out := []ModelOption{}
	if p == nil {
		return out
	}
	add := func(v RoleModel) {
		selected, _, identity := Resolve(p, v.ID)
		out = append(out, ModelOption{v, PreviewID(selected, identity)})
	}
	add(RoleModel{ID: "", Name: "服务默认模型"})
	if c, ok := p.(*OpenAI); ok {
		for _, v := range c.catalog {
			add(v.RoleModel)
		}
	}
	return out
}

// Resolve never substitutes the default for a removed choice. The private identity
// detects changed destinations when a saved attachment is used again after restart.
func Resolve(p Completer, id string) (selected Completer, vision bool, identity string) {
	p = Snapshot(p)
	if p == nil {
		return nil, false, ""
	}
	c, ok := p.(*OpenAI)
	if !ok {
		if id == "" {
			if d, ok := p.(interface{ WorkflowDestinationID() string }); ok {
				return p, false, d.WorkflowDestinationID()
			}
			return p, false, ""
		}
		return nil, false, ""
	}
	picked := *c
	if id != "" {
		found := false
		for _, v := range c.catalog {
			if v.ID == id {
				if v.provider != nil {
					picked = *v.provider
				}
				picked.model = v.Model
				vision = v.Vision
				found = true
				break
			}
		}
		if !found {
			return nil, false, ""
		}
	}
	destination := picked.endpoint + "\x00" + picked.model + "\x00" + picked.key
	if picked.providerID != "" {
		destination += "\x00" + picked.providerID
	}
	picked.meter, picked.modelID = c.meter, id
	return &picked, vision, fmt.Sprintf("%x", sha256.Sum256([]byte(destination)))
}

func (m Message) MarshalJSON() ([]byte, error) {
	type plain Message
	if m.ImageURL == "" {
		return json.Marshal(plain(m))
	}
	// Only the server's locally validated inline images are representable.
	if m.Role != "user" || !(strings.HasPrefix(m.ImageURL, "data:image/jpeg;base64,") || strings.HasPrefix(m.ImageURL, "data:image/png;base64,")) {
		return nil, errors.New("invalid inline image")
	}
	return json.Marshal(map[string]any{"role": m.Role, "content": []any{map[string]string{"type": "text", "text": m.Content}, map[string]any{"type": "image_url", "image_url": map[string]string{"url": m.ImageURL}}}})
}
