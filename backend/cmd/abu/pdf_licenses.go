package main

import (
	"embed"
	"fmt"
	"io"
)

//go:embed pdf-licenses/*
var pdfLicenses embed.FS

func printPDFLicenses(w io.Writer) error {
	entries, err := pdfLicenses.ReadDir("pdf-licenses")
	if err != nil {
		return err
	}
	for _, entry := range entries {
		body, err := pdfLicenses.ReadFile("pdf-licenses/" + entry.Name())
		if err != nil {
			return err
		}
		if _, err := fmt.Fprintf(w, "%s\n\n%s\n\n", entry.Name(), body); err != nil {
			return err
		}
	}
	return nil
}
