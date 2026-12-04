package syllabus

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/anthropics/anthropic-sdk-go/v2"

	"ganigeorgiev.com/pocketbase/dbx"
	"ganigeorgiev.com/pocketbase/pocketbase/core"

	"vectra/pb/internal/ratelimit"
)

const (
	// Collection is where the answers are kept (migration 19).
	Collection = "syllabus_rules"

	// MaxPDFBytes and MaxTextChars bound one document. A syllabus is a few
	// pages; these leave room for a scanned one.
	MaxPDFBytes  = 8 << 20
	MaxTextChars = 200_000
	maxCourseLen = 200

	// MaxParts and MaxTotalBytes bound one request: a course's lecture and
	// seminar files, read together.
	MaxParts      = 4
	MaxTotalBytes = 16 << 20
	maxFileName   = 200

	// keyVersion changes when the prompt or the schema does, so old answers
	// are not reused for them.
	keyVersion = "8"
)

// Service is the syllabus route's state. A nil reader means the feature is off.
type Service struct {
	reader   Reader
	perUser  *ratelimit.Limiter
	upstream *ratelimit.Limiter
	now      func() time.Time

	mu      sync.Mutex
	pending map[string]*call
}

type call struct {
	done  chan struct{}
	rules Rules
	err   error
}

// New returns the service. perUser bounds documents read per user, upstream
// all reads; answers from the cache count against neither.
func New(reader Reader, perUser, upstream *ratelimit.Limiter) *Service {
	return &Service{reader: reader, perUser: perUser, upstream: upstream, now: time.Now, pending: map[string]*call{}}
}

// NewFromEnv reads VECTRA_ANTHROPIC_API_KEY and VECTRA_SYLLABUS_MODEL; without
// a key the service is off.
func NewFromEnv(getenv func(string) string, perUser, upstream *ratelimit.Limiter) *Service {
	var reader Reader
	if key := strings.TrimSpace(getenv("VECTRA_ANTHROPIC_API_KEY")); key != "" {
		reader = NewClaude(key, strings.TrimSpace(getenv("VECTRA_SYLLABUS_MODEL")))
	}
	return New(reader, perUser, upstream)
}

// Enabled says whether syllabi can be read (an API key is set).
func (s *Service) Enabled() bool { return s != nil && s.reader != nil }

type request struct {
	part
	Documents []part `json:"documents"`
	Course    string `json:"course"`
}

// part is one file as sent: exactly one of pdf, docx (both base64) or text.
type part struct {
	Name string `json:"name"`
	PDF  string `json:"pdf"`
	Docx string `json:"docx"`
	Text string `json:"text"`
}

type response struct {
	Rules  Rules `json:"rules"`
	Cached bool  `json:"cached"`
}

// Handler is POST /api/vectra/syllabus:
//
//	{"documents": [{"name": "...", "pdf" | "docx": "<base64>" | "text": "..."}, ...]}
//	or one file at the top level ({"pdf": "<base64>"}), with an optional
//	"course": the course name the student opened it from. Up to four files
//	of one course are read together, in one model call.
//
// It answers {"rules": Rules, "cached": bool}: 503 when the feature is off,
// 429 over the limits, 422 when the document could not be read and 502 when
// the model could not be reached.
func (s *Service) Handler(e *core.RequestEvent) error {
	if e.Auth == nil {
		return e.UnauthorizedError("Authentication required", nil)
	}
	if !s.Enabled() {
		return e.Error(http.StatusServiceUnavailable, "Syllabus reading is not set up on this server", nil)
	}
	var body request
	if err := e.BindBody(&body); err != nil {
		return e.BadRequestError("Invalid request body", err)
	}
	doc, err := body.document()
	if err != nil {
		return e.BadRequestError(err.Error(), nil)
	}
	key := cacheKey(s.reader.Model(), doc)

	if rules, ok := s.cached(e.App, key); ok {
		return e.JSON(http.StatusOK, response{Rules: rules, Cached: true})
	}
	now := s.now()
	if s.upstream.Exhausted("all", now) || !s.perUser.Allow(e.Auth.Id, now) {
		return e.TooManyRequestsError("Too many syllabi read today, try again tomorrow", nil)
	}
	// The user's slot is taken first, so parallel requests cannot pass the
	// per-user limit together, and given back when the read is not theirs to
	// pay for: the server's own daily ceiling refusing it, or the model never
	// running (unreachable or overloaded). Every model call still counts
	// against upstream.
	if !s.upstream.Allow("all", now) {
		s.perUser.Release(e.Auth.Id, now)
		return e.TooManyRequestsError("Too many syllabi read today, try again tomorrow", nil)
	}

	rules, err := s.read(e.Request.Context(), key, doc)
	switch {
	case errors.Is(err, ErrUnreadable):
		// Kept: the model read the whole document, often to its token limit,
		// so a free retry would let one user spend the shared budget.
		return e.Error(http.StatusUnprocessableEntity, "This document could not be read as a syllabus", nil)
	case err != nil:
		if modelNeverRan(err) {
			s.perUser.Release(e.Auth.Id, now)
		}
		e.App.Logger().Warn("syllabus: reading failed", "error", err)
		return e.Error(http.StatusBadGateway, "Could not read the syllabus right now, try again later", nil)
	}
	s.store(e.App, key, rules)
	return e.JSON(http.StatusOK, response{Rules: rules})
}

