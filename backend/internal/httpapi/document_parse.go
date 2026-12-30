package httpapi

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/csv"
	"encoding/xml"
	"errors"
	"io"
	"path"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	maxDocumentUpload   = 4 << 20
	maxDocumentExpanded = 8 << 20
	maxDocumentText     = 256 << 10
	maxDocumentParts    = 512
	documentPartRunes   = 1000
)

type documentError string

func (e documentError) Error() string { return string(e) }

const (
	invalidDocument documentError = "invalid_document"
	unsafeDocument  documentError = "unsafe_document"
	emptyDocument   documentError = "empty_document"
	documentLimit   documentError = "document_limit"
	documentBusy    documentError = "document_busy"
	pdfEncrypted    documentError = "pdf_encrypted"
	pdfNoText       documentError = "pdf_no_text"
	pdfTimeout      documentError = "pdf_extraction_timeout"
	pdfOCRMissing   documentError = "pdf_ocr_unavailable"
	pdfOCREmpty     documentError = "pdf_ocr_no_text"
	pdfOCRFailed    documentError = "pdf_ocr_failed"
	pdfOCRLimit     documentError = "pdf_ocr_limit"
)

type documentPart struct {
	Segment int    `json:"segment"`
	Page    int    `json:"page,omitempty"`
	Text    string `json:"text"`
	OCR     bool   `json:"ocr,omitempty"`
}

func documentNameValid(name string) bool {
	return boundedText(name, 120) && strings.TrimSpace(name) == name && !strings.ContainsAny(name, "/\\:") &&
		strings.IndexFunc(name, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }) < 0
}

func documentTextValid(text string) bool {
	return utf8.ValidString(text) && strings.IndexFunc(text, func(r rune) bool {
		return unicode.IsControl(r) && r != '\r' && r != '\n' && r != '\t'
	}) < 0
}

type documentParts struct {
	parts []documentPart
	bytes int
}

func (p *documentParts) add(s string, page int) error {
	if !documentTextValid(s) {
		return invalidDocument
	}
	if strings.TrimSpace(s) == "" {
		return nil
	}
	p.bytes += len(s)
	if p.bytes > maxDocumentText {
		return documentLimit
	}
	for len(s) > 0 {
		end, count, wordBoundary := len(s), 0, 0
		for i, r := range s {
			if count == documentPartRunes {
				end = i
				if wordBoundary > 0 {
					end = wordBoundary
				}
				break
			}
			count++
			if count >= documentPartRunes/2 && (unicode.IsSpace(r) || unicode.IsPunct(r)) {
				wordBoundary = i + utf8.RuneLen(r)
			}
		}
		if len(p.parts) >= maxDocumentParts {
			return documentLimit
		}
		p.parts = append(p.parts, documentPart{Segment: len(p.parts) + 1, Page: page, Text: s[:end]})
		s = s[end:]
	}
	return nil
}

func (p *documentParts) paragraphs(text string, page int) error {
	start, end := -1, 0
	for offset := 0; offset < len(text); {
		line, _, more := strings.Cut(text[offset:], "\n")
		if strings.TrimSpace(line) == "" {
			if start >= 0 {
				if err := p.add(text[start:end], page); err != nil {
					return err
				}
				start = -1
			}
		} else {
			if start < 0 {
				start = offset
			}
			end = offset + len(line)
		}
		offset += len(line)
		if more {
			offset++
		}
	}
	if start >= 0 {
		return p.add(text[start:end], page)
	}
	return nil
}

func parseDocument(ctx context.Context, format string, raw []byte) (documentParts, error) {
	return parseDocumentOCR(ctx, format, raw, "")
}

