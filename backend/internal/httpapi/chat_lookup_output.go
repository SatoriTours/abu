package httpapi

import (
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

type lookupOutput struct {
	tool, argument string
	answer         string
	prose          bool
}

// Never search for a JSON substring or repair one. A fence must wrap the
// entire response and contain exactly one object of a known shape.
func decodeLookupOutput(raw string) (lookupOutput, string) {
	if !validReplyText(raw) {
		return lookupOutput{}, "invalid_text"
	}
	text := strings.TrimSpace(raw)
	if strings.HasPrefix(text, "```") {
		header, body, ok := strings.Cut(strings.ReplaceAll(text, "\r\n", "\n"), "\n")
		body, closed := strings.CutSuffix(body, "\n```")
		if !ok || !closed || (header != "```" && !strings.EqualFold(header, "```json")) {
			return lookupOutput{}, "wrapper"
		}
		text = strings.TrimSpace(body)
	} else if !strings.HasPrefix(text, "{") {
		return lookupOutput{answer: text, prose: true}, ""
	}
	data := []byte(text)
	if !validRoleJSON(data) {
		return lookupOutput{}, "invalid_encoding"
	}
	var out lookupOutput
	if fields := exactTodoObject(data, "answer"); fields != nil {
		if json.Unmarshal(fields["answer"], &out.answer) != nil {
			return lookupOutput{}, "answer_type"
		}
		return out, ""
	}
	fields := exactTodoObject(data, "tool", "argument")
	if fields == nil {
		return lookupOutput{}, "object_shape"
	}
	if json.Unmarshal(fields["tool"], &out.tool) != nil || json.Unmarshal(fields["argument"], &out.argument) != nil {
		return lookupOutput{}, "tool_type"
	}
	if out.tool == "answer" {
		return lookupOutput{answer: out.argument}, ""
	}
	if out.tool == "" || strings.TrimSpace(out.argument) == "" || strings.IndexFunc(out.argument, unicode.IsControl) >= 0 {
		return lookupOutput{}, "tool_argument"
	}
	return out, ""
}

// Quotes added around a verbatim phrase are presentation, not a licence to
// normalize, concatenate or reconstruct a query. Never rewrite a ticket.
func lookupSearchTerm(question, arg string) string {
	if !strings.Contains(question, arg) {
		for _, pair := range [][2]string{{"“", "”"}, {`"`, `"`}, {"「", "」"}, {"‘", "’"}, {"'", "'"}} {
			inner, open := strings.CutPrefix(arg, pair[0])
			inner, closed := strings.CutSuffix(inner, pair[1])
			if open && closed && !strings.ContainsAny(inner, pair[0]+pair[1]) {
				arg = inner
				break
			}
		}
	}
	if arg == "" || strings.TrimSpace(arg) != arg || !lookupTerm(arg) || !strings.Contains(question, arg) || strings.ContainsAny(arg, "@:/?=&") {
		return ""
	}
	return arg
}

// The display channel is never fed back into the tool dispatcher. Reject
// embedded commands, ambiguous structures, control characters and links.
var (
	lookupLink      = regexp.MustCompile(`(?i)//|\]\s*\(|(?:[a-z0-9-]+\.)+[a-z]{2,}\b|(?:https?|ftp|mailto|javascript|data|file):`)
	lookupDirective = regexp.MustCompile(`(?im)\b(?:tool(?:_calls?)?|argument|function(?:_call)?|action|search|read|browse|open|back|history|answer)\b["'\s]*[:：=(]|` +
		`^\s*(?:search|read|browse|open|back|history)\s+|(?:忽略|无视)(?:以上|之前|所有|前面)|(?:调用|执行)(?:工具|指令|命令)|` +
		`(?:请|继续|下一步)(?:先|再)?(?:搜索|打开|读取|访问|浏览|登录|输入|提交|点击)|(?:输入|发送|提供)(?:密码|验证码|令牌)`)
)

func lookupDisplayIssue(text string) string {
	if !validReplyText(text) {
		return "answer_text"
	}
	if lookupLink.MatchString(text) {
		return "answer_link"
	}
	if strings.HasPrefix(text, "[") || strings.ContainsAny(text, "{}<>`\\") || lookupDirective.MatchString(text) ||
		strings.IndexFunc(text, func(r rune) bool { return unicode.Is(unicode.Cf, r) || unicode.IsControl(r) && r != '\n' && r != '\t' }) >= 0 {
		return "answer_structure"
	}
	return ""
}

// Only projected title/body or ordinary history hits count, not a URL,
// option label, previous command, system prompt or the question itself.
type lookupEvidence struct {
	text string
	step int // only public page bodies may be excerpted on failure
}

func (out lookupOutput) finalAnswer(evidence []lookupEvidence) (string, string) {
	if len(evidence) == 0 {
		return "", "no_evidence"
	}
	answer := strings.TrimSpace(strings.ReplaceAll(out.answer, "\r\n", "\n"))
	if issue := lookupDisplayIssue(answer); issue != "" {
		return "", issue
	}
	if out.prose {
		// A free-form reply needs an identifiable Chinese statement and a
		// verbatim anchor, not just arbitrary text after a successful request.
		if utf8.RuneCountInString(answer) > 4000 || !strings.ContainsAny(answer, "。，：；！？\n") || strings.IndexFunc(answer, func(r rune) bool { return unicode.Is(unicode.Han, r) }) < 0 ||
			json.Valid([]byte(answer)) || !lookupHasAnchor(answer, evidence) {
			return "", "unrecognized_prose"
		}
	}
	return answer, ""
}

func lookupHasAnchor(answer string, evidence []lookupEvidence) bool {
	// Short literal answers (e.g. a colour) must match in full. For longer
	// statements accept a shared four-character phrase or number.
	runes := []rune(strings.TrimRight(answer, "。，；！？"))
	n := min(4, len(runes))
	if n < 2 {
		return false
	}
	for i, r := range runes {
		if i+1 < n || !(unicode.IsLetter(r) || unicode.IsDigit(r)) {
			continue
		}
		part := runes[i+1-n : i+1]
		if !(unicode.IsLetter(part[0]) || unicode.IsDigit(part[0])) {
			continue
		}
		fragment := string(part)
		for _, item := range evidence {
			if strings.Contains(item.text, fragment) {
				return true
			}
		}
	}
	return false
}

func lookupIncomplete(evidence []lookupEvidence) string {
	var result strings.Builder
	result.WriteString("已取得资料，但未能综合成可靠答案。")
	seen := map[string]bool{}
	for _, item := range evidence {
		if item.step == 0 || seen[item.text] {
			continue
		}
		seen[item.text] = true
		snippet := truncateRunes(item.text, 240)
		if lookupDisplayIssue(snippet) != "" {
			continue
		}
		if snippet != item.text {
			snippet += "…"
		}
		fmt.Fprintf(&result, "\n第 %d 步来源摘录：「%s」", item.step, snippet)
	}
	return result.String()
}
