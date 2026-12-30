// Package model defines provider-independent completion contracts.
package model

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

type Message struct {
	ImageURL string `json:"-"`
	Role     string `json:"role"`
	Content  string `json:"content"`
}

const DefaultCompletionTimeout = 45 * time.Second

// MaxReplyRunes bounds one assistant turn. A long reply is still sent back to the model as
// history, so assistant messages use a wider budget than user and system messages.
const MaxReplyRunes = 16000

// maxPromptRunes bounds user and system text. It stays narrow on purpose: only a model
// reply may be long.
const maxPromptRunes = 4000

type Completer interface {
	Complete(context.Context, []Message) (string, error)
}

// StreamCompleter is an optional extension: providers that can report reply text
// incrementally. Complete stays the authoritative whole-body contract.
type StreamCompleter interface {
	Completer
	CompleteStream(ctx context.Context, messages []Message, onDelta func(delta string) error) (string, error)
}

// BoundedStreamCompleter is an optional extension for a caller whose single reply may be
// larger than one chat turn. limit bounds the accumulated reply in bytes and the same
// streaming protections apply; CompleteStream keeps its own MaxReplyRunes bound. A provider
// that only implements Completer stays valid and is simply not asked to stream.
type BoundedStreamCompleter interface {
	CompleteStreamBounded(ctx context.Context, messages []Message, limit int, onDelta func(delta string) error) (string, error)
}

// StreamPhases records what the Go adapter itself observed during one streamed attempt,
// measured from the moment the HTTP request was sent. It never holds reply text, addresses or
// provider detail, and it says nothing about why an upstream stayed silent.
type StreamPhases struct {
	HeadersSeen bool
	HeadersMS   int64 // set only when HeadersSeen
	FramesSeen  bool  // at least one complete SSE data frame was read
	AuxSeen     bool  // a valid frame carried no reply text (role, usage or finish only)
	TextSeen    bool
	TextMS      int64 // set only when TextSeen; the first validated non-empty delta
	TotalMS     int64
}

type phaseError struct {
	err    error
	phases StreamPhases
}

func (e *phaseError) Error() string { return e.err.Error() }

func (e *phaseError) Unwrap() error { return e.err }

// StreamPhasesOf reports the adapter phases attached to a failed streamed completion. A nil,
// foreign or non-streamed error has none.
func StreamPhasesOf(err error) (StreamPhases, bool) {
	var pe *phaseError
	if errors.As(err, &pe) {
		return pe.phases, true
	}
	return StreamPhases{}, false
}

// Failure classifies why one completion call failed. It never carries a prompt, reply,
// endpoint, key or provider text, so a caller may persist or display the class itself.
type Failure int

const (
	FailureUnknown Failure = iota
	FailureTimeout
	FailureCanceled
	FailureConnection
	FailureStatus
	FailureTruncated
	FailureIncomplete
	FailureInvalidResponse
)

type callError struct {
	failure Failure
	status  int
	msg     string
}

func (e *callError) Error() string { return e.msg }

// FailureOf reports the sanitized class of a completion error and, for FailureStatus, the
// provider HTTP status. Nil and foreign errors are FailureUnknown with status 0.
func FailureOf(err error) (Failure, int) {
	var ce *callError
	if errors.As(err, &ce) {
		return ce.failure, ce.status
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return FailureTimeout, 0
	}
	if errors.Is(err, context.Canceled) {
		return FailureCanceled, 0
	}
	return FailureUnknown, 0
}

type Config struct {
	Catalog string
	BaseURL string
	Model   string
	APIKey  string
}

type OpenAI struct {
	meter        Meter
	modelID      string
	previewEpoch string
	providerID   string
	catalog      []CatalogEntry
	endpoint     string
	// baseURL is the normalized configured service, kept so the one measured draft combination
	// can be recognized without touching any other path.
	baseURL string
	model   string
	key     string
	client  *http.Client
}

// draftThinkingTarget reports the one service and model where a top-level disabled thinking
// block was measured to make a draft stream return a complete V1 inside the 90s bound. It is a
// variable so tests can compare both wire shapes without reaching that service.
var draftThinkingTarget = func(baseURL, model string) bool {
	return baseURL == "https://magpie.home.jimxl.com/v1" && model == "group/deepseek-flash-4.1"
}

