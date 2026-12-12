package httpapi

import (
	"fmt"
	"strings"
	"sync"
)

type fakeBrowserSink struct {
	mu        sync.Mutex
	delivered []string
	started   chan struct{}
	gate      chan struct{}
	failure   bool
}

func (s *fakeBrowserSink) DeliverTaskResult(botID, sessionID, taskID, content string) error {
	s.mu.Lock()
	started := s.started
	s.started = nil
	gate := s.gate
	s.mu.Unlock()
	if started != nil {
		close(started)
	}
	if gate != nil {
		<-gate
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failure {
		return fmt.Errorf("temporary delivery failure")
	}
	s.delivered = append(s.delivered, fmt.Sprintf("%s %s %s %s", botID, sessionID, taskID, strings.TrimSpace(content)))
	return nil
}
