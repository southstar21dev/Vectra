package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.util.roundHalfUpToInt
import kotlin.math.floor

/* Numbers and notes on the grades tab that have to agree with the grade shown next to them. */

private const val CutoffEpsilon = 1e-9

/**
 * [percent] as a whole number that never reads as a cutoff it hasn't reached: 61.5% next to a 2,
 * where a 3 starts at 62%, is 61%, not 62%. Rounded as usual everywhere else.
 */
internal fun cutoffSafePercent(percent: Double, scale: List<GradingScaleTier>): Int {
    val rounded = roundHalfUpToInt(percent)
    val crosses = scale.any { percent + CutoffEpsilon < it.minPercentage && it.minPercentage <= rounded }
    return if (crosses) floor(percent).toInt() else rounded
}