// draftThinking selects the extra field for a streamed draft only. Chat, plain text, proposals
// and every other service or model keep their original request bytes.
func (c *OpenAI) draftThinking() bool {
	return draftThinkingTarget(c.baseURL, c.model)
}

var (
	_ Completer       = (*OpenAI)(nil)
	_ StreamCompleter = (*OpenAI)(nil)
)

// NewOpenAI supports non-streaming Chat Completions. It makes no network request.
func NewOpenAI(cfg Config) (*OpenAI, error) {
	catalog, err := ParseCatalog(cfg.Catalog)
	if err != nil {
		return nil, err
	}
	return newOpenAI(cfg, catalog)
}

// NewManagedOpenAI validates the stricter limits for client-managed settings.
func NewManagedOpenAI(cfg Config, catalog []CatalogEntry) (*OpenAI, error) {
	base, err := url.Parse(cfg.BaseURL)
	if err != nil || base.Scheme != "https" || len(cfg.BaseURL) > 2048 ||
		strings.ContainsAny(cfg.BaseURL, "#\\") || len(cfg.Model) > 256 ||
		len(cfg.APIKey) > 4096 || strings.ContainsFunc(cfg.APIKey, func(r rune) bool { return r < ' ' || r == 127 }) ||
		!validCatalog(catalog) {
		return nil, errors.New("invalid managed model settings")
	}
	if port := base.Port(); port != "" || strings.HasSuffix(base.Host, ":") {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 {
			return nil, errors.New("invalid managed model settings")
		}
	}
	return newOpenAI(cfg, slices.Clone(catalog))
}

func newOpenAI(cfg Config, catalog []CatalogEntry) (*OpenAI, error) {
	base, err := url.Parse(cfg.BaseURL)
	if err != nil || base.Hostname() == "" || base.User != nil || base.RawQuery != "" || base.ForceQuery || base.Fragment != "" {
		return nil, errors.New("invalid model base URL")
	}
	local := base.Hostname() == "localhost"
	if ip := net.ParseIP(base.Hostname()); ip != nil {
		local = ip.IsLoopback()
	}
	if base.Scheme != "https" && !(base.Scheme == "http" && local) {
		return nil, errors.New("model endpoint requires HTTPS except on loopback")
	}
	if strings.TrimSpace(cfg.Model) == "" || strings.TrimSpace(cfg.APIKey) == "" || strings.ContainsAny(cfg.APIKey, "\r\n") {
		return nil, errors.New("model and API key are required")
	}
	path := strings.TrimRight(base.Path, "/")
	baseURL := base.Scheme + "://" + base.Host + path
	base.Path = path + "/chat/completions"
	base.RawPath = ""
	return &OpenAI{catalog: catalog, previewEpoch: rand.Text(),
		endpoint: base.String(), baseURL: baseURL, model: cfg.Model, key: cfg.APIKey,
		client: &http.Client{Timeout: DefaultCompletionTimeout, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }},
	}, nil
}

func validateMessages(messages []Message) error {
	if len(messages) == 0 || len(messages) > 200 {
		return errors.New("invalid message count")
	}
	for _, m := range messages {
		if m.Role != "system" && m.Role != "user" && m.Role != "assistant" {
			return errors.New("unsupported message role")
		}
		limit := maxPromptRunes
		if m.Role == "assistant" {
			limit = MaxReplyRunes
		}
		if strings.TrimSpace(m.Content) == "" || !utf8.ValidString(m.Content) || utf8.RuneCountInString(m.Content) > limit {
			return errors.New("invalid message content")
		}
	}
	return nil
}

func (c *OpenAI) Complete(ctx context.Context, messages []Message) (string, error) {
	return c.complete(ctx, messages, 0)
}

