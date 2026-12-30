package httpapi

import (
	"bytes"
	"compress/gzip"
	"context"
	_ "embed"
	"errors"
	"io"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/klippa-app/go-pdfium"
	pdferrors "github.com/klippa-app/go-pdfium/errors"
	"github.com/klippa-app/go-pdfium/references"
	"github.com/klippa-app/go-pdfium/requests"
	"github.com/klippa-app/go-pdfium/webassembly"
	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/api"
	"github.com/tetratelabs/wazero/experimental"
	"github.com/tetratelabs/wazero/imports/wasi_snapshot_preview1"
)

const (
	pdfExtractionDeadline = 10 * time.Second
	maxPDFExtractions     = 2
	pdfMemoryPages        = 1024 // 64 MiB of linear memory per extraction
)

// Share compiled code only. Each extraction has one fresh sandbox and one request deadline.
var pdfCodeCache = wazero.NewCompilationCache()
var pdfExtractionSlots = make(chan struct{}, maxPDFExtractions)

//go:embed pdf_page_tree.wasm.gz
var pdfPageTreeGzip []byte

var loadPDFPageTreeWASM = sync.OnceValues(func() ([]byte, error) {
	reader, err := gzip.NewReader(bytes.NewReader(pdfPageTreeGzip))
	if err != nil {
		return nil, err
	}
	defer reader.Close()
	return io.ReadAll(reader)
})

func pdfRuntimeConfig() wazero.RuntimeConfig {
	return wazero.NewRuntimeConfigInterpreter().
		WithCompilationCache(pdfCodeCache).
		WithMemoryLimitPages(pdfMemoryPages).
		WithCloseOnContextDone(true)
}

func extractPDFTextPages(parent context.Context, raw []byte) ([]string, error) {
	return extractPDFPages(parent, raw, "", nil)
}

