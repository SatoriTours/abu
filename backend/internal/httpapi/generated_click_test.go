package httpapi

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

const clickBusiness = `Abu.onChange(function (state) {
  document.getElementById("count").textContent = String((state.document && state.document.count) || 0);
});
document.getElementById("save").addEventListener("click", function () {
  var current = (Abu.state.document && Abu.state.document.count) || 0;
  Abu.save({count: current + 1});
});`

// TestPackagedPageSavesFromButtonClick runs the served bytes: an explicit type=button click
// listener builds the document and calls Abu.save, which posts one propose message with the host
// revision. It covers the pattern the prompt now requires; a blocked form submit is never used.
func TestPackagedPageSavesFromButtonClick(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("node is not installed")
	}
	bundle, reason := parseDraftOutput(draftOutput(t, `<h1>Reading</h1><p id="count"></p><button type="button" id="save">save</button>`, "", genSDKMark+"\n"+clickBusiness))
	if reason != "" {
		t.Fatalf("packaged draft rejected: %s", reason)
	}
	dir := t.TempDir()
	script := filepath.Join(dir, "app.js")
	if err := os.WriteFile(script, []byte(bundle[2]), 0600); err != nil {
		t.Fatal(err)
	}
	harness, err := filepath.Abs(filepath.Join("testdata", "sdk_click_harness.js"))
	if err != nil {
		t.Fatal(err)
	}
	out, err := exec.Command(node, harness, script).CombinedOutput()
	if err != nil {
		t.Fatalf("click harness failed: %v\n%s", err, out)
	}
	if !strings.Contains(string(out), `"ok":true`) {
		t.Fatalf("click harness output: %s", out)
	}
}
