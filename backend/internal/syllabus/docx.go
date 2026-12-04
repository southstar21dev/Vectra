package syllabus

import (
	"archive/zip"
	"bytes"
	"encoding/xml"
	"errors"
	"io"
	"strings"
)

// maxDocxXML bounds how much of word/document.xml is read, so a zip that
// unpacks to far more than it weighs cannot exhaust memory.
const maxDocxXML = 32 << 20

var errNotDocx = errors.New("not a Word document")

// docxText is the text of a .docx file: paragraphs on their own lines, table
// cells separated by " | " and rows on their own lines, which keeps a grading
// table readable.
func docxText(data []byte) (string, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", errNotDocx
	}
	var body *zip.File
	for _, f := range zr.File {
		if f.Name == "word/document.xml" {
			body = f
			break
		}
	}
	if body == nil {
		return "", errNotDocx
	}
	rc, err := body.Open()
	if err != nil {
		return "", errNotDocx
	}
	defer rc.Close()

	var out strings.Builder
	dec := xml.NewDecoder(io.LimitReader(rc, maxDocxXML))
	inText := false
	cellStarted := false
	for {
		tok, err := dec.Token()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			// A cut-off or odd document still gives what was read so far.
			break
		}
		switch t := tok.(type) {
		case xml.StartElement:
			switch t.Name.Local {
			case "t":
				inText = true
			case "tab":
				out.WriteByte('\t')
			case "br", "cr":
				out.WriteByte('\n')
			case "tc":
				if cellStarted {
					out.WriteString(" | ")
				}
				cellStarted = true
			case "tr":
				cellStarted = false
			}
		case xml.EndElement:
			switch t.Name.Local {
			case "t":
				inText = false
			case "p":
				// Paragraphs inside a cell stay on the cell's line.
				if !cellStarted {
					out.WriteByte('\n')
				} else {
					out.WriteByte(' ')
				}
			case "tr":
				out.WriteByte('\n')
				cellStarted = false
			}
		case xml.CharData:
			if inText {
				out.Write(t)
			}
		}
	}
	// Paragraph breaks inside cells leave runs of spaces: tidy each line.
	lines := strings.Split(out.String(), "\n")
	for i, line := range lines {
		lines[i] = strings.TrimSpace(strings.Join(strings.FieldsFunc(line, func(r rune) bool { return r == ' ' }), " "))
	}
	text := strings.TrimSpace(strings.Join(lines, "\n"))
	if text == "" {
		return "", errNotDocx
	}
	return text, nil
}
