package syllabus

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"ganigeorgiev.com/pocketbase/pocketbase/apis"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tests"
	"github.com/anthropics/anthropic-sdk-go/v2"
	"github.com/stretchr/testify/require"

	"vectra/pb/internal/ratelimit"
	_ "vectra/pb/migrations"
)

type fakeReader struct {
	calls atomic.Int32
	rules Rules
	err   error
	last  atomic.Pointer[Document]
}

func (f *fakeReader) Read(_ context.Context, doc Document) (Rules, error) {
	f.calls.Add(1)
	f.last.Store(&doc)
	return f.rules, f.err
}

func (f *fakeReader) Model() string { return "test-model" }

func ptr[T any](v T) *T { return &v }

func sampleRules() Rules {
	return Rules{
		IsSyllabus: true,
		CourseName: "Marketing",
		Components: []Component{
			{Name: "Midterm", Kind: KindExam, WeightPercent: ptr(30.0), Keywords: []string{"Midterm", "zh", "midterm"}},
			{Name: "Quizzes", Kind: KindQuiz, WeightPercent: ptr(20.0)},
		},
		GradingScale: percents(50, 63, 76, 88),
		MaxAbsences:  ptr(3),
	}
}

func user(t *testing.T, app core.App, email string) string {
	t.Helper()
	users, err := app.FindCollectionByNameOrId("users")
	require.NoError(t, err)
	u := core.NewRecord(users)
	u.SetEmail(email)
	u.SetPassword("password123")
	require.NoError(t, app.Save(u))
	token, err := u.NewAuthToken()
	require.NoError(t, err)
	return token
}

// scenario posts body to the route as a signed-in user of a fresh app.
func scenario(t *testing.T, s *Service, body string, status int, check func(testing.TB, *tests.TestApp, *http.Response)) {
	t.Helper()
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	defer app.Cleanup()
	token := user(t, app, "a@test.local")
	sc := tests.ApiScenario{
		Method:         http.MethodPost,
		URL:            "/api/vectra/syllabus",
		Body:           strings.NewReader(body),
		Headers:        map[string]string{"Authorization": token},
		ExpectedStatus: status,
		ExpectedContent: []string{
			map[bool]string{true: `"rules"`, false: `"status"`}[status == http.StatusOK],
		},
		TestAppFactory: func(testing.TB) *tests.TestApp { return app },
		BeforeTestFunc: func(_ testing.TB, _ *tests.TestApp, e *core.ServeEvent) {
			e.Router.POST("/api/vectra/syllabus", s.Handler).Bind(apis.RequireAuth("users"))
		},
		AfterTestFunc: check,
	}
	sc.DisableTestAppCleanup = true
	sc.Test(t)
}

func newService(r Reader, perUser int) *Service {
	return New(r, ratelimit.New(perUser, time.Hour), ratelimit.New(100, time.Hour))
}

func TestWithoutAKeyTheRouteIsOff(t *testing.T) {
	scenario(t, New(nil, ratelimit.New(1, time.Hour), ratelimit.New(1, time.Hour)), `{"text":"Midterm 30%"}`, http.StatusServiceUnavailable, nil)
}

func TestTheDocumentMustBeOneOfPDFOrText(t *testing.T) {
	r := &fakeReader{rules: sampleRules()}
	for _, body := range []string{
		`{}`,
		`{"text":"   "}`,
		`{"text":"x","pdf":"JVBERi0="}`,
		`{"pdf":"` + base64.StdEncoding.EncodeToString([]byte("not a pdf")) + `"}`,
		`{"pdf":"%%%"}`,
		`{"docx":"` + base64.StdEncoding.EncodeToString([]byte("not a zip")) + `"}`,
		`{"documents":[{"text":"a"},{"text":"b"},{"text":"c"},{"text":"d"},{"text":"e"}]}`,
		`{"documents":[{"text":"a"}],"text":"b"}`,
		`{"documents":[{"text":"a","pdf":"JVBERi0="}]}`,
	} {
		scenario(t, newService(r, 5), body, http.StatusBadRequest, nil)
	}
	require.Zero(t, r.calls.Load())
}

