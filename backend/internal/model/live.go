package model

import (
	"context"
	"errors"
	"sync/atomic"
)

// Live publishes immutable model adapters to existing spaces without restarting their workers.
type Live struct {
	current atomic.Pointer[Completer]
}

func (l *Live) Store(provider Completer) {
	l.current.Store(&provider)
}

// Snapshot pins the adapter (including its optional capabilities) for one operation.
func Snapshot(provider Completer) Completer {
	if live, ok := provider.(*Live); ok {
		if current := live.current.Load(); current != nil {
			return *current
		}
		return nil
	}
	return provider
}

func (l *Live) Complete(ctx context.Context, messages []Message) (string, error) {
	if provider := Snapshot(l); provider != nil {
		return provider.Complete(ctx, messages)
	}
	return "", errors.New("model is not configured")
}
