package httpapi

import (
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"abu.local/backend/internal/model"
)

const sdkBusinessJS = `Abu.onChange(function (state) { document.body.textContent = state.mode; });`

func draftOutput(t *testing.T, html, css, js string) string {
	t.Helper()
	raw, err := json.Marshal(map[string]string{"index.html": html, "app.css": css, "app.js": js})
	if err != nil {
		t.Fatal(err)
	}
	return string(raw)
}

// TestDraftSDKMarkerReplacesOnlyItsFirstLine pins the opt-in packaging rule: the marker line is
// replaced by the fixed helper, every other byte of the model's app.js is kept, and a draft that
// does not start with the marker keeps its exact bytes.
func TestDraftSDKMarkerReplacesOnlyItsFirstLine(t *testing.T) {
	business := sdkBusinessJS
	cases := []struct {
		name     string
		js       string
		wantShim bool
		wantRest string
	}{
		{"lf", genSDKMarkV1 + "\n" + business, true, business},
		{"crlf", genSDKMarkV1 + "\r\n" + business, true, business},
		{"marker-alone", genSDKMarkV1, true, ""},
		{"marker-late", business + "\n" + genSDKMarkV1, false, business + "\n" + genSDKMarkV1},
		{"unmarked", business, false, business},
		{"other-first-line", "//abu-sdk v1\n" + business, false, "//abu-sdk v1\n" + business},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			bundle, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", tc.js))
			if reason != "" {
				t.Fatalf("rejected: %s", reason)
			}
			if tc.wantShim {
				if !strings.HasPrefix(bundle[2], genSDKShim) || bundle[2] != genSDKShim+tc.wantRest {
					t.Fatalf("packaged bytes are not helper plus business code: %q", bundle[2])
				}
				if strings.HasPrefix(bundle[2], genSDKMark) {
					t.Fatal("marker line was kept in the final bytes")
				}
				return
			}
			if bundle[2] != tc.wantRest {
				t.Fatalf("unselected app.js changed: %q", bundle[2])
			}
		})
	}
}

// TestDraftSDKPackagingDrivesSizeAndHash keeps the delivery contract on the bytes that are really
// served: the per-file limit and the manifest digest describe the packaged app.js, so a file that
// only fits before packaging is refused, and a file that fits after packaging is published.
func TestDraftSDKPackagingDrivesSizeAndHash(t *testing.T) {
	fits := strings.Repeat("x", genFileLimit-len(genSDKShimV2))
	bundle, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMark+"\n"+fits))
	if reason != "" || len(bundle[2]) != genFileLimit {
		t.Fatalf("packaged file at the limit was refused: reason=%s size=%d", reason, len(bundle[2]))
	}
	manifest := bundle.manifest("gen-reader", 0)
	var appJS appAssetMetadata
	for _, asset := range manifest.Assets {
		if asset.Path == "app.js" {
			appJS = asset
		}
	}
	if appJS.Size != len(bundle[2]) || appJS.SHA256 != shaHex([]byte(bundle[2])) {
		t.Fatalf("manifest does not describe the served bytes: %+v", appJS)
	}
	// The model's own bytes fit, the packaged bytes do not: the final size decides.
	over := strings.Repeat("x", genFileLimit-len(genSDKShimV2)+1)
	if _, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMark+"\n"+over)); reason != draftRejectFile {
		t.Fatalf("oversized packaged file: %s", reason)
	}
}

// TestDraftPromptSendsMarkerInsteadOfHelper keeps a revision from re-sending the injected helper:
// the model sees its own code with the marker line, not the packaged prefix, and an unmarked
// base version is passed through unchanged.
func TestDraftPromptSendsMarkerInsteadOfHelper(t *testing.T) {
	business := sdkBusinessJS
	base, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMarkV2+"\n"+business))
	if reason != "" {
		t.Fatal(reason)
	}
	prompt := promptText(genPrompt(genJob{Kind: "draft", Name: "阅读记录", Request: "按书名汇总"}, &base))
	if !strings.Contains(prompt, genSDKMark) || !strings.Contains(prompt, business) {
		t.Fatalf("prompt lost the marker or the business code: %q", prompt)
	}
	if strings.Contains(prompt, "__abuSdkV1") || strings.Contains(prompt, genSDKShim) {
		t.Fatal("prompt re-sent the injected helper")
	}
	plain, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", business))
	if reason != "" {
		t.Fatal(reason)
	}
	if prompt := promptText(genPrompt(genJob{Kind: "draft", Request: "按书名汇总"}, &plain)); !strings.Contains(prompt, business) {
		t.Fatal("unmarked base version was not passed through")
	}
}

func promptText(msgs []model.Message) string {
	var out []string
	for _, m := range msgs {
		out = append(out, m.Content)
	}
	return strings.Join(out, "\n")
}

// TestPackagedPageRunsAgainstTheHostBridge runs the final served app.js, not a copy of the
// helper, in Node's vm sandbox: handshake order, first-port only, rendering, save eligibility and
// the four read-only/error states are observed through a fake host port.
func TestPackagedPageRunsAgainstTheHostBridge(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("node is not installed")
	}
	business := `
var saved = false;
Abu.onChange(function (state) {
  var out = document.getElementById("out");
  out.textContent = state.mode + ":" + (state.document && typeof state.document.count === "number" ? state.document.count : 0) + (state.error ? ":" + state.error : "");
  if (!saved && state.mode === "online" && !state.error && state.document && state.document.count === 1) {
    saved = true;
    out.dataset.saved = String(Abu.save({count: 2}));
  }
});
`
	bundle, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMarkV2+"\n"+business))
	if reason != "" {
		t.Fatalf("packaged draft rejected: %s", reason)
	}
	dir := t.TempDir()
	script := filepath.Join(dir, "app.js")
	if err := os.WriteFile(script, []byte(bundle[2]), 0600); err != nil {
		t.Fatal(err)
	}
	harness, err := filepath.Abs(filepath.Join("testdata", "sdk_page_harness.js"))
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
