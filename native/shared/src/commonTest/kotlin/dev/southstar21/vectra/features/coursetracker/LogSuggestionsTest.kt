package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The parts the add sheet offers as "still to log". */
class LogSuggestionsTest {
    private val quizzes = GradeComponent("q", "Quizzes", "quiz", 15.0, keywords = listOf("quiz"))
    private val midterm = GradeComponent("m", "Midterm exam", "exam", 30.0, maxPoints = 50.0, keywords = listOf("midterm"))
    private val final = GradeComponent("f", "Final exam", "exam", 35.0, keywords = listOf("final"))
    private val retake = GradeComponent("r", "Comprehensive exam", "exam", 65.0, replaces = listOf("m", "f"))
    private val parts = listOf(quizzes, midterm, final, retake)

    private fun item(name: String, max: Double = 10.0, date: String? = null) = AssessmentItem(name, name, 8.0, max, date = date)

    @Test fun theNextNumberFollowsTheName() {
        assertEquals("Quiz 4", nextInSeries("Quiz 3"))
        assertEquals("ZH3", nextInSeries("ZH2"))
        assertEquals("Homework 10", nextInSeries("Homework 9 "))
        assertNull(nextInSeries("Midterm"))
        assertNull(nextInSeries("Quiz 1: Chapter 3"), "a second number makes it a name")
        assertNull(nextInSeries("Midterm 2026"), "a year is not a series")
    }

    @Test fun emptyPartsAndTheNextInASeriesAreOffered() {
        val logged = listOf(item("Quiz 1", date = "2026-09-12"), item("Quiz 3", date = "2026-10-10"), item("Quiz 2", date = "2026-09-26"))
        val s = logSuggestions(logged, parts)
        assertEquals(listOf("Quiz 4", "Midterm exam", "Final exam"), s.map { it.name })
        assertEquals(quizzes, s[0].part)
        assertEquals(10.0, s[0].maxPoints, "out of what the last quiz was")
        assertEquals(50.0, s[1].maxPoints, "out of what the syllabus says the part is worth")
    }

    @Test fun aLoggedPartWithoutANumberIsDoneAndARetakeIsNeverOffered() {
        val s = logSuggestions(listOf(item("Midterm", 50.0)), parts)
        assertEquals(listOf("Quizzes", "Final exam"), s.map { it.name })
    }

    @Test fun aSeriesGoesOnAfterItsHighestNumber() {
        // The newest has no date (Moodle's items have none): the series still goes on after it.
        val logged = listOf(item("Quiz 1", date = "2026-09-12"), item("Quiz 2"))
        assertEquals("Quiz 3", logSuggestions(logged, parts).first().name)
    }

    @Test fun eachPieceOfASplitPartIsLoggedOnce() {
        val midterms = GradeComponent("syllabus-2", "Midterm exams (2 x 45 points)", "exam", maxPoints = 90.0, keywords = listOf("midterm"))
        val split = splitCombinedParts(listOf(midterms))
        val first = AssessmentItem("a", "Midterm exam 1", 30.0, 45.0, isCompleted = true, part = "Midterm exam 1")
        val s = logSuggestions(listOf(first), split)
        assertEquals(listOf("Midterm exam 2"), s.map { it.name })
        assertEquals("syllabus-2-2", s.single().part.id, "filed into the second midterm, not the first")
        assertEquals(listOf(), logSuggestions(listOf(first, first.copy(id = "b", name = "Midterm exam 2", part = "Midterm exam 2")), split))
    }

    @Test fun noSyllabusNoSuggestions() {
        assertEquals(emptyList(), logSuggestions(listOf(item("Quiz 1")), emptyList()))
    }
}
