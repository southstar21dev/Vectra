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

// Part is one file of a course's syllabus: a PDF, or plain text (a Word
// file arrives here as its text).
type Part struct {
	// Name is the file's name, shown to the model as the document's title.
	Name string
	PDF  []byte
	Text string
}

// Document is what is read in one go: the syllabus files of one course, such
// as the lecture's and the seminar's.
type Document struct {
	Parts []Part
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

- Report every number exactly as the document gives it. Never convert points into percentages or percentages into points, and never compute a share the document does not state.
- components: every graded part of the course (exams, midterms, finals, quizzes, homework, projects, presentations, participation, certificates). weightPercent is its share of the final grade, only when the document gives a percentage or share. points is what it is worth, only when the document gives points (for example "Homeworks: 10 points" is points 10, weightPercent null). Every item the document grades on its own is its own component, never folded into a group: "2 midterms, 2x45 points" is "Midterm 1" and "Midterm 2" with points 45 each, and "Homeworks: Bloomberg Certificate 5 points, StockTrak 5 points" is "Bloomberg Certificate" and "StockTrak" with points 5 each. Number repeated items in order (Midterm 1, Midterm 2) unless the document names them. Only items pooled under one shared total and never weighted one by one (for example "weekly quizzes, 20% in total", "the best 8 of 10 quizzes") are one component with the total. Give a numbered component the number in its keywords too (for example "midterm 1", "zh 1"). Never list a group's total as a component next to its items: "Homeworks, 10 points" made of "Bloomberg Certificate, 5" and "StockTrak, 5" is only those two. count: when a component still stands for several items graded one by one (for example "Midterm exams, 90 points" when the document says there are two midterms), how many; null for a single item or a pool. kind is one of exam, quiz, homework, project, presentation, participation, other; midterms, finals, "zárthelyi" (ZH) and written or oral exams are exam.
- mustPass and minPassPercent: a component the course cannot be passed without, and the least it needs in percent of that component's own points (for example "at least 45 of the 90 points" is 50).
- keywords: lowercase words that items of this component are likely to be named with on Moodle, in the document's language and in English (for example "quiz", "kvíz", "zh", "midterm", "homework", "házi", "assignment").
- replaces: a part that stands in for other parts instead of adding to them (a retake or resit, a make-up exam, "pótZH", "javítóZH", a comprehensive exam instead of the midterm and the final) is its own component, with the exact names of the components it replaces; for every other part, an empty list. When the document says every exam can be retaken, add a retake component for each exam that can be. Give a replacement its own weightPercent or points as the document states them (null when it does not), and never count a replacement in the totals: the ordinary parts alone add up to the whole grade and to totalPoints.
- replaceRule: ifFailed when only students who failed or missed what it replaces may take it, or only then does it count; ifBetter when the better of the two results counts; always when, once taken, its result counts instead even if it is lower; none for an ordinary part.
- maxGrade: the best course grade a student who uses the replacement can get, when the document caps it (for example "after a retake the grade is at most 2"), else null. maxPercent: the most the replacement's result can count for, in percent of its own points, when the document caps it, else null. Both are null for an ordinary part.
- Mock, practice, sample or trial exams and tests ("mock exam", "próbaZH", "gyakorló teszt") are not components unless the document explicitly says they count toward the grade; then include them, with a name that says mock or practice as the document does (for example "Mock exam").
- A replacement's keywords are only words its own items are named with ("retake", "pót", "javító", "comprehensive"), never the words of the parts it replaces.
- gradingScale: the least needed for grades 5, 4, 3 and 2 on the Hungarian five-point scale (5 is the best, 1 is a fail). Use minPercent when the document gives percentages and minPoints when it gives points (for example "51 - Pass, 67 - Satisfactory" on a course graded in points is minPoints 51 for grade 2 and 67 for grade 3); fill only one of the two, the same one for all four grades. Grade names: 5 excellent/jeles, 4 good/jó, 3 satisfactory/közepes, 2 pass/elégséges. Leave the list empty if the document does not give all four.
- totalPoints: for a course graded in points, the points it is out of, not counting bonus points, when the document states it or its parts add up to it. null for a course graded in percentages.
- maxAbsences: the most classes a student may miss; "at least 9 of 13 classes" means 4. minAttendancePercent: the attendance required, only when the document gives it in percent. null when not stated.
- isSyllabus: false if the document contains no grading information at all.
- Several documents may come from the same course (for example one from the lecture's Moodle page and one from the seminar's). Combine them into one set of rules for the whole course: the final grade, its parts and their weights. When they disagree, follow the one that is the official syllabus or the more specific one. Documents without grading information (reading material, slides) are ignored.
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
	if len(doc.Parts) > 1 {
		ask = "These documents are from the same course. Report how the course is graded, combining them."
	}
	if course := strings.TrimSpace(doc.Course); course != "" {
		ask += fmt.Sprintf(" If the document covers several courses, report the one named %q.", course)
	}
	var blocks []anthropic.ContentBlockParamUnion
	for _, part := range doc.Parts {
		block := anthropic.NewDocumentBlock(anthropic.PlainTextSourceParam{Data: part.Text})
		if len(part.PDF) > 0 {
			block = anthropic.NewDocumentBlock(anthropic.Base64PDFSourceParam{Data: base64.StdEncoding.EncodeToString(part.PDF)})
		}
		if name := strings.TrimSpace(part.Name); name != "" {
			block.OfDocument.Title = anthropic.String(name)
		}
		blocks = append(blocks, block)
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
