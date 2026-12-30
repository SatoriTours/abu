package httpapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"sort"
	"strings"
	"time"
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
	chatSummaryMatchItems = 4
	chatSummaryScanTime   = 4 * time.Second
	chatSummaryBatchSize  = 16
)

// chatContextPlan is the bounded model context of one reply request. previous holds whole
// recent turns in chronological order; summary is derived from earlier ordinary user text only.
type chatContextPlan struct {
	previous []Message
	boundary string
}

// chatContextPlan picks the newest whole turns that fit the historical text budget, always
// keeping the immediately preceding turn whole. Untouched older turns plus turns evicted by the
// budget remain eligible for the live early summary.
func planChatContext(history []Message) chatContextPlan {
	if len(history) == 0 {
		return chatContextPlan{}
	}
	boundary := len(history) - 1
	total := 0
	for i := len(history) - 2; i >= 0; i-- {
		m := history[i]
		if m.Document != nil || m.Forwarded {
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
	plan := chatContextPlan{previous: history[boundary : len(history)-1]}
	if len(history) >= chatRecentTurnLimit || boundary > 0 {
		plan.boundary = history[boundary].ID
	}
	return plan
}

type chatRecall struct {
	bot, session, version, boundary, question string
}

func recallContext(r *http.Request) (context.Context, func()) {
	ctx, cancel := context.WithCancel(r.Context())
	stop := context.AfterFunc(syncLogin(r), cancel)
	return ctx, func() {
		stop()
		cancel()
	}
}

// Only consume recall after rechecking the session version under the normal
// account and role locks. Each batch returns the SQLite connection before scoring.
func (s *chatStore) earlySummary(parent context.Context, recall chatRecall) (string, error) {
	ctx, cancel := context.WithTimeout(parent, chatSummaryScanTime)
	defer cancel()

	var before int64
	err := s.QueryRowContext(ctx, "SELECT seq FROM records WHERE kind='message' AND bot=? AND session=? AND id=?",
		recall.bot, recall.session, recall.boundary).Scan(&before)
	if errors.Is(err, sql.ErrNoRows) || ctx.Err() != nil {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	ascending, err := s.prepareChatRecallBatch(ctx, false)
	if err != nil {
		if ctx.Err() != nil {
			return "", nil
		}
		return "", err
	}
	defer ascending.Close()
	first, err := chatRecallBatch(ctx, ascending, recall, 0, before, chatSummaryFirstTurns)
	if err != nil {
		if ctx.Err() != nil {
			return "", nil
		}
		return "", err
	}
	if len(first) == 0 {
		return "", nil
	}
	after := first[len(first)-1].seq
	var last []chatRecallRow
	descending, err := s.prepareChatRecallBatch(ctx, true)
	if err != nil && ctx.Err() == nil {
		return "", err
	}
	if descending != nil {
		defer descending.Close()
	}
	for len(last) < chatSummaryNearTurns && ctx.Err() == nil {
		limit := min(chatSummaryBatchSize, chatSummaryNearTurns-len(last))
		batch, err := chatRecallBatch(ctx, descending, recall, after, before, limit)
		if err != nil {
			if ctx.Err() != nil {
				break
			}
			return "", err
		}
		last = append(last, batch...)
		if len(batch) < limit {
			break
		}
		before = batch[len(batch)-1].seq
	}
	if len(last) > 0 {
		before = last[len(last)-1].seq
	}
	slices.Reverse(last)
	candidates := make([]Message, 0, len(first)+len(last)+chatSummaryMatchItems)
	appendEdges := func(rows []chatRecallRow) error {
		for _, row := range rows {
			if parent.Err() != nil {
				break
			}
			message, err := row.eligibleMessage()
			if err != nil {
				return err
			}
			if message.Content != "" {
				candidates = append(candidates, message)
			}
		}
		return nil
	}
	if err := appendEdges(first); err != nil {
		return "", err
	}
	middleAt := len(candidates)
	if err := appendEdges(last); err != nil {
		return "", err
	}
	if len(last) == chatSummaryNearTurns && ctx.Err() == nil {
		middle, err := earlyMiddleMatches(ctx, ascending, recall, after, before, candidates)
		if err != nil {
			return "", err
		}
		candidates = slices.Insert(candidates, middleAt, middle...)
	}
	if parent.Err() != nil {
		return "", nil
	}
	return summarizeChatCandidates(candidates, recall.question), nil
}

type chatRecallRow struct {
	seq int64
	raw string
}

func (row chatRecallRow) eligibleMessage() (Message, error) {
	var message Message
	if err := json.Unmarshal([]byte(row.raw), &message); err != nil {
		return Message{}, err
	}
	if message.UsesSource || !message.lookupTextAllowed() {
		return Message{}, nil
	}
	return message, nil
}

func (s *chatStore) prepareChatRecallBatch(ctx context.Context, newest bool) (*sql.Stmt, error) {
	order := " ASC"
	if newest {
		order = " DESC"
	}
	// A prepared statement can borrow the sole connection on each page without
	// recompiling the SQL or reserving the connection between pages.
	return s.PrepareContext(ctx, `SELECT seq,data FROM records INDEXED BY scope_page
		WHERE kind='message' AND bot=? AND session=? AND seq>? AND seq<?
		ORDER BY seq`+order+` LIMIT ?`)
}

func chatRecallBatch(ctx context.Context, stmt *sql.Stmt, recall chatRecall, after, before int64, limit int) ([]chatRecallRow, error) {
	rows, err := stmt.QueryContext(ctx, recall.bot, recall.session, after, before, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	batch := make([]chatRecallRow, 0, limit)
	for rows.Next() {
		var row chatRecallRow
		if err := rows.Scan(&row.seq, &row.raw); err != nil {
			return nil, err
		}
		batch = append(batch, row)
	}
	return batch, rows.Err()
}

func earlyMiddleMatches(ctx context.Context, ascending *sql.Stmt, recall chatRecall, after, before int64, edges []Message) ([]Message, error) {
	table := newChatTermTable(recall.question)
	if len(table.terms) == 0 {
		return nil, nil
	}
	duplicates := make(map[string]bool, len(edges))
	for _, edge := range edges {
		if edge.lookupTextAllowed() {
			duplicates[edge.Content] = true
		}
	}
	type match struct {
		text  string
		score int
		seq   int64
	}
	var best []match
	sink := chatCandidateSink{table: &table, seen: make([]uint32, table.count)}
	for ctx.Err() == nil && after < before {
		batch, err := chatRecallBatch(ctx, ascending, recall, after, before, chatSummaryBatchSize)
		if err != nil {
			if ctx.Err() != nil {
				break
			}
			return nil, err
		}
		for _, row := range batch {
			if ctx.Err() != nil {
				break
			}
			if !recallContainsTerm(table, row.raw) {
				continue
			}
			message, err := row.eligibleMessage()
			if err != nil {
				return nil, err
			}
			text := message.Content
			if text == "" || duplicates[text] || slices.ContainsFunc(best, func(m match) bool { return m.text == text }) {
				continue
			}
			hit := sink.match(text)
			if hit.score == 0 {
				continue
			}
			insert := len(best)
			for i, m := range best {
				if hit.score > m.score {
					insert = i
					break
				}
			}
			if insert < chatSummaryMatchItems {
				best = slices.Insert(best, insert, match{text, hit.score, row.seq})
				best = best[:min(len(best), chatSummaryMatchItems)]
			}
		}
		if len(batch) < chatSummaryBatchSize {
			break
		}
		after = batch[len(batch)-1].seq
	}
	sort.Slice(best, func(i, j int) bool { return best[i].seq < best[j].seq })
	out := make([]Message, 0, len(best))
	for _, m := range best {
		out = append(out, Message{Content: m.text})
	}
	return out, nil
}

// Search raw rows before decoding. Escaped Unicode can hide a term in raw
// JSON, so those rows always go through normal decoding and scoring.
func recallContainsTerm(table chatTermTable, raw string) bool {
	if len(table.terms) > 16 || strings.Contains(raw, `\u`) {
		return true
	}
	for term := range table.terms {
		if strings.Contains(raw, term) || isASCIIAlphaNumByte(term[0]) && recallContainsFoldedASCII(raw, term) {
			return true
		}
	}
	return false
}

func recallContainsFoldedASCII(raw, term string) bool {
	for pivot := 0; pivot < len(term); pivot++ {
		lower := term[pivot]
		if lower < 'a' || lower > 'z' {
			continue
		}
		for _, letter := range [2]byte{lower, lower - ('a' - 'A')} {
			for next := pivot; next < len(raw); {
				index := strings.IndexByte(raw[next:], letter)
				if index < 0 {
					break
				}
				at := next + index - pivot
				if at+len(term) <= len(raw) && strings.EqualFold(raw[at:at+len(term)], term) {
					return true
				}
				next += index + 1
			}
		}
		break
	}
	return false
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
			hits[i] = sink.match(m.Content)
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
		for i := 0; i < len(matches) && i < chatSummaryMatchItems; i++ {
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

func (s *chatCandidateSink) match(text string) chatMatch {
	s.epoch++
	s.text = text
	s.score, s.bestWeight, s.hitAt, s.hitLen = 0, 0, 0, 0
	s.bestTerm = ""
	scanChatUnits(text, s)
	return chatMatch{score: s.score, at: s.hitAt, length: s.hitLen}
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