func parseDocumentOCR(ctx context.Context, format string, raw []byte, language string) (documentParts, error) {
	var p documentParts
	if len(raw) > maxDocumentUpload {
		return p, documentLimit
	}
	switch format {
	case "txt", "md", "csv":
		text := strings.TrimPrefix(string(raw), "\ufeff")
		if len(text) > maxDocumentText {
			return p, documentLimit
		}
		if !documentTextValid(text) {
			return p, invalidDocument
		}
		if format == "csv" {
			r := csv.NewReader(strings.NewReader(text))
			for {
				start := r.InputOffset()
				if _, err := r.Read(); err != nil {
					if errors.Is(err, io.EOF) {
						break
					}
					return p, invalidDocument
				}
				if err := p.add(text[start:r.InputOffset()], 0); err != nil {
					return p, err
				}
			}
		} else if err := p.paragraphs(strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\r", "\n"), 0); err != nil {
			return p, err
		}
	case "docx":
		if err := parseDOCX(raw, &p); err != nil {
			return p, err
		}
	case "pdf":
		scans := map[int]bool{}
		pages, err := extractPDFPages(ctx, raw, language, scans)
		if err != nil {
			return p, err
		}
		for i, text := range pages {
			start := len(p.parts)
			if err := p.paragraphs(text, i+1); err != nil {
				return p, err
			}
			for j := start; scans[i+1] && j < len(p.parts); j++ {
				p.parts[j].OCR = true
			}
		}
	}
	if len(p.parts) == 0 {
		return p, emptyDocument
	}
	return p, nil
}

const (
	docxWordNS       = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
	docxStrictWordNS = "http://purl.oclc.org/ooxml/wordprocessingml/main"
	docxTypesNS      = "http://schemas.openxmlformats.org/package/2006/content-types"
	docxMainType     = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
)

func parseDOCX(raw []byte, p *documentParts) error {
	z, err := zip.NewReader(bytes.NewReader(raw), int64(len(raw)))
	if err != nil {
		return invalidDocument
	}
	if len(z.File) > 256 {
		return documentLimit
	}
	var (
		mainXML  []byte
		manifest bool
		expanded uint64
	)
	seen := map[string]bool{}
	for _, f := range z.File {
		name := strings.TrimSuffix(f.Name, "/")
		lower := strings.ToLower(name)
		if !utf8.ValidString(name) || name == "." || name == ".." || path.Clean(name) != name || strings.HasPrefix(name, "../") ||
			strings.HasPrefix(name, "/") || strings.ContainsAny(name, "\\:\x00") || seen[lower] ||
			f.Flags&1 != 0 || (f.Mode().Type() != 0 && !f.Mode().IsDir()) ||
			strings.Contains(lower, "vbaproject") || strings.Contains(lower, "vbadata") ||
			strings.HasPrefix(lower, "word/embeddings/") || strings.HasPrefix(lower, "word/activex/") {
			return unsafeDocument
		}
		seen[lower] = true
		if f.UncompressedSize64 > maxDocumentExpanded-expanded {
			return documentLimit
		}
		expanded += f.UncompressedSize64
		reader, err := f.Open()
		if err != nil {
			return invalidDocument
		}
		bounded := io.LimitReader(reader, int64(f.UncompressedSize64)+1)
		var data []byte
		var n int64
		switch {
		case name == "[Content_Types].xml", name == "word/document.xml", strings.HasSuffix(lower, ".rels"):
			data, err = io.ReadAll(bounded)
			n = int64(len(data))
		default:
			n, err = io.Copy(io.Discard, bounded)
		}
		closeErr := reader.Close()
		if err != nil || closeErr != nil || n != int64(f.UncompressedSize64) {
			return invalidDocument
		}
		switch {
		case name == "[Content_Types].xml":
			err = scanDOCXXML(data, func(token xml.Token, depth int) error {
				v, ok := token.(xml.StartElement)
				if !ok {
					return nil
				}
				if depth == 1 && v.Name != (xml.Name{Space: docxTypesNS, Local: "Types"}) {
					return invalidDocument
				}
				var part, contentType string
				for _, a := range v.Attr {
					switch a.Name.Local {
					case "PartName":
						part = a.Value
					case "ContentType":
						contentType = a.Value
					}
				}
				mime := strings.ToLower(contentType)
				if strings.Contains(mime, "macroenabled") || strings.Contains(mime, "vbaproject") || strings.Contains(mime, "oleobject") {
					return unsafeDocument
				}
				if depth == 2 && v.Name == (xml.Name{Space: docxTypesNS, Local: "Override"}) && part == "/word/document.xml" {
					if manifest || contentType != docxMainType {
						return invalidDocument
					}
					manifest = true
				}
				return nil
			})
		case strings.HasSuffix(lower, ".rels"):
			err = scanDOCXXML(data, func(token xml.Token, _ int) error {
				if v, ok := token.(xml.StartElement); ok && v.Name.Local == "Relationship" {
					for _, a := range v.Attr {
						target := strings.TrimSpace(a.Value)
						if a.Name.Local == "TargetMode" && !strings.EqualFold(target, "Internal") ||
							a.Name.Local == "Target" && (strings.ContainsAny(target, ":\\") || strings.HasPrefix(target, "//")) {
							return unsafeDocument
						}
					}
				}
				return nil
			})
		case name == "word/document.xml":
			mainXML = data
		}
		if err != nil {
			return err
		}
	}
	if !manifest || len(mainXML) == 0 {
		return invalidDocument
	}
	return parseDOCXBody(mainXML, p)
}

