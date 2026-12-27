package httpapi

import (
	"strings"
	"testing"
)

const pageSkeletonBusiness = `function init() { document.getElementById("add").addEventListener("click", function () {}); }
function render(state) { document.getElementById("mode").textContent = state.mode; }
function buildDocument(state) { return { rows: [] }; }`

const oldConfirmFormBusiness = `document.getElementById("form").addEventListener("submit", function (event) {
  event.preventDefault();
  if (!window.confirm("save?")) return;
  Abu.save({ count: 2 });
});`

// TestPagePromptContractForNewDraft pins the authoring contract the model sees: three functions,
// one platform save button, no raw bridge and no page-side confirmation.
func TestPagePromptContractForNewDraft(t *testing.T) {
	system := draftPromptFor(t, nil)
	for _, want := range []string{genPageMarkV2, "function init()", "function render(state)", "function buildDocument(state)",
		`id='abu-save'`, `type="button"`, "native", "in-page message"} {
		if !strings.Contains(system, want) {
			t.Fatalf("prompt lost %q: %q", want, system)
		}
	}
	for _, banned := range []string{"Abu.onChange", "Abu.save", "abu-generated-v1", "WebMessagePort", "abu-sdk v1", "abu-sdk v2"} {
		if strings.Contains(system, banned) {
			t.Fatalf("prompt still teaches %q", banned)
		}
	}
}

// TestPagePromptKeepsOldVersionForRevision proves a revision keeps the published bytes untouched
// and still receives the same three-function contract, even when the old version used a form and
// a web confirm.
func TestPagePromptKeepsOldVersionForRevision(t *testing.T) {
	base, reason := parseDraftOutput(draftOutput(t, `<h1>Reading</h1><form id="form"><button>save</button></form>`, "", oldConfirmFormBusiness))
	if reason != "" {
		t.Fatal(reason)
	}
	before := base
	prompt := draftPromptFor(t, &base)
	if base != before {
		t.Fatal("prompt generation changed the existing bundle")
	}
	if !strings.Contains(prompt, oldConfirmFormBusiness) {
		t.Fatal("prompt lost the existing app.js")
	}
	if !strings.Contains(prompt, genPageMarkV2) || !strings.Contains(prompt, "buildDocument") {
		t.Fatalf("revision prompt lost the authoring contract: %q", prompt)
	}
}

func TestPagePromptStillKeepsStrictSchema(t *testing.T) {
	for _, base := range []*generatedBundle{nil, oldConfirmBundle(t)} {
		system := draftPromptFor(t, base)
		for _, want := range []string{"index.html", "app.css", "app.js", genPageMarkV2, "No Markdown",
			"one complete JSON object on one line", "double-quoted string values", "single quotes for HTML attributes and JS string literals",
			"Escape embedded double quotes, backslashes and line breaks for JSON", `JSON escape \n after the app.js marker`,
			"about 4,000 characters total", "keep all requested behavior", "the host supplies its own wrapper",
			"INCLUDING all staged changes", "newer confirmed online document"} {
			if !strings.Contains(system, want) {
				t.Fatalf("prompt lost %q", want)
			}
		}
	}
}
