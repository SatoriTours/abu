package httpapi

import (
	"bytes"
	"encoding/json"
	"slices"
)

// Part of messages.json: commands + messages, deleted sessions + grants, and role purges
// must each commit or roll back in one replacement. Absent in pre-feature snapshots.
type chatExtras struct {
	Memories []savedMemory      `json:"memories,omitempty"`
	Grants   []collabGrant      `json:"grants,omitempty"`
	Runs     []CollaborationRun `json:"runs,omitempty"`
}

func (x *chatExtras) empty() bool { return len(x.Memories)+len(x.Grants)+len(x.Runs) == 0 }
func (x *chatExtras) dropSession(bot, session string) {
	x.Grants = slices.DeleteFunc(slices.Clone(x.Grants), func(g collabGrant) bool { return g.BotID == bot && (session == "" || g.SessionID == session) })
	x.Runs = slices.DeleteFunc(slices.Clone(x.Runs), func(r CollaborationRun) bool { return r.BotID == bot && (session == "" || r.SessionID == session) })
}
func (x *chatExtras) dropOwner(bot string) bool {
	n := len(x.Memories) + len(x.Grants) + len(x.Runs)
	x.dropSession(bot, "")
	x.Memories = slices.DeleteFunc(slices.Clone(x.Memories), func(m savedMemory) bool { return m.BotID == bot })
	return n != len(x.Memories)+len(x.Grants)+len(x.Runs)
}
func (x *chatExtras) load(raw []byte, bots *Bots, sessions map[[2]string]bool) bool {
	// This private subdocument is only written by the Go store. Reject missing, duplicate,
	// null, unknown or mis-cased fields rather than decoding damaged grants as authorization.
	var compact bytes.Buffer
	if json.Compact(&compact, raw) != nil || json.Unmarshal(raw, x) != nil {
		return false
	}
	canonical, err := json.Marshal(x)
	if err != nil || !bytes.Equal(canonical, compact.Bytes()) {
		return false
	}
	if len(x.Memories) > memoryReceiptLimit || len(x.Runs) > maxAccountRuns || len(x.Grants) > botCapacity*maxSessionsPerBot {
		return false
	}
	memIDs := map[[2]string]bool{}
	active := map[string]int{}
	for _, m := range x.Memories {
		key := [2]string{m.BotID, m.ID}
		if _, ok := bots.lookup(m.BotID); !ok || !taskIDPattern.MatchString(m.ID) || memIDs[key] || m.Revision < 1 || m.Revision > maxBotRevision {
			return false
		}
		if m.Text == "" {
			if m.Shared || m.Revision < 2 || m.CreationHash != "" {
				return false
			}
		} else {
			if !boundedText(m.Text, 512) || !validCreationHash(m.CreationHash) {
				return false
			}
			active[m.BotID]++
			if active[m.BotID] > memoryLimit {
				return false
			}
		}
		memIDs[key] = true
	}
	grants := map[[2]string]collabGrant{}
	for _, g := range x.Grants {
		key := [2]string{g.BotID, g.SessionID}
		if _, ok := bots.lookup(g.BotID); !ok || (g.SessionID != defaultSessionID && !sessions[key]) || grants[key].Revision != 0 || g.Revision < 1 || g.Revision > maxBotRevision || g.Enabled != (g.Revision%2 == 1) {
			return false
		}
		grants[key] = g
	}
	ids := map[runKey]bool{}
	counts := map[[2]string]int{}
	running := map[[2]string]bool{}
	for _, r := range x.Runs {
		key := [2]string{r.BotID, r.SessionID}
		g, ok := grants[key]
		counts[key]++
		if !ok || counts[key] > maxSessionRuns || !taskIDPattern.MatchString(r.ID) || ids[r.key()] || !boundedText(r.Task, maxCollabText) || r.Steps == nil || len(r.Steps) > maxCollabHops {
			return false
		}
		ids[r.key()] = true
		prev := r.BotID
		seen := map[string]bool{prev: true}
		for _, step := range r.Steps {
			if step.From != prev || !taskIDPattern.MatchString(step.To) || seen[step.To] || !boundedText(step.Instruction, maxCollabText) {
				return false
			}
			seen[step.To] = true
			prev = step.To
		}
		if r.Status != "completed" && r.Result != "" {
			return false
		}
		switch r.Status {
		case "running":
			if !g.Enabled || running[key] || r.Error != "" {
				return false
			}
			running[key] = true
		case "completed":
			if len(r.Steps) == 0 || !boundedText(r.Result, maxCollabText) || r.Error != "" {
				return false
			}
		case "cancelled":
			if r.Error != "" && r.Error != "grant_revoked" {
				return false
			}
		case "interrupted":
			if r.Error != "" {
				return false
			}
		case "failed":
			if !slices.Contains([]string{"time_limit", "model_failed", "invalid_model_output", "dispatch_required", "invalid_recipient", "dispatch_cycle", "hop_limit"}, r.Error) {
				return false
			}
		default:
			return false
		}
	}
	return len(running) <= maxAccountWorkers
}
