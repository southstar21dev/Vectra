package syllabus

import (
	"fmt"
	"math"
	"regexp"
	"strings"
)

// A syllabus groups items it grades one by one ("Midterm exams: 2 x 45
// points", "Homeworks: Bloomberg Certificate 5 points, StockTrak 5 points").
// The student logs and sees them one by one, so each is a part of its own.

const maxCount = 6

var brackets = regexp.MustCompile(`\s*[(\[].*?[)\]]`)

// singular turns "Midterm exams" into "Midterm exam", "Quizzes" into "Quiz".
func singular(name string) string {
	words := strings.Fields(name)
	if len(words) == 0 {
		return name
	}
	last := words[len(words)-1]
	lower := strings.ToLower(last)
	switch {
	case len(last) <= 3, strings.HasSuffix(lower, "ss"):
	case strings.HasSuffix(lower, "zzes"):
		last = last[:len(last)-3]
	case strings.HasSuffix(lower, "ies"):
		last = last[:len(last)-3] + "y"
	case strings.HasSuffix(lower, "s"):
		last = last[:len(last)-1]
	}
	words[len(words)-1] = last
	return strings.Join(words, " ")
}

func divided(v *float64, n int) *float64 {
	if v == nil {
		return nil
	}
	d := math.Round(*v/float64(n)*100) / 100
	return &d
}

// expandCounts makes a part that stands for count items ("Midterm exams",
// count 2) into numbered parts of its own ("Midterm exam 1", "Midterm exam
// 2"), its weight or points shared out evenly. A replacement that named the
// group stands in for every piece.
func expandCounts(cs []Component) []Component {
	pieces := map[string][]string{}
	var out []Component
	for _, c := range cs {
		n := 0
		if c.Count != nil {
			n = *c.Count
		}
		c.Count = nil
		if n < 2 || n > maxCount || c.IsReplacement() {
			out = append(out, c)
			continue
		}
		base := singular(strings.TrimSpace(brackets.ReplaceAllString(c.Name, "")))
		if base == "" {
			base = c.Name
		}
		for i := 1; i <= n; i++ {
			p := c
			p.Name = fmt.Sprintf("%s %d", base, i)
			p.WeightPercent = divided(c.WeightPercent, n)
			p.Points = divided(c.Points, n)
			// "midterm 2" and "zh2" first, so the second midterm finds its own part.
			var kws []string
			for _, k := range append(append([]string{}, c.Keywords...), strings.ToLower(base)) {
				kws = append(kws, fmt.Sprintf("%s %d", k, i), fmt.Sprintf("%s%d", k, i))
			}
			kws = append(kws, c.Keywords...)
			p.Keywords = uniqueCapped(kws)
			out = append(out, p)
			pieces[strings.ToLower(c.Name)] = append(pieces[strings.ToLower(c.Name)], p.Name)
		}
	}
	for i := range out {
		var replaces []string
		for _, r := range out[i].Replaces {
			if names, ok := pieces[strings.ToLower(strings.TrimSpace(r))]; ok {
				replaces = append(replaces, names...)
			} else {
				replaces = append(replaces, r)
			}
		}
		out[i].Replaces = replaces
	}
	if out == nil {
		out = []Component{}
	}
	return out
}

func uniqueCapped(in []string) []string {
	seen := map[string]bool{}
	out := []string{}
	for _, k := range in {
		if k != "" && !seen[k] && len(out) < maxKeywords {
			seen[k] = true
			out = append(out, k)
		}
	}
	return out
}

// dropGroupTotals leaves out a part that is only the total of the parts
// listed right after (or before) it ("Homeworks, 10 points" over "Bloomberg
// Certificate, 5" and "StockTrak, 5"), when counting it would take the parts
// past what the course is out of.
func dropGroupTotals(cs []Component, totalPoints *float64) []Component {
	value := func(c Component, byPoints bool) (float64, bool) {
		v := c.WeightPercent
		if byPoints {
			v = c.Points
		}
		if v == nil || c.IsReplacement() {
			return 0, false
		}
		return *v, true
	}
	for _, byPoints := range []bool{true, false} {
		limit := 100.0
		if byPoints {
			if totalPoints == nil {
				continue
			}
			limit = *totalPoints
		}
		sum := 0.0
		for _, c := range cs {
			if v, ok := value(c, byPoints); ok {
				sum += v
			}
		}
		for i, c := range cs {
			v, ok := value(c, byPoints)
			if !ok || sum <= limit+0.01 || math.Abs(sum-v-limit) > 0.01 {
				continue
			}
			if runAddsUp(cs, i, v, byPoints, value) {
				return append(append([]Component{}, cs[:i]...), cs[i+1:]...)
			}
		}
	}
	return cs
}

// runAddsUp: two or more parts right after (or right before) part i add up to v.
func runAddsUp(cs []Component, i int, v float64, byPoints bool, value func(Component, bool) (float64, bool)) bool {
	for _, step := range []int{1, -1} {
		sum, n := 0.0, 0
		for j := i + step; j >= 0 && j < len(cs); j += step {
			w, ok := value(cs[j], byPoints)
			if !ok {
				break
			}
			sum += w
			n++
			if n >= 2 && math.Abs(sum-v) <= 0.01 {
				return true
			}
			if sum > v {
				break
			}
		}
	}
	return false
}
