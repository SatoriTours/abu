package httpapi

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

type gmailFailure struct {
	status int
	code   string
}

func gf(status int, code string) *gmailFailure { return &gmailFailure{status, code} }
func upstreamFailure() *gmailFailure           { return gf(502, "gmail_unavailable") }

type googleTokens struct {
	Access  string `json:"access_token"`
	Refresh string `json:"refresh_token"`
	Type    string `json:"token_type"`
	Expires int64  `json:"expires_in"`
	Scope   string `json:"scope"`
}

// No caller can supply the provider origin. Errors and untrusted upstream bodies never cross
// the household API; in particular http.Client errors can include a URL containing a cursor.
func (g *gmailService) google(ctx context.Context, method, endpoint, access string, form url.Values, limit int64) (int, []byte, *gmailFailure) {
	var body io.Reader
	if form != nil {
		body = strings.NewReader(form.Encode())
	}
	r, e := http.NewRequestWithContext(ctx, method, endpoint, body)
	if e != nil {
		return 0, nil, upstreamFailure()
	}
	if form != nil {
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	if access != "" {
		r.Header.Set("Authorization", "Bearer "+access)
	}
	r.Header.Set("Accept", "application/json")
	resp, e := g.client.Do(r)
	if e != nil {
		return 0, nil, upstreamFailure()
	}
	defer resp.Body.Close()
	bound := limit
	if resp.StatusCode/100 != 2 {
		bound = 4096
	}
	raw, e := io.ReadAll(io.LimitReader(resp.Body, bound+1))
	if e != nil {
		return 0, nil, upstreamFailure()
	}
	if int64(len(raw)) > bound {
		return 0, nil, gf(413, "message_too_large")
	}
	if resp.StatusCode == 429 {
		return 429, nil, gf(429, "gmail_rate_limited")
	}
	return resp.StatusCode, raw, nil
}
func (g *gmailService) token(ctx context.Context, form url.Values, initial bool) (googleTokens, *gmailFailure) {
	form.Set("client_id", g.cfg.clientID)
	form.Set("client_secret", g.cfg.secret)
	status, raw, fail := g.google(ctx, "POST", googleToken, "", form, 16<<10)
	var t googleTokens
	if fail != nil {
		return t, fail
	}
	if status != 200 {
		var body struct{ Error string }
		_ = json.Unmarshal(raw, &body)
		if status == 400 && body.Error == "invalid_grant" {
			if initial {
				return t, gf(409, "attempt_invalid")
			}
			return t, gf(409, "reconnect_required")
		}
		return t, upstreamFailure()
	}
	if json.Unmarshal(raw, &t) != nil || !strings.EqualFold(t.Type, "Bearer") || !gmailOpaque(t.Access, 4096) || t.Expires < 1 || t.Expires > 86400 || t.Refresh != "" && !gmailOpaque(t.Refresh, 4096) || initial && t.Refresh == "" || ((initial || t.Scope != "") && t.Scope != gmailScope) {
		return t, upstreamFailure()
	}
	return t, nil
}
func (g *gmailService) revoke(token string) bool {
	if token == "" || !gmailOpaque(token, 4096) {
		return false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	status, _, e := g.google(ctx, "POST", googleRevoke, "", url.Values{"token": {token}}, 4096)
	return e == nil && status == 200
}

type gmailSummary struct {
	ID         string `json:"id"`
	From       string `json:"from"`
	Subject    string `json:"subject"`
	ReceivedAt string `json:"receivedAt"`
	Snippet    string `json:"snippet"`
}
type gmailMessage struct {
	Summary   gmailSummary `json:"summary"`
	Text      string       `json:"text"`
	Truncated bool         `json:"truncated"`
}
type gmailPage struct {
	Messages      []gmailSummary `json:"messages"`
	NextPageToken string         `json:"nextPageToken,omitempty"`
}
type googlePart struct {
	MimeType, Filename string
	Headers            []struct{ Name, Value string }
	Body               struct {
		Data, AttachmentID string
		Size               int
	}
	Parts []googlePart
}
type googleMessage struct {
	ID, InternalDate, Snippet string
	LabelIDs                  []string
	Payload                   googlePart
}

// A subject, address, snippet or body is just text. Also drop bidi controls so a hostile
// display name cannot reverse surrounding UI. Never interpret links, HTML, or attachments.
func gmailText(s string, limit int, lines bool) (string, bool) {
	var b strings.Builder
	count := 0
	for _, r := range s {
		if unicode.In(r, unicode.Bidi_Control) {
			continue
		}
		if unicode.IsControl(r) {
			if lines && r == '\n' {
			} else if r == '\t' || r == '\n' {
				r = ' '
			} else {
				continue
			}
		}
		if count == limit {
			return b.String(), true
		}
		b.WriteRune(r)
		count++
	}
	return b.String(), false
}
func gmailHeader(p googlePart, key string) string {
	for _, h := range p.Headers {
		if strings.EqualFold(h.Name, key) {
			v, _ := gmailText(h.Value, 512, false)
			return v
		}
	}
	return ""
}
func plainPart(p *googlePart, depth int, remaining *int) (string, bool, *gmailFailure) {
	if depth > 8 || *remaining <= 0 {
		return "", true, nil
	}
	*remaining--
	if p.Filename != "" || p.Body.AttachmentID != "" || strings.HasPrefix(strings.ToLower(gmailHeader(*p, "Content-Disposition")), "attachment") {
		return "", false, nil
	}
	switch {
	case strings.EqualFold(p.MimeType, "text/plain"):
		raw, e := base64.RawURLEncoding.DecodeString(strings.TrimRight(p.Body.Data, "="))
		if e != nil {
			return "", false, upstreamFailure()
		}
		text, cut := gmailText(strings.ToValidUTF8(string(raw), "�"), 32768, true)
		return text, cut || p.Body.Size > len(raw), nil
	case strings.HasPrefix(strings.ToLower(p.MimeType), "multipart/"):
		cut := false
		for i := range p.Parts {
			text, c, e := plainPart(&p.Parts[i], depth+1, remaining)
			cut = cut || c
			if text != "" || e != nil || *remaining <= 0 {
				return text, cut, e
			}
		}
		return "", cut, nil
	default:
		return "", false, nil
	}
}
func (o *gmailOp) get(endpoint string, dst any, limit int64) *gmailFailure {
	for i := 0; i < 2; i++ {
		if e := o.accessToken(); e != nil {
			return e
		}
		status, raw, fail := o.g.google(o.ctx, "GET", endpoint, o.access, nil, limit)
		if fail != nil {
			return fail
		}
		if status == 401 && !o.forcedRefresh {
			o.forcedRefresh = true
			o.access = ""
			continue
		}
		if status == 404 {
			return gf(404, "message_not_found")
		}
		if status == 401 {
			return gf(409, "reconnect_required")
		}
		if status != 200 || !utf8.Valid(raw) || json.Unmarshal(raw, dst) != nil {
			return upstreamFailure()
		}
		return nil
	}
	return gf(409, "reconnect_required")
}
func (o *gmailOp) message(id string, full bool) (gmailMessage, *gmailFailure) {
	var m gmailMessage
	var data googleMessage
	q := url.Values{"format": {"metadata"}, "metadataHeaders": {"From", "Subject"}, "fields": {"id,labelIds,internalDate,snippet,payload(headers)"}}
	limit := int64(128 << 10)
	if full {
		// Don't request a body simply because a member supplied a syntactically valid ID.
		// Check labels first, then check again in the full response in case the mail moved.
		var ref struct {
			ID       string
			LabelIDs []string
		}
		if f := o.get(gmailMe+"messages/"+id+"?fields=id%2ClabelIds&format=minimal", &ref, 8192); f != nil {
			return m, f
		}
		if ref.ID != id {
			return m, upstreamFailure()
		}
		if !slices.Contains(ref.LabelIDs, "INBOX") {
			return m, gf(404, "message_not_found")
		}

		q = url.Values{"format": {"full"}, "fields": {"id,labelIds,internalDate,snippet,payload"}}
		limit = 2 << 20
	}
	if f := o.get(gmailMe+"messages/"+id+"?"+q.Encode(), &data, limit); f != nil {
		return m, f
	}
	if data.ID != id {
		return m, upstreamFailure()
	}
	if !slices.Contains(data.LabelIDs, "INBOX") {
		return m, gf(404, "message_not_found")
	}
	ms, e := strconv.ParseInt(data.InternalDate, 10, 64)
	if e != nil || ms < 0 || ms > 253402300799999 {
		return m, upstreamFailure()
	}
	snippet, _ := gmailText(data.Snippet, 512, false)
	m.Summary = gmailSummary{id, gmailHeader(data.Payload, "From"), gmailHeader(data.Payload, "Subject"), time.UnixMilli(ms).UTC().Format(time.RFC3339), snippet}
	if full {
		budget := 128
		var f *gmailFailure
		m.Text, m.Truncated, f = plainPart(&data.Payload, 0, &budget)
		if f != nil {
			return m, f
		}
	}
	return m, nil
}
func (o *gmailOp) inbox(cursor string) (gmailPage, *gmailFailure) {
	page := gmailPage{Messages: []gmailSummary{}}
	aad := "abu:gmail:page:" + o.name + ":" + o.cred.ID
	type nextCursor struct {
		Token   string
		Expires int64
	}
	q := url.Values{"labelIds": {"INBOX"}, "maxResults": {"10"}, "fields": {"messages(id),nextPageToken"}}
	if cursor != "" {
		var c nextCursor
		raw, e := o.g.cfg.open(aad, cursor)
		if e != nil || json.Unmarshal(raw, &c) != nil || !gmailOpaque(c.Token, 2048) || c.Expires <= o.g.h.now().Unix() {
			return page, gf(400, "invalid_page")
		}
		q.Set("pageToken", c.Token)
	}
	var list struct {
		Messages      []struct{ ID string }
		NextPageToken string
	}
	if f := o.get(gmailMe+"messages?"+q.Encode(), &list, 64<<10); f != nil {
		return page, f
	}
	if len(list.Messages) > 10 {
		return page, upstreamFailure()
	}
	seen := map[string]bool{}
	for _, r := range list.Messages {
		if !taskIDPattern.MatchString(r.ID) || seen[r.ID] {
			return page, upstreamFailure()
		}
		seen[r.ID] = true
		m, f := o.message(r.ID, false)
		if f != nil {
			if f.status == 404 {
				continue
			}
			return page, f
		}
		page.Messages = append(page.Messages, m.Summary)
	}
	if list.NextPageToken != "" {
		if !gmailOpaque(list.NextPageToken, 2048) || list.NextPageToken == q.Get("pageToken") {
			return page, upstreamFailure()
		}
		raw, _ := json.Marshal(nextCursor{list.NextPageToken, o.g.h.now().Add(30 * time.Minute).Unix()})
		page.NextPageToken = o.g.cfg.seal(aad, raw)
	}
	return page, nil
}
