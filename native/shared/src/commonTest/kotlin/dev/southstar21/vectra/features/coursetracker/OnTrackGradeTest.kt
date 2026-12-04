package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.abs

class OnTrackGradeTest {
    private fun close(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 0.01, "$expected vs $actual")

    @Test fun twoNearlyFullMarksOnHalfTheCourseAreOnTrackForAFive() {
        // Marketing: 18/20 worth 40% and 10/10 worth 20%; 40% of the course isn't graded yet.
        val s = calculatePointsSummary(
            listOf(
                AssessmentItem("a", "Final Presentation", 18.0, 20.0, weightPercent = 40.0, isCompleted = true),
                AssessmentItem("b", "Pres. Ques.", 10.0, 10.0, weightPercent = 20.0, isCompleted = true),
            ),
            useWeightedCategories = true,
        )
        close(56.0, s.overallPercentage)
        close(93.33, s.gradedPercentage)
        close(60.0, s.gradedShare)
        assertEquals(2, s.estimatedGrade)
        assertEquals(5, s.trackGrade)
    }

    @Test fun pointsCoursesTrackTheGradedPointsOnly() {
        val s = calculatePointsSummary(listOf(AssessmentItem("q", "Quiz", 18.0, 20.0, isCompleted = true)), totalPoints = 100.0)
        close(90.0, s.gradedPercentage)
        close(20.0, s.gradedShare)
        assertEquals(5, s.trackGrade)
        assertEquals(1, s.estimatedGrade)
    }

    @Test fun aFailedMustPassIsStillAOne() {
        val s = calculatePointsSummary(
            listOf(
                AssessmentItem("a", "Exam", 5.0, 20.0, isMustPass = true, isCompleted = true),
                AssessmentItem("b", "Quiz", 20.0, 20.0, isCompleted = true),
            ),
        )
        assertEquals(1, s.trackGrade)
    }

    @Test fun nothingGradedFallsBackToTheCourseTotal() {
        val s = calculatePointsSummary(listOf(AssessmentItem("a", "Exam", 0.0, 50.0, isCompleted = false)))
        assertEquals(s.estimatedGrade, s.trackGrade)
        close(0.0, s.gradedShare)
    }
}
