package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MoodlePointsTest {
    private val identity = CourseIdentity(courseCode = "E01-GM-EoA", courseName = "Elements of Accounting", semester = "2026/27/1")
    private val key = resolveCourseKey(identity)
    private val quiz = ImportedGrade(1, "Quiz 1", 40.0, 40.0, date = "2026-10-01")
    private val midterm = ImportedGrade(2, "Midterm", 65.4, 100.0, date = "2026-11-02")

    private fun empty(): CourseTrackerData = applySessions(createEmptyTrackerData(), identity, emptyList(), "2026-09-01T00:00:00Z")
    private fun points(d: CourseTrackerData) = d.trackers.getValue(key).points

    @Test fun gradesBecomeItemsAndACourseWithoutOwnItemsCountsByWeight() {
        val d = applyMoodleGrades(empty(), mapOf(key to listOf(midterm, quiz)))
        val p = points(d)
        assertEquals(listOf("moodle-1", "moodle-2"), p.assessments.map { it.id })
        assertTrue(p.assessments.all { it.weightPercent == null })
        assertTrue(p.assessments.all { it.isCompleted == true && it.isFromMoodle })
        assertTrue(p.useWeightedCategories)
        // The same grades again change nothing.
        assertSame(d, applyMoodleGrades(d, mapOf(key to listOf(midterm, quiz))))
    }

    @Test fun changesFollowMoodleButAWeightTheStudentSetStays() {
        var d = applyMoodleGrades(empty(), mapOf(key to listOf(quiz, midterm)))
        d = applyAssessments(d, identity) { list -> list.map { if (it.id == "moodle-2") it.copy(weightPercent = 30.0) else it } }
        d = applyMoodleGrades(d, mapOf(key to listOf(quiz.copy(earned = 38.0), midterm.copy(earned = 70.0))))
        val p = points(d)
        assertEquals(38.0, p.assessments.first { it.id == "moodle-1" }.earnedPoints)
        assertEquals(70.0, p.assessments.first { it.id == "moodle-2" }.earnedPoints)
        assertEquals(30.0, p.assessments.first { it.id == "moodle-2" }.weightPercent)
        // An item Moodle no longer lists goes; the course's other items stay.
        d = applyMoodleGrades(d, mapOf(key to listOf(quiz)))
        assertEquals(listOf("moodle-1"), points(d).assessments.map { it.id })
    }

    @Test fun anImportNeverMakesATrackerNewerThanAStudentsEdit() {
        val base = empty().let { d -> d.copy(trackers = d.trackers.mapValues { it.value.copy(updatedAt = "2026-09-01T00:00:00Z") }) }
        // This device imports a Moodle grade; another one logged a result by hand before it synced.
        val imported = applyMoodleGrades(base, mapOf(key to listOf(quiz)))
        assertEquals(base.trackers.getValue(key).updatedAt, imported.trackers.getValue(key).updatedAt)
        val own = AssessmentItem("mine", "Quiz 4", 8.0, 10.0, isCompleted = true)
        val logged = applyAddAssessment(base, identity, own, "2026-10-02T10:00:00Z")
        // Either way round, the hand-logged result survives the merge; the import comes back with the next sync.
        assertEquals(listOf("mine"), points(mergeTrackerData(imported, logged)).assessments.map { it.id })
        assertEquals(listOf("mine"), points(mergeTrackerData(logged, imported)).assessments.map { it.id })
    }

    @Test fun aDeletedMoodleItemStaysDeletedUntilUndone() {
        var d = applyMoodleGrades(empty(), mapOf(key to listOf(quiz, midterm)))
        val removed = points(d).assessments.first { it.id == "moodle-1" }
        d = applyRemoveAssessment(d, identity, "moodle-1")
        d = applyMoodleGrades(d, mapOf(key to listOf(quiz, midterm)))
        assertEquals(listOf("moodle-2"), points(d).assessments.map { it.id })
        d = applyAddAssessment(d, identity, removed)
        assertEquals(emptyList(), points(d).dismissedMoodleItems)
        d = applyMoodleGrades(d, mapOf(key to listOf(quiz, midterm)))
        assertEquals(setOf("moodle-1", "moodle-2"), points(d).assessments.map { it.id }.toSet())
    }

    @Test fun theStudentsOwnItemsAndModeAreLeftAlone() {
        val own = AssessmentItem("mine", "Essay", 18.0, 20.0, isCompleted = true)
        var d = applyAddAssessment(empty(), identity, own)
        d = applyMoodleGrades(d, mapOf(key to listOf(quiz)))
        val p = points(d)
        assertEquals(listOf("mine", "moodle-1"), p.assessments.map { it.id })
        assertFalse(p.useWeightedCategories)
        assertEquals(own, p.assessments.first())
    }

    @Test fun coursesWithoutGradesAreNotTouched() {
        val d = empty()
        assertSame(d, applyMoodleGrades(d, mapOf("other_2026-27-1" to listOf(quiz))))
    }
}
