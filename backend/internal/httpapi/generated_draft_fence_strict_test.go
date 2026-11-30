package httpapi

import (
	"strings"
	"testing"
)

// TestDraftFenceRejectsNonJSONWhitespace pins the outer-whitespace contract to space, tab, CR
// and LF. A no-break space is legal Unicode inside a JSON string but never around the fence.
func TestDraftFenceRejectsNonJSONWhitespace(t *testing.T) {
	const nbsp = "\u00a0"
	for _, tc := range []struct{ name, output string }{
		{"before-open", nbsp + "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60\n"},
		{"after-close", "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60\n" + nbsp},
		{"open-line-tail", "\x60\x60\x60json" + nbsp + "\n" + fenceJSON + "\n\x60\x60\x60\n"},
		{"close-line-tail", "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60" + nbsp + "\n"},
		{"close-line-head", "\x60\x60\x60json\n" + fenceJSON + "\n" + nbsp + "\x60\x60\x60\n"},
		{"bare-trailing", fenceJSON + nbsp},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if b, ok := parseGeneratedOutput(tc.output); ok {
				t.Fatalf("accepted non-JSON whitespace: %q", b[0])
			}
		})
	}
	// JSON whitespace and no-break spaces inside a string value stay legal.
	inside := `{"index.html":"<p>` + nbsp + `</p>","app.css":"\t","app.js":" "}`
	if got, ok := parseGeneratedOutput(inside); !ok || got[0] != "<p>"+nbsp+"</p>" {
		t.Fatalf("string content changed: %q ok=%v", got, ok)
	}
	for _, output := range []string{
		"\t \x60\x60\x60json\r\n" + fenceJSON + "\r\n\x60\x60\x60 \t",
		"\n\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60\n\n",
	} {
		if _, ok := parseGeneratedOutput(output); !ok {
			t.Fatalf("legal JSON whitespace rejected: %q", output)
		}
	}
}

// TestDraftOutputSeparatesSyntaxFromFields pins the categories: broken JSON is an outer problem,
// only a valid JSON object with a wrong key set is a field problem.
func TestDraftOutputSeparatesSyntaxFromFields(t *testing.T) {
	var b generatedBundle
	_ = b
	for _, tc := range []struct{ name, output, want string }{
		{"bare-ok", fenceJSON, ""},
		{"fence-ok", "\x60\x60\x60json\n" + fenceJSON + "\n\x60\x60\x60", ""},
		{"truncated", strings.TrimSuffix(fenceJSON, "}"), draftRejectOuter},
		{"fenced-truncated", "\x60\x60\x60json\n" + strings.TrimSuffix(fenceJSON, "}") + "\n\x60\x60\x60", draftRejectOuter},
		{"bad-syntax", `{"index.html":"a",,"app.css":"b","app.js":"c"}`, draftRejectOuter},
		{"trailing-prose", fenceJSON + " done", draftRejectOuter},
		{"array", "[]", draftRejectOuter},
		{"number", "1", draftRejectOuter},
		{"extra-key", `{"index.html":"a","app.css":"b","app.js":"c","publish":true}`, draftRejectFields},
		{"missing-key", `{"index.html":"a","app.css":"b"}`, draftRejectFields},
		{"duplicate-key", `{"index.html":"a","app.css":"b","app.js":"c","app.js":"d"}`, draftRejectFields},
		{"null-value", `{"index.html":"a","app.css":"b","app.js":null}`, draftRejectFields},
		{"wrong-type", `{"index.html":1,"app.css":"b","app.js":"c"}`, draftRejectFileType},
		{"blank-html", `{"index.html":"  ","app.css":"b","app.js":"c"}`, draftRejectFile},
		{"too-large", strings.Repeat("x", genModelOutputLimit+1), draftRejectSize},
		{"bad-unicode", "{\"index.html\":\"\\ud800\",\"app.css\":\"b\",\"app.js\":\"c\"}", draftRejectOuter},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, reason := parseDraftOutput(tc.output); reason != tc.want {
				t.Fatalf("reason=%q want %q", reason, tc.want)
			}
		})
	}
}
