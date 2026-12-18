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
    }
}
