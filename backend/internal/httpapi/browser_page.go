package httpapi

import (
	"context"
	"errors"
	"sync"
)

func (b *Browser) identityGate(identityID string) *sync.Mutex {
	b.gateMu.Lock()
	defer b.gateMu.Unlock()
	if b.gates == nil {
		b.gates = map[string]*sync.Mutex{}
	}
	gate, ok := b.gates[identityID]
	if !ok {
		gate = &sync.Mutex{}
		b.gates[identityID] = gate
	}
	return gate
}

// resetPage creates a fresh tab and closes every other tab, then verifies that only the new
// target remains. The caller holds the session action gate.
func (b *Browser) resetPage(ctx context.Context, session *browserSession, targetURL string) (string, error) {
	target, err := session.runtime.NewTab(ctx, targetURL)
	if err != nil {
		return "", err
	}
	tabs, err := session.runtime.ListTabs(ctx)
	if err != nil {
		return "", err
	}
	for _, tab := range tabs {
		if tab.TargetID == target || tab.TargetID == "" {
			continue
		}
		if err := session.runtime.CloseTab(ctx, tab.TargetID); err != nil {
			return "", err
		}
	}
	tabs, err = session.runtime.ListTabs(ctx)
	if err != nil {
		return "", err
	}
	if len(tabs) != 1 || tabs[0].TargetID != target {
		return "", errors.New("browser page isolation could not be verified")
	}
	if err := session.runtime.SelectTab(ctx, target); err != nil {
		return "", err
	}
	return target, nil
}

// prepareTaskPage gives one task its own tab. A resumed waiting task keeps its existing tab;
// every other task starts from a new tab and cannot see a previous page, history or popup.
func (b *Browser) prepareTaskPage(ctx context.Context, session *browserSession, taskID string) error {
	b.mu.Lock()
	sameTask := session.pageTask == taskID && session.pageTab != ""
	pageTab := session.pageTab
	b.mu.Unlock()
	if sameTask {
		if err := session.runtime.SelectTab(ctx, pageTab); err == nil {
			return nil
		}
	}
	url := "about:blank"
	if current, err := session.runtime.CurrentURL(ctx); err == nil {
		if _, ok := b.readOnlyAdapter(current); ok {
			url = current
		}
	}
	target, err := b.resetPage(ctx, session, url)
	if err != nil {
		b.quarantineSession(session, "page_cleanup_failed")
		return err
	}
	b.mu.Lock()
	session.pageTab = target
	session.pageTask = taskID
	session.pageError = ""
	b.mu.Unlock()
	return nil
}

// cleanupTaskPage closes the task tab and all popups, then creates a clean manual page. The
// identity is not released to queued work until this succeeds.
func (b *Browser) cleanupTaskPage(ctx context.Context, session *browserSession) error {
	b.mu.Lock()
	pageTask := session.pageTask
	b.mu.Unlock()
	if pageTask != "" {
		b.forgetGoogleTarget(pageTask)
	}
	target, err := b.resetPage(ctx, session, "about:blank")
	b.mu.Lock()
	defer b.mu.Unlock()
	if err != nil {
		b.quarantineSessionLocked(session, "page_cleanup_failed")
		return err
	}
	session.pageTab = target
	session.pageTask = ""
	session.pageError = ""
	return nil
}

func (b *Browser) quarantineSession(session *browserSession, code string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.quarantineSessionLocked(session, code)
}

func (b *Browser) quarantineSessionLocked(session *browserSession, code string) {
	b.stopHandoverTimerLocked(session)
	session.pageTask = ""
	session.pageTab = ""
	session.pageError = code
	session.holder = "quarantined"
	session.token = ""
	session.taskID = ""
	session.generation++
}
