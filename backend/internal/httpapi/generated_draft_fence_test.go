package httpapi

import (
	"context"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"abu.local/backend/internal/model"
)

const fenceJSON = `{"index.html":"<h1>Fenced</h1>","app.css":"body{color:blue}","app.js":"/* app */"}`

// TestDraftOutputAcceptsBareObjectOrOneFence pins that one clearly delimited Markdown json
// fence is unwrapped, that the decoded files are byte-identical to the bare object, and that
// nothing else about the reply is rewritten.
func TestDraftOutputAcceptsBareObjectOrOneFence(t *testing.T) {
	bare, ok := parseGeneratedOutput(fenceJSON)
	if !ok {
		t.Fatal("bare object rejected")
	}
	want := [3]string{"<h1>Fenced</h1>", "body{color:blue}", "/* app */"}
	if bare != want {
		t.Fatalf("bare=%q", bare)
	}
	for _, tc := range []struct{ name, output string }{
		{"lf", "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60"},
		{"crlf", "\x60\x60\x60json\r\n" + fenceJSON + "\r\n\x60\x60\x60"},
		{"crlf-trailing-newline", "\x60\x60\x60json\r\n" + fenceJSON + "\r\n\x60\x60\x60\r\n"},
		{"outer-whitespace", "\n\t \x60\x60\x60json\t\n" + fenceJSON + "\n \x60\x60\x60 \t\n\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got, ok := parseGeneratedOutput(tc.output)
			if !ok {
				t.Fatalf("clean fence rejected: %q", tc.output)
			}
			if got != want {
				t.Fatalf("files changed: %q", got)
			}
		})
	}
}

// TestDraftOutputRejectsEverythingElse keeps the strict contract: no searching for JSON inside
// prose, no second block, no repair, no partial object.
func TestDraftOutputRejectsEverythingElse(t *testing.T) {
	for _, tc := range []struct{ name, output string }{
		{"prose-before", "Here is the app:\n\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60"},
		{"prose-after", "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60\nEnjoy!"},
		{"two-blocks", "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60\n\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60"},
		{"unclosed-fence", "\x60\x60\x60json\n" + fenceJSON},
		{"other-language", "\x60\x60\x60javascript\n" + fenceJSON + "\n\x60\x60\x60"},
		{"inline-fence", "\x60\x60\x60json" + fenceJSON + "\x60\x60\x60"},
		{"truncated", "\x60\x60\x60json\n" + strings.TrimSuffix(fenceJSON, "}") + "\n\x60\x60\x60"},
		{"array", "[]"},
		{"string", "\"text\""},
		{"trailing-text", fenceJSON + " done"},
		{"extra-key", `{"index.html":"a","app.css":"b","app.js":"c","publish":true}`},
		{"missing-key", `{"index.html":"a","app.css":"b"}`},
		{"duplicate-key", `{"index.html":"a","app.css":"b","app.js":"c","app.js":"d"}`},
		{"null-value", `{"index.html":"a","app.css":"b","app.js":null}`},
		{"wrong-type", `{"index.html":1,"app.css":"b","app.js":"c"}`},
		{"blank-html", `{"index.html":"  ","app.css":"b","app.js":"c"}`},
		{"empty-file-too-large", `{"index.html":"a","app.css":"b","app.js":"` + strings.Repeat("x", genFileLimit+1) + `"}`},
		{"bad-unicode", "\x60\x60\x60json\n{\"index.html\":\"\\ud800\",\"app.css\":\"b\",\"app.js\":\"c\"}\n\x60\x60\x60"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, ok := parseGeneratedOutput(tc.output); ok {
				t.Fatalf("accepted %q", tc.name)
			}
		})
	}
}

// TestGeneratedDraftPublishesFromOneFence proves the real worker accepts a fenced reply and
// that the stored resources are exactly the decoded values.
func TestGeneratedDraftPublishesFromOneFence(t *testing.T) {
	fenced := "\x60\x60\x60json\r\n" + fenceJSON + "\r\n\x60\x60\x60\r\n"
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { return fenced, nil })
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, time.Second, time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	create := func(id, app, request string) {
		body := `{"id":"` + id + `","botId":"abu","appId":"` + app + `","name":"Fixture","request":"` + request + `","baseVersion":0}`
		generatedCall(t, g, "POST", "/api/app-drafts", testToken, body, 201)
	}
	create("fenced", "gen-fenced", "fenced draft")
	ready := waitGeneratedTerminal(t, g, "fenced")
	if ready.Status != "ready" || ready.Manifest == nil {
		t.Fatalf("fenced draft: %+v", ready)
	}
	if got := generatedCall(t, g, "GET", "/api/app-drafts/fenced/assets/index.html", testToken, "", 200); got != "<h1>Fenced</h1>" {
		t.Fatalf("index.html=%q", got)
	}
	if got := generatedCall(t, g, "GET", "/api/app-drafts/fenced/assets/app.js", testToken, "", 200); got != "/* app */" {
		t.Fatalf("app.js=%q", got)
	}
	generatedCall(t, g, "POST", "/api/app-drafts/fenced/publish", testToken,
		`{"hash":"`+ready.Hash+`","expectedVersion":0,"expectedRevision":0}`, 200)
}

// TestGeneratedDraftRejectsTwoBlocksAndLogsFixedCategory keeps a rejected draft out of the
// resource store and reports one fixed category without any reply text.
func TestGeneratedDraftRejectsTwoBlocksAndLogsFixedCategory(t *testing.T) {
	double := "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60\n\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60"
	provider := taskProviderFunc(func(context.Context, []model.Message) (string, error) { return double, nil })
	var logs lockedBuffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	dir := t.TempDir()
	g := NewGenerated(filepath.Join(dir, "generated.json"), testToken, nil)
	api, err := newTaskAPI(filepath.Join(dir, "tasks.json"), testToken, provider, time.Second, time.Second, nil, g)
	if err != nil {
		t.Fatal(err)
	}
	defer stopTaskAPI(t, api)
	body := `{"id":"two","botId":"abu","appId":"gen-two","name":"Fixture","request":"two blocks","baseVersion":0}`
	generatedCall(t, g, "POST", "/api/app-drafts", testToken, body, 201)
	if j := waitGeneratedTerminal(t, g, "two"); j.Status != "failed" || j.Error != "invalid_generated_output" || j.Manifest != nil {
		t.Fatalf("two blocks: %+v", j)
	}
	generatedCall(t, g, "GET", "/api/app-drafts/two/assets/index.html", testToken, "", 404)
	if got := generatedCall(t, g, "POST", "/api/app-drafts/two/publish", testToken,
		`{"hash":"`+strings.Repeat("a", 64)+`","expectedVersion":0,"expectedRevision":0}`, 409); !strings.Contains(got, "draft_not_ready") {
		t.Fatal(got)
	}
	lines := 0
	for _, line := range strings.Split(logs.String(), "\n") {
		if !strings.Contains(line, "generated draft output rejected") {
			continue
		}
		lines++
		if !strings.Contains(line, "reason=outer") {
			t.Fatalf("line=%q", line)
		}
	}
	if lines != 1 {
		t.Fatalf("rejection lines=%d: %q", lines, logs.String())
	}
	for _, banned := range []string{"index.html", "app.css", "Fenced", "\\x60"} {
		if strings.Contains(logs.String(), banned) {
			t.Fatalf("log leaked %q", banned)
		}
	}
}