func TestASyllabusIsReadOnceAndThenServedFromTheCache(t *testing.T) {
	r := &fakeReader{rules: sampleRules()}
	s := newService(r, 1)
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	defer app.Cleanup()
	pdf := base64.StdEncoding.EncodeToString([]byte("%PDF-1.7 grading: midterm 30%"))
	for i, who := range []string{"a@test.local", "b@test.local", "a2@test.local"} {
		token := user(t, app, who)
		sc := tests.ApiScenario{
			Method:          http.MethodPost,
			URL:             "/api/vectra/syllabus",
			Body:            strings.NewReader(`{"pdf":"` + pdf + `","course":"Marketing"}`),
			Headers:         map[string]string{"Authorization": token},
			ExpectedStatus:  http.StatusOK,
			ExpectedContent: []string{`"cached":` + map[bool]string{true: "true", false: "false"}[i > 0], `"weightPercent":30`},
			TestAppFactory:  func(testing.TB) *tests.TestApp { return app },
			BeforeTestFunc: func(_ testing.TB, _ *tests.TestApp, e *core.ServeEvent) {
				e.Router.POST("/api/vectra/syllabus", s.Handler).Bind(apis.RequireAuth("users"))
			},
		}
		sc.DisableTestAppCleanup = true
		sc.Test(t)
	}
	require.EqualValues(t, 1, r.calls.Load(), "one model call for the same document")
}

func TestTheDailyLimitStopsNewReadings(t *testing.T) {
	r := &fakeReader{rules: sampleRules()}
	s := newService(r, 1)
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	defer app.Cleanup()
	token := user(t, app, "a@test.local")
	for i, status := range []int{http.StatusOK, http.StatusTooManyRequests} {
		sc := tests.ApiScenario{
			Method:          http.MethodPost,
			URL:             "/api/vectra/syllabus",
			Body:            strings.NewReader(`{"text":"syllabus ` + string(rune('a'+i)) + `"}`),
			Headers:         map[string]string{"Authorization": token},
			ExpectedStatus:  status,
			ExpectedContent: []string{`"`},
			TestAppFactory:  func(testing.TB) *tests.TestApp { return app },
			BeforeTestFunc: func(_ testing.TB, _ *tests.TestApp, e *core.ServeEvent) {
				e.Router.POST("/api/vectra/syllabus", s.Handler).Bind(apis.RequireAuth("users"))
			},
		}
		sc.DisableTestAppCleanup = true
		sc.Test(t)
	}
	require.EqualValues(t, 1, r.calls.Load())
}

// post sends body to s as the user behind token, in app.
func post(t *testing.T, app *tests.TestApp, s *Service, token, body string, status int) {
	t.Helper()
	sc := tests.ApiScenario{
		Method:          http.MethodPost,
		URL:             "/api/vectra/syllabus",
		Body:            strings.NewReader(body),
		Headers:         map[string]string{"Authorization": token},
		ExpectedStatus:  status,
		ExpectedContent: []string{`"`},
		TestAppFactory:  func(testing.TB) *tests.TestApp { return app },
		BeforeTestFunc: func(_ testing.TB, _ *tests.TestApp, e *core.ServeEvent) {
			e.Router.POST("/api/vectra/syllabus", s.Handler).Bind(apis.RequireAuth("users"))
		},
	}
	sc.DisableTestAppCleanup = true
	sc.Test(t)
}

