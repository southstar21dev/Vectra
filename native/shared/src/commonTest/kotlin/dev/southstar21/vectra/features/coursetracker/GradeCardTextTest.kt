package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals

class GradeCardTextTest {
    @Test fun aPercentNeverReadsAsACutoffItHasNotReached() {
        assertEquals(61, cutoffSafePercent(61.5, DefaultGradingScale), "a 2, with the 3 starting at 62%")
        assertEquals(86, cutoffSafePercent(86.6, DefaultGradingScale))
        assertEquals(64, cutoffSafePercent(63.5, DefaultGradingScale), "no cutoff in the way: rounded as usual")
        assertEquals(62, cutoffSafePercent(62.0, DefaultGradingScale))
        assertEquals(62, cutoffSafePercent(61.99999999999, DefaultGradingScale), "the grade counts it as reached too")
        assertEquals(39, cutoffSafePercent(39.6, listOf(40.0)), "under a must-pass minimum of 40%")
    }

    @Test fun theWeightsAddUpWithTheSyllabussParts() {
        val parts = listOf(
            GradeComponent("q", "Quizzes", "quiz", 20.0, keywords = listOf("quiz")),
            GradeComponent("m", "Midterm", "exam", 30.0, keywords = listOf("midterm")),
            GradeComponent("f", "Final exam", "exam", 50.0, keywords = listOf("final")),
            GradeComponent("r", "Final retake", "exam", replaces = listOf("f"), replaceRule = ReplaceRule.IfFailed),
        )
        val items = listOf(
            AssessmentItem("1", "Quiz 1", 15.0, 20.0, isCompleted = true),
            AssessmentItem("2", "Essay", 8.0, 10.0, weightPercent = 25.0, isCompleted = true),
        )
        assertEquals(125.0, weightTotal(items, parts, null), 1e-9)
        assertEquals(100.0, weightTotal(items, parts, "2"), 1e-9, "the item being edited is added by its field")
        assertEquals(25.0, weightTotal(items, emptyList(), "1"), 1e-9, "without a syllabus, the items' own weights")
    }
}
