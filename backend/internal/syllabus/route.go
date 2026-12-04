package syllabus

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/http"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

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

	// keyVersion changes when the prompt or the schema does, so old answers
	// are not reused for them.
	keyVersion = "1"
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
	PDF    string `json:"pdf"`
	Text   string `json:"text"`
	Course string `json:"course"`
}

type response struct {
	Rules  Rules `json:"rules"`
	Cached bool  `json:"cached"`
}

// Handler is POST /api/vectra/syllabus:
//
//	{"pdf": "<base64>"} or {"text": "..."}, with an optional "course": the
//	course name the student opened it from.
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
	if s.upstream.Exhausted("all", now) || !s.perUser.Allow(e.Auth.Id, now) || !s.upstream.Allow("all", now) {
		return e.TooManyRequestsError("Too many syllabi read today, try again tomorrow", nil)
	}

	rules, err := s.read(e.Request.Context(), key, doc)
	switch {
	case errors.Is(err, ErrUnreadable):
		return e.Error(http.StatusUnprocessableEntity, "This document could not be read as a syllabus", nil)
	case err != nil:
		e.App.Logger().Warn("syllabus: reading failed", "error", err)
		return e.Error(http.StatusBadGateway, "Could not read the syllabus right now, try again later", nil)
	}
	s.store(e.App, key, rules)
	return e.JSON(http.StatusOK, response{Rules: rules})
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
	hasPDF, hasText := r.PDF != "", strings.TrimSpace(r.Text) != ""
	switch {
	case hasPDF == hasText:
		return Document{}, errors.New("send either pdf or text")
	case hasPDF:
		if base64.StdEncoding.DecodedLen(len(r.PDF)) > MaxPDFBytes+3 {
			return Document{}, errors.New("the PDF is too large")
		}
		pdf, err := base64.StdEncoding.DecodeString(r.PDF)
		// The PDF header may follow a little junk; readers look in the first KiB.
		if err != nil || len(pdf) > MaxPDFBytes || !bytes.Contains(pdf[:min(len(pdf), 1024)], []byte("%PDF-")) {
			return Document{}, errors.New("pdf must be a base64 PDF of at most 8 MiB")
		}
		return Document{PDF: pdf, Course: course}, nil
	default:
		if !utf8.ValidString(r.Text) || utf8.RuneCountInString(r.Text) > MaxTextChars {
			return Document{}, errors.New("text must be UTF-8 of at most 200000 characters")
		}
		return Document{Text: r.Text, Course: course}, nil
	}
}

// cacheKey is the SHA-256 of what decides the answer: the prompt version, the
// model, the course hint and the document.
func cacheKey(model string, doc Document) string {
	h := sha256.New()
	for _, part := range []string{keyVersion, model, strings.ToLower(doc.Course)} {
		h.Write([]byte(part))
		h.Write([]byte{0})
	}
	if len(doc.PDF) > 0 {
		h.Write([]byte("pdf\x00"))
		h.Write(doc.PDF)
	} else {
		h.Write([]byte("text\x00"))
		h.Write([]byte(doc.Text))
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
