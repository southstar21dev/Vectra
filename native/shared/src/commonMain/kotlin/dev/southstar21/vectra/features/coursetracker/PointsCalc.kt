package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.time.parseIsoDate
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// ---------------------------------------------------------------------------
// Points
// ---------------------------------------------------------------------------

internal data class PointsSummary(
    val totalEarned: Double,
    val totalMax: Double,
    val scoredMax: Double,
    /** Points earned on the scored (completed) assessments only. */
    val scoredEarned: Double,
    val remainingMax: Double,
    /** Success rate on the work graded so far: scored earned / scored max. */
    val currentPercentage: Double,
    /** Share of the COURSE earned so far — the number the grade is estimated from. */
    val overallPercentage: Double,
    /** The grade the course total gives so far, counting work still to come as zero. */
    val estimatedGrade: Int,
    val hasFailedMustPass: Boolean,
    val failedMustPassItems: List<AssessmentItem>,
    /** How well the graded work went: by weight in a weighted course, by points otherwise. */
    val gradedPercentage: Double = currentPercentage,
    /** How much of the course is graded, in percent (by weight, or points of the course total). */
    val gradedShare: Double = 0.0,
    /**
     * The grade the student is on track for: the graded work's rate on the scale (a failed
     * must-pass item is a 1). Before anything is graded, the course total's grade.
     */
    val trackGrade: Int = estimatedGrade,
    /** Retakes and other parts that replace others, and where each stands; null without any. */
    val replacements: ReplacementOutcome? = null,
    /** The replacement whose maxGrade holds [trackGrade] below what the work earns; null when none does. */
    val gradeCappedBy: GradeComponent? = null,
)

/** Far below anything a percentage is shown with, far above double rounding error. */
private const val GradeEpsilon = 1e-9

internal fun estimateGrade(percentage: Double, scale: List<GradingScaleTier> = DefaultGradingScale): Int {
    for (tier in scale.sortedByDescending { it.minPercentage }) {
        // Exactly at a cutoff counts as reaching it, whatever rounding the division left behind.
        if (percentage + GradeEpsilon >= tier.minPercentage) return tier.grade
    }
    return 1
}

/** Explicitly completed, or (when unset) any points earned. */
internal val AssessmentItem.isScored: Boolean get() = isCompleted ?: (earnedPoints > 0)

internal fun calculatePointsSummary(
    assessments: List<AssessmentItem>,
    useWeightedCategories: Boolean = false,
    gradingScale: List<GradingScaleTier>? = null,
    totalPoints: Double? = null,
    components: List<GradeComponent> = emptyList(),
    assign: ((AssessmentItem) -> GradeComponent?)? = null,
): PointsSummary {
    // Mock exams and anything the student left out never reach the grade.
    if (assessments.any { !it.countsToward(components) }) {
        return calculatePointsSummary(assessments.filter { it.countsToward(components) }, useWeightedCategories, gradingScale, totalPoints, components, assign)
    }
    if (components.any { it.replaces.isNotEmpty() }) return summaryWithRetakes(assessments, useWeightedCategories, gradingScale, totalPoints, components)
    val scale = gradingScale ?: DefaultGradingScale
    val courseTotal = if (totalPoints != null && totalPoints > 0) totalPoints else DefaultCourseTotalPoints
    var totalEarned = 0.0
    var totalMax = 0.0
    var scoredMax = 0.0
    var scoredEarned = 0.0
    val failed = mutableListOf<AssessmentItem>()
    for (item in assessments) {
        totalEarned += item.earnedPoints
        totalMax += item.maxPoints
        val scored = item.isScored
        if (scored) {
            scoredMax += item.maxPoints
            scoredEarned += item.earnedPoints
        }
        if (item.isMustPass == true && scored) {
            val minRequired = item.minPassPoints ?: (item.maxPoints * 0.5)
            if (item.earnedPoints < minRequired) failed += item
        }
    }
    val remainingMax = max(0.0, totalMax - scoredMax)
    // Numerator and denominator cover the same items, so typed-but-incomplete
    // points never push the rate past 100%.
    // Multiply first: 57 / 100 * 100 is 56.99999999999999, which would miss a 57% cutoff.
    val currentPercentage = if (scoredMax > 0) scoredEarned * 100 / scoredMax else 0.0
    // Share of the whole course: one 18/20 quiz on a 100-point course is 18%.
    val overall = if (useWeightedCategories) {
        assessments.filter { it.maxPoints > 0 && it.weightPercent != null }
            .sumOf { it.earnedPoints * it.weightPercent!! / it.maxPoints }
    } else if (courseTotal > 0) totalEarned * 100 / courseTotal else 0.0
    val hasFailed = failed.isNotEmpty()
    // Weighted: the graded items' weights are the share graded, their weighted scores the rate.
    // Graded items without a weight count by points when none has one.
    val gradedWeighted = assessments.filter { it.isScored && it.maxPoints > 0 && it.weightPercent != null }
    val gradedWeight = gradedWeighted.sumOf { it.weightPercent!! }
    val (rate, share) = if (useWeightedCategories && gradedWeight > 0) {
        gradedWeighted.sumOf { it.earnedPoints * it.weightPercent!! / it.maxPoints } * 100 / gradedWeight to gradedWeight
    } else {
        currentPercentage to if (useWeightedCategories) 0.0 else scoredMax * 100 / courseTotal
    }
    val secured = if (hasFailed) 1 else estimateGrade(overall, scale)
    val onTrack = when {
        hasFailed -> 1
        scoredMax > 0 -> estimateGrade(rate, scale)
        else -> secured
    }
    val summary = PointsSummary(
        totalEarned, totalMax, scoredMax, scoredEarned, remainingMax, currentPercentage, overall,
        secured, hasFailed, failed,
        gradedPercentage = rate,
        gradedShare = share.coerceIn(0.0, 100.0),
        trackGrade = onTrack,
    )
    // The syllabus's components, when the student confirmed them, decide the weights; in a course
    // graded by points they only add their minimums ("the midterms together at least 50%").
    val owner = assign ?: { item: AssessmentItem -> componentFor(item, components) }
    return when {
        components.any { it.weightPercent != null } -> componentSummary(assessments, components, scale, summary, owner)
        components.any { it.isMustPass == true } -> componentMinimums(assessments, components, summary, owner)
        else -> summary
    }
}

