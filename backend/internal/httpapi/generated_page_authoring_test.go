package httpapi

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

const pageBusiness = `var rows = [];
var mode = "";
function show() {
  document.getElementById("list").textContent = rows.map(function (r) { return r.title + ":" + r.pages; }).join(",");
  document.getElementById("total").textContent = String(rows.reduce(function (sum, r) { return sum + r.pages; }, 0));
  document.getElementById("mode").textContent = mode;
}

function init() {
  window.__initCalls = (window.__initCalls || 0) + 1;
  document.getElementById("add").addEventListener("click", function () {
    var title = document.getElementById("title").value.trim();
    var pages = Number(document.getElementById("pages").value);
    if (!title || !(pages > 0)) { document.getElementById("message").textContent = "请输入书名和页数"; return; }
    rows = rows.concat([{ title: title, pages: pages }]);
    document.getElementById("title").value = "";
    show();
  });
}
function render(state) {
  rows = (state.document && state.document.rows) || [];
  mode = state.mode + "/" + state.theme + (state.error ? ":" + state.error : "");
  document.getElementById("mode").textContent = mode;
  show();
}
function buildDocument(state) {
  return rows.length ? { rows: rows } : false;
}`

// TestPageAuthoringMarkerPackagesReversibleWrapper pins the new authoring contract: only
// // abu-page v1 gets the fixed DOM-ready wrapper, its business body is untouched, and the V2
// context strips exactly the injected prefix and suffix.
func TestPageAuthoringMarkerPackagesReversibleWrapper(t *testing.T) {
	bundle, reason := parseDraftOutput(draftOutput(t,
		`<h1>Reading</h1><input id="title"><input id="pages"><button type="button" id="add">add</button><button type="button" id="abu-save">save</button>`,
		"", genPageMark+"\n"+pageBusiness))
	if reason != "" {
		t.Fatalf("page draft rejected: %s", reason)
	}
	final := bundle[2]
	if !strings.HasPrefix(final, genSDKShimV2) || !strings.Contains(final, pageBusiness) {
		t.Fatalf("page bytes do not start with the SDK wrapper plus business code")
	}
	if strings.Contains(final, genPageMark) {
		t.Fatal("authoring marker stayed in the served bytes")
	}
	context := draftSDKContext(final)
	if context != genPageMark+"\n"+pageBusiness {
		t.Fatalf("page context: %q", context)
	}
	if repacked := packageDraftSDK(context); repacked != final {
		t.Fatal("page context round trip changed the served bytes")
	}
	// The wrapper is charged to the same final-byte limit.
	over := strings.Repeat("x", genFileLimit-len(genPagePrefix)-len(genPageSuffix)+1)
	if _, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genPageMark+"\n"+over)); reason != draftRejectFile {
		t.Fatalf("oversized page wrapper: %s", reason)
	}
}

// TestPagePromptDescribesOnlyTheAuthoringContract removes the old raw protocol teaching: the
// model sees three functions and one platform save button, never ports, arrays or old markers.
func TestPagePromptDescribesOnlyTheAuthoringContract(t *testing.T) {
	for _, base := range []*generatedBundle{nil, oldConfirmBundle(t)} {
		job := genJob{Kind: "draft", Name: "阅读记录", Request: "记录书名和页数", BaseVersion: 0}
		if base != nil {
			job.BaseVersion = 1
		}
		system := genPrompt(job, base)[0].Content
		for _, want := range []string{genPageMarkV2, "function init()", "function render(state)", "function buildDocument(state)",
			`id='abu-save'`, `type="button"`, "after the DOM is ready", "natively"} {
			if !strings.Contains(system, want) {
				t.Fatalf("system prompt lost %q: %q", want, system)
			}
		}
		for _, banned := range []string{"abu-generated-v1", "WebMessagePort", `["read"]`, `["propose"`, "Abu.onChange", "Abu.save", "abu-sdk v1", "abu-sdk v2"} {
			if strings.Contains(system, banned) {
				t.Fatalf("system prompt still teaches %q: %q", banned, system)
			}
		}
	}
}

func TestPageWrapperStartsOnlyOnceAndSavesOnce(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("node is not installed")
	}
	bundle, reason := parseDraftOutput(draftOutput(t,
		`<h1>Reading</h1><input id="title"><input id="pages"><button type="button" id="add">add</button><p id="list"></p><p id="total"></p><p id="mode"></p><p id="message"></p><button type="button" id="abu-save">save</button>`,
		"", genPageMark+"\n"+pageBusiness))
	if reason != "" {
		t.Fatalf("packaged draft rejected: %s", reason)
	}
	dir := t.TempDir()
	script := filepath.Join(dir, "app.js")
	if err := os.WriteFile(script, []byte(bundle[2]), 0600); err != nil {
		t.Fatal(err)
	}
	harness, err := filepath.Abs(filepath.Join("testdata", "page_authoring_harness.js"))
	if err != nil {
		t.Fatal(err)
	}
	out, err := exec.Command(node, harness, script).CombinedOutput()
	if err != nil {
		t.Fatalf("page harness failed: %v\n%s", err, out)
	}
	if !strings.Contains(string(out), `"ok":true`) {
		t.Fatalf("page harness output: %s", out)
	}
}

func draftPromptFor(t *testing.T, base *generatedBundle) string {
	t.Helper()
	job := genJob{Kind: "draft", Name: "阅读记录", Request: "记录书名和页数", BaseVersion: 0}
	if base != nil {
		job.BaseVersion = 1
	}
	return promptText(genPrompt(job, base))
}
