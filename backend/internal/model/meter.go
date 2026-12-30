package model

import (
	"context"
	"strings"
	"unicode/utf8"
)

type Inference struct {
	Temperature *float64 `json:"temperature,omitempty"`
	MaxOutput   int      `json:"maxOutput,omitempty"`
	Reasoning   string   `json:"reasoning,omitempty"`
}

func (v Inference) Valid() bool {
	return (v.Temperature == nil || *v.Temperature >= 0 && *v.Temperature <= 2) &&
		v.MaxOutput >= 0 && v.MaxOutput <= 32768 &&
		(v.Reasoning == "" || v.Reasoning == "low" || v.Reasoning == "medium" || v.Reasoning == "high")
}

type CallScope struct {
	Owner, Role, Session, Group, Kind string
	Inference                         Inference
}

type callScopeKey struct{}

func WithCall(ctx context.Context, scope CallScope) context.Context {
	if scope.Owner == "" {
		prior, _ := ctx.Value(callScopeKey{}).(CallScope)
		scope.Owner = prior.Owner
	}
	return context.WithValue(ctx, callScopeKey{}, scope)
}

type CallInfo struct {
	CallScope
	ModelID, Model, Service string
	EstimatedInput          int
	HasImage                bool
}

type CallPolicy struct {
	StreamUsage      bool `json:"streamUsage"`
	Temperature      bool `json:"temperature"`
	Reasoning        bool `json:"reasoning"`
	CompletionTokens bool `json:"completionTokens"`
}

type Usage struct {
	Input, Output *int64
	Model         string
}

type Meter interface {
	Begin(CallInfo) (CallPolicy, func(Usage, string), error)
}

func (c *OpenAI) WithMeter(m Meter, id string) *OpenAI {
	copy := *c
	copy.meter, copy.modelID = m, id
	return &copy
}

type usageObserverKey struct{}

func ObserveUsage(ctx context.Context, observer func(Usage)) context.Context {
	return context.WithValue(ctx, usageObserverKey{}, observer)
}

func (c *OpenAI) begin(ctx context.Context, messages []Message) (CallPolicy, Inference, func(Usage, error), error) {
	scope, _ := ctx.Value(callScopeKey{}).(CallScope)
	report := func(usage Usage) Usage {
		if strings.Contains(usage.Model, c.key) {
			usage.Model = ""
		}
		if observe, ok := ctx.Value(usageObserverKey{}).(func(Usage)); ok {
			observe(usage)
		}
		return usage
	}
	if c.meter == nil {
		return CallPolicy{}, scope.Inference, func(usage Usage, _ error) { report(usage) }, nil
	}
	info := CallInfo{CallScope: scope, ModelID: c.modelID, Model: c.model, Service: c.baseURL}
	for _, m := range messages {
		info.EstimatedInput += 4 + utf8.RuneCountInString(m.Content)
		info.HasImage = info.HasImage || m.ImageURL != ""
	}
	policy, finish, err := c.meter.Begin(info)
	if err != nil {
		return CallPolicy{}, Inference{}, nil, err
	}
	return policy, scope.Inference, func(usage Usage, err error) {
		state := "completed"
		if ctx.Err() != nil {
			state = "cancelled"
		} else if err != nil {
			state = "failed"
		}
		finish(report(usage), state)
	}, nil
}

type completionControls struct {
	Temperature         *float64 `json:"temperature,omitempty"`
	MaxTokens           int      `json:"max_tokens,omitempty"`
	MaxCompletionTokens int      `json:"max_completion_tokens,omitempty"`
	Reasoning           string   `json:"reasoning_effort,omitempty"`
}

func controls(policy CallPolicy, tuning Inference, limit int) completionControls {
	if tuning.MaxOutput > 0 && (limit == 0 || tuning.MaxOutput < limit) {
		limit = tuning.MaxOutput
	}
	var result completionControls
	if policy.CompletionTokens {
		result.MaxCompletionTokens = limit
	} else {
		result.MaxTokens = limit
	}
	if policy.Temperature {
		result.Temperature = tuning.Temperature
	}
	if policy.Reasoning {
		result.Reasoning = tuning.Reasoning
	}
	return result
}

type usageFrame struct {
	Model string `json:"model"`
	Usage *struct {
		Input  *int64 `json:"prompt_tokens"`
		Output *int64 `json:"completion_tokens"`
	} `json:"usage"`
}

func (frame usageFrame) appendUsage(out *Usage) {
	if len(frame.Model) <= 256 && strings.TrimSpace(frame.Model) != "" &&
		!strings.ContainsAny(frame.Model, "\r\n\x00") {
		out.Model = frame.Model
	}
	if frame.Usage == nil {
		return
	}
	if v := frame.Usage.Input; v != nil && *v >= 0 && *v <= 10000000 {
		out.Input = v
	}
	if v := frame.Usage.Output; v != nil && *v >= 0 && *v <= 10000000 {
		out.Output = v
	}
}