/**
 * Retakes settled first (GradeReplacements.kt), then the grade worked out from what stands, with
 * no replacements left, and capped where a retake caps it.
 */
private fun summaryWithRetakes(
    assessments: List<AssessmentItem>,
    useWeightedCategories: Boolean,
    gradingScale: List<GradingScaleTier>?,
    totalPoints: Double?,
    components: List<GradeComponent>,
): PointsSummary {
    val resolved = resolveReplacements(assessments, components)
    val summary = calculatePointsSummary(resolved.assessments, useWeightedCategories, gradingScale, totalPoints, resolved.components, resolved.assign)
    val cap = resolved.outcome.gradeCap ?: return summary.copy(replacements = resolved.outcome)
    return summary.copy(
        estimatedGrade = minOf(summary.estimatedGrade, cap),
        trackGrade = minOf(summary.trackGrade, cap),
        replacements = resolved.outcome,
        gradeCappedBy = resolved.outcome.capBy.takeIf { cap < summary.trackGrade },
    )
}

// ---------------------------------------------------------------------------
// Grades
// ---------------------------------------------------------------------------

/** What each grade means on the Hungarian five-point scale. */
internal val GradeNames: Map<Int, String> = mapOf(5 to "Excellent", 4 to "Good", 3 to "Satisfactory", 2 to "Pass", 1 to "Fail")

/** The grade a percentage earns on [scale] (1 when it clears no cutoff). */
internal fun gradeForPercent(percent: Double, scale: List<GradingScaleTier>): Int =
    scale.filter { it.grade >= 2 && percent >= it.minPercentage }.fold(1) { best, t -> if (t.grade > best) t.grade else best }

// ---------------------------------------------------------------------------
// Numeric input
// ---------------------------------------------------------------------------

/**
 * Hungarian keyboards type decimal commas ("12,5"): treat comma and dot alike,
 * keep one decimal point, and leave clamping to the commit step.
 */
internal fun normalizeDecimalInput(raw: String): String {
    val cleaned = raw.replace(',', '.').filter { it.isDigit() || it == '.' }
    val parts = cleaned.split('.')
    return if (parts.size > 2) "${parts[0]}.${parts.drop(1).joinToString("")}" else cleaned
}

/** Null for empty input, a lone separator, or anything non-finite. */
internal fun parseFiniteNumber(raw: String): Double? {
    val normalized = normalizeDecimalInput(raw).trim()
    if (normalized.isEmpty() || normalized == ".") return null
    // Only digits and one point remain, so "12." and ".5" parse as 12.0 and 0.5.
    return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
}

internal fun clampNumber(value: Double, min: Double, max: Double): Double = min(max, max(min, value))

/**
 * Grade cutoffs must be monotonic (5 ≥ 4 ≥ 3 ≥ 2 ≥ 1); an out-of-order scale
 * silently misgrades every estimate, so the write is blocked with a reason.
 */
internal fun validateScaleOrder(scale: List<GradingScaleTier>): String? {
    fun minOf(grade: Int) = scale.firstOrNull { it.grade == grade }?.minPercentage ?: 0.0
    for ((higher, lower) in listOf(5 to 4, 4 to 3, 3 to 2, 2 to 1)) {
        if (minOf(higher) < minOf(lower)) {
            return "Grade $higher cutoff must be at least the Grade $lower cutoff (${formatNumber(minOf(lower))}%)."
        }
    }
    return null
}

/** Whole numbers without a decimal point: `12`, `12.5`. */
internal fun formatNumber(value: Double): String =
    if (value == floor(value) && abs(value) < 1e15) value.toLong().toString() else value.toString()

// ---------------------------------------------------------------------------
// Session dates
// ---------------------------------------------------------------------------

private val WeekdaysShort = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val MonthsShort = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** "Today" stays literal; everything else reads day-month like a timetable. */
internal fun formatSessionDate(iso: String, todayIso: String): String = if (iso == todayIso) "Today" else formatSessionDateFull(iso)

/** en-GB `Tue 15 Sept`-style reading: weekday, day, short month. */
internal fun formatSessionDateFull(iso: String): String {
    val d = parseIsoDate(iso) ?: return iso
    // en-GB spells September "Sept".
    val month = if (d.month.ordinal == 8) "Sept" else MonthsShort[d.month.ordinal]
    return "${WeekdaysShort[d.dayOfWeek.ordinal]} ${d.day} $month"
}

/** Month/day/weekday parts of a date tile (month always three letters, upper-case). */
internal data class TileParts(val month: String, val day: String, val weekday: String)

internal fun tileParts(iso: String?): TileParts? {
    val d = parseIsoDate(iso ?: return null) ?: return null
    return TileParts(MonthsShort[d.month.ordinal].uppercase(), d.day.toString(), WeekdaysShort[d.dayOfWeek.ordinal])
}