// CompleteLimited caps upstream generation as well as the caller's output validation.
// Ordinary chat retains the configured model's existing defaults.
func (c *OpenAI) CompleteLimited(ctx context.Context, messages []Message, maxTokens int) (string, error) {
	if maxTokens < 1 || maxTokens > 4096 {
		return "", errors.New("invalid completion budget")
	}
	return c.complete(ctx, messages, maxTokens)
}
func (c *OpenAI) complete(ctx context.Context, messages []Message, maxTokens int) (text string, err error) {
	if err := validateMessages(messages); err != nil {
		return "", err
	}
	policy, tuning, finished, err := c.begin(ctx, messages)
	if err != nil {
		return "", err
	}
	var usage Usage
	defer func() { finished(usage, err) }()
	payload, err := json.Marshal(struct {
		Model    string    `json:"model"`
		Messages []Message `json:"messages"`
		Stream   bool      `json:"stream"`
		completionControls
	}{c.model, messages, false, controls(policy, tuning, maxTokens)})
	if err != nil {
		return "", errors.New("could not encode model request")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(payload))
	if err != nil {
		return "", errors.New("could not create model request")
	}
	req.Header.Set("Authorization", "Bearer "+c.key)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	client := c.client
	if _, bounded := ctx.Deadline(); bounded {
		// The server supplies a finite per-purpose deadline that covers both headers
		// and body. Do not impose a second short limit on draft generation.
		withDeadline := *client
		withDeadline.Timeout = 0
		client = &withDeadline
	}
	response, err := client.Do(req)
	if err != nil {
		if deadlineErr := completionDeadlineError(ctx, err); deadlineErr != nil {
			return "", deadlineErr
		}
		return "", &callError{FailureConnection, 0, "model connection failed or timed out"}
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return "", &callError{FailureStatus, response.StatusCode, fmt.Sprintf("model returned HTTP %d", response.StatusCode)}
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, 1024*1024+1))
	if err != nil {
		if deadlineErr := completionDeadlineError(ctx, err); deadlineErr != nil {
			return "", deadlineErr
		}
		return "", &callError{FailureConnection, 0, "could not read model response"}
	}
	if len(body) > 1024*1024 {
		return "", &callError{FailureInvalidResponse, 0, "model response exceeds size limit"}
	}
	// Validate the raw bytes first: encoding/json would silently replace bad bytes with U+FFFD.
	if !utf8.Valid(body) {
		return "", &callError{FailureInvalidResponse, 0, "invalid model response encoding"}
	}
	var result struct {
		usageFrame
		Choices []struct {
			Message struct {
				Role      string            `json:"role"`
				Content   string            `json:"content"`
				ToolCalls []json.RawMessage `json:"tool_calls"`
			} `json:"message"`
			FinishReason string `json:"finish_reason"`
		} `json:"choices"`
	}
	if json.Unmarshal(body, &result) != nil {
		return "", &callError{FailureInvalidResponse, 0, "invalid model response"}
	}
	result.appendUsage(&usage)
	if len(result.Choices) != 1 {
		return "", &callError{FailureInvalidResponse, 0, "invalid model response"}
	}
	choice := result.Choices[0]
	if choice.FinishReason != "stop" || len(choice.Message.ToolCalls) > 0 || choice.Message.Role != "assistant" {
		// "length" is the provider's own statement that the reply hit its output limit;
		// it is reported apart from other incomplete replies so a truncated draft is not
		// mistaken for a transport failure.
		if choice.FinishReason == "length" {
			return "", &callError{FailureTruncated, 0, "model output was truncated"}
		}
		return "", &callError{FailureIncomplete, 0, "model did not return a complete text reply"}
	}
	if strings.TrimSpace(choice.Message.Content) == "" {
		return "", &callError{FailureIncomplete, 0, "model returned an empty reply"}
	}
	return choice.Message.Content, nil
}

func completionDeadlineError(ctx context.Context, err error) error {
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return context.DeadlineExceeded
	}
	return nil
}

const maxStreamBody = 4 * 1024 * 1024

// CompleteStream reads an SSE chat-completions stream. It reports each non-empty text
// delta to onDelta and returns the accumulated text only when the stream completed
// normally; a cancelled, truncated or oversized stream is never reported as success.
func (c *OpenAI) CompleteStream(ctx context.Context, messages []Message, onDelta func(delta string) error) (string, error) {
	return c.stream(ctx, messages, func(content string) bool {
		return utf8.RuneCountInString(content) > MaxReplyRunes
	}, onDelta, false)
}

// CompleteStreamBounded streams one reply whose accumulated text may reach limit bytes. It
// exists for callers that must accept a long single result while staying bounded; the bound
// is checked here and the reply is still validated by the caller.
func (c *OpenAI) CompleteStreamBounded(ctx context.Context, messages []Message, limit int, onDelta func(delta string) error) (string, error) {
	if limit <= 0 || limit > maxStreamBody {
		return "", &callError{FailureInvalidResponse, 0, "invalid stream limit"}
	}
	return c.stream(ctx, messages, func(content string) bool { return len(content) > limit }, onDelta, c.draftThinking())
}

