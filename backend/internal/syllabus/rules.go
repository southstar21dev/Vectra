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
	// WeightPercent is its share of the final grade, when the syllabus gives
	// it as a percentage or share.
	WeightPercent *float64 `json:"weightPercent"`
	// Points is what it is worth, when the syllabus gives points. The two are
	// never converted into each other.
	Points *float64 `json:"points"`
	// MustPass: the course fails without at least MinPassPercent on it.
	MustPass       bool     `json:"mustPass"`
	MinPassPercent *float64 `json:"minPassPercent"`
	// Keywords are words the component's items are likely named with on
	// Moodle ("quiz", "zh", "midterm"), lowercase.
	Keywords []string `json:"keywords"`
}

// Cutoff is the least that earns Grade (2 to 5; 1 is a fail): a percentage
// of the course, or a number of points, as the syllabus gives it. A cleaned
// scale uses one of the two for all four grades.
type Cutoff struct {
	Grade      int      `json:"grade"`
	MinPercent *float64 `json:"minPercent"`
	MinPoints  *float64 `json:"minPoints"`
}

// Rules is what a syllabus says about grading. Fields it does not state are
// null or empty, never guessed.
type Rules struct {
	// IsSyllabus is false when the document has no grading information.
	IsSyllabus   bool        `json:"isSyllabus"`
	CourseName   string      `json:"courseName"`
	Components   []Component `json:"components"`
	GradingScale []Cutoff    `json:"gradingScale"`
	// TotalPoints is what a points-graded course is out of (bonus points not
	// counted), when the syllabus says or its parts add up to it.
	TotalPoints          *float64 `json:"totalPoints"`
	MaxAbsences          *int     `json:"maxAbsences"`
	MinAttendancePercent *float64 `json:"minAttendancePercent"`
	// Notes are rules that do not fit the fields, in a sentence or two.
	Notes string `json:"notes"`
}

const (
	maxComponents = 30
	maxKeywords   = 12
	maxNameLen    = 120
	maxNotesLen   = 600
	maxPoints     = 10000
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
		clean := Component{Name: name, Kind: kind, MustPass: c.MustPass, WeightPercent: percent(c.WeightPercent), Points: points(c.Points), MinPassPercent: percent(c.MinPassPercent)}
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
	out.GradingScale = cleanScale(r.GradingScale)
	out.TotalPoints = points(r.TotalPoints)
	if out.TotalPoints != nil && *out.TotalPoints == 0 {
		out.TotalPoints = nil
	}
	if r.MaxAbsences != nil && *r.MaxAbsences >= 0 && *r.MaxAbsences <= 100 {
		v := *r.MaxAbsences
		out.MaxAbsences = &v
	}
	out.MinAttendancePercent = percent(r.MinAttendancePercent)
	return out
}

// cleanScale keeps a scale with all four passing grades in one unit (percent
// or points), each needing more than the one below; anything else is empty.
func cleanScale(in []Cutoff) []Cutoff {
	for _, inPoints := range []bool{false, true} {
		grades := map[int]float64{}
		for _, c := range in {
			v := percent(c.MinPercent)
			if inPoints {
				v = points(c.MinPoints)
			}
			if c.Grade >= 2 && c.Grade <= 5 && v != nil && *v > 0 {
				grades[c.Grade] = *v
			}
		}
		if len(grades) != 4 || grades[2] >= grades[3] || grades[3] >= grades[4] || grades[4] >= grades[5] {
			continue
		}
		out := make([]Cutoff, 0, 4)
		for g := 5; g >= 2; g-- {
			v := grades[g]
			c := Cutoff{Grade: g, MinPercent: &v}
			if inPoints {
				c = Cutoff{Grade: g, MinPoints: &v}
			}
			out = append(out, c)
		}
		return out
	}
	return []Cutoff{}
}

// points is a number of points within reason, rounded to hundredths.
func points(v *float64) *float64 {
	if v == nil || math.IsNaN(*v) || math.IsInf(*v, 0) || *v < 0 || *v > maxPoints {
		return nil
	}
	x := math.Round(*v*100) / 100
	return &x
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
		"required":             []string{"isSyllabus", "courseName", "components", "gradingScale", "totalPoints", "maxAbsences", "minAttendancePercent", "notes"},
		"properties": map[string]any{
			"isSyllabus": map[string]any{"type": "boolean"},
			"courseName": map[string]any{"type": "string"},
			"components": map[string]any{
				"type": "array",
				"items": map[string]any{
					"type":                 "object",
					"additionalProperties": false,
					"required":             []string{"name", "kind", "weightPercent", "points", "mustPass", "minPassPercent", "keywords"},
					"properties": map[string]any{
						"name":           map[string]any{"type": "string"},
						"kind":           map[string]any{"type": "string", "enum": kinds},
						"weightPercent":  nullable("number"),
						"points":         nullable("number"),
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
					"required":             []string{"grade", "minPercent", "minPoints"},
					"properties": map[string]any{
						"grade":      map[string]any{"type": "integer"},
						"minPercent": nullable("number"),
						"minPoints":  nullable("number"),
					},
				},
			},
			"totalPoints":          nullable("number"),
			"maxAbsences":          nullable("integer"),
			"minAttendancePercent": nullable("number"),
			"notes":                map[string]any{"type": "string"},
		},
	}
}
