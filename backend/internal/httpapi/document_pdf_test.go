package httpapi

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"
)

func pdfFixture(streams ...string) string {
	var objects []string
	var kids, out strings.Builder
	out.WriteString("%PDF-1.7\n")
	for i := range streams {
		fmt.Fprintf(&kids, "%d 0 R ", 4+i*2)
	}
	objects = append(objects, "<< /Type /Catalog /Pages 2 0 R >>",
		fmt.Sprintf("<< /Type /Pages /Count %d /Kids [%s] >>", len(streams), kids.String()),
		fmt.Sprintf("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode %d 0 R >>", 4+2*len(streams)))
	for i, content := range streams {
		objects = append(objects,
			fmt.Sprintf("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R >> >> /Contents %d 0 R >>", 5+2*i),
			fmt.Sprintf("<< /Length %d >>\nstream\n%sendstream", len(content), content))
	}
	// Remap two source character codes to CJK for the text-layer fixture.
	cmap := `/CIDInit /ProcSet findresource begin
12 dict begin
begincmap
/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
/CMapName /AbuFixture def
/CMapType 2 def
1 begincodespacerange
<00> <FF>
endcodespacerange
2 beginbfchar
<40> <5170>
<23> <82B1>
endbfchar
endcmap
CMapName currentdict /CMap defineresource pop
end
end
`
	objects = append(objects, fmt.Sprintf("<< /Length %d >>\nstream\n%sendstream", len(cmap), cmap))
	offsets := make([]int, 0, len(objects))
	for i, obj := range objects {
		offsets = append(offsets, out.Len())
		fmt.Fprintf(&out, "%d 0 obj\n%s\nendobj\n", i+1, obj)
	}
	xref := out.Len()
	fmt.Fprintf(&out, "xref\n0 %d\n0000000000 65535 f \n", len(objects)+1)
	for _, offset := range offsets {
		fmt.Fprintf(&out, "%010d 00000 n \n", offset)
	}
	fmt.Fprintf(&out, "trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n", len(objects)+1, xref)
	return out.String()
}

func pdfFixtureText(line string) string {
	return "BT /F1 14 Tf 20 700 Td (" + line + ") Tj ET\n"
}

func TestDocumentsPDFPageSources(t *testing.T) {
	raw := pdfFixture(pdfFixtureText("First page: juniper"), pdfFixtureText("Second page: ORCHID is blue @#"))
	p := &documentModelProbe{dest: "model-A"}
	e := newHouseholdEnv(t, t.TempDir(), p, "")
	alice := registerMember(t, e, "alice", "test password")
	d := docUpload(t, e, alice, "pdf", "pages.pdf", "", raw, 201)
	id := d["id"].(string)
	if d["segmentCount"] != float64(2) {
		t.Fatalf("PDF page count lost: %v", d)
	}
	if v := docUpload(t, e, alice, "pdf", "pages.pdf", "", raw, 200); v["id"] != id {
		t.Fatal("PDF retry changed the ID")
	}
	path := documentsURL + "/" + id
	res := apiRequest(t, e, "GET", path+"?offset=1&limit=1", alice, "", 200)
	if !strings.Contains(res, `"page":2`) || !strings.Contains(res, "ORCHID is blue 兰花") || strings.Contains(res, "juniper") {
		t.Fatalf("wrong PDF source page: %s", res)
	}
	res = apiRequest(t, e, "GET", documentsURL+"/search?q=%E5%85%B0%E8%8A%B1", alice, "", 200)
	if !strings.Contains(res, `"page":2`) || !strings.Contains(res, `"segment":2`) {
		t.Fatalf("PDF search lost page: %s", res)
	}
	pr := apiRequest(t, e, "POST", path+"/preview", alice,
		`{"mode":"ask","content":"ORCHID","modelId":"","destinationId":"model-A"}`, 200)
	if !strings.Contains(pr, `"page":2`) || !strings.Contains(pr, `"selection":`) || len(p.calls) != 0 {
		t.Fatalf("PDF preview lost its page or called a model: %s", pr)
	}
	selection, _ := json.Marshal(docJSON(t, pr)["selection"])
	apiRequest(t, e, "POST", "/api/chat/messages", alice, fmt.Sprintf(`{"id":"pdf-question","content":"ORCHID","document":%s}`, selection), 201)
	res = apiRequest(t, e, "POST", "/api/chat/replies", alice, `{"messageId":"pdf-question"}`, 200)
	if !strings.Contains(res, `"page":2`) || len(p.calls) != 1 {
		t.Fatalf("PDF reply lost its page or duplicated the model call: %s", res)
	}
	modelInput, _ := json.Marshal(p.calls[0])
	if !strings.Contains(string(modelInput), "ORCHID is blue") || strings.Contains(string(modelInput), "juniper") {
		t.Fatalf("unexpected PDF model input: %s", modelInput)
	}
}

