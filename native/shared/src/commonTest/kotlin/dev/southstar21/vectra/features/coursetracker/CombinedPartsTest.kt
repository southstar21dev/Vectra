package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CombinedPartsTest {
    private val midterms = GradeComponent("syllabus-2", "Midterm exams (2 x 45 points)", "exam", maxPoints = 90.0, isMustPass = true, minPassPercent = 50.0, keywords = listOf("midterm", "zh"))
    private val homeworks = GradeComponent("syllabus-1", "Homeworks (Bloomberg Certificate 5 points, StockTrak 5 points)", "homework", maxPoints = 10.0, keywords = listOf("homework"))

    private fun item(name: String) = AssessmentItem(name, name, 10.0, 45.0, isCompleted = true)

    @Test fun repeatedExamsBecomeOnePartEach() {
        val parts = splitCombinedParts(listOf(midterms))
        assertEquals(listOf("Midterm exam 1", "Midterm exam 2"), parts.map { it.name })
        assertEquals(listOf(45.0, 45.0), parts.map { it.maxPoints })
        assertEquals(listOf("syllabus-2-1", "syllabus-2-2"), parts.map { it.id })
        assertEquals(true, parts[1].isMustPass)
        assertEquals("Midterm exam 1", componentFor(item("Midterm 1"), parts)?.name)
        assertEquals("Midterm exam 2", componentFor(item("Midterm 2"), parts)?.name)
        assertEquals("Midterm exam 2", componentFor(item("ZH2"), parts)?.name)
    }

    @Test fun namedItemsBecomeTheirOwnParts() {
        val parts = splitCombinedParts(listOf(homeworks))
        assertEquals(listOf("Bloomberg Certificate", "StockTrak"), parts.map { it.name })
        assertEquals(listOf(5.0, 5.0), parts.map { it.maxPoints })
        assertEquals("StockTrak", componentFor(item("StockTrak challenge"), parts)?.name)
    }

    @Test fun sharesSplitToo() {
        val quizzes = GradeComponent("q", "Quizzes (2 x 10%)", "quiz", weightPercent = 20.0)
        assertEquals(listOf(10.0, 10.0), splitCombinedParts(listOf(quizzes)).map { it.weightPercent })
        val essays = GradeComponent("e", "Essays (Essay 15%, Reflection 5%)", "other", weightPercent = 20.0)
        assertEquals(listOf("Essay" to 15.0, "Reflection" to 5.0), splitCombinedParts(listOf(essays)).map { it.name to it.weightPercent })
    }

    @Test fun nothingIsSplitWhenTheNumbersDontAddUp() {
        val pooled = listOf(
            GradeComponent("a", "Quizzes, best 8 of 10", "quiz", weightPercent = 20.0),
            GradeComponent("b", "Midterms (2 x 45 points)", "exam", maxPoints = 100.0),
            GradeComponent("c", "Homework (weekly, 5 points)", "homework", maxPoints = 30.0),
        )
        assertSame(pooled, splitCombinedParts(pooled))
    }

    @Test fun aReplacementCoversEveryPiece() {
        val retake = GradeComponent("syllabus-3", "Comprehensive exam", "exam", replaces = listOf("syllabus-2"))
        val parts = splitCombinedParts(listOf(homeworks, midterms, retake))
        assertEquals(listOf("syllabus-2-1", "syllabus-2-2"), parts.last().replaces)
        assertEquals(splitCombinedParts(parts), parts, "splitting again changes nothing")
    }

    @Test fun theFinancialMarketsSyllabusAsItWasRead() {
        val read = listOf(
            GradeComponent("syllabus-1", "Homeworks", "homework", maxPoints = 10.0, keywords = listOf("homework")),
            GradeComponent("syllabus-2", "Bloomberg Certificate", "homework", maxPoints = 5.0, keywords = listOf("bloomberg")),
            GradeComponent("syllabus-3", "StockTrak", "homework", maxPoints = 5.0, keywords = listOf("stocktrak")),
            GradeComponent("syllabus-4", "Midterm exams", "exam", maxPoints = 90.0, keywords = listOf("midterm")),
        )
        val logged = listOf(item("Midterm 1"), AssessmentItem("t", "test", 0.0, 20.0, isCompleted = true))
        val parts = splitCombinedParts(read, logged, 100.0)
        assertEquals(listOf("Bloomberg Certificate", "StockTrak", "Midterm exam 1", "Midterm exam 2"), parts.map { it.name })
        assertEquals(listOf(5.0, 5.0, 45.0, 45.0), parts.map { it.maxPoints })
        assertEquals("Midterm exam 1", componentFor(item("Midterm 1"), parts)?.name)
        assertEquals("Midterm exam 2", componentFor(item("Midterm 2"), parts)?.name)
        assertEquals(parts, splitCombinedParts(parts, logged, 100.0), "loading again changes nothing")
    }

    @Test fun aPluralPartWithoutItemsOrThatFitsTheCourseStays() {
        val midterms = GradeComponent("m", "Midterm exams", "exam", maxPoints = 90.0)
        assertEquals(listOf("Midterm exams"), splitCombinedParts(listOf(midterms), emptyList(), 100.0).map { it.name })
        val fits = listOf(GradeComponent("h", "Homework", "homework", maxPoints = 10.0), GradeComponent("a", "A", "other", maxPoints = 5.0), GradeComponent("b", "B", "other", maxPoints = 5.0))
        assertEquals(3, splitCombinedParts(fits, emptyList(), 20.0).size, "they add up to the course: no group total")
    }

    private val identity = CourseIdentity(courseCode = "QA101", courseName = "QA Course", semester = "2026/27/1")

    /** Homework 10 and "Midterm exams" 90 (no count in the name), with a retake for the midterms. */
    private fun plural(): CourseTrackerData {
        val t = createDefaultTracker("QA Course", "QA101", "2026/27/1")
        val parts = listOf(
            GradeComponent("syllabus-1", "Homework", "homework", maxPoints = 10.0, keywords = listOf("homework")),
            GradeComponent("syllabus-2", "Midterm exams", "exam", maxPoints = 90.0, isMustPass = true, minPassPercent = 40.0, keywords = listOf("midterm")),
            GradeComponent("syllabus-3", "Retake exam", "exam", maxPoints = 90.0, replaces = listOf("syllabus-2"), replaceRule = ReplaceRule.IfFailed, maxGrade = 3),
        )
        return applyUpsertTracker(createEmptyTrackerData(), t.copy(points = t.points.copy(components = parts)), "2026-12-01T00:00:00Z")
    }

    private fun parts(d: CourseTrackerData) = findTracker(d, identity)!!.points.components

    @Test fun aPluralPartSplitsAsSoonAsAResultTellsHow() {
        val first = AssessmentItem("a", "Midterm exams", 15.0, 45.0, isCompleted = true, part = "Midterm exams")
        val logged = applyAddAssessment(plural(), identity, first, "2026-12-02T00:00:00Z")
        val split = parts(logged)
        assertEquals(listOf("Homework", "Midterm exam 1", "Midterm exam 2", "Retake exam"), split.map { it.name })
        assertEquals(listOf("syllabus-2-1", "syllabus-2-2"), split.last().replaces)
        assertEquals("Midterm exam 1", componentFor(first, split)?.name)
        val offered = logSuggestions(findTracker(logged, identity)!!.points.assessments, split).map { it.name }
        assertTrue("Midterm exam 2" in offered, "the second midterm is offered right away: $offered")
        // Deleting the result keeps the two midterms the syllabus meant.
        assertEquals(split, parts(applyRemoveAssessment(logged, identity, "a", "2026-12-03T00:00:00Z")))
    }

    @Test fun editingOrImportingAResultSplitsToo() {
        val typo = AssessmentItem("a", "Midterm 1", 15.0, 90.0, isCompleted = true)
        val added = applyAddAssessment(plural(), identity, typo, "2026-12-02T00:00:00Z")
        assertEquals("Midterm exams", parts(added)[1].name, "out of the whole 90: one midterm so far, nothing to split")
        val edited = applyAssessments(added, identity, "2026-12-03T00:00:00Z") { list -> list.map { it.copy(maxPoints = 45.0) } }
        assertEquals(listOf("Midterm exam 1", "Midterm exam 2"), parts(edited).drop(1).take(2).map { it.name })
        val key = resolveCourseKey(identity)
        val imported = applyMoodleGrades(plural(), mapOf(key to listOf(ImportedGrade(7, "Midterm 1", 30.0, 45.0, "2026-11-02"))))
        assertEquals(listOf("Midterm exam 1", "Midterm exam 2"), imported.trackers.getValue(key).points.components.drop(1).take(2).map { it.name })
    }
}
