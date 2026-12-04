package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scores logged by hand into a graded part, whatever they are called. */
class ChosenPartTest {
    private val quizzes = GradeComponent("q", "Quizzes", "quiz", 20.0, keywords = listOf("quiz"))
    private val group = GradeComponent("g", "Group work 2", "project", 30.0, keywords = listOf("group work 2"))
    private val final = GradeComponent("f", "Final exam", "exam", 50.0, keywords = listOf("final"))
    private val parts = listOf(quizzes, group, final)

    private fun item(name: String, earned: Double, part: String? = null) =
        AssessmentItem(name, name, earned, 100.0, isCompleted = true, part = part)

    @Test fun aChosenPartWinsOverTheName() {
        val presentation = item("Presentation", 90.0, part = "Group work 2")
        assertNull(componentFor(presentation.copy(part = null), parts), "no part's name fits it")
        assertEquals(group, componentFor(presentation, parts))
        // A quiz-named item put in the final by hand goes to the final.
        assertEquals(final, componentFor(item("Quiz-style final", 70.0, part = "Final exam"), parts))
    }

    @Test fun itCountsWithThePartsShare() {
        val s = calculatePointsSummary(listOf(item("Presentation", 90.0, part = "Group work 2")), true, null, null, parts)
        assertEquals(27.0, s.overallPercentage, 1e-9, "90% of the part's 30%")
    }

    @Test fun thePartIsMatchedLooselyAndFallsBackWhenTheSyllabusDropsIt() {
        assertEquals(group, componentFor(item("Presentation", 1.0, part = "group  work-2"), parts))
        val orphan = item("Quiz 3", 1.0, part = "Homework")
        assertEquals(quizzes, componentFor(orphan, parts), "a part the syllabus no longer has: back to the name")
        assertNull(chosenPart(orphan, parts))
    }

    @Test fun practicePutInAGradedPracticePartCounts() {
        val mockPart = GradeComponent("p", "Mock exam", "exam", 10.0)
        val withMock = parts + mockPart
        val mock = AssessmentItem("x", "Trial run", 50.0, 100.0, isCompleted = true, part = "Mock exam")
        assertTrue(mock.countsToward(withMock))
        assertFalse(mock.needsCountAnswer(withMock))
        assertTrue(countsByDefault("Trial run", withMock, "Mock exam"))
        assertNull(storedCounts("Trial run", true, withMock, "Mock exam"))
    }
}
