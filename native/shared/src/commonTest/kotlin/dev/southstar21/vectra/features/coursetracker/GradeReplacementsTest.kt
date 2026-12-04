package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GradeReplacementsTest {
    private val scale = listOf(
        GradingScaleTier(5, 85.0), GradingScaleTier(4, 75.0), GradingScaleTier(3, 65.0), GradingScaleTier(2, 50.0), GradingScaleTier(1, 0.0),
    )

    // Elements of Accounting: a comprehensive exam for those who fail the midterm replaces the midterm and the final.
    private val quizzes = GradeComponent("q", "Quizzes", "quiz", 15.0, keywords = listOf("quiz"))
    private val group1 = GradeComponent("g1", "Group work 1", "project", 10.0, keywords = listOf("group work 1"))
    private val midterm = GradeComponent("m", "Midterm exam", "exam", 30.0, isMustPass = true, keywords = listOf("midterm"))
    private val group2 = GradeComponent("g2", "Group work 2", "project", 10.0, keywords = listOf("group work 2"))
    private val final = GradeComponent("f", "Final exam", "exam", 35.0, isMustPass = true, keywords = listOf("final"))
    private val comprehensive = GradeComponent(
        "c", "Comprehensive exam", "exam", 65.0, isMustPass = true, keywords = listOf("comprehensive"),
        replaces = listOf("m", "f"), replaceRule = ReplaceRule.IfFailed,
    )
    private val course = listOf(quizzes, group1, midterm, group2, final, comprehensive)

    private fun item(name: String, earned: Double, max: Double = 100.0) = AssessmentItem(name, name, earned, max, isCompleted = true)

    private fun summary(items: List<AssessmentItem>, parts: List<GradeComponent> = course, weighted: Boolean = true, total: Double? = null) =
        calculatePointsSummary(items, weighted, scale, total, parts)

    private fun ReplacementOutcome?.state(id: String) = this!!.statusOf(id)!!.state

    @Test fun theComprehensiveExamNeverAddsToTheGrade() {
        val s = summary(listOf(item("Quiz 1", 80.0), item("Midterm", 70.0), item("Final", 60.0)))
        assertEquals(ReplacementState.Waiting, s.replacements.state("c"), "everything passed: nothing calls for it")
        assertEquals(80.0, s.gradedShare, 1e-9, "15 + 30 + 35, not 165")
        assertEquals(12.0 + 21.0 + 21.0, s.overallPercentage, 1e-9)
        assertFalse(s.hasFailedMustPass)
    }

    @Test fun aFailedMidtermWaitsOnTheComprehensiveExamInsteadOfFailingTheCourse() {
        val s = summary(listOf(item("Quiz 1", 90.0), item("Midterm", 40.0)))
        assertFalse(s.hasFailedMustPass, "the course isn't lost while the comprehensive exam is ahead")
        assertEquals(ReplacementState.Needed, s.replacements.state("c"))
        assertEquals(listOf("c"), s.replacements!!.waitingOn["m"]!!.map { it.id })
        assertEquals(15.0, s.gradedShare, 1e-9, "the failed midterm's share waits on the comprehensive exam")
        assertEquals(5, s.trackGrade, "on track by the quizzes")
    }

    @Test fun theComprehensiveExamCountsForTheMidtermAndTheFinal() {
        val s = summary(listOf(item("Quiz 1", 80.0), item("Midterm", 40.0), item("Comprehensive exam", 80.0)))
        assertEquals(ReplacementState.Counted, s.replacements.state("c"))
        assertEquals(setOf("m", "f"), s.replacements!!.replacedBy.keys)
        assertEquals(80.0, s.gradedShare, 1e-9, "quizzes 15 and the comprehensive exam with the midterm's and the final's 65")
        assertEquals(15 * 0.8 + 65 * 0.8, s.overallPercentage, 1e-9)
        assertFalse(s.hasFailedMustPass, "the failed midterm no longer counts")
        assertEquals(4, s.trackGrade)
    }

    @Test fun theComprehensiveExamTakenAfterPassingDoesNotCount() {
        val s = summary(listOf(item("Midterm", 70.0), item("Final", 60.0), item("Comprehensive exam", 95.0)))
        assertEquals(ReplacementState.NotCounted, s.replacements.state("c"), "it is only for those who failed")
        assertEquals(65.0, s.gradedShare, 1e-9)
        assertEquals(21.0 + 21.0, s.overallPercentage, 1e-9)
    }

    @Test fun failingTheComprehensiveExamFailsTheCourse() {
        val s = summary(listOf(item("Midterm", 40.0), item("Comprehensive exam", 30.0)))
        assertTrue(s.hasFailedMustPass, "it is must-pass itself, and it inherits the midterm's minimum anyway")
        assertEquals(1, s.trackGrade)
    }

    @Test fun aRetakeInheritsTheMinimumOfWhatItReplaces() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.IfFailed)
        val strict = midterm.copy(minPassPercent = 60.0)
        val s = summary(listOf(item("Midterm", 40.0), item("Midterm retake", 55.0)), listOf(quizzes, strict, final, retake))
        assertTrue(s.hasFailedMustPass, "55% is below the midterm's 60%")
    }

    @Test fun aMissedMidtermIsReplacedByTheComprehensiveExam() {
        val s = summary(listOf(item("Final", 60.0), item("Comprehensive exam", 70.0)))
        assertEquals(ReplacementState.Counted, s.replacements.state("c"), "the midterm is missing")
    }

    @Test fun belowAPassWithoutAMinimumTheReplacementIsPossibleNotNeeded() {
        val loose = listOf(quizzes, midterm.copy(isMustPass = null), final.copy(isMustPass = null), comprehensive.copy(isMustPass = null))
        val s = summary(listOf(item("Midterm", 40.0)), loose)
        assertEquals(ReplacementState.Possible, s.replacements.state("c"))
        assertEquals(30.0, s.gradedShare, 1e-9, "the low midterm still counts until it is replaced")
        assertFalse(s.hasFailedMustPass)
    }

    @Test fun theBetterOfTwoCounts() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.IfBetter)
        val parts = listOf(midterm, final, retake)
        val worse = summary(listOf(item("Midterm", 60.0), item("Midterm retake", 55.0)), parts)
        assertEquals(ReplacementState.NotCounted, worse.replacements.state("r"))
        assertEquals(18.0, worse.overallPercentage, 1e-9)
        val better = summary(listOf(item("Midterm", 60.0), item("Midterm retake", 90.0)), parts)
        assertEquals(ReplacementState.Counted, better.replacements.state("r"))
        assertEquals(27.0, better.overallPercentage, 1e-9)
    }

    @Test fun anAlwaysRetakeCountsEvenWhenLower() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.Always)
        val s = summary(listOf(item("Midterm", 80.0), item("Midterm retake", 60.0)), listOf(midterm, final, retake))
        assertEquals(18.0, s.overallPercentage, 1e-9)
    }

    @Test fun aRetakeCapsTheGrade() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.IfFailed, maxGrade = 2)
        val parts = listOf(midterm.copy(weightPercent = 50.0), final.copy(weightPercent = 50.0), retake)
        val needed = summary(listOf(item("Midterm", 30.0), item("Final", 100.0)), parts)
        assertEquals(ReplacementState.Needed, needed.replacements.state("r"))
        assertEquals(2, needed.trackGrade, "the retake is needed, and with it a 2 at most")
        val taken = summary(listOf(item("Midterm", 30.0), item("Final", 100.0), item("Midterm retake", 100.0)), parts)
        assertEquals(100.0, taken.overallPercentage, 1e-9)
        assertEquals(2, taken.estimatedGrade)
        assertEquals(2, taken.trackGrade)
        val passed = summary(listOf(item("Midterm", 90.0), item("Final", 100.0)), parts)
        assertEquals(5, passed.trackGrade, "unused, it caps nothing")
    }

    @Test fun aRetakeCountsAtMostItsCap() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.IfFailed, maxPercent = 60.0)
        val s = summary(listOf(item("Midterm", 30.0), item("Midterm retake", 90.0)), listOf(midterm.copy(weightPercent = 50.0), final.copy(weightPercent = 50.0), retake))
        assertEquals(30.0, s.overallPercentage, 1e-9, "60% of the midterm's 50")
    }

    @Test fun aRetakeOfTheComprehensiveExam() {
        val second = GradeComponent("c2", "Comprehensive retake", "exam", replaces = listOf("c"), replaceRule = ReplaceRule.IfFailed, keywords = listOf("comprehensive retake"))
        val parts = course + second
        val needed = summary(listOf(item("Midterm", 40.0), item("Comprehensive exam", 30.0)), parts)
        assertFalse(needed.hasFailedMustPass, "the second chance is still ahead")
        assertEquals(ReplacementState.Needed, needed.replacements.state("c2"))
        val passed = summary(listOf(item("Midterm", 40.0), item("Comprehensive exam", 30.0), item("Comprehensive retake", 70.0)), parts)
        assertEquals(ReplacementState.Counted, passed.replacements.state("c2"))
        assertEquals(65 * 0.7, passed.overallPercentage, 1e-9)
        assertFalse(passed.hasFailedMustPass)
        val unused = summary(listOf(item("Midterm", 70.0), item("Final", 70.0)), parts)
        assertEquals(ReplacementState.Waiting, unused.replacements.state("c2"), "the comprehensive exam it retakes isn't counted")
    }

    @Test fun aPointsCourseCountsTheRetakesPointsOnceScaledToThePart() {
        val zh = GradeComponent("zh", "ZH", "exam", maxPoints = 50.0, isMustPass = true, keywords = listOf("zh"))
        val homework = GradeComponent("h", "Homework", "homework", maxPoints = 50.0, keywords = listOf("homework"))
        val pot = GradeComponent("p", "PótZH", "exam", maxPoints = 25.0, replaces = listOf("zh"), replaceRule = ReplaceRule.IfFailed, keywords = listOf("pótzh"))
        val parts = listOf(zh, homework, pot)
        val s = summary(listOf(item("ZH", 20.0, 50.0), item("Homework 1", 40.0, 50.0), item("PótZH", 20.0, 25.0)), parts, weighted = false, total = 100.0)
        assertEquals(ReplacementState.Counted, s.replacements.state("p"))
        assertEquals(40.0 + 40.0, s.totalEarned, 1e-9, "20 of 25 is worth 40 of the ZH's 50; the failed ZH's 20 are gone")
        assertFalse(s.hasFailedMustPass)
        val waiting = summary(listOf(item("ZH", 20.0, 50.0), item("Homework 1", 40.0, 50.0)), parts, weighted = false, total = 100.0)
        assertFalse(waiting.hasFailedMustPass)
        assertEquals(40.0, waiting.totalEarned, 1e-9)
    }

    @Test fun retakeItemsGoToTheRetake() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.IfFailed)
        val zh = GradeComponent("zh", "ZH", "exam", 50.0, keywords = listOf("zh"))
        val pot = GradeComponent("p", "Pót ZH", "exam", replaces = listOf("zh"))
        val parts = listOf(midterm, retake, zh, pot)
        assertEquals("r", componentFor(item("Midterm retake", 0.0), parts)?.id)
        assertEquals("r", componentFor(item("Midterm make-up exam", 0.0), parts)?.id)
        assertEquals("m", componentFor(item("Midterm 1", 0.0), parts)?.id)
        assertEquals("p", componentFor(item("PótZH", 0.0), parts)?.id, "a Hungarian retake, written as one word")
        assertEquals("p", componentFor(item("Javító ZH", 0.0), parts)?.id)
        assertEquals("zh", componentFor(item("ZH 2", 0.0), parts)?.id)
        assertEquals("m", componentFor(item("Midterm retake", 0.0), listOf(midterm))?.id, "without a retake, it stays with the midterm")
        assertTrue(isRetakeName("Re-sit exam") && !isRetakeName("Pontszám") && !isRetakeName("Final"))
    }

    @Test fun brokenReferencesNeverLoopOrVanish() {
        val a = GradeComponent("a", "A", "exam", 50.0, keywords = listOf("a"), replaces = listOf("nowhere"))
        val b = GradeComponent("b", "B", "exam", 50.0, keywords = listOf("b"), replaces = listOf("c"))
        val c = GradeComponent("c", "C", "exam", keywords = listOf("c"), replaces = listOf("b"), replaceRule = ReplaceRule.Always)
        val s = summary(listOf(item("A", 50.0), item("B", 50.0), item("C", 100.0)), listOf(a, b, c))
        // A refers to nothing: an ordinary part. B refers to a later replacement: ignored, so B is ordinary
        // and C, an earlier part's replacement, retakes it.
        assertEquals(ReplacementState.Counted, s.replacements.state("c"))
        assertEquals(25.0 + 50.0, s.overallPercentage, 1e-9)
    }

    @Test fun aCourseWithoutReplacementsIsUnchanged() {
        val s = summary(listOf(item("Midterm", 40.0)), listOf(quizzes, midterm, final))
        assertNull(s.replacements)
        assertTrue(s.hasFailedMustPass)
    }

    @Test fun theSyllabusTotalsLeaveReplacementsOut() {
        val rules = SyllabusRules(
            components = listOf(
                SyllabusComponent("Quizzes", "quiz", 35.0),
                SyllabusComponent("Midterm exam", "exam", 30.0, mustPass = true),
                SyllabusComponent("Final exam", "exam", 35.0, mustPass = true),
                SyllabusComponent("Comprehensive exam", "exam", 65.0, replaces = listOf("midterm exam", "Final  exam", "Comprehensive exam"), replaceRule = "ifFailed", maxGrade = 9),
            ),
        )
        assertTrue(rules.weightsAddUp, "35 + 30 + 35, without the 65")
        val identity = CourseIdentity("EOA101", "Elements of Accounting", "2026/27/1")
        val tracker = findTracker(applySyllabusRules(createEmptyTrackerData(), identity, rules), identity)!!
        val comp = tracker.points.components.last()
        assertEquals(listOf("syllabus-2", "syllabus-3"), comp.replaces, "by id, never itself")
        assertEquals(ReplaceRule.IfFailed, comp.replaceRule)
        assertNull(comp.maxGrade)
        assertTrue(tracker.points.components.dropLast(1).all { it.replaces.isEmpty() && it.replaceRule == null })
    }

    // "Midterm exams (2 x 45 points)", must-pass at 40%, with one retake for them that caps the grade at 3.
    private val splitCourse = splitCombinedParts(
        listOf(
            GradeComponent("syllabus-1", "Homework", "homework", maxPoints = 10.0, keywords = listOf("homework")),
            GradeComponent("syllabus-2", "Midterm exams (2 x 45 points)", "exam", maxPoints = 90.0, isMustPass = true, minPassPercent = 40.0, keywords = listOf("midterm")),
            GradeComponent("syllabus-3", "Retake exam", "exam", maxPoints = 90.0, replaces = listOf("syllabus-2"), replaceRule = ReplaceRule.IfFailed, maxGrade = 3),
        ),
    )

    private fun splitSummary(vararg items: AssessmentItem) = calculatePointsSummary(items.toList(), false, DefaultGradingScale, 100.0, splitCourse)

    @Test fun aRetakeOfASplitPartStandsInForTheFailedPieceOnly() {
        val homework = item("Homework", 8.0, 10.0)
        val failed = item("Midterm 1", 15.0, 45.0)
        val passed = item("Midterm 2", 40.0, 45.0)
        val waiting = splitSummary(homework, failed, passed)
        assertEquals(ReplacementState.Needed, waiting.replacements.state("syllabus-3"))
        assertEquals(listOf("Midterm exam 1"), waiting.replacements!!.statusOf("syllabus-3")!!.instead.map { it.name })

        val retaken = splitSummary(homework, failed, passed, item("Retake exam", 80.0, 90.0))
        assertEquals(ReplacementState.Counted, retaken.replacements.state("syllabus-3"))
        assertEquals(setOf("syllabus-2-1"), retaken.replacements!!.replacedBy.keys, "the passed midterm keeps counting")
        assertEquals(8.0 + 40.0 + 40.0, retaken.totalEarned, 1e-9, "80 of 90 is worth 40 of the failed midterm's 45")
        assertEquals(3, retaken.trackGrade, "88% would be a 5, the retake caps it")
        assertEquals("Retake exam caps the grade at 3", gradeCapNote(retaken))
        assertEquals(8.0 + 40.0 + 25.0, splitSummary(homework, failed, passed, item("Retake exam", 50.0, 90.0)).totalEarned, 1e-9)
    }

    @Test fun aRetakeOfASplitPartAfterPassingBothDoesNotCount() {
        val s = splitSummary(item("Midterm 1", 30.0, 45.0), item("Midterm 2", 40.0, 45.0), item("Retake exam", 90.0, 90.0))
        assertEquals(ReplacementState.NotCounted, s.replacements.state("syllabus-3"))
        assertEquals(listOf("Midterm exam 1", "Midterm exam 2"), s.replacements!!.statusOf("syllabus-3")!!.instead.map { it.name })
        assertEquals(70.0, s.totalEarned, 1e-9)
        assertNull(gradeCapNote(s))
        // Nothing failed, the first one missed: the retake stands in for the missed one.
        val missed = splitSummary(item("Midterm 2", 40.0, 45.0), item("Retake exam", 60.0, 90.0))
        assertEquals(setOf("syllabus-2-1"), missed.replacements!!.replacedBy.keys)
        assertEquals(40.0 + 30.0, missed.totalEarned, 1e-9)
    }

    @Test fun theCardSaysWhenAResultCountsOnlyUpToAShare() {
        val retake = GradeComponent("r", "Midterm retake", "exam", replaces = listOf("m"), replaceRule = ReplaceRule.IfFailed, maxPercent = 60.0)
        val s = summary(listOf(item("Midterm", 30.0), item("Midterm retake", 90.0)), listOf(quizzes, midterm, retake))
        assertEquals("Midterm retake counts up to 60%", gradeCapNote(s))
    }
}
