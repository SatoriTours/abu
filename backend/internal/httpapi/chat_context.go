package httpapi

import (
	"database/sql"
	"errors"
	"sort"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	chatRecentTurnLimit   = 20
	chatHistoryRuneBudget = 32000
	chatSummaryMaxItems   = 8
	chatSummaryItemRunes  = 160
	chatSummaryFirstTurns = 4
	chatSummaryNearTurns  = 128
)

// chatContextPlan is the bounded model context of one reply request. previous holds whole
// recent turns in chronological order; summary is derived from earlier ordinary user text only.
type chatContextPlan struct {
	previous []Message
	summary  string
	boundary string
}

// chatContextPlan picks the newest whole turns that fit the historical text budget, always
// keeping the immediately preceding turn whole. Untouched older turns plus turns evicted by the
// budget remain eligible for the live early summary.
func (s *chatStore) chatContextPlan(bot, session string, history []Message) (chatContextPlan, error) {
	if len(history) == 0 {
		return chatContextPlan{}, nil
	}
	current := history[len(history)-1]
	boundary := len(history) - 1
	total := 0
	for i := len(history) - 2; i >= 0; i-- {
		m := history[i]
		if m.Document != nil {
			boundary = i
			continue
		}
		cost := utf8.RuneCountInString(m.Content)
		if m.ReplyStatus == "completed" && !m.UsesSource {
			cost += utf8.RuneCountInString(m.Reply)
		}
		if i != len(history)-2 && total+cost > chatHistoryRuneBudget {
			break
		}
		total += cost
		boundary = i
	}
	plan := chatContextPlan{previous: history[boundary : len(history)-1], boundary: history[boundary].ID}
	if len(history) < chatRecentTurnLimit && boundary == 0 {
		return plan, nil
	}
	summary, err := s.earlySummary(bot, session, plan.boundary, current.Content)
	if err != nil {
		return chatContextPlan{}, err
	}
	plan.summary = summary
	return plan, nil
}

// earlySummary queries only the earliest four and most recent 128 turns before the boundary
// through the existing scoped sequence index. It never scans the whole conversation.
func (s *chatStore) earlySummary(bot, session, boundaryID, question string) (string, error) {
	var boundarySeq int64
	err := s.QueryRow("SELECT seq FROM records WHERE kind='message' AND bot=? AND session=? AND id=?", bot, session, boundaryID).Scan(&boundarySeq)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	rows, err := queryRows[Message](s, `WITH early AS NOT MATERIALIZED (
		SELECT seq,data FROM records INDEXED BY scope_page
		WHERE kind='message' AND bot=? AND session=? AND seq<?
	), first AS (
		SELECT seq,data FROM early ORDER BY seq LIMIT ?
	), last AS (
		SELECT seq,data FROM early ORDER BY seq DESC LIMIT ?
	)
	SELECT data FROM (SELECT seq,data FROM first UNION SELECT seq,data FROM last) ORDER BY seq`,
		bot, session, boundarySeq, chatSummaryFirstTurns, chatSummaryNearTurns)
	if err != nil {
		return "", err
	}
	return summarizeChatCandidates(rows, question), nil
}

func summarizeChatCandidates(rows []Message, question string) string {
	list := make([]Message, 0, len(rows))
	seen := map[string]bool{}
	for _, m := range rows {
		if m.UsesSource || !m.lookupTextAllowed() || seen[m.Content] {
			continue
		}
		seen[m.Content] = true
		list = append(list, m)
	}
	if len(list) == 0 {
		return ""
	}
	table := newChatTermTable(question)
	hits := make([]chatMatch, len(list))
	if table.count > 0 {
		seenTerms := make([]uint32, table.count)
		sink := chatCandidateSink{table: &table, seen: seenTerms}
		for i, m := range list {
			sink.epoch++
			sink.text = m.Content
			sink.score, sink.bestWeight, sink.hitAt, sink.hitLen = 0, 0, 0, 0
			sink.bestTerm = ""
			scanChatUnits(m.Content, &sink)
			hits[i] = chatMatch{score: sink.score, at: sink.hitAt, length: sink.hitLen}
		}
	}
	chosen := make([]bool, len(list))
	chosen[0] = true
	if len(list) > 1 {
		chosen[len(list)-1] = true
	}
	if len(list) <= chatSummaryMaxItems {
		for i := range list {
			chosen[i] = true
		}
	} else {
		type scored struct{ index, score int }
		matches := make([]scored, 0, len(list))
		for i := range list {
			if chosen[i] || hits[i].score == 0 {
				continue
			}
			matches = append(matches, scored{i, hits[i].score})
		}
		sort.SliceStable(matches, func(a, b int) bool {
			if matches[a].score != matches[b].score {
				return matches[a].score > matches[b].score
			}
			return matches[a].index < matches[b].index
		})
		for i := 0; i < len(matches) && i < 4; i++ {
			chosen[matches[i].index] = true
		}
		count := 0
		for _, ok := range chosen {
			if ok {
				count++
			}
		}
		lo, hi := 0, len(list)-1
		for count < chatSummaryMaxItems {
			for lo <= hi && chosen[lo] {
				lo++
			}
			if lo > hi {
				break
			}
			chosen[lo] = true
			count++
			lo++
			if count >= chatSummaryMaxItems {
				break
			}
			for hi >= lo && chosen[hi] {
				hi--
			}
			if hi < lo {
				break
			}
			chosen[hi] = true
			count++
			hi--
		}
	}
	lines := make([]string, 0, chatSummaryMaxItems)
	seenLine := map[string]bool{}
	for i, m := range list {
		if !chosen[i] {
			continue
		}
		line := chatSummaryExcerpt(m.Content, hits[i])
		if seenLine[line] {
			continue
		}
		seenLine[line] = true
		lines = append(lines, "• "+line)
	}
	return strings.Join(lines, "\n")
}