func TestOnlyReadsTheUserPaysForUseTheirDailySlots(t *testing.T) {
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	defer app.Cleanup()
	token := user(t, app, "a@test.local")
	perUser := ratelimit.New(1, time.Hour)

	// The server's own ceiling is reached: the user keeps their slot.
	full := New(&fakeReader{rules: sampleRules()}, perUser, ratelimit.New(1, time.Hour))
	full.upstream.Allow("all", time.Now())
	post(t, app, full, token, `{"text":"syllabus a"}`, http.StatusTooManyRequests)

	// The model can't be reached: no slot either (with one slot a day, a spent
	// one would make each later request a 429).
	down := &fakeReader{err: &net.OpError{Op: "dial", Net: "tcp", Err: errors.New("connection refused")}}
	post(t, app, New(down, perUser, ratelimit.New(100, time.Hour)), token, `{"text":"syllabus b"}`, http.StatusBadGateway)
	overloaded := &fakeReader{err: &anthropic.Error{StatusCode: 529}}
	post(t, app, New(overloaded, perUser, ratelimit.New(100, time.Hour)), token, `{"text":"syllabus d"}`, http.StatusBadGateway)

	// A document the model read but couldn't use still counts.
	unreadable := New(&fakeReader{err: ErrUnreadable}, perUser, ratelimit.New(100, time.Hour))
	post(t, app, unreadable, token, `{"text":"syllabus c"}`, http.StatusUnprocessableEntity)
	post(t, app, New(&fakeReader{rules: sampleRules()}, perUser, ratelimit.New(100, time.Hour)), token, `{"text":"syllabus e"}`, http.StatusTooManyRequests)
}

func TestACallThatMayHaveRunKeepsTheSlot(t *testing.T) {
	for _, err := range []error{
		context.Canceled,
		fmt.Errorf("post: %w", context.DeadlineExceeded),
		&anthropic.Error{StatusCode: http.StatusBadRequest},
		errors.New("unexpected end of JSON input"),
	} {
		t.Run(err.Error(), func(t *testing.T) {
			app, appErr := tests.NewTestApp()
			require.NoError(t, appErr)
			defer app.Cleanup()
			token := user(t, app, "a@test.local")
			perUser := ratelimit.New(1, time.Hour)
			post(t, app, New(&fakeReader{err: err}, perUser, ratelimit.New(100, time.Hour)), token, `{"text":"syllabus a"}`, http.StatusBadGateway)
			post(t, app, New(&fakeReader{rules: sampleRules()}, perUser, ratelimit.New(100, time.Hour)), token, `{"text":"syllabus b"}`, http.StatusTooManyRequests)
		})
	}
}

func TestAnUnreadableDocumentIs422AndNotCached(t *testing.T) {
	r := &fakeReader{err: ErrUnreadable}
	scenario(t, newService(r, 5), `{"text":"lorem ipsum"}`, http.StatusUnprocessableEntity, func(t testing.TB, app *tests.TestApp, _ *http.Response) {
		n, err := app.CountRecords(Collection)
		require.NoError(t, err)
		require.Zero(t, n)
	})
}

func TestCleanBoundsWhatTheModelSaid(t *testing.T) {
	in := sampleRules()
	in.Components = append(in.Components,
		Component{Name: "  ", Kind: KindExam},
		Component{Name: "Final", Kind: "essay", WeightPercent: ptr(140.0), MinPassPercent: ptr(-5.0)},
	)
	in.GradingScale = percents(50, 40, 76, 88)
	in.MaxAbsences = ptr(-1)
	out := in.Clean()

	require.Len(t, out.Components, 3, "a nameless component is dropped")
	require.Equal(t, []string{"midterm", "zh"}, out.Components[0].Keywords, "lowercase, no repeats")
	require.Equal(t, []string{}, out.Components[1].Keywords)
	final := out.Components[2]
	require.Equal(t, KindOther, final.Kind)
	require.Nil(t, final.WeightPercent)
	require.Nil(t, final.MinPassPercent)
	require.Empty(t, out.GradingScale, "cutoffs out of order are dropped")
	require.Nil(t, out.MaxAbsences)

	good := sampleRules().Clean()
	require.Equal(t, []Cutoff{
		{Grade: 5, MinPercent: ptr(88.0)}, {Grade: 4, MinPercent: ptr(76.0)}, {Grade: 3, MinPercent: ptr(63.0)}, {Grade: 2, MinPercent: ptr(50.0)},
	}, good.GradingScale)
	require.Equal(t, 3, *good.MaxAbsences)
}

