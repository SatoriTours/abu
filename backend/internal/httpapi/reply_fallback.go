package httpapi

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"net/http"

	"abu.local/backend/internal/model"
)

const replyFallbackPath = "/api/chat/replies/fallback"

type replyFallback struct {
	ModelID     *string `json:"modelId"`
	Destination string  `json:"destinationId"`
	Confirm     string  `json:"confirm"`
}

func (f replyFallback) valid(preview bool) bool {
	if f.ModelID == nil {
		return preview && f.Destination == "" && f.Confirm == ""
	}
	return len(*f.ModelID) <= sessionModelMaxIDLength && f.Destination != "" &&
		(preview && f.Confirm == "" || !preview && len(f.Confirm) == sha256.Size*2)
}

func (m Message) fallbackPlain() bool {
	return m.lookupTextAllowed() && !m.UsesSource && len(m.Lookup) == 0 && len(m.Answers) == 0
}

func (m Message) canFallback() bool {
	return m.ReplyStatus == "failed" && m.Reply == "" && m.FallbackRoute != "" &&
		m.FallbackFrom == "" && m.fallbackPlain()
}

func fallbackRoute(p model.Completer) string {
	service, name := model.RouteDetails(p)
	if service == "" || name == "" {
		return ""
	}
	return documentFingerprint(service, name)
}

// Called under the same role and chat locks as ordinary reply preparation.
func (s *chatStore) prepareFallback(w http.ResponseWriter, m Message, f replyFallback, sessionModel, revision, run string, preview bool) model.Completer {
	if !m.canFallback() || run == m.RunID {
		apiError(w, 409, "reply_fallback_unavailable")
		return nil
	}
	catalog := model.Snapshot(s.provider)
	if f.ModelID == nil {
		options := []model.ModelOption{}
		for _, option := range model.Options(catalog) {
			target, _, _ := model.Resolve(catalog, option.ID)
			if route := fallbackRoute(target); route != "" && route != m.FallbackRoute && option.DestinationID != "" {
				options = append(options, option)
			}
		}
		writeJSON(w, 200, map[string]any{"original": m.ReplyModel, "models": options})
		return nil
	}
	target, vision, destination := model.Resolve(catalog, *f.ModelID)
	if route := fallbackRoute(target); route == "" || route == m.FallbackRoute ||
		model.PreviewID(target, destination) != f.Destination {
		apiError(w, 409, "reply_fallback_target_changed")
		return nil
	}
	change, err := s.revision(s, m.BotID, m.SessionID)
	if err != nil {
		apiError(w, 503, "storage_unavailable")
		return nil
	}
	_, _, sessionDest := model.Resolve(catalog, sessionModel)
	mac := hmac.New(sha256.New, []byte(s.documentKey))
	mac.Write(eventJSON([]string{"abu-reply-fallback-v1", s.syncEpoch, m.BotID, m.SessionID, m.ID, m.CreatedAt, m.Content,
		m.RunID, m.FallbackRoute, revision, change.Version, sessionModel, sessionDest, *f.ModelID, f.Destination, run}))
	tag := hex.EncodeToString(mac.Sum(nil))
	if preview {
		writeJSON(w, 200, map[string]any{"original": m.ReplyModel, "question": m.Content,
			"model": model.DefaultDisplayName(target), "vision": vision, "scope": "question_only", "confirm": tag})
		return nil
	}
	if !hmac.Equal([]byte(f.Confirm), []byte(tag)) {
		apiError(w, 409, "reply_fallback_preview_changed")
		return nil
	}
	return target
}