func scanDOCXXML(raw []byte, handle func(xml.Token, int) error) error {
	dec := xml.NewDecoder(bytes.NewReader(raw))
	depth, roots := 0, 0
	for {
		token, err := dec.Token()
		if errors.Is(err, io.EOF) && depth == 0 && roots == 1 {
			return nil
		}
		if err != nil {
			return invalidDocument
		}
		switch v := token.(type) {
		case xml.Directive:
			return unsafeDocument
		case xml.ProcInst:
			if v.Target != "xml" || roots != 0 {
				return unsafeDocument
			}
		case xml.StartElement:
			if depth == 0 {
				roots++
				if roots != 1 {
					return invalidDocument
				}
			}
			depth++
			if depth > 96 || len(v.Attr) > 128 {
				return documentLimit
			}
		case xml.CharData:
			if depth == 0 && len(bytes.TrimSpace(v)) != 0 {
				return invalidDocument
			}
		}
		if err := handle(token, depth); err != nil {
			return err
		}
		if _, ok := token.(xml.EndElement); ok {
			depth--
		}
	}
}

func parseDOCXBody(raw []byte, parts *documentParts) error {
	var text strings.Builder
	var ns string
	body, para, word, hidden := 0, 0, 0, 0
	sawBody := false
	err := scanDOCXXML(raw, func(token xml.Token, depth int) error {
		switch v := token.(type) {
		case xml.StartElement:
			if depth == 1 {
				ns = v.Name.Space
				if (ns != docxWordNS && ns != docxStrictWordNS) || v.Name.Local != "document" {
					return invalidDocument
				}
			}
			if v.Name.Space != ns {
				return nil
			}
			switch v.Name.Local {
			case "altChunk", "object", "subDoc":
				return unsafeDocument
			case "body":
				if depth != 2 || sawBody {
					return invalidDocument
				}
				body, sawBody = depth, true
			case "del", "moveFrom", "drawing", "pict":
				if hidden == 0 {
					hidden = depth
				}
			case "p":
				if body != 0 && hidden == 0 {
					if para != 0 {
						return invalidDocument
					}
					para = depth
				}
			case "t", "tab", "br", "cr":
				if para != 0 && hidden == 0 {
					switch v.Name.Local {
					case "t":
						word = depth
					case "tab":
						text.WriteByte('\t')
					default:
						text.WriteByte('\n')
					}
				}
			}
		case xml.CharData:
			if word != 0 && hidden == 0 {
				if text.Len()+len(v)+parts.bytes > maxDocumentText {
					return documentLimit
				}
				text.Write(v)
			}
		case xml.EndElement:
			if depth == word {
				word = 0
			}
			if depth == hidden {
				hidden = 0
			}
			if depth == para {
				if err := parts.add(text.String(), 0); err != nil {
					return err
				}
				text.Reset()
				para = 0
			}
			if depth == body {
				body = 0
			}
		}
		return nil
	})
	if err == nil && !sawBody {
		return invalidDocument
	}
	return err
}