// percents is a scale for grades 2, 3, 4 and 5, in that order, in percent.
func percents(two, three, four, five float64) []Cutoff {
	return []Cutoff{{Grade: 2, MinPercent: &two}, {Grade: 3, MinPercent: &three}, {Grade: 4, MinPercent: &four}, {Grade: 5, MinPercent: &five}}
}

func TestAPointsCourseKeepsItsPoints(t *testing.T) {
	in := Rules{
		IsSyllabus: true,
		Components: []Component{
			{Name: "Homeworks", Kind: KindHomework, Points: ptr(10.0)},
			{Name: "Midterm exams", Kind: KindExam, Points: ptr(90.0), MustPass: true, MinPassPercent: ptr(50.0)},
		},
		// Points over 100 are fine for a points course; the scale is in points, not percent.
		GradingScale: []Cutoff{{Grade: 2, MinPoints: ptr(51.0)}, {Grade: 3, MinPoints: ptr(67.0)}, {Grade: 4, MinPoints: ptr(77.0)}, {Grade: 5, MinPoints: ptr(87.0)}},
		TotalPoints:  ptr(100.0),
	}
	out := in.Clean()
	require.Equal(t, 10.0, *out.Components[0].Points)
	require.Nil(t, out.Components[0].WeightPercent)
	require.Equal(t, []Cutoff{
		{Grade: 5, MinPoints: ptr(87.0)}, {Grade: 4, MinPoints: ptr(77.0)}, {Grade: 3, MinPoints: ptr(67.0)}, {Grade: 2, MinPoints: ptr(51.0)},
	}, out.GradingScale)
	require.Equal(t, 100.0, *out.TotalPoints)

	// Four cutoffs split between the units make no scale.
	mixed := in
	mixed.GradingScale = []Cutoff{{Grade: 2, MinPoints: ptr(51.0)}, {Grade: 3, MinPoints: ptr(67.0)}, {Grade: 4, MinPercent: ptr(77.0)}, {Grade: 5, MinPercent: ptr(87.0)}}
	require.Empty(t, mixed.Clean().GradingScale)
	// Out of reach points are dropped.
	in.TotalPoints = ptr(-3.0)
	require.Nil(t, in.Clean().TotalPoints)
}

func TestTheSchemaRequiresEveryField(t *testing.T) {
	raw, err := json.Marshal(schema())
	require.NoError(t, err)
	var s struct {
		Required   []string                   `json:"required"`
		Properties map[string]json.RawMessage `json:"properties"`
	}
	require.NoError(t, json.Unmarshal(raw, &s))
	require.Len(t, s.Required, len(s.Properties), "structured outputs need every property required")
}

func text(course string, texts ...string) Document {
	doc := Document{Course: course}
	for _, t := range texts {
		doc.Parts = append(doc.Parts, Part{Text: t})
	}
	return doc
}

func TestTheCacheKeyDependsOnModelCourseAndDocument(t *testing.T) {
	doc := text("Marketing", "Midterm 30%")
	k := cacheKey("m", doc)
	require.Equal(t, k, cacheKey("m", text("marketing", "Midterm 30%")))
	require.NotEqual(t, k, cacheKey("m2", doc))
	require.NotEqual(t, k, cacheKey("m", text("Finance", "Midterm 30%")))
	require.NotEqual(t, k, cacheKey("m", text("Marketing", "Midterm 31%")))
	require.NotEqual(t, k, cacheKey("m", Document{Parts: []Part{{PDF: []byte("Midterm 30%")}}, Course: "Marketing"}))
	// Where one file ends and the next begins counts too.
	require.NotEqual(t, cacheKey("m", text("x", "ab", "c")), cacheKey("m", text("x", "a", "bc")))
	require.NotEqual(t, cacheKey("m", text("x", "Midterm 30%", "Final 70%")), k)
}