func asciiLower(text string) string {
	var b strings.Builder
	changed := false
	for i := 0; i < len(text); i++ {
		c := text[i]
		if c >= 'A' && c <= 'Z' {
			if !changed {
				b.Grow(len(text))
				b.WriteString(text[:i])
				changed = true
			}
			b.WriteByte(c + ('a' - 'A'))
		} else if changed {
			b.WriteByte(c)
		}
	}
	if !changed {
		return text
	}
	return b.String()
}

func isASCIIAlphaNumByte(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
}

var chatStopBigrams = map[string]bool{
	"什么": true, "怎么": true, "这个": true, "那个": true, "我们": true, "你们": true, "他们": true,
	"可以": true, "不是": true, "就是": true, "一下": true, "之前": true, "最近": true, "现在": true,
	"然后": true, "还是": true, "没有": true, "一个": true, "哪些": true, "哪个": true, "多少": true,
	"如何": true, "是否": true, "已经": true, "因为": true, "所以": true, "但是": true, "如果": true,
	"记得": true, "知道": true, "告诉": true, "请问": true, "帮我": true,
}

var chatStopRunes = map[rune]bool{'的': true, '了': true, '是': true, '在': true, '我': true, '有': true, '和': true, '就': true, '不': true, '也': true, '吗': true, '呢': true}

type chatTerm struct {
	index  int
	weight int
	text   string
}

type chatTermTable struct {
	terms map[string]chatTerm
	count int
}

type chatMatch struct {
	score  int
	at     int
	length int
}

type chatTokenSink interface {
	single(start, end, startRune int, r rune)
	bigram(start, end, startRune int)
	trigram(start, end, startRune int)
	ascii(start, end, startRune int)
}

type chatQuerySink struct {
	text  string
	terms map[string]chatTerm
	count int
}

func (s *chatQuerySink) add(term string, weight int) {
	if term == "" || weight <= 0 {
		return
	}
	if old, ok := s.terms[term]; ok {
		if weight > old.weight {
			old.weight = weight
			s.terms[term] = old
		}
		return
	}
	s.terms[term] = chatTerm{index: s.count, weight: weight, text: term}
	s.count++
}

func (s *chatQuerySink) single(start, end, startRune int, r rune) {
	if chatStopRunes[r] {
		return
	}
	s.add(s.text[start:end], 1)
}

func (s *chatQuerySink) bigram(start, end, startRune int) {
	term := s.text[start:end]
	if chatStopBigrams[term] {
		return
	}
	s.add(term, 2)
}

func (s *chatQuerySink) trigram(start, end, startRune int) {
	_, size1 := utf8.DecodeRuneInString(s.text[start:end])
	_, size2 := utf8.DecodeRuneInString(s.text[start+size1 : end])
	if chatStopBigrams[s.text[start:start+size1+size2]] {
		return
	}
	s.add(s.text[start:end], 3)
}

func (s *chatQuerySink) ascii(start, end, startRune int) {
	token := asciiLower(s.text[start:end])
	weight := len(token)
	if weight > 8 {
		weight = 8
	}
	if weight < 2 {
		weight = 2
	}
	s.add(token, weight)
}

type chatCandidateSink struct {
	text       string
	table      *chatTermTable
	seen       []uint32
	epoch      uint32
	score      int
	bestWeight int
	bestTerm   string
	hitAt      int
	hitLen     int
}

func (s *chatCandidateSink) record(info chatTerm, startRune, termLen int) {
	if s.seen[info.index] == s.epoch {
		return
	}
	s.seen[info.index] = s.epoch
	s.score += info.weight
	if info.weight > s.bestWeight || info.weight == s.bestWeight && (s.bestTerm == "" || info.text < s.bestTerm) {
		s.bestWeight = info.weight
		s.bestTerm = info.text
		s.hitAt = startRune
		s.hitLen = termLen
	}
}

func (s *chatCandidateSink) single(start, end, startRune int, _ rune) {
	if info, ok := s.table.terms[s.text[start:end]]; ok {
		s.record(info, startRune, 1)
	}
}

func (s *chatCandidateSink) bigram(start, end, startRune int) {
	if info, ok := s.table.terms[s.text[start:end]]; ok {
		s.record(info, startRune, 2)
	}
}

