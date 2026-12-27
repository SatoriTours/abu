package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

const reliabilityEntry = `<!doctype html><link rel="stylesheet" href="./app.css"><input id="entry"><button type="button" id="stage">Add</button><p id="summary"></p><p id="message"></p><button type="button" id="abu-save">Save</button><script src="./app.js"></script>`

func TestGeneratedPageEntryBoundaries(t *testing.T) {
	js := genPageMarkV2 + "\r\n" + pageSkeletonBusiness
	for _, tc := range []struct{ name, entry, source, want string }{
		{"valid", reliabilityEntry, js, ""},
		{"blank-author-body", reliabilityEntry, genPageMarkV2 + "\n ", draftRejectScript},
		{"wrong-script", strings.Replace(reliabilityEntry, "./app.js", "./other.js", 1), js, draftRejectAssets},
		{"non-executable-script", strings.Replace(reliabilityEntry, "<script", `<script type="application/json"`, 1), js, draftRejectAssets},
		{"missing-css", strings.Replace(reliabilityEntry, "./app.css", "./other.css", 1), js, draftRejectAssets},
		{"wrong-save-type", strings.Replace(reliabilityEntry, `type="button" id="abu-save"`, `type="submit" id="abu-save"`, 1), js, draftRejectSave},
		{"duplicate-id", reliabilityEntry + `<div id="abu-save"></div>`, js, draftRejectSave},
		{"inert-save", strings.Replace(reliabilityEntry, `<button type="button" id="abu-save">Save</button>`,
			`<template><button type="button" id="abu-save">Save</button></template>`, 1), js, draftRejectSave},
		{"legacy", "<p>Legacy entry</p>", genPageMark + "\n" + pageSkeletonBusiness, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got, reason := parseDraftOutput(draftOutput(t, tc.entry, "", tc.source))
			if reason != tc.want {
				t.Fatalf("entry rejection = %q, want %q", reason, tc.want)
			}
			if reason == "" && packageDraftSDK(draftSDKContext(got[2])) != got[2] {
				t.Fatal("rebuilding the modification context changed packaged bytes")
			}
		})
	}
}

const expenseBusiness = `let snapshot, staged = [];
const field = id => document.getElementById(id);
function rows() {
  const confirmed = snapshot.document.expenses || [];
  return confirmed.concat(staged.filter(row => !confirmed.some(old => old.id === row.id)));
}
function draw() {
  const visible = rows();
  field("summary").textContent = visible.reduce((sum, row) => sum + row.cents, 0) + SUMMARY_SUFFIX;
}
function init() {
  field("stage").addEventListener("click", () => {
    const value = Number(field("entry").value);
    if (!Number.isSafeInteger(value) || value <= 0) { field("message").textContent = "Invalid"; return; }
    staged.push({ id: "expense-" + snapshot.revision + "-" + staged.length, cents: value, base: snapshot.revision });
    field("message").textContent = "";
    draw();
  });
}
function render(state) {
  snapshot = state;
  if (state.mode === "online" && !state.error && !state.localDraft) {
    staged = staged.filter(row => !((state.document.expenses || []).some(old =>
      old.id === row.id && old.cents === row.cents && state.revision > row.base)));
  }
  draw();
}
function buildDocument(state) {
  if (!staged.length) return false;
  return { ...state.document, expenses: rows().map(({ id, cents }) => ({ id, cents })) };
}`

const habitBusiness = `let snapshot, marked = new Map();
const field = id => document.getElementById(id);
function days() {
  return [...new Set([...(snapshot.document.days || []), ...marked.keys()])].sort();
}
function draw() {
  const visible = days();
  field("summary").textContent = visible.length + SUMMARY_SUFFIX;
}
function init() {
  field("stage").addEventListener("click", () => {
    const date = field("entry").value;
    if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) { field("message").textContent = "Invalid"; return; }
    if (!days().includes(date)) marked.set(date, snapshot.revision);
    field("message").textContent = "";
    draw();
  });
}
function render(state) {
  snapshot = state;
  if (state.mode === "online" && !state.error && !state.localDraft) {
    for (const [date, base] of marked) {
      if (state.revision > base && (state.document.days || []).includes(date)) marked.delete(date);
    }
  }
  draw();
}
function buildDocument(state) {
  return marked.size ? { ...state.document, days: days() } : false;
}`