// wordFile is a minimal .docx with a paragraph and a one-row table.
func wordFile(t *testing.T) []byte {
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	w, err := zw.Create("word/document.xml")
	require.NoError(t, err)
	_, err = w.Write([]byte(`<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>` +
		`<w:p><w:r><w:t>Assessment</w:t></w:r></w:p>` +
		`<w:tbl><w:tr><w:tc><w:p><w:r><w:t>Midterm</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>40%</w:t></w:r></w:p></w:tc></w:tr></w:tbl>` +
		`<w:p><w:r><w:t xml:space="preserve">Final exam </w:t></w:r><w:r><w:t>60%</w:t></w:r></w:p>` +
		`</w:body></w:document>`))
	require.NoError(t, err)
	require.NoError(t, zw.Close())
	return buf.Bytes()
}

func TestAWordFileIsReadAsItsText(t *testing.T) {
	got, err := docxText(wordFile(t))
	require.NoError(t, err)
	require.Equal(t, "Assessment\nMidterm | 40%\nFinal exam 60%", got)
}

func TestTheLectureAndSeminarFilesAreReadTogether(t *testing.T) {
	r := &fakeReader{rules: sampleRules()}
	pdf := base64.StdEncoding.EncodeToString([]byte("%PDF-1.7 seminar"))
	docx := base64.StdEncoding.EncodeToString(wordFile(t))
	body := `{"course":"Law","documents":[{"name":"Syllabus.docx","docx":"` + docx + `"},{"name":"Seminar.pdf","pdf":"` + pdf + `"}]}`
	scenario(t, newService(r, 5), body, http.StatusOK, nil)
	require.EqualValues(t, 1, r.calls.Load(), "one model call for both files")
	doc := r.last.Load()
	require.Len(t, doc.Parts, 2)
	require.Equal(t, "Syllabus.docx", doc.Parts[0].Name)
	require.Contains(t, doc.Parts[0].Text, "Midterm | 40%")
	require.Equal(t, "Seminar.pdf", doc.Parts[1].Name)
	require.NotEmpty(t, doc.Parts[1].PDF)
}

func TestAComprehensiveExamReplacesTheMidtermAndTheFinal(t *testing.T) {
	in := Rules{IsSyllabus: true, Components: []Component{
		{Name: "Quizzes", Kind: KindQuiz, WeightPercent: ptr(15.0), Keywords: []string{"quiz"}},
		{Name: "Midterm exam", Kind: KindExam, WeightPercent: ptr(30.0), MustPass: true, Keywords: []string{"midterm"}},
		{Name: "Final exam", Kind: KindExam, WeightPercent: ptr(35.0), MustPass: true, Keywords: []string{"final"}},
		{
			Name: "Comprehensive exam", Kind: KindExam, WeightPercent: ptr(65.0), MustPass: true,
			Keywords:    []string{"comprehensive", "midterm", "final", "Final exam"},
			Replaces:    []string{"midterm EXAM", " Final  exam", "Nowhere", "Comprehensive exam", "Final exam"},
			ReplaceRule: "sometimes", MaxGrade: ptr(9), MaxPercent: ptr(140.0),
		},
	}}
	out := in.Clean()
	comp := out.Components[3]
	require.True(t, comp.IsReplacement())
	require.Equal(t, []string{"Midterm exam", "Final exam"}, comp.Replaces, "names as the components spell them, no unknown, itself or repeats")
	require.Equal(t, ReplaceIfFailed, comp.ReplaceRule, "a replacement without a known rule is for those who failed")
	require.Equal(t, []string{"comprehensive"}, comp.Keywords, "the replaced parts' words stay theirs")
	require.Nil(t, comp.MaxGrade)
	require.Nil(t, comp.MaxPercent)
	for _, c := range out.Components[:3] {
		require.False(t, c.IsReplacement())
		require.Equal(t, ReplaceNone, c.ReplaceRule)
		require.Equal(t, []string{}, c.Replaces)
	}
}