func extractPDFPages(parent context.Context, raw []byte, language string, scans map[int]bool) ([]string, error) {
	if !bytes.HasPrefix(raw, []byte("%PDF-")) || !bytes.HasSuffix(bytes.TrimRight(raw, "\x00\t\n\f\r "), []byte("%%EOF")) {
		return nil, invalidDocument
	}
	if parent.Err() != nil {
		return nil, pdfTimeout
	}
	select {
	case pdfExtractionSlots <- struct{}{}:
		defer func() { <-pdfExtractionSlots }()
	default:
		return nil, documentBusy
	}
	deadline := pdfExtractionDeadline
	if language != "" {
		deadline = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(parent, deadline)
	defer cancel()

	pages, err := readPDFPages(ctx, raw, language, scans)
	if err == nil {
		err = verifyPDFPageCount(ctx, raw, len(pages))
	}
	if ctx.Err() != nil {
		return nil, pdfTimeout
	}
	if err != nil {
		var reason documentError
		switch {
		case errors.As(err, &reason):
			return nil, reason
		case errors.Is(err, pdferrors.ErrPassword), errors.Is(err, pdferrors.ErrSecurity):
			return nil, pdfEncrypted
		default:
			return nil, invalidDocument
		}
	}
	return pages, nil
}

func readPDFPages(ctx context.Context, raw []byte, language string, scans map[int]bool) ([]string, error) {
	pool, err := webassembly.Init(webassembly.Config{
		Context: ctx, MaxTotal: 1, FSConfig: wazero.NewFSConfig(),
		Stdout: io.Discard, Stderr: io.Discard,
		RuntimeConfig: pdfRuntimeConfig().
			WithCoreFeatures(api.CoreFeaturesV2 | experimental.CoreFeaturesExceptionHandling),
	})
	if err != nil {
		return nil, err
	}
	defer pool.Close()
	worker, err := pool.GetInstanceWithContext(ctx)
	if err != nil {
		return nil, err
	}
	defer worker.Close()

	opened, err := worker.OpenDocument(&requests.OpenDocument{File: &raw})
	if err != nil {
		return nil, err
	}
	doc := opened.Document
	security, err := worker.FPDF_GetSecurityHandlerRevision(&requests.FPDF_GetSecurityHandlerRevision{Document: doc})
	if err != nil {
		return nil, err
	}
	if security.SecurityHandlerRevision != -1 {
		return nil, pdfEncrypted
	}
	xref, err := worker.FPDF_DocumentHasValidCrossReferenceTable(&requests.FPDF_DocumentHasValidCrossReferenceTable{Document: doc})
	if err != nil {
		return nil, err
	}
	if !xref.DocumentHasValidCrossReferenceTable {
		return nil, invalidDocument
	}
	count, err := worker.FPDF_GetPageCount(&requests.FPDF_GetPageCount{Document: doc})
	if err != nil {
		return nil, err
	}
	if count.PageCount <= 0 {
		return nil, invalidDocument
	}
	if count.PageCount > maxDocumentParts {
		return nil, documentLimit
	}
	pages := make([]string, 0, count.PageCount)
	remaining := maxDocumentText
	for page := range count.PageCount {
		text, err := readPDFPage(worker, doc, page, remaining)
		if errors.Is(err, pdfNoText) && language != "" {
			if len(scans) >= 12 {
				return nil, pdfOCRLimit
			}
			text, err = recognizePDFPage(ctx, worker, doc, page, language)
			if err == nil {
				scans[page+1] = true
			}
		}
		if err != nil {
			return nil, err
		}
		if len(text) > remaining {
			return nil, documentLimit
		}
		remaining -= len(text)
		pages = append(pages, text)
	}
	return pages, nil
}

func readPDFPage(worker pdfium.Pdfium, doc references.FPDF_DOCUMENT, index, remaining int) (string, error) {
	page, err := worker.FPDF_LoadPage(&requests.FPDF_LoadPage{Document: doc, Index: index})
	if err != nil {
		return "", err
	}
	defer worker.FPDF_ClosePage(&requests.FPDF_ClosePage{Page: page.Page})
	textPage, err := worker.FPDFText_LoadPage(&requests.FPDFText_LoadPage{Page: requests.Page{ByReference: &page.Page}})
	if err != nil {
		return "", err
	}
	defer worker.FPDFText_ClosePage(&requests.FPDFText_ClosePage{TextPage: textPage.TextPage})
	count, err := worker.FPDFText_CountChars(&requests.FPDFText_CountChars{TextPage: textPage.TextPage})
	if err != nil {
		return "", err
	}
	if count.Count < 0 {
		return "", invalidDocument
	}
	if count.Count > remaining {
		return "", documentLimit
	}

	// The bulk text API drops glyphs without mappings. Inspect each character
	// so undecodable text cannot silently disappear from a confirmed source.
	var text strings.Builder
	for i := range count.Count {
		ch, err := worker.FPDFText_GetUnicode(&requests.FPDFText_GetUnicode{TextPage: textPage.TextPage, Index: i})
		if err != nil {
			return "", err
		}
		r := rune(ch.Unicode)
		n := utf8.RuneLen(r)
		if n < 0 || r == 0 || r == utf8.RuneError {
			return "", invalidDocument
		}
		if text.Len()+n > remaining {
			return "", documentLimit
		}
		text.WriteRune(r)
	}
	normalized := strings.ReplaceAll(strings.ReplaceAll(text.String(), "\r\n", "\n"), "\r", "\n")
	if strings.TrimSpace(normalized) == "" {
		return "", pdfNoText
	}
	if !documentTextValid(normalized) {
		return "", invalidDocument
	}
	return normalized, nil
}

// PDFium trusts a positive /Count in the page tree. Check its result against
// the actual reachable page leaves before committing any extracted text.
func verifyPDFPageCount(ctx context.Context, raw []byte, count int) error {
	wasm, err := loadPDFPageTreeWASM()
	if err != nil {
		return err
	}
	vm := wazero.NewRuntimeWithConfig(ctx, pdfRuntimeConfig())
	defer vm.Close(ctx)
	if _, err := wasi_snapshot_preview1.Instantiate(ctx, vm); err != nil {
		return err
	}
	var output bytes.Buffer
	config := wazero.NewModuleConfig().WithStdin(bytes.NewReader(raw)).WithStdout(&output)
	if _, err := vm.InstantiateWithConfig(ctx, wasm, config); err != nil {
		return err
	}
	verified, err := strconv.Atoi(strings.TrimSpace(output.String()))
	if err != nil || verified != count {
		return invalidDocument
	}
	return nil
}