func TestGeneratedPageReliability(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("node is required for the trusted page fixture")
	}
	for _, tc := range []struct {
		app, business, v1, v2, input, initial, expected, staged, preview string
		base                                                             int
	}{
		{"expense", expenseBusiness, `" cents"`, `" cents / " + visible.length + " expenses"`,
			"725", `"expenses":[{"id":"seed","cents":450}]`, `"expenses":[{"id":"seed","cents":450},{"id":"expense-1-0","cents":725}]`,
			"1175 cents / 2 expenses", "725 cents / 1 expenses", 0},
		{"habit", habitBusiness, `" days"`, `" days checked in"`, "2026-12-27", `"days":["2026-12-26"]`,
			`"days":["2026-12-26","2026-12-27"]`, "2 days checked in", "1 days checked in", 1},
	} {
		t.Run(tc.app, func(t *testing.T) {
			dir := t.TempDir()
			g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
			bundle := func(suffix string) string {
				return draftOutput(t, reliabilityEntry, "body{color:#123}", genPageMarkV2+"\n"+strings.ReplaceAll(tc.business, "SUMMARY_SUFFIX", suffix))
			}
			v1Output, v2Output := bundle(tc.v1), bundle(tc.v2)
			var calls atomic.Int32
			var promptIssue atomic.Bool
			provider := taskProviderFunc(func(_ context.Context, messages []model.Message) (string, error) {
				calls.Add(1)
				system := messages[0].Content
				switch {
				case strings.Contains(system, "explicitly requested repair"):
					hint := "valid JSON escapes"
					if tc.base != 0 {
						hint = "real type=button"
					}
					if !strings.Contains(system, hint) || strings.Contains(promptText(messages), "private-model-output") {
						promptIssue.Store(true)
					}
					if tc.base == 0 {
						return v1Output, nil
					}
					return v2Output, nil
				case strings.Contains(promptText(messages), "break this draft"):
					if tc.base == 0 {
						return "private-model-output", nil
					}
					return strings.Replace(v2Output, "abu-save", "private-model-output", 1), nil
				case strings.Contains(promptText(messages), "change summary"):
					if !strings.Contains(promptText(messages), genPageMarkV2+"\nlet snapshot") ||
						strings.Contains(promptText(messages), "fixed helper injected") {
						promptIssue.Store(true)
					}
					return v2Output, nil
				default:
					return v1Output, nil
				}
			})
			api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, 2*time.Second, 2*time.Second, nil, g)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { stopTaskAPI(t, api) })
			app := "gen-" + tc.app
			path := "/api/generated-apps/" + app
			drafts := "/api/app-drafts"
			generatedCall(t, g, "POST", drafts+"/missing/repair", testToken, `{"id":"fixed"}`, 404)
			create := func(id, request string, base int) {
				generatedCall(t, g, "POST", drafts, testToken, fmt.Sprintf(
					`{"id":%q,"botId":"abu","appId":%q,"name":%q,"request":%q,"baseVersion":%d}`,
					id, app, tc.app, request, base), 201)
			}
			publish := func(id string, version int) generatedJobView {
				view := journeyReady(t, g, id)
				body := fmt.Sprintf(`{"hash":%q,"expectedVersion":%d,"expectedRevision":%d}`, view.Hash, version, version)
				generatedCall(t, g, "POST", drafts+"/"+id+"/publish", testToken, body, 200)
				return view
			}
			repair := func() {
				before := calls.Load()
				create("failed", "break this draft", tc.base)
				failed := waitGeneratedTerminal(t, g, "failed")
				want := "invalid_generated_output_outer"
				if tc.base != 0 {
					want = "invalid_generated_output_save"
				}
				if failed.Status != "failed" || failed.Error != "invalid_generated_output" || failed.Manifest != nil || failed.Hash != "" {
					t.Fatalf("failed draft: %+v", failed)
				}
				body := generatedCall(t, g, "GET", drafts+"/failed", testToken, "", 200)
				if strings.Contains(body, "private-model-output") {
					t.Fatal("failed job leaked model response")
				}
				var details struct{ Code, Hint string }
				body = generatedCall(t, g, "GET", drafts+"/failed/repair", testToken, "", 200)
				if err := json.Unmarshal([]byte(body), &details); err != nil || details.Code != want ||
					details.Hint != draftRepairHint(want) || strings.Contains(body, "private-model-output") {
					t.Fatalf("unexpected repair details: %s (%v)", body, err)
				}
				generatedCall(t, g, "GET", drafts+"/failed/assets/app.js", testToken, "", 404)
				generatedCall(t, g, "POST", drafts+"/failed/publish", testToken, fmt.Sprintf(
					`{"hash":%q,"expectedVersion":%d,"expectedRevision":%d}`, strings.Repeat("a", 64), tc.base, tc.base), 409)
				generatedCall(t, g, "POST", drafts+"/failed/repair", testToken, `{"id":"failed"}`, 400)
				generatedCall(t, g, "POST", drafts+"/failed/repair", testToken, `{"id":"fixed","appId":"gen-other"}`, 400)
				generatedCall(t, g, "POST", drafts+"/failed/repair", testToken, `{"id":"fixed"}`, 201)
				generatedCall(t, g, "POST", drafts+"/failed/repair", testToken, `{"id":"fixed"}`, 200)
				generatedCall(t, g, "POST", drafts, testToken, fmt.Sprintf(
					`{"id":"fixed","botId":"abu","appId":%q,"name":%q,"request":"break this draft","baseVersion":%d}`,
					app, tc.app, tc.base), 409)
				publish("fixed", tc.base)
				generatedCall(t, g, "POST", drafts+"/fixed/repair", testToken, `{"id":"another"}`, 409)
				if calls.Load() != before+2 {
					t.Fatalf("request/repair model calls: %d to %d", before, calls.Load())
				}
			}
			if tc.base == 0 {
				repair()
			} else {
				create("version-one", "create habit check-in", 0)
				publish("version-one", 0)
			}
			data := path + "/data"
			session := journeySession(t, g, app)
			generatedCall(t, g, "GET", "/api/generated-apps/gen-other/data", session, "", 403)
			expired := g.tokens.signToken(app, time.Now().Add(-time.Second))
			generatedCall(t, g, "GET", data, expired, "", 401)
			generatedCall(t, g, "POST", drafts+"/failed/repair", session, `{"id":"forbidden"}`, 401)
			save := func(id string, base int, document string, status int) string {
				return generatedCall(t, g, "PUT", data, session, fmt.Sprintf(
					`{"mutationId":%q,"baseRevision":%d,"document":%s}`, id, base, document), status)
			}
			initial := save("seed", 0, "{"+tc.initial+"}", 200)
			oldJS := generatedCall(t, g, "GET", path+"/versions/1/assets/app.js", testToken, "", 200)
			if tc.base == 0 {
				create("version-two", "change summary", 1)
				publish("version-two", 1)
			} else {
				repair()
			}
			if got := generatedCall(t, g, "GET", data, session, "", 200); got != initial {
				t.Fatalf("generation or publish changed data: %s", got)
			}
			if calls.Load() != 3 || promptIssue.Load() {
				t.Fatalf("model calls=%d prompt issue=%t", calls.Load(), promptIssue.Load())
			}
			stopTaskAPI(t, api)
			asset := path + "/versions/2/assets/"
			js := generatedCall(t, g, "GET", asset+"app.js", testToken, "", 200)
			trusted, reason := parseDraftOutput(v2Output)
			if reason != "" || js != trusted[2] || js == oldJS {
				t.Fatal("version 2 did not serve the expected synthetic bytes")
			}
			html := generatedCall(t, g, "GET", asset+"index.html", testToken, "", 200)
			conflict := save("concurrent", 1, "{"+tc.initial+`,"note":"concurrent"}`, 200)
			fixture := map[string]any{
				"script": js, "html": html, "initial": json.RawMessage(initial), "conflict": json.RawMessage(conflict),
				"firstDocument": json.RawMessage("{" + tc.expected + "}"),
				"confirmed":     json.RawMessage(`{"revision":3,"document":{` + tc.expected + `,"note":"concurrent"}}`),
				"input":         tc.input, "staged": tc.staged, "stored": tc.staged, "preview": tc.preview,
			}
			input, err := json.Marshal(fixture)
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, node, filepath.Join("testdata", "page_reliability_harness.js"))
			cmd.Stdin = strings.NewReader(string(input))
			out, err := cmd.CombinedOutput()
			if err != nil {
				t.Fatalf("page fixture: %v\n%s", err, out)
			}
			var proposals [2][3]json.RawMessage
			if err := json.Unmarshal(out, &proposals); err != nil {
				t.Fatal(err)
			}
			save("stale", 1, string(proposals[0][2]), 409)
			if got := generatedCall(t, g, "GET", data, session, "", 200); got != conflict {
				t.Fatalf("conflict changed the snapshot: %s", got)
			}
			written := save("confirmed", 2, string(proposals[1][2]), 200)
			if strings.TrimSpace(written) != string(fixture["confirmed"].(json.RawMessage)) {
				t.Fatalf("confirmed HTTP snapshot differs from the reopened page fixture: %s", written)
			}
			if retry := save("confirmed", 2, string(proposals[1][2]), 200); retry != written {
				t.Fatal("a repeated confirmation changed data")
			}
			generatedCall(t, g, "PUT", path+"/active", testToken, `{"id":"rollback","version":1,"expectedRevision":2}`, 200)
			if got := generatedCall(t, g, "GET", path+"/versions/1/assets/app.js", testToken, "", 200); got != oldJS {
				t.Fatal("rollback did not retain prior JS bytes")
			}
			if got := generatedCall(t, g, "GET", data, journeySession(t, g, app), "", 200); got != written {
				t.Fatalf("rollback/reopen changed confirmed data: %s", got)
			}
			if calls.Load() != 3 {
				t.Fatalf("load or save called the model, total=%d", calls.Load())
			}
		})
	}
}