func (s *chatCandidateSink) trigram(start, end, startRune int) {
	if info, ok := s.table.terms[s.text[start:end]]; ok {
		s.record(info, startRune, 3)
	}
}

func (s *chatCandidateSink) ascii(start, end, startRune int) {
	raw := s.text[start:end]
	n := end - start
	if info, ok := s.table.terms[raw]; ok {
		s.record(info, startRune, n)
		return
	}
	hasUpper := false
	for i := 0; i < n; i++ {
		if raw[i] >= 'A' && raw[i] <= 'Z' {
			hasUpper = true
			break
		}
	}
	if !hasUpper {
		return
	}
	var buf [64]byte
	if n <= len(buf) {
		for i := 0; i < n; i++ {
			c := raw[i]
			if c >= 'A' && c <= 'Z' {
				c += 'a' - 'A'
			}
			buf[i] = c
		}
		if info, ok := s.table.terms[string(buf[:n])]; ok {
			s.record(info, startRune, n)
		}
		return
	}
	if info, ok := s.table.terms[asciiLower(raw)]; ok {
		s.record(info, startRune, n)
	}
}

func newChatTermTable(question string) chatTermTable {
	sink := chatQuerySink{text: question, terms: map[string]chatTerm{}}
	scanChatUnits(question, &sink)
	return chatTermTable{terms: sink.terms, count: sink.count}
}

// scanChatUnits is the single tokenizer shared by question terms and candidate scans. It emits
// original byte/rune spans for standalone Han characters, Han bigrams/trigrams, and ASCII
// alphanumeric tokens without allocating per candidate.
func scanChatUnits[S chatTokenSink](text string, sink S) {
	inHan := false
	runLen := 0
	runStartByte, runStartRune := 0, 0
	var firstRune rune
	prev1Start, prev2Start := 0, 0
	prev1Rune, prev2Rune := 0, 0
	runeIdx := 0
	i := 0
	for i < len(text) {
		b := text[i]
		if b < utf8.RuneSelf {
			if inHan {
				if runLen == 1 {
					sink.single(runStartByte, i, runStartRune, firstRune)
				}
				inHan = false
			}
			if isASCIIAlphaNumByte(b) {
				start := i
				for i < len(text) && text[i] < utf8.RuneSelf && isASCIIAlphaNumByte(text[i]) {
					i++
				}
				n := i - start
				allDigits := true
				for j := start; j < i; j++ {
					if text[j] < '0' || text[j] > '9' {
						allDigits = false
						break
					}
				}
				if n >= 2 || allDigits {
					sink.ascii(start, i, runeIdx)
				}
				runeIdx += n
				continue
			}
			i++
			runeIdx++
			continue
		}
		r, size := utf8.DecodeRuneInString(text[i:])
		if unicode.Is(unicode.Han, r) {
			if !inHan {
				inHan = true
				runLen = 0
				runStartByte = i
				runStartRune = runeIdx
				firstRune = r
			}
			if runLen >= 1 {
				sink.bigram(prev1Start, i+size, prev1Rune)
			}
			if runLen >= 2 {
				sink.trigram(prev2Start, i+size, prev2Rune)
			}
			prev2Start, prev2Rune = prev1Start, prev1Rune
			prev1Start, prev1Rune = i, runeIdx
			runLen++
			i += size
			runeIdx++
			continue
		}
		if inHan {
			if runLen == 1 {
				sink.single(runStartByte, i, runStartRune, firstRune)
			}
			inHan = false
		}
		i += size
		runeIdx++
	}
	if inHan && runLen == 1 {
		sink.single(runStartByte, i, runStartRune, firstRune)
	}
}

func chatSummaryExcerpt(text string, hit chatMatch) string {
	if utf8.RuneCountInString(text) <= chatSummaryItemRunes {
		return text
	}
	if hit.length > 0 {
		return clipAroundRunes([]rune(text), hit.at, hit.length, chatSummaryItemRunes)
	}
	return clipped(text, chatSummaryItemRunes)
}

func clipAroundRunes(runes []rune, at, termLen, limit int) string {
	if len(runes) <= limit {
		return string(runes)
	}
	if limit < 3 {
		return clipped(string(runes), limit)
	}
	usable := limit - 2
	if termLen > usable {
		termLen = usable
	}
	if at < 0 {
		at = 0
	}
	if at > len(runes) {
		at = len(runes)
	}
	start := at - (usable-termLen)/2
	if start < 0 {
		start = 0
	}
	end := start + usable
	if end > len(runes) {
		end = len(runes)
		start = end - usable
		if start < 0 {
			start = 0
		}
	}
	if end < at+termLen {
		end = at + termLen
		if end > len(runes) {
			end = len(runes)
		}
		start = end - usable
		if start < 0 {
			start = 0
		}
	}
	var b strings.Builder
	if start > 0 {
		b.WriteRune('…')
	}
	b.WriteString(string(runes[start:end]))
	if end < len(runes) {
		b.WriteRune('…')
	}
	return b.String()
}
