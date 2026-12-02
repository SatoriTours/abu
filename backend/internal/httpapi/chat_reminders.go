package httpapi

import (
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"
)

var reminderTime = regexp.MustCompile(`^(每(?:周|星期)[一二三四五六日天1-7]?|今天|明天|后天|[0-9]{4}-[0-9]{2}-[0-9]{2})?\s*(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上)?\s*([0-9一二两三四五六七八九十零]{1,3})(?:(?:点|时)(半|[零一二两三四五六七八九十0-9]{1,3}分?)?|[:：]([0-9]{2}))`)

type reminderDraft struct {
	Content   string `json:"content"`
	Frequency string `json:"frequency"`
	LocalTime string `json:"localTime,omitempty"`
	Weekday   int    `json:"weekday,omitempty"`
	RunAt     string `json:"runAt,omitempty"`
}

func clockNumber(v string) int {
	if n, e := strconv.Atoi(v); e == nil {
		return n
	}
	v = strings.ReplaceAll(v, "两", "二")
	digits := []rune("零一二三四五六七八九")
	digit := func(x string) int {
		for i, d := range digits {
			if x == string(d) {
				return i
			}
		}
		return -1
	}
	a, b, tens := strings.Cut(v, "十")
	if !tens {
		if strings.HasPrefix(v, "零") && len([]rune(v)) == 2 {
			return digit(strings.TrimPrefix(v, "零"))
		}
		return digit(v)
	}
	n := 1
	if a != "" {
		n = digit(a)
		if n <= 0 {
			return -1
		}
	}
	u := 0
	if b != "" {
		u = digit(b)
		if u < 0 {
			return -1
		}
	}
	return n*10 + u
}
func parseReminder(text string, at time.Time) reminderDraft {
	prefix, tail, has := strings.Cut(strings.TrimSpace(text), "提醒")
	d := reminderDraft{Content: text, Frequency: "once"}
	expr := strings.TrimSpace(prefix)
	post := false
	if has {
		d.Content = strings.TrimSpace(strings.TrimPrefix(tail, "我"))
		if expr == "" {
			expr = d.Content
			post = true
		}
	}
	if strings.HasPrefix(expr, "每周") || strings.HasPrefix(expr, "每星期") {
		d.Frequency = "weekly"
	}
	m := reminderTime.FindStringSubmatch(expr)
	if m == nil {
		return d
	}
	rest := strings.TrimSpace(strings.TrimPrefix(expr, m[0]))
	if !post && rest != "" {
		return d
	}
	if post {
		d.Content = rest
	}
	hour := clockNumber(m[3])
	min := 0
	switch {
	case m[5] != "":
		min = clockNumber(m[5])
	case m[4] == "半":
		min = 30
	case m[4] != "":
		min = clockNumber(strings.TrimSuffix(m[4], "分"))
	}
	if hour < 0 || hour > 23 || min < 0 || min > 59 {
		return d
	}
	if m[2] != "" {
		if hour > 12 {
			return d
		}
		switch m[2] {
		case "下午", "傍晚", "晚上":
			if hour < 12 {
				hour += 12
			}
		case "中午":
			if hour == 1 || hour == 2 {
				hour += 12
			} else if hour != 11 && hour != 12 {
				return d
			}
		case "凌晨":
			if hour == 12 {
				hour = 0
			}
		}
	} else if m[5] == "" && hour >= 1 && hour <= 12 {
		return d
	}
	d.LocalTime = fmt.Sprintf("%02d:%02d", hour, min)
	if d.Frequency == "weekly" {
		day := strings.TrimPrefix(strings.TrimPrefix(m[1], "每星期"), "每周")
		if day == "日" || day == "天" {
			d.Weekday = 7
		} else {
			n := clockNumber(day)
			if n >= 1 && n <= 7 {
				d.Weekday = n
			}
		}
		return d
	}
	day := at
	switch m[1] {
	case "今天":
	case "明天":
		day = at.AddDate(0, 0, 1)
	case "后天":
		day = at.AddDate(0, 0, 2)
	case "":
		return d
	default:
		var e error
		day, e = time.ParseInLocation("2006-01-02", m[1], at.Location())
		if e != nil {
			return d
		}
	}
	wall := time.Date(day.Year(), day.Month(), day.Day(), hour, min, 0, 0, day.Location())
	if wall.Hour() == hour && wall.Minute() == min && wall.Day() == day.Day() && wall.After(at) {
		d.RunAt = stamp(wall)
	}
	return d
}
func (s *chatStore) reminderDraft(w http.ResponseWriter, r *http.Request) {
	in, ok := extensionBody(w, r, "botId", "sessionId", "id", "timeZone")
	if !ok {
		return
	}
	if in.TimeZone == "" || len(in.TimeZone) > 128 || in.TimeZone == "Local" || strings.Contains(in.TimeZone, "..") {
		apiError(w, 400, "invalid_plan")
		return
	}
	loc, e := time.LoadLocation(in.TimeZone)
	if e != nil {
		apiError(w, 400, "invalid_plan")
		return
	}
	s.scoped(w, in.BotID, in.SessionID, func(Bot) {
		m, ok := s.message(w, in.BotID, in.SessionID, in.ID)
		if !ok {
			return
		}
		at, e := time.Parse(time.RFC3339Nano, m.CreatedAt)
		if m.ReminderPlanID == "" || e != nil {
			apiError(w, 409, "invalid_plan")
			return
		}
		d := parseReminder(m.Content, at.In(loc))
		writeJSON(w, 200, struct {
			reminderDraft
			BotID     string `json:"botId"`
			SessionID string `json:"sessionId"`
			ID        string `json:"id"`
		}{d, m.BotID, m.SessionID, m.ID})
	})
}