func TestDocumentsPDFRejectPartialEncryptedAndCorrupt(t *testing.T) {
	text := pdfFixtureText("First page")
	scan := "BI /W 1 /H 1 /BPC 8 /CS /RGB ID \xff\xff\xff EI\n"
	// Both fixtures were written with pypdf 5.4.0. One opens with an empty user password.
	encrypted, err := os.ReadFile("testdata/document-encrypted.pdf")
	if err != nil {
		t.Fatal(err)
	}
	password, err := os.ReadFile("testdata/document-password.pdf")
	if err != nil {
		t.Fatal(err)
	}
	valid := pdfFixture(text)
	head, _, _ := strings.Cut(valid, "startxref\n")
	corrupt := head + "startxref\n1\n%%EOF\n"
	otherPages := make([]string, maxDocumentParts+1)
	e := newHouseholdEnv(t, t.TempDir(), nil, "")
	token := registerMember(t, e, "alice", "test password")
	for _, tc := range []struct {
		name, raw string
		want      documentError
		status    int
	}{
		{"scan", pdfFixture(scan), pdfNoText, 422},
		{"mixed", pdfFixture(text, scan, text), pdfNoText, 422},
		{"malformed", pdfFixture(text, "not valid page content"), pdfNoText, 422},
		{"encrypted", string(encrypted), pdfEncrypted, 422},
		{"password", string(password), pdfEncrypted, 422},
		{"truncated", valid[:len(valid)-7], invalidDocument, 422},
		{"xref", corrupt, invalidDocument, 422},
		{"undercounted", strings.Replace(pdfFixture(text, text), "/Count 2 /Kids", "/Count 1 /Kids", 1), invalidDocument, 422},
		{"pages", pdfFixture(otherPages...), documentLimit, 413},
	} {
		t.Run(tc.name, func(t *testing.T) {
			v := docUpload(t, e, token, tc.name, tc.name+".pdf", "", tc.raw, tc.status)
			if v["error"] != string(tc.want) {
				t.Fatalf("expected %s, got %v", tc.want, v)
			}
		})
	}
	if list := apiRequest(t, e, "GET", documentsURL, token, "", 200); !strings.Contains(list, `"documents":[]`) {
		t.Fatalf("partially imported PDF: %s", list)
	}
	// A failed import never consumes its upload receipt.
	docUpload(t, e, token, "mixed", "mixed.pdf", "", valid, 201)
}

func TestDocumentsPDFExtractionSlotsAndCancellation(t *testing.T) {
	raw := []byte(pdfFixture(pdfFixtureText("Text")))
	for range maxPDFExtractions {
		pdfExtractionSlots <- struct{}{}
	}
	_, full := extractPDFTextPages(context.Background(), raw)
	for range maxPDFExtractions {
		<-pdfExtractionSlots
	}
	if full != documentBusy {
		t.Fatalf("PDF extraction exceeded the process limit: %v", full)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	entered := make(chan struct{})
	start := make(chan struct{})
	defer close(start)
	result := make(chan error, 1)
	go func() {
		_, err := extractPDFTextPages(pdfDeadlineGate{ctx, entered, start}, raw)
		result <- err
	}()
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("PDF did not enter its deadline scope")
	}
	if len(pdfExtractionSlots) != 1 {
		t.Fatal("PDF did not acquire an extraction slot")
	}
	cancel()
	start <- struct{}{}
	select {
	case err := <-result:
		if err != pdfTimeout || len(pdfExtractionSlots) != 0 {
			t.Fatalf("PDF cancellation failed or held a slot: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("canceled PDF did not stop")
	}
	if pages, err := extractPDFTextPages(context.Background(), raw); err != nil || len(pages) != 1 || len(pdfExtractionSlots) != 0 {
		t.Fatalf("PDF slot not reusable: %v, %v", pages, err)
	}
}

type pdfDeadlineGate struct {
	context.Context
	entered, release chan struct{}
}

func (c pdfDeadlineGate) Deadline() (time.Time, bool) {
	// A context asks for the parent's deadline after extraction has taken its slot.
	select {
	case c.entered <- struct{}{}:
		<-c.release
	case <-c.Context.Done():
	}
	return c.Context.Deadline()
}
