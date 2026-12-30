package model

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"unicode"
)

const ConnectionTestPrompt = "Reply with the single word OK."

// Discover lists candidate model names only. Providers may return other metadata.
func (c *OpenAI) Discover(ctx context.Context) ([]string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimSuffix(c.endpoint, "/chat/completions")+"/models", nil)
	if err != nil {
		return nil, errors.New("invalid model list endpoint")
	}
	req.Header.Set("Authorization", "Bearer "+c.key)
	req.Header.Set("Accept", "application/json")
	res, err := c.client.Do(req)
	if err != nil {
		return nil, errors.New("model list unavailable")
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, errors.New("model list unavailable")
	}
	const limit = 512 << 10
	data, err := io.ReadAll(io.LimitReader(res.Body, limit+1))
	var wire struct {
		Data []struct{ ID string } `json:"data"`
	}
	if err != nil || len(data) > limit || json.Unmarshal(data, &wire) != nil || wire.Data == nil {
		return nil, errors.New("invalid model list")
	}
	result := make([]string, 0, min(len(wire.Data), 100))
	seen := make(map[string]bool)
	for _, row := range wire.Data {
		if strings.TrimSpace(row.ID) == "" || len(row.ID) > 256 || strings.ContainsFunc(row.ID, unicode.IsControl) ||
			seen[row.ID] || strings.Contains(row.ID, c.key) {
			continue
		}
		seen[row.ID] = true
		result = append(result, row.ID)
		if len(result) == 100 {
			break
		}
	}
	return result, nil
}
