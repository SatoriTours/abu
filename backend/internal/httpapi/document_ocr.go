package httpapi

import (
	"bytes"
	"context"
	"image/png"
	"io"
	"os/exec"
	"strings"
	"time"

	"github.com/klippa-app/go-pdfium"
	"github.com/klippa-app/go-pdfium/references"
	"github.com/klippa-app/go-pdfium/requests"
)

func recognizePDFPage(ctx context.Context, worker pdfium.Pdfium, doc references.FPDF_DOCUMENT, page int, language string) (string, error) {
	binary, err := exec.LookPath("tesseract")
	if err != nil {
		return "", pdfOCRMissing
	}
	img, err := worker.RenderPageInPixels(&requests.RenderPageInPixels{
		Page: requests.Page{ByIndex: &requests.PageByIndex{Document: doc, Index: page}}, Width: 1800, Height: 2400,
	})
	if err != nil {
		return "", pdfOCRFailed
	}
	var raster bytes.Buffer
	defer img.Cleanup()
	if err := png.Encode(&raster, img.Result.Image); err != nil {
		return "", pdfOCRFailed
	}
	pageCtx, cancel := context.WithTimeout(ctx, 9*time.Second)
	defer cancel()
	cmd := exec.CommandContext(pageCtx, binary, "stdin", "stdout", "-l", language)
	cmd.Env = []string{"OMP_THREAD_LIMIT=1", "LANG=C.UTF-8"}
	cmd.Stdin = &raster
	stdout, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		return "", pdfOCRFailed
	}
	raw, err := io.ReadAll(io.LimitReader(stdout, maxDocumentText+1))
	if len(raw) > maxDocumentText || err != nil {
		cancel()
		_ = cmd.Wait()
		return "", documentLimit
	}
	if err := cmd.Wait(); err != nil {
		if pageCtx.Err() != nil {
			return "", pdfTimeout
		}
		return "", pdfOCRMissing
	}
	text := strings.TrimSpace(strings.TrimSuffix(string(raw), "\f"))
	if text == "" {
		return "", pdfOCREmpty
	}
	if !documentTextValid(text) {
		return "", pdfOCRFailed
	}
	return text, nil
}
