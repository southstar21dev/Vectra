package syllabus

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"ganigeorgiev.com/pocketbase/pocketbase/apis"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tests"
	"github.com/stretchr/testify/require"

	"vectra/pb/internal/ratelimit"
	_ "vectra/pb/migrations"
)

type fakeReader struct {
	calls atomic.Int32
	rules Rules
	err   error
}

func (f *fakeReader) Read(context.Context, Document) (Rules, error) {
	f.calls.Add(1)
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
		GradingScale: []Cutoff{{Grade: 2, MinPercent: 50}, {Grade: 3, MinPercent: 63}, {Grade: 4, MinPercent: 76}, {Grade: 5, MinPercent: 88}},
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
	in.GradingScale = []Cutoff{{Grade: 2, MinPercent: 50}, {Grade: 3, MinPercent: 40}, {Grade: 4, MinPercent: 76}, {Grade: 5, MinPercent: 88}}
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
	require.Equal(t, []Cutoff{{5, 88}, {4, 76}, {3, 63}, {2, 50}}, good.GradingScale)
	require.Equal(t, 3, *good.MaxAbsences)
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

func TestTheCacheKeyDependsOnModelCourseAndDocument(t *testing.T) {
	doc := Document{Text: "Midterm 30%", Course: "Marketing"}
	k := cacheKey("m", doc)
	require.Equal(t, k, cacheKey("m", Document{Text: "Midterm 30%", Course: "marketing"}))
	require.NotEqual(t, k, cacheKey("m2", doc))
	require.NotEqual(t, k, cacheKey("m", Document{Text: "Midterm 30%", Course: "Finance"}))
	require.NotEqual(t, k, cacheKey("m", Document{Text: "Midterm 31%", Course: "Marketing"}))
	require.NotEqual(t, k, cacheKey("m", Document{PDF: []byte("Midterm 30%"), Course: "Marketing"}))
}
