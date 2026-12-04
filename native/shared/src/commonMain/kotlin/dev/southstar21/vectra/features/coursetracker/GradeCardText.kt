package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.util.roundHalfUpToInt
import kotlin.math.floor

/* Numbers and notes on the grades tab that have to agree with the grade shown next to them. */

private const val CutoffEpsilon = 1e-9

/**
 * [percent] as a whole number that never reads as a cutoff it hasn't reached: 61.5% next to a 2,
 * where a 3 starts at 62%, is 61%, not 62%. Rounded as usual everywhere else.
 */
internal fun cutoffSafePercent(percent: Double, scale: List<GradingScaleTier>): Int = cutoffSafePercent(percent, scale.map { it.minPercentage })

/** [percent] as a whole number that never reads as one of [cutoffs] it hasn't reached (a must-pass minimum). */
internal fun cutoffSafePercent(percent: Double, cutoffs: Collection<Double>): Int {
    val rounded = roundHalfUpToInt(percent)
    val crosses = cutoffs.any { percent + CutoffEpsilon < it && it <= rounded }
    return if (crosses) floor(percent).toInt() else rounded
}

/** Why the grade is lower than the work alone gives: a retake that caps it, or one that counts only up to a share. */
internal fun gradeCapNote(summary: PointsSummary): String? {
    summary.gradeCappedBy?.let { r -> r.maxGrade?.let { return "${r.name} caps the grade at $it" } }
    val held = summary.replacements?.heldDown.orEmpty().mapNotNull { r -> r.maxPercent?.let { "${r.name} counts up to ${formatNumber(it)}%" } }
    return held.takeIf { it.isNotEmpty() }?.joinToString(". ")
}

/**
 * What the shares of the grade add up to without the item [exceptId]: the syllabus's parts, and the
 * items outside them that carry a weight of their own.
 */
internal fun weightTotal(assessments: List<AssessmentItem>, components: List<GradeComponent>, exceptId: String?): Double {
    val parts = components.filter { it.replaces.isEmpty() }.sumOf { it.weightPercent ?: 0.0 }
    val loose = assessments.filter { it.id != exceptId && it.countsToward(components) && componentFor(it, components)?.weightPercent == null }
    return parts + loose.sumOf { it.weightPercent ?: 0.0 }
}