// streamRequest is one streamed Chat Completions body. The optional disabled thinking block is
// only set for the measured draft combination, so every other caller sends the original shape.
type streamRequest struct {
	completionControls
	StreamOptions map[string]bool `json:"stream_options,omitempty"`
	Model         string          `json:"model"`
	Messages      []Message       `json:"messages"`
	Stream        bool            `json:"stream"`
	Thinking      *struct {
		Type string `json:"type"`
	} `json:"thinking,omitempty"`
}

func (c *OpenAI) stream(ctx context.Context, messages []Message, overLimit func(string) bool, onDelta func(delta string) error, disabledThinking bool) (text string, err error) {
	if err := validateMessages(messages); err != nil {
		return "", err
	}
	policy, tuning, finished, err := c.begin(ctx, messages)
	if err != nil {
		return "", err
	}
	var usage Usage
	defer func() { finished(usage, err) }()
	body := streamRequest{Model: c.model, Messages: messages, Stream: true,
		completionControls: controls(policy, tuning, 0)}
	if policy.StreamUsage {
		body.StreamOptions = map[string]bool{"include_usage": true}
	}
	if disabledThinking {
		body.Thinking = &struct {
			Type string `json:"type"`
		}{"disabled"}
	}
	payload, err := json.Marshal(body)
	if err != nil {
		return "", errors.New("could not encode model request")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(payload))
	if err != nil {
		return "", errors.New("could not create model request")
	}
	req.Header.Set("Authorization", "Bearer "+c.key)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "text/event-stream")
	client := c.client
	if _, bounded := ctx.Deadline(); bounded {
		withDeadline := *client
		withDeadline.Timeout = 0
		client = &withDeadline
	}
	start := time.Now()
	var phases StreamPhases
	defer func() {
		if err != nil {
			// Attach the adapter-visible stages to whatever this attempt failed with, so the
			// caller can describe the HTTP stage without parsing provider text.
			phases.TotalMS = time.Since(start).Milliseconds()
			err = &phaseError{err: err, phases: phases}
		}
	}()
	response, err := client.Do(req)
	if err != nil {
		if deadlineErr := completionDeadlineError(ctx, err); deadlineErr != nil {
			return "", deadlineErr
		}
		return "", &callError{FailureConnection, 0, "model connection failed or timed out"}
	}
	phases.HeadersSeen, phases.HeadersMS = true, time.Since(start).Milliseconds()
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return "", &callError{FailureStatus, response.StatusCode, fmt.Sprintf("model returned HTTP %d", response.StatusCode)}
	}
	var content strings.Builder
	reader := bufio.NewReader(io.LimitReader(response.Body, maxStreamBody+1))
	read := int64(0)
	finishReason := ""
	// One SSE event is framed by a blank line and may carry several data lines.
	var dataLines []string
	dispatch := func() (bool, error) {
		if len(dataLines) == 0 {
			return false, nil
		}
		raw := strings.Join(dataLines, "\n")
		dataLines = dataLines[:0]
		// A dispatched event is one complete frame. It may still hold no reply text, which is
		// recorded separately so a silent attempt can be described without guessing why.
		phases.FramesSeen = true
		if raw == "[DONE]" {
			return true, nil
		}
		if strings.TrimSpace(raw) == "" {
			return false, nil
		}
		// Validate the raw event bytes first: encoding/json would silently replace bad
		// bytes with U+FFFD, which would let a corrupt stream pass as valid text.
		if !utf8.ValidString(raw) {
			return false, &callError{FailureInvalidResponse, 0, "invalid model stream encoding"}
		}
		var frame usageFrame
		if json.Unmarshal([]byte(raw), &frame) == nil {
			frame.appendUsage(&usage)
		}
		reason, appended, err := consumeChunk(raw)
		if err != nil {
			return false, err
		}
		if appended == "" {
			phases.AuxSeen = true
		}
		if finishReason != "" {
			// The first terminal reason is the verdict and the reply ends with its frame.
			// Text after it would be assembled past completion, so it is refused instead of
			// delivered; a second reason in a completed stream is refused too, because the
			// outcome would otherwise depend on frame order. A stream that already failed
			// on its first reason keeps that reason: a later "stop" cannot erase it.
			if appended != "" || (reason != "" && finishReason == "stop") {
				return false, &callError{FailureInvalidResponse, 0, "model stream continued after completion"}
			}
			return false, nil
		}
		if reason != "" {
			finishReason = reason
		}
		if appended == "" {
			return false, nil
		}
		content.WriteString(appended)
		if !utf8.ValidString(content.String()) {
			return false, &callError{FailureInvalidResponse, 0, "invalid model stream content"}
		}
		if overLimit(content.String()) {
			return false, &callError{FailureInvalidResponse, 0, "model stream exceeds length limit"}
		}
		// Match the final empty-reply check: a delta holding only blanks carries no reply
		// text, so it must not start the first-text clock. The blanks themselves are still
		// appended and delivered unchanged.
		if !phases.TextSeen && strings.TrimSpace(appended) != "" {
			phases.TextSeen, phases.TextMS = true, time.Since(start).Milliseconds()
		}
		if onDelta != nil {
			if err := onDelta(appended); err != nil {
				return false, err
			}
		}
		return false, nil
	}
	stopped := false
	for {
		line, readErr := reader.ReadString('\n')
		read += int64(len(line))
		if read > maxStreamBody {
			return "", &callError{FailureInvalidResponse, 0, "model stream exceeds size limit"}
		}
		if readErr != nil && readErr != io.EOF {
			if deadlineErr := completionDeadlineError(ctx, readErr); deadlineErr != nil {
				return "", deadlineErr
			}
			return "", &callError{FailureConnection, 0, "could not read model stream"}
		}
		// Bytes without a trailing newline are the remains of an unfinished line.
		truncated := line != "" && !strings.HasSuffix(line, "\n")
		if !truncated {
			frame := strings.TrimSuffix(strings.TrimSuffix(line, "\n"), "\r")
			// Only a real blank line ends an event. A line holding blanks or tabs is not
			// blank, so it must not dispatch a frame that is still open. An empty read at
			// EOF must never dispatch whatever is still buffered either.
			if line != "" && frame == "" {
				stop, err := dispatch()
				if err != nil {
					return "", err
				}
				stopped = stop
			} else if data, ok := sseData(frame); ok {
				dataLines = append(dataLines, data)
			}
		}
		if readErr != nil {
			// EOF, or a stream that ended without a blank line: a trailing partial line or an
			// undispatched event is an incomplete stream, never a complete event.
			if truncated || len(dataLines) > 0 {
				return "", &callError{FailureConnection, 0, "incomplete model stream"}
			}
			break
		}
		if stopped {
			break
		}
	}
	if deadlineErr := completionDeadlineError(ctx, nil); deadlineErr != nil {
		return "", deadlineErr
	}
	if finishReason != "stop" {
		if finishReason == "length" {
			return "", &callError{FailureTruncated, 0, "model output was truncated"}
		}
		return "", &callError{FailureIncomplete, 0, "model did not return a complete text reply"}
	}
	text = content.String()
	if strings.TrimSpace(text) == "" {
		return "", &callError{FailureIncomplete, 0, "model returned an empty reply"}
	}
	return text, nil
}

