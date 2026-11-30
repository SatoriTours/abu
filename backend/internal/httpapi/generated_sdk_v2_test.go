package httpapi

import (
	"crypto/sha256"
	"encoding/hex"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// frozenSDKV1 is the sha256 of the original helper text. Published v1 applications were hashed
// and served from these exact bytes, so any change here would invalidate them.
const frozenSDKV1 = "14d31d11edfa95d177ff78a71b2e4649b72254c13d1f23efd8bf4c85b3d0e577"

func v2Business() string {
	return `var rows = [];
function render() {
  document.getElementById("list").textContent = rows.map(function (r) { return r.title + ":" + r.pages; }).join(",");
  document.getElementById("total").textContent = String(rows.reduce(function (sum, r) { return sum + r.pages; }, 0));
}
Abu.onChange(function (state) {
  rows = (state.document && state.document.rows) || [];
  render();
});
document.getElementById("add").addEventListener("click", function () {
  var title = document.getElementById("title").value.trim();
  var pages = Number(document.getElementById("pages").value);
  if (!title || !(pages > 0)) { document.getElementById("message").textContent = "请输入书名和页数"; return; }
  rows = rows.concat([{title: title, pages: pages}]);
  document.getElementById("title").value = "";
  render();
});
Abu.bindSave(document.querySelector("#save"), function () {
  return rows.length ? {rows: rows} : null;
});`
}

// TestSDKV1PackagedBytesStayFrozen keeps already published resources valid: the v1 helper text is
// byte-identical, v2 reuses it as its prefix, and a v1 marker still packages to exactly v1.
func TestSDKV1PackagedBytesStayFrozen(t *testing.T) {
	sum := sha256.Sum256([]byte(genSDKShim))
	if got := hex.EncodeToString(sum[:]); got != frozenSDKV1 {
		t.Fatalf("v1 helper bytes changed: %s", got)
	}
	if genSDKShimV2 != genSDKShim+genSDKV2 {
		t.Fatal("v2 helper does not reuse the v1 bytes")
	}
	business := sdkBusinessJS
	bundle, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMarkV1+"\n"+business))
	if reason != "" || bundle[2] != genSDKShim+business {
		t.Fatalf("v1 packaging changed: %q %s", bundle[2], reason)
	}
	if !strings.Contains(genSDKV2, "Abu.bindSave") || !strings.Contains(genSDKV2, "canSave") {
		t.Fatal("v2 helper lost the save binding")
	}
}

// TestSDKV2PackagingAndContextUseTheLongestMarker proves a v2 draft is packaged with the v2
// helper and its model context strips exactly that helper back to the v2 marker, not to the v1
// prefix plus leftover binding code.
func TestSDKV2PackagingAndContextUseTheLongestMarker(t *testing.T) {
	business := v2Business()
	bundle, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMarkV2+"\n"+business))
	if reason != "" || bundle[2] != genSDKShimV2+business {
		t.Fatalf("v2 packaging: %q %s", bundle[2], reason)
	}
	if got := draftSDKContext(bundle[2]); got != genSDKMarkV2+"\n"+business {
		t.Fatalf("v2 context: %q", got)
	}
	if repacked := packageDraftSDK(draftSDKContext(bundle[2])); repacked != bundle[2] {
		t.Fatal("v2 context round trip changed the served bytes")
	}
	v1, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", genSDKMarkV1+"\n"+business))
	if reason != "" || draftSDKContext(v1[2]) != genSDKMarkV1+"\n"+business {
		t.Fatalf("v1 context regressed: %s", reason)
	}
	if strings.Contains(draftSDKContext(bundle[2]), "__abuSdkSaveBound") {
		t.Fatal("v2 context leaked the injected binding")
	}
}

func oldConfirmBundle(t *testing.T) *generatedBundle {
	t.Helper()
	old := `Abu.onChange(function (state) { document.getElementById("count").textContent = state.document.count; });
document.getElementById("save").addEventListener("click", function () {
  if (!window.confirm("save?")) return;
  Abu.save({count: 1});
});`
	bundle, reason := parseDraftOutput(draftOutput(t, "<h1>Reading</h1>", "", old))
	if reason != "" {
		t.Fatal(reason)
	}
	return &bundle
}

// TestSDKV2PageSavesFromBoundButton runs the served bytes with inputs, an add-row action and a
// bound save button. Web dialogs are unavailable and fail the test if touched; the page only
// proposes, and native approval remains outside this test.
func TestSDKV2PageSavesFromBoundButton(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("node is not installed")
	}
	bundle, reason := parseDraftOutput(draftOutput(t,
		`<h1>Reading</h1><input id="title"><input id="pages"><button type="button" id="add">add</button><p id="list"></p><p id="total"></p><p id="message"></p><button type="button" id="save">save</button>`,
		"", genSDKMarkV2+"\n"+v2Business()))
	if reason != "" {
		t.Fatalf("packaged draft rejected: %s", reason)
	}
	dir := t.TempDir()
	script := filepath.Join(dir, "app.js")
	if err := os.WriteFile(script, []byte(bundle[2]), 0600); err != nil {
		t.Fatal(err)
	}
	harness, err := filepath.Abs(filepath.Join("testdata", "sdk_v2_harness.js"))
	if err != nil {
		t.Fatal(err)
	}
	out, err := exec.Command(node, harness, script).CombinedOutput()
	if err != nil {
		t.Fatalf("v2 harness failed: %v\n%s", err, out)
	}
	if !strings.Contains(string(out), `"ok":true`) {
		t.Fatalf("v2 harness output: %s", out)
	}
}
