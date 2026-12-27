//go:build wasip1

// Command pdf-page-tree is the offline PDF page-count validator used in the WASI sandbox.
package main

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"os"

	"github.com/giraffesyo/pdf"
)

func main() {
	const maxInput = 4 << 20
	raw, err := io.ReadAll(io.LimitReader(os.Stdin, maxInput+1))
	if err != nil || len(raw) > maxInput {
		os.Exit(1)
	}
	// Select no content pages. The engine walks the full page tree before applying
	// the range and returns the number of leaves independently of /Count.
	doc, err := pdf.ExtractPages(context.Background(), bytes.NewReader(raw), int64(len(raw)),
		pdf.Options{Strict: true, Pages: []pdf.PageRange{{First: 1 << 30}}}, func(pdf.Page) error {
			return fmt.Errorf("page validation range exceeded")
		})
	if err != nil || doc.PageCount < 1 {
		os.Exit(1)
	}
	fmt.Fprintln(os.Stdout, doc.PageCount)
}
