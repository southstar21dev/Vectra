// Package syllabus reads a course syllabus into the grading rules the app's
// course tracker uses: the graded components and their share of the grade,
// the grade cutoffs and the attendance limit. The student confirms them in the
// app before anything changes.
//
// POST /api/vectra/syllabus takes the syllabus (a PDF or its text), asks Claude
// for the rules, and keeps the answer under the document's SHA-256, so every
// student of a course pays for one reading at most. The document itself is not
// stored. Without VECTRA_ANTHROPIC_API_KEY the route answers 503.
package syllabus

import (
	"math"
	"strings"
)

// Kinds of graded components. Exams are counted by their weight; quizzes and
// homework are pooled by points within theirs.
const (
	KindExam          = "exam"
	KindQuiz          = "quiz"
	KindHomework      = "homework"
	KindProject       = "project"
	KindPresentation  = "presentation"
	KindParticipation = "participation"
	KindOther         = "other"
)

var kinds = []string{KindExam, KindQuiz, KindHomework, KindProject, KindPresentation, KindParticipation, KindOther}

// Component is one graded part of the course.
type Component struct {
	Name string `json:"name"`
	Kind string `json:"kind"`
	// WeightPercent is its share of the final grade, when the syllabus says.
	WeightPercent *float64 `json:"weightPercent"`
	// MustPass: the course fails without at least MinPassPercent on it.
	MustPass       bool     `json:"mustPass"`
	MinPassPercent *float64 `json:"minPassPercent"`
	// Keywords are words the component's items are likely named with on
	// Moodle ("quiz", "zh", "midterm"), lowercase.
	Keywords []string `json:"keywords"`
}

// Cutoff is the lowest percentage that earns Grade (2 to 5; 1 is a fail).
type Cutoff struct {
	Grade      int     `json:"grade"`
	MinPercent float64 `json:"minPercent"`
}

// Rules is what a syllabus says about grading. Fields it does not state are
// null or empty, never guessed.
type Rules struct {
	// IsSyllabus is false when the document has no grading information.
	IsSyllabus           bool        `json:"isSyllabus"`
	CourseName           string      `json:"courseName"`
	Components           []Component `json:"components"`
	GradingScale         []Cutoff    `json:"gradingScale"`
	MaxAbsences          *int        `json:"maxAbsences"`
	MinAttendancePercent *float64    `json:"minAttendancePercent"`
	// Notes are rules that do not fit the fields, in a sentence or two.
	Notes string `json:"notes"`
}

const (
	maxComponents = 30
	maxKeywords   = 12
	maxNameLen    = 120
	maxNotesLen   = 600
)

// Clean bounds what the model returned: names trimmed and capped, kinds from
// the list, percentages within 0..100, cutoffs only for grades 2..5 and in
// order, at most maxComponents components.
func (r Rules) Clean() Rules {
	out := Rules{
		IsSyllabus: r.IsSyllabus,
		CourseName: capLen(strings.TrimSpace(r.CourseName), maxNameLen),
		Notes:      capLen(strings.TrimSpace(r.Notes), maxNotesLen),
	}
	for _, c := range r.Components {
		name := capLen(strings.TrimSpace(c.Name), maxNameLen)
		if name == "" || len(out.Components) == maxComponents {
			continue
		}
		kind := KindOther
		for _, k := range kinds {
			if c.Kind == k {
				kind = k
			}
		}
		clean := Component{Name: name, Kind: kind, MustPass: c.MustPass, WeightPercent: percent(c.WeightPercent), MinPassPercent: percent(c.MinPassPercent)}
		seen := map[string]bool{}
		for _, k := range c.Keywords {
			k = capLen(strings.ToLower(strings.TrimSpace(k)), 40)
			if k != "" && !seen[k] && len(clean.Keywords) < maxKeywords {
				seen[k] = true
				clean.Keywords = append(clean.Keywords, k)
			}
		}
		if clean.Keywords == nil {
			clean.Keywords = []string{}
		}
		out.Components = append(out.Components, clean)
	}
	if out.Components == nil {
		out.Components = []Component{}
	}
	grades := map[int]float64{}
	for _, c := range r.GradingScale {
		if c.Grade >= 2 && c.Grade <= 5 && !math.IsNaN(c.MinPercent) && c.MinPercent > 0 && c.MinPercent <= 100 {
			grades[c.Grade] = c.MinPercent
		}
	}
	// A usable scale has all four passing grades, each needing more than the one below.
	if len(grades) == 4 && grades[2] < grades[3] && grades[3] < grades[4] && grades[4] < grades[5] {
		for g := 5; g >= 2; g-- {
			out.GradingScale = append(out.GradingScale, Cutoff{Grade: g, MinPercent: grades[g]})
		}
	} else {
		out.GradingScale = []Cutoff{}
	}
	if r.MaxAbsences != nil && *r.MaxAbsences >= 0 && *r.MaxAbsences <= 100 {
		v := *r.MaxAbsences
		out.MaxAbsences = &v
	}
	out.MinAttendancePercent = percent(r.MinAttendancePercent)
	return out
}

func percent(v *float64) *float64 {
	if v == nil || math.IsNaN(*v) || *v < 0 || *v > 100 {
		return nil
	}
	x := math.Round(*v*100) / 100
	return &x
}

func capLen(s string, n int) string {
	r := []rune(s)
	if len(r) > n {
		return string(r[:n])
	}
	return s
}

// schema is the JSON schema the model's answer must follow (structured outputs).
func schema() map[string]any {
	nullable := func(t string) map[string]any {
		return map[string]any{"anyOf": []any{map[string]any{"type": t}, map[string]any{"type": "null"}}}
	}
	return map[string]any{
		"type":                 "object",
		"additionalProperties": false,
		"required":             []string{"isSyllabus", "courseName", "components", "gradingScale", "maxAbsences", "minAttendancePercent", "notes"},
		"properties": map[string]any{
			"isSyllabus": map[string]any{"type": "boolean"},
			"courseName": map[string]any{"type": "string"},
			"components": map[string]any{
				"type": "array",
				"items": map[string]any{
					"type":                 "object",
					"additionalProperties": false,
					"required":             []string{"name", "kind", "weightPercent", "mustPass", "minPassPercent", "keywords"},
					"properties": map[string]any{
						"name":           map[string]any{"type": "string"},
						"kind":           map[string]any{"type": "string", "enum": kinds},
						"weightPercent":  nullable("number"),
						"mustPass":       map[string]any{"type": "boolean"},
						"minPassPercent": nullable("number"),
						"keywords":       map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
					},
				},
			},
			"gradingScale": map[string]any{
				"type": "array",
				"items": map[string]any{
					"type":                 "object",
					"additionalProperties": false,
					"required":             []string{"grade", "minPercent"},
					"properties": map[string]any{
						"grade":      map[string]any{"type": "integer"},
						"minPercent": map[string]any{"type": "number"},
					},
				},
			},
			"maxAbsences":          nullable("integer"),
			"minAttendancePercent": nullable("number"),
			"notes":                map[string]any{"type": "string"},
		},
	}
}