// sseData returns the value of an SSE data line. Blank lines, comments and other
// fields carry no reply text and are ignored.
func sseData(line string) (string, bool) {
	if !strings.HasPrefix(line, "data:") {
		return "", false
	}
	return strings.TrimPrefix(strings.TrimPrefix(line, "data:"), " "), true
}

// consumeChunk decodes one SSE JSON chunk and returns its finish reason and text delta.
func consumeChunk(data string) (string, string, error) {
	var chunk struct {
		Choices []struct {
			Delta struct {
				Role      string            `json:"role"`
				Content   string            `json:"content"`
				ToolCalls []json.RawMessage `json:"tool_calls"`
			} `json:"delta"`
			FinishReason string `json:"finish_reason"`
		} `json:"choices"`
	}
	if json.Unmarshal([]byte(data), &chunk) != nil || len(chunk.Choices) > 1 {
		return "", "", &callError{FailureInvalidResponse, 0, "invalid model stream chunk"}
	}
	if len(chunk.Choices) == 0 {
		// Trailing usage-only chunks are valid and carry no text.
		return "", "", nil
	}
	choice := chunk.Choices[0]
	if len(choice.Delta.ToolCalls) > 0 || (choice.Delta.Role != "" && choice.Delta.Role != "assistant") {
		return "", "", &callError{FailureIncomplete, 0, "model did not return a complete text reply"}
	}
	return choice.FinishReason, choice.Delta.Content, nil
}