func TestReplacementsNeverLoop(t *testing.T) {
	in := Rules{IsSyllabus: true, Components: []Component{
		{Name: "Midterm", Kind: KindExam, WeightPercent: ptr(50.0)},
		{Name: "Retake", Kind: KindExam, Replaces: []string{"Midterm", "Second retake"}, ReplaceRule: ReplaceIfBetter, MaxGrade: ptr(2), MaxPercent: ptr(60.0)},
		{Name: "Second retake", Kind: KindExam, Replaces: []string{"Retake"}, ReplaceRule: ReplaceAlways},
		{Name: "Final", Kind: KindExam, WeightPercent: ptr(50.0), Replaces: []string{"Nothing here"}, ReplaceRule: ReplaceAlways, MaxGrade: ptr(3)},
	}}
	out := in.Clean()
	require.Equal(t, []string{"Midterm"}, out.Components[1].Replaces, "a later replacement is not a target")
	require.Equal(t, ReplaceIfBetter, out.Components[1].ReplaceRule)
	require.Equal(t, 2, *out.Components[1].MaxGrade)
	require.Equal(t, 60.0, *out.Components[1].MaxPercent)
	require.Equal(t, []string{"Retake"}, out.Components[2].Replaces, "a retake of the retake")
	final := out.Components[3]
	require.False(t, final.IsReplacement(), "replacing nothing that exists is an ordinary part")
	require.Equal(t, ReplaceNone, final.ReplaceRule)
	require.Nil(t, final.MaxGrade)
}

func TestGroupedItemsBecomePartsOfTheirOwn(t *testing.T) {
	f := func(v float64) *float64 { return &v }
	two := 2
	r := Rules{IsSyllabus: true, TotalPoints: f(100), Components: []Component{
		{Name: "Homeworks", Kind: KindHomework, Points: f(10), Keywords: []string{"homework"}},
		{Name: "Bloomberg Certificate", Kind: KindHomework, Points: f(5)},
		{Name: "StockTrak", Kind: KindHomework, Points: f(5)},
		{Name: "Midterm exams", Kind: KindExam, Points: f(90), MustPass: true, Count: &two, Keywords: []string{"midterm", "zh"}},
		{Name: "Retake", Kind: KindExam, Replaces: []string{"Midterm exams"}, ReplaceRule: ReplaceIfFailed},
	}}.Clean()
	var names []string
	for _, c := range r.Components {
		names = append(names, c.Name)
	}
	require.Equal(t, []string{"Bloomberg Certificate", "StockTrak", "Midterm exam 1", "Midterm exam 2", "Retake"}, names)
	require.Equal(t, 45.0, *r.Components[2].Points)
	require.True(t, r.Components[3].MustPass)
	require.Contains(t, r.Components[3].Keywords, "midterm 2")
	require.Contains(t, r.Components[3].Keywords, "zh2")
	require.Nil(t, r.Components[2].Count)
	require.Equal(t, []string{"Midterm exam 1", "Midterm exam 2"}, r.Components[4].Replaces)
}

func TestATotalThatFitsTheCourseIsKept(t *testing.T) {
	f := func(v float64) *float64 { return &v }
	r := Rules{IsSyllabus: true, TotalPoints: f(20), Components: []Component{
		{Name: "Homework", Points: f(10)},
		{Name: "Quiz A", Points: f(5)},
		{Name: "Quiz B", Points: f(5)},
	}}.Clean()
	require.Len(t, r.Components, 3, "the parts add up to the course, so none is a group total")
}
