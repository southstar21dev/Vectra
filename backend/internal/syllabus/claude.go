package syllabus

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/anthropics/anthropic-sdk-go/v2"
	"github.com/anthropics/anthropic-sdk-go/v2/option"
)

// Document is a syllabus to read: a PDF, or plain text.
type Document struct {
	PDF  []byte
	Text string
	// Course is the course the student opened it from, a hint for documents
	// that cover several courses.
	Course string
}

// Reader turns a syllabus into Rules.
type Reader interface {
	Read(ctx context.Context, doc Document) (Rules, error)
	Model() string
}

// ErrUnreadable means the model declined or could not finish; trying the same
// document again will not help.
var ErrUnreadable = errors.New("the syllabus could not be read")

// DefaultModel is small and cheap: reading a syllabus is extraction.
const DefaultModel = "claude-haiku-5-5"

const systemPrompt = `You read university course syllabi (in English or Hungarian) and report how the course is graded, for a student's grade tracker.

Report only what the document states. When something is not stated, use null or leave it out; never guess or fill in typical values.

- components: every graded part of the course (exams, midterms, finals, quizzes, homework, projects, presentations, participation). weightPercent is its share of the final grade in percent. If the syllabus gives points instead (for example "midterm 30 points of 100"), convert to percent of the course total. A group of similar items with one shared weight (for example "quizzes, 20% in total") is one component. kind is one of exam, quiz, homework, project, presentation, participation, other; midterms, finals, "zárthelyi" (ZH) and written or oral exams are exam.
- mustPass and minPassPercent: a component the course cannot be passed without, and the minimum it needs in percent of that component.
- keywords: lowercase words that items of this component are likely to be named with on Moodle, in the document's language and in English (for example "quiz", "kvíz", "zh", "midterm", "homework", "házi", "assignment").
- gradingScale: the minimum percent of the course total for grades 5, 4, 3 and 2 on the Hungarian five-point scale (5 is the best, 1 is a fail). Convert other scales or point thresholds to percent. Leave it empty if the document does not give all four.
- maxAbsences: the most classes a student may miss; minAttendancePercent: the attendance required in percent. null when not stated.
- isSyllabus: false if the document contains no grading information at all.
- notes: at most two short sentences on grading rules that do not fit the fields (for example "best 3 of 4 quizzes count"), or an empty string.`

// Claude reads syllabi with the Claude API.
type Claude struct {
	client anthropic.Client
	model  string
}

// NewClaude returns a Reader that uses apiKey and model (DefaultModel when empty).
func NewClaude(apiKey, model string) *Claude {
	if model == "" {
		model = DefaultModel
	}
	return &Claude{
		client: anthropic.NewClient(option.WithAPIKey(apiKey), option.WithRequestTimeout(3*time.Minute)),
		model:  model,
	}
}

// Model is the model the answers come from.
func (c *Claude) Model() string { return c.model }

// Read asks the model for the document's rules.
func (c *Claude) Read(ctx context.Context, doc Document) (Rules, error) {
	ask := "Report how this course is graded."
	if course := strings.TrimSpace(doc.Course); course != "" {
		ask += fmt.Sprintf(" If the document covers several courses, report the one named %q.", course)
	}
	var blocks []anthropic.ContentBlockParamUnion
	if len(doc.PDF) > 0 {
		blocks = append(blocks, anthropic.NewDocumentBlock(anthropic.Base64PDFSourceParam{Data: base64.StdEncoding.EncodeToString(doc.PDF)}))
	} else {
		blocks = append(blocks, anthropic.NewDocumentBlock(anthropic.PlainTextSourceParam{Data: doc.Text}))
	}
	blocks = append(blocks, anthropic.NewTextBlock(ask))

	resp, err := c.client.Messages.New(ctx, anthropic.MessageNewParams{
		Model:        c.model,
		MaxTokens:    16000,
		System:       []anthropic.TextBlockParam{{Text: systemPrompt}},
		Messages:     []anthropic.MessageParam{anthropic.NewUserMessage(blocks...)},
		OutputConfig: anthropic.OutputConfigParam{Format: anthropic.JSONOutputFormatParam{Schema: schema()}},
	})
	if err != nil {
		return Rules{}, err
	}
	if resp.StopReason == anthropic.StopReasonRefusal || resp.StopReason == anthropic.StopReasonMaxTokens {
		return Rules{}, ErrUnreadable
	}
	var text strings.Builder
	for _, block := range resp.Content {
		if t, ok := block.AsAny().(anthropic.TextBlock); ok {
			text.WriteString(t.Text)
		}
	}
	var rules Rules
	if err := json.Unmarshal([]byte(text.String()), &rules); err != nil {
		return Rules{}, ErrUnreadable
	}
	return rules.Clean(), nil
}
