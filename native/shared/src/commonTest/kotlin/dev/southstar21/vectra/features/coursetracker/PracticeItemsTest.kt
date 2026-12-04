package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PracticeItemsTest {
    private val midterm = GradeComponent("m", "Midterm", "exam", 50.0, keywords = listOf("midterm"))
    private val final = GradeComponent("f", "Final", "exam", 50.0, keywords = listOf("final"))
    private val parts = listOf(midterm, final)

    private fun item(name: String, earned: Double, counts: Boolean? = null) = AssessmentItem(name, name, earned, 100.0, isCompleted = true, counts = counts)

    @Test fun practiceNamesInEnglishAndHungarian() {
        listOf("Mock exam", "Mock midterm", "Practice quiz 2", "PróbaZH", "Próba vizsga", "Gyakorló teszt", "Sample test", "Self-test 1").forEach {
            assertTrue(isPracticeName(it), it)
        }
        listOf("Midterm", "Practical exam", "Gyakorlati ZH", "Seminar task", "Final exam", "ZH 2").forEach {
            assertFalse(isPracticeName(it), it)
        }
    }

    @Test fun aMockExamIsLeftOutAndAskedAbout() {
        val mock = item("Mock midterm", 20.0)
        val s = calculatePointsSummary(listOf(item("Midterm", 80.0), mock), true, null, null, parts)
        assertEquals(40.0, s.overallPercentage, 1e-9, "only the real midterm counts")
        assertTrue(mock.needsCountAnswer(parts))
        assertFalse(mock.countsToward(parts), "it would fall into the midterm only once the student says it counts")
    }

    @Test fun theStudentsAnswerDecides() {
        val yes = calculatePointsSummary(listOf(item("Mock midterm", 60.0, counts = true)), true, null, null, parts)
        assertEquals(30.0, yes.overallPercentage, 1e-9, "counted, it falls into the midterm")
        val no = calculatePointsSummary(listOf(item("Midterm", 60.0, counts = false)), true, null, null, parts)
        assertEquals(0.0, no.overallPercentage, 1e-9, "any item can be left out")
        assertFalse(item("Mock midterm", 1.0, counts = false).needsCountAnswer(parts))
    }

    @Test fun aMockTheSyllabusGradesCountsWithoutAsking() {
        val mockPart = GradeComponent("k", "Mock exam", "exam", 10.0, keywords = listOf("mock"))
        val graded = listOf(midterm.copy(weightPercent = 45.0), final.copy(weightPercent = 45.0), mockPart)
        val mock = item("Mock exam 1", 50.0)
        assertFalse(mock.needsCountAnswer(graded))
        assertEquals("k", componentFor(mock, graded)?.id)
        assertEquals("m", componentFor(item("Midterm", 1.0), graded)?.id, "real items never land in the mock's part")
        val s = calculatePointsSummary(listOf(mock), true, null, null, graded)
        assertEquals(5.0, s.overallPercentage, 1e-9)
    }

    @Test fun theFormStoresOnlyWhatMatters() {
        assertNull(storedCounts("Midterm", true, parts), "an ordinary item that counts stays ordinary")
        assertEquals(false, storedCounts("Midterm", false, parts))
        assertEquals(false, storedCounts("Mock exam", false, parts), "practice gets the answer, so it isn't asked again")
        assertEquals(true, storedCounts("Mock exam", true, parts))
    }
}
