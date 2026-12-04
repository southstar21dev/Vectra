package dev.southstar21.vectra.features.coursetracker

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyllabusGradingTest {
    private fun close(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 0.01, "$expected vs $actual")

    private val parts = listOf(
        GradeComponent("q", "Quizzes", "quiz", 20.0, keywords = listOf("quiz", "kvíz")),
        GradeComponent("h", "Homework", "homework", 20.0, keywords = listOf("homework", "házi", "assignment")),
        GradeComponent("m", "Midterm", "exam", 25.0, keywords = listOf("midterm", "zh")),
        GradeComponent("f", "Final exam", "exam", 35.0, isMustPass = true, minPassPercent = 40.0, keywords = listOf("final", "exam", "vizsga")),
    )

    private fun item(name: String, earned: Double, max: Double, done: Boolean = true) = AssessmentItem(name, name, earned, max, isCompleted = done)

    @Test fun itemsFindTheirPartByName() {
        assertEquals("q", componentFor(item("Quiz 3", 0.0, 10.0), parts)?.id)
        assertEquals("q", componentFor(item("Quizzes week 2", 0.0, 10.0), parts)?.id)
        assertEquals("h", componentFor(item("Házi feladat 1", 0.0, 10.0), parts)?.id)
        assertEquals("m", componentFor(item("ZH 1", 0.0, 10.0), parts)?.id)
        assertEquals("m", componentFor(item("Midterm exam", 0.0, 10.0), parts)?.id, "a specific word beats a general one")
        assertEquals("f", componentFor(item("Final Exam", 0.0, 10.0), parts)?.id)
        assertNull(componentFor(item("Zhang's essay", 0.0, 10.0), parts), "short keywords match whole words only")
        assertNull(componentFor(item("Presentation", 0.0, 10.0), parts))
    }

    @Test fun quizzesPoolByPointsAndExamsCountByTheirShare() {
        val s = calculatePointsSummary(
            listOf(
                item("Quiz 1", 8.0, 10.0),
                item("Quiz 2", 2.0, 5.0),
                item("Midterm", 20.0, 25.0),
                item("Final exam", 0.0, 50.0, done = false),
            ),
            useWeightedCategories = true,
            components = parts,
        )
        // Quizzes 10/15 = 66.7% of 20; midterm 80% of 25: 45% of the grade graded at 74.8%.
        close(45.0, s.gradedShare)
        close((20 * 66.667 + 25 * 80.0) / 45, s.gradedPercentage)
        close((20 * 66.667 + 25 * 80.0) / 100, s.overallPercentage)
        assertEquals(estimateGrade(s.gradedPercentage, DefaultGradingScale), s.trackGrade)
    }

    @Test fun aMustPassPartBelowItsMinimumIsAOne() {
        val s = calculatePointsSummary(
            listOf(item("Quiz 1", 10.0, 10.0), item("Final exam", 15.0, 50.0)),
            useWeightedCategories = true,
            components = parts,
        )
        assertTrue(s.hasFailedMustPass)
        assertEquals(1, s.trackGrade)
        assertEquals(listOf("Final exam"), s.failedMustPassItems.map { it.name })
    }

    @Test fun anItemThatFitsNoPartCountsOnlyWithItsOwnWeight() {
        val s = calculatePointsSummary(
            listOf(item("Quiz 1", 10.0, 10.0), AssessmentItem("p", "Presentation", 5.0, 10.0, weightPercent = 10.0, isCompleted = true), item("Essay", 0.0, 10.0)),
            useWeightedCategories = true,
            components = parts,
        )
        close(30.0, s.gradedShare)
        close((20 * 100.0 + 10 * 50.0) / 30, s.gradedPercentage)
    }

    @Test fun nothingGradedKeepsTheCourseTotalsGrade() {
        val s = calculatePointsSummary(listOf(item("Quiz 1", 0.0, 10.0, done = false)), useWeightedCategories = true, components = parts)
        close(0.0, s.gradedShare)
        assertFalse(s.hasFailedMustPass)
    }

    private val identity = CourseIdentity("ABC123", "Marketing", "2026/27/1")

    private val rules = SyllabusRules(
        components = listOf(
            SyllabusComponent("Quizzes", "quiz", 30.0, keywords = listOf("quiz")),
            SyllabusComponent("Final exam", "exam", 70.0, mustPass = true, minPassPercent = 50.0, keywords = listOf("final")),
        ),
        gradingScale = listOf(SyllabusCutoff(5, 90.0), SyllabusCutoff(4, 80.0), SyllabusCutoff(3, 70.0), SyllabusCutoff(2, 60.0)),
        maxAbsences = 4,
    )

    @Test fun applyingTheRulesSetsPartsCutoffsAndAbsencesAndConfirmsThem() {
        val data = applySyllabusRules(createEmptyTrackerData(), identity, rules, "2026-12-04T10:00:00Z")
        val t = findTracker(data, identity)!!
        assertTrue(t.settingsConfirmed)
        assertEquals(listOf("Quizzes", "Final exam"), t.points.components.map { it.name })
        assertEquals(true, t.points.components[1].isMustPass)
        assertEquals(50.0, t.points.components[1].minPassPercent)
        assertTrue(t.points.useWeightedCategories)
        assertEquals(listOf(5 to 90.0, 4 to 80.0, 3 to 70.0, 2 to 60.0, 1 to 0.0), t.points.gradingScale.map { it.grade to it.minPercentage })
        assertEquals(4, t.attendance.maxAbsencesAllowed)
    }

    @Test fun whatTheSyllabusDoesntSayStaysAsItWas() {
        val partial = SyllabusRules(components = rules.components, gradingScale = listOf(SyllabusCutoff(5, 90.0)))
        val t = findTracker(applySyllabusRules(createEmptyTrackerData(), identity, partial), identity)!!
        assertEquals(DefaultGradingScale, t.points.gradingScale)
        assertEquals(DefaultAttendanceLimits.MaxAbsencesAllowed, t.attendance.maxAbsencesAllowed)
    }

    @Test fun partsSurviveStorageAndAreLeftOutWhenThereAreNone() {
        val data = applySyllabusRules(createEmptyTrackerData(), identity, rules)
        val back = parseTrackerData(serializeTrackerData(data))!!
        assertEquals(data.trackers.values.single().points.components, back.trackers.values.single().points.components)

        val plain = findOrCreateTracker(createEmptyTrackerData(), identity)
        val stored = serializeTrackerData(CourseTrackerData(1, mapOf(plain.courseKey to plain)))
        assertFalse("components" in stored, "older readers never see the key when it's empty")
    }

    @Test fun weightsThatDontAddUpAreFlagged() {
        assertTrue(rules.weightsAddUp)
        assertFalse(rules.copy(components = rules.components.take(1)).weightsAddUp)
    }

    /** Basics of Financial Markets as one reading gave it: graded by points, with point cutoffs, Homeworks listed next to the two homeworks it heads. */
    private val pointsRules = SyllabusRules(
        components = listOf(
            SyllabusComponent("Homeworks", "homework", points = 10.0, keywords = listOf("homework")),
            SyllabusComponent("Bloomberg Certificate", "other", points = 5.0, keywords = listOf("bloomberg")),
            SyllabusComponent("StockTrak", "homework", points = 5.0, keywords = listOf("stocktrak")),
            SyllabusComponent("Midterm exams", "exam", points = 90.0, mustPass = true, minPassPercent = 50.0, keywords = listOf("midterm")),
        ),
        gradingScale = listOf(SyllabusCutoff(5, minPoints = 87.0), SyllabusCutoff(4, minPoints = 77.0), SyllabusCutoff(3, minPoints = 67.0), SyllabusCutoff(2, minPoints = 51.0)),
        maxAbsences = 4,
    )

    @Test fun aPointsCourseKeepsTheSyllabussOwnNumbers() {
        assertTrue(pointsRules.byPoints)
        assertEquals(100.0, pointsRules.pointsBase, "cutoffs up to 100 points read as they are, the rest is extra")
        val t = findTracker(applySyllabusRules(createEmptyTrackerData(), identity, pointsRules, "2026-12-04T10:00:00Z"), identity)!!
        assertFalse(t.points.useWeightedCategories)
        assertEquals(100.0, t.points.totalPoints)
        assertEquals(listOf(5 to 87.0, 4 to 77.0, 3 to 67.0, 2 to 51.0, 1 to 0.0), t.points.gradingScale.map { it.grade to it.minPercentage })
        // "Homeworks: 10 points" heads Bloomberg and StockTrak, and the midterms are two of 45: one part each.
        assertEquals(listOf("Bloomberg Certificate", "StockTrak", "Midterm exams"), t.points.components.map { it.name })
        assertEquals(listOf(5.0, 5.0, 90.0), t.points.components.map { it.maxPoints })
        assertTrue(t.points.components.all { it.weightPercent == null })
    }

    @Test fun pointsCutoffsAboveAHundredUseTheCoursesOwnTotal() {
        val r = pointsRules.copy(
            gradingScale = listOf(SyllabusCutoff(5, minPoints = 180.0), SyllabusCutoff(4, minPoints = 160.0), SyllabusCutoff(3, minPoints = 140.0), SyllabusCutoff(2, minPoints = 120.0)),
            totalPoints = 200.0,
        )
        assertEquals(200.0, r.pointsBase)
        val t = findTracker(applySyllabusRules(createEmptyTrackerData(), identity, r, "2026-12-04T10:00:00Z"), identity)!!
        assertEquals(listOf(5 to 90.0, 4 to 80.0, 3 to 70.0, 2 to 60.0, 1 to 0.0), t.points.gradingScale.map { it.grade to it.minPercentage })
        // A small course out of 60 points: the cutoffs are percent of 60.
        val small = pointsRules.copy(
            components = listOf(SyllabusComponent("Tests", "exam", points = 60.0)),
            gradingScale = listOf(SyllabusCutoff(5, minPoints = 54.0), SyllabusCutoff(4, minPoints = 48.0), SyllabusCutoff(3, minPoints = 42.0), SyllabusCutoff(2, minPoints = 31.0)),
        )
        assertEquals(60.0, small.pointsBase)
    }

    @Test fun aPointsCourseIsGradedByItsPointsTotal() {
        val t = findTracker(applySyllabusRules(createEmptyTrackerData(), identity, pointsRules, "2026-12-04T10:00:00Z"), identity)!!
        val items = listOf(item("Homework 1", 10.0, 10.0), item("Midterm 1", 40.0, 45.0), item("Midterm 2", 40.0, 45.0))
        val s = calculatePointsSummary(items, t.points.useWeightedCategories, t.points.gradingScale, t.points.totalPoints, t.points.components)
        assertEquals(5, s.estimatedGrade, "90 points clears 87")
    }

    @Test fun aPartsMinimumFailsOnlyWhenItCanNoLongerBeReached() {
        val t = findTracker(applySyllabusRules(createEmptyTrackerData(), identity, pointsRules, "2026-12-04T10:00:00Z"), identity)!!
        fun summary(vararg items: AssessmentItem) = calculatePointsSummary(items.toList(), false, t.points.gradingScale, t.points.totalPoints, t.points.components)
        // 20 of 45 is under half, but the second midterm can still bring both to 45 of 90.
        assertFalse(summary(item("Midterm 1", 20.0, 45.0)).hasFailedMustPass)
        assertFalse(summary(item("Midterm 1", 20.0, 45.0), item("Midterm 2", 25.0, 45.0)).hasFailedMustPass, "exactly 45 of 90 passes")
        val failed = summary(item("Midterm 1", 20.0, 45.0), item("Midterm 2", 24.0, 45.0), item("Homework", 10.0, 10.0))
        assertTrue(failed.hasFailedMustPass)
        assertEquals(1, failed.estimatedGrade)
        assertEquals(1, failed.trackGrade)
    }
}
