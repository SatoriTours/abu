package httpapi

import (
	"strings"
	"unicode"
	"unicode/utf8"
)

// groupMentionNames snapshots only live assignments, outside the group mutex.
func (h *Household) groupMentionNames(owner groupPerson, refs []groupBot) map[string]string {
	names := make(map[string]string, len(refs))
	if len(refs) == 0 {
		return names
	}
	bots := h.groupBotStore(owner)
	if bots == nil {
		return names
	}
	bots.mu.RLock()
	defer bots.mu.RUnlock()
	for _, bot := range bots.records {
		if bots.pendingDeleteID == bot.ID {
			continue
		}
		for _, ref := range refs {
			if ref.ID == bot.ID && ref.Birth == bot.Birth {
				names[bot.ID] = strings.TrimSpace(bot.Name)
				break
			}
		}
	}
	return names
}

func mentionBoundary(r rune) bool {
	return unicode.IsSpace(r) || strings.ContainsRune(",，、。！？!?;；:：()（）[]【】{}｛｝<>《》“”‘’「」『』\"'…—–.", r)
}

func mentionEnd(rest string) bool {
	if rest == "" {
		return true
	}
	first, n := utf8.DecodeRuneInString(rest)
	if first == '.' && len(rest) > n {
		next, _ := utf8.DecodeRuneInString(rest[n:])
		// A dot within a handle or domain is part of that token.
		return mentionBoundary(next)
	}
	return mentionBoundary(first)
}

// quotedMailboxEnd finds the closing quote of an email local part. Only an
// unescaped closing quote next to the domain's @ makes the quoted text a mailbox.
func quotedMailboxEnd(rest string) int {
	escaped := false
	for i, r := range rest {
		if r == '"' && !escaped {
			domain, ok := strings.CutPrefix(rest[i+1:], "@")
			first, _ := utf8.DecodeRuneInString(domain)
			if ok && (unicode.IsLetter(first) || unicode.IsDigit(first) || first == '[') {
				return i + 1
			}
			break
		}
		escaped = r == '\\' && !escaped
	}
	return 0
}

func groupMentions(text string, names map[string]string) map[string]bool {
	targets := make(map[string]bool)
	skip := 0
	quoted, escaped := false, false
	for i, marker := range text {
		if marker == '"' && !escaped {
			if !quoted {
				if end := quotedMailboxEnd(text[i+1:]); end > 0 {
					skip = max(skip, i+1+end)
				}
			}
			quoted = !quoted
		}
		escaped = marker == '\\' && !escaped
		if i < skip || (marker != '@' && marker != '＠') {
			continue
		}
		if i != 0 {
			prev, _ := utf8.DecodeLastRuneInString(text[:i])
			if !mentionBoundary(prev) || prev == '"' && !quoted {
				continue
			}
		}
		start := i + utf8.RuneLen(marker)
		rest := text[start:]
		if strings.HasPrefix(rest, "[") {
			if end := strings.IndexByte(rest, ']'); end >= 0 {
				if id := rest[1:end]; taskIDPattern.MatchString(id) {
					if _, ok := names[id]; ok {
						targets[id] = true
					}
				}
				skip = start + end + 1
			} else {
				// An unfinished picker token is never a named mention.
				break
			}
			continue
		}
		var longest, matches int
		var picked string
		for id, name := range names {
			if len(name) < longest || name == "" || !strings.HasPrefix(rest, name) {
				continue
			}
			if len(name) > longest {
				longest, matches, picked = len(name), 0, id
			}
			matches++
		}
		// Never fall back to a shorter name if the longest prefix continues
		// into another word. Duplicate names require the explicit ID.
		if longest > 0 {
			skip = start + longest
			if matches == 1 && mentionEnd(rest[longest:]) {
				targets[picked] = true
			}
		}
	}
	return targets
}

// Braces identify an account, while square brackets identify a BOT.
func groupPersonMentioned(text, username string) bool {
	for i, marker := range text {
		if marker != '@' && marker != '＠' {
			continue
		}
		if i > 0 {
			prev, _ := utf8.DecodeLastRuneInString(text[:i])
			if !mentionBoundary(prev) {
				continue
			}
		}
		if rest, ok := strings.CutPrefix(text[i+utf8.RuneLen(marker):], "{"+username+"}"); ok && mentionEnd(rest) {
			return true
		}
	}
	return false
}