// modelNeverRan reports whether err means the model was never reached or
// turned the call away before reading (overloaded, rate limited, a server
// error), so nothing was spent on it. A client that hung up, a timeout or a
// request the model refused for its content all keep the slot: the call may
// have run, and a free retry would let one user spend the shared budget.
func modelNeverRan(err error) bool {
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return false
	}
	var api *anthropic.Error
	if errors.As(err, &api) {
		return api.StatusCode == http.StatusTooManyRequests || api.StatusCode >= http.StatusInternalServerError
	}
	var dns *net.DNSError
	var op *net.OpError
	return errors.As(err, &dns) || (errors.As(err, &op) && op.Op == "dial")
}

// read runs one model call per key at a time: a second request for the same
// document waits for the first one's answer.
func (s *Service) read(ctx context.Context, key string, doc Document) (Rules, error) {
	s.mu.Lock()
	if c, ok := s.pending[key]; ok {
		s.mu.Unlock()
		select {
		case <-c.done:
			return c.rules, c.err
		case <-ctx.Done():
			return Rules{}, ctx.Err()
		}
	}
	c := &call{done: make(chan struct{})}
	s.pending[key] = c
	s.mu.Unlock()

	// The model call outlives a client that hung up, so the answer still
	// reaches the cache.
	c.rules, c.err = s.reader.Read(context.WithoutCancel(ctx), doc)
	close(c.done)
	s.mu.Lock()
	delete(s.pending, key)
	s.mu.Unlock()
	return c.rules, c.err
}

func (r request) document() (Document, error) {
	course := capLen(strings.TrimSpace(r.Course), maxCourseLen)
	parts := r.Documents
	if len(parts) == 0 {
		parts = []part{r.part}
	} else if !r.part.empty() {
		return Document{}, errors.New("send the files in documents only")
	}
	if len(parts) > MaxParts {
		return Document{}, fmt.Errorf("send at most %d documents", MaxParts)
	}
	doc := Document{Course: course}
	total, chars := 0, 0
	for _, p := range parts {
		got, err := p.decode()
		if err != nil {
			return Document{}, err
		}
		total += len(got.PDF) + len(got.Text)
		chars += utf8.RuneCountInString(got.Text)
		doc.Parts = append(doc.Parts, got)
	}
	if total > MaxTotalBytes {
		return Document{}, errors.New("the documents are too large together")
	}
	if chars > MaxTextChars {
		return Document{}, errors.New("the documents have too much text together")
	}
	return doc, nil
}

func (p part) empty() bool { return p.PDF == "" && p.Docx == "" && strings.TrimSpace(p.Text) == "" }

func (p part) decode() (Part, error) {
	name := capLen(strings.TrimSpace(p.Name), maxFileName)
	given := 0
	for _, v := range []string{p.PDF, p.Docx, strings.TrimSpace(p.Text)} {
		if v != "" {
			given++
		}
	}
	if given != 1 {
		return Part{}, errors.New("send each document as one of pdf, docx or text")
	}
	switch {
	case p.PDF != "":
		pdf, err := decodeFile(p.PDF)
		// The PDF header may follow a little junk; readers look in the first KiB.
		if err != nil || !bytes.Contains(pdf[:min(len(pdf), 1024)], []byte("%PDF-")) {
			return Part{}, errors.New("pdf must be a base64 PDF of at most 8 MiB")
		}
		return Part{Name: name, PDF: pdf}, nil
	case p.Docx != "":
		data, err := decodeFile(p.Docx)
		if err != nil {
			return Part{}, errors.New("docx must be a base64 Word file of at most 8 MiB")
		}
		text, err := docxText(data)
		if err != nil {
			return Part{}, errors.New("docx must be a Word (.docx) file with text in it")
		}
		return Part{Name: name, Text: text}, nil
	default:
		if !utf8.ValidString(p.Text) || utf8.RuneCountInString(p.Text) > MaxTextChars {
			return Part{}, errors.New("text must be UTF-8 of at most 200000 characters")
		}
		return Part{Name: name, Text: p.Text}, nil
	}
}

// decodeFile is base64 of at most MaxPDFBytes.
func decodeFile(b64 string) ([]byte, error) {
	if base64.StdEncoding.DecodedLen(len(b64)) > MaxPDFBytes+3 {
		return nil, errors.New("too large")
	}
	data, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(data) == 0 || len(data) > MaxPDFBytes {
		return nil, errors.New("not a file")
	}
	return data, nil
}

// cacheKey is the SHA-256 of what decides the answer: the prompt version, the
// model, the course hint and the document.
func cacheKey(model string, doc Document) string {
	h := sha256.New()
	for _, part := range []string{keyVersion, model, strings.ToLower(doc.Course)} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	// Each part's kind, length and bytes, so the parts' boundaries are part of the key.
	for _, p := range doc.Parts {
		kind, data := "text", []byte(p.Text)
		if len(p.PDF) > 0 {
			kind, data = "pdf", p.PDF
		}
		fmt.Fprintf(h, "%s:%d:%s\x00", kind, len(data), p.Name)
		h.Write(data)
	}
	return hex.EncodeToString(h.Sum(nil))
}

func (s *Service) cached(app core.App, key string) (Rules, bool) {
	rec, err := app.FindFirstRecordByFilter(Collection, "key = {:k}", dbx.Params{"k": key})
	if err != nil {
		return Rules{}, false
	}
	var rules Rules
	if err := rec.UnmarshalJSONField("rules", &rules); err != nil {
		return Rules{}, false
	}
	return rules.Clean(), true
}

func (s *Service) store(app core.App, key string, rules Rules) {
	col, err := app.FindCollectionByNameOrId(Collection)
	if err != nil {
		return
	}
	rec := core.NewRecord(col)
	rec.Set("key", key)
	rec.Set("model", s.reader.Model())
	rec.Set("rules", rules)
	// A concurrent request may have stored it first (unique key): that copy is as good.
	_ = app.Save(rec)
}
