package dev.southstar21.vectra.features.coursetracker

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Tracking
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.VectraColors
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.plannerCard
import dev.southstar21.vectra.core.designsystem.theme.rgba
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.util.roundHalfUpToInt
import kotlin.math.round
import dev.southstar21.vectra.core.designsystem.theme.Radius
import androidx.compose.runtime.setValue

/**
 * One hue per grade everywhere a grade is drawn. [zone] is the scale bar's band: on a dark card the
 * grade's light ink almost opaque, on a light card a clean mid hue, so no band turns maroon or ochre.
 */
internal data class GradeTone(val fill: Color, val dim: Color, val zone: Color, val text: Color)

internal fun gradeTone(grade: Int, c: VectraColors): GradeTone {
    val dark = c.isDark
    val fill = when (grade) {
        5 -> Fills.Emerald500
        4 -> Fills.Sky500
        3 -> Fills.Amber500
        2 -> Fills.Orange500
        else -> Fills.Red500
    }
    // Light mode: amber's shared ink is too close to orange's, so grade 3 reads in a mustard of its own.
    val ink = when (grade) {
        5 -> c.tints.emerald.text
        4 -> c.tints.sky.text
        3 -> if (dark) c.tints.amber.text else GradeThreeLightInk
        2 -> c.tints.orange.text
        else -> c.tints.red.text
    }
    val zone = if (dark) ink.copy(alpha = DarkZoneAlpha) else if (grade == 3) GradeThreeLightBand else fill.copy(alpha = LightZoneAlpha)
    return GradeTone(fill, fill.copy(alpha = 0.45f), zone, ink)
}

internal val GradeThreeLightInk = Color(0xFF7A5A00)
private val GradeThreeLightBand = Color(0xFFCA8A04)
private const val DarkZoneAlpha = 0.9f
private const val LightZoneAlpha = 0.9f

/** Rounded to two decimals, printed without a trailing `.0`. */
internal fun formatScore(value: Double): String = formatNumber(round(value * 100) / 100)

// ---------------------------------------------------------------------------
// Grade scale bar
// ---------------------------------------------------------------------------

internal data class Zone(val grade: Int, val start: Double, val end: Double)

/** The scale as contiguous bands from 0 to 100, lowest grade first. */
internal fun zonesFor(scale: List<GradingScaleTier>): List<Zone> {
    val cutoffs = scale.filter { it.grade >= 2 && it.minPercentage > 0 && it.minPercentage < 100 }.sortedBy { it.minPercentage }
    val zones = mutableListOf<Zone>()
    var start = 0.0
    var grade = 1
    for (tier in cutoffs) {
        if (tier.minPercentage > start) zones += Zone(grade, start, tier.minPercentage)
        start = tier.minPercentage
        grade = tier.grade
    }
    zones += Zone(grade, start, 100.0)
    return zones
}

/** The grading scale as a banded track with each band's starting percentage underneath. */
@Composable
internal fun GradeScaleBar(scale: List<GradingScaleTier>, label: String, modifier: Modifier = Modifier) {
    val c = Vectra.colors
    val zones = zonesFor(scale)
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().height(14.dp).clip(CircleShape).semantics { contentDescription = label },
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            for (z in zones) {
                val w = (z.end - z.start).toFloat()
                if (w > 0f) Box(Modifier.weight(w).fillMaxHeight().background(gradeTone(z.grade, c).zone))
            }
        }
        // Each label sits at its band's start, centred on it (the first hugs the left edge).
        Layout(
            content = {
                for (z in zones) VText(formatNumber(z.start), style = vtext(10.sp to 14.sp, mono = true).tnum(), color = c.textMuted)
            },
            modifier = Modifier.padding(top = 6.dp).fillMaxWidth().height(14.dp),
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0)) }
            layout(constraints.maxWidth, 14.dp.roundToPx()) {
                placeables.forEachIndexed { i, p ->
                    val start = zones[i].start
                    val x = (constraints.maxWidth * start / 100.0).toInt() - if (start > 0) p.width / 2 else 0
                    p.place(x, 0)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Assessment card
// ---------------------------------------------------------------------------

/**
 * A score input holding its own draft while focused ("18." or a cleared field
 * can be typed through); every parseable draft commits as typed. A [blank] one
 * (no score yet) starts empty, so typing does not add to a placeholder 0.
 */
@Composable
internal fun ScoreField(value: Double, min: Double, max: Double, label: String, blank: Boolean = false, onCommit: (Double) -> Unit) {
    var draft by remember { mutableStateOf<String?>(null) }
    val shown = if (blank) "" else formatScore(value)
    DraftField(
        value = draft ?: shown,
        onValueChange = { raw ->
            val next = normalizeDecimalInput(raw).take(7)
            draft = next
            parseFiniteNumber(next)?.let { onCommit(clampNumber(it, min, max)) }
        },
        onFocus = { draft = shown },
        onCommit = { draft = null },
        modifier = Modifier.width(64.dp).height(40.dp),
        placeholder = if (blank) "-" else null,
        style = vtext(15.sp to 20.sp, Weight.Black).tnum(),
        contentDescription = label,
    )
}

// ---------------------------------------------------------------------------
// Points tab
// ---------------------------------------------------------------------------

/**
 * The points tab: the grade on the five-point scale, the points it is read
 * from, must-pass failures, and the assessment list with an add/edit sheet.
 */
@Composable
internal fun PointsTab(
    tracker: CourseTracker,
    online: Boolean,
    onAddAssessment: (AssessmentItem) -> Unit,
    onUpdateAssessment: (String, (AssessmentItem) -> AssessmentItem) -> Unit,
    onRemoveAssessment: (String) -> Unit,
    toast: UndoToastState,
) {
    val c = Vectra.colors
    var showSheet by remember { mutableStateOf(false) }
    /** Kept through the close animation so the sheet title does not flip. */
    var editing by remember { mutableStateOf<AssessmentItem?>(null) }
    val assessments = tracker.points.assessments
    val scale = tracker.points.gradingScale
    val totalPoints = tracker.points.totalPoints.takeIf { it > 0 } ?: DefaultCourseTotalPoints
    val weighted = tracker.points.useWeightedCategories
    val summary = calculatePointsSummary(assessments, weighted, scale, totalPoints)
    // Weighted courses grade from the weighted sum, so the bar reads from it too.
    val coursePct = if (weighted) summary.overallPercentage else summary.totalEarned / totalPoints * 100
    val fill = coursePct.coerceIn(0.0, 100.0)
    val unweightedCount = if (weighted) assessments.count { it.weightPercent == null } else 0
    // What isn't graded yet; points already lost on graded work are not "still open".
    val toCome = if (weighted) 100 - summary.gradedShare else maxOf(0.0, totalPoints - summary.scoredMax)
    // Logged but without a score: never "All graded" while one is left, even when the points add up.
    val ungraded = assessments.count { !it.isScored }
    // Weighted with no share known for anything yet: "0% of the grade secured" next to a grade
    // would only contradict it, so that line waits.
    val sharesUnknown = weighted && assessments.isNotEmpty() && assessments.none { it.weightPercent != null }
    val weightTotal = assessments.filter { it.id != editing?.id }.sumOf { it.weightPercent ?: 0.0 }
    val hasGrades = assessments.isNotEmpty()
    // The grade for how the graded work went; the bar below shows how much of the course is secured.
    val grade = summary.trackGrade
    val tones = gradeTone(grade, c)

    fun removeAssessment(item: AssessmentItem) {
        onRemoveAssessment(item.id)
        toast.show("Assessment deleted", item.name) { onAddAssessment(item) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        val shape = Radius.Card
        Column(Modifier.fillMaxWidth().plannerCard(shape).padding(20.dp).semantics { contentDescription = "Grade" }) {
            if (hasGrades) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    VText(grade.toString(), Modifier.alignByBaseline(), vtext(44.sp to 44.sp, Weight.Black, Tracking.Tight), tones.text)
                    VText(GradeNames.getValue(grade), Modifier.alignByBaseline(), vtext(15.sp to 22.sp, Weight.Bold), c.textPrimary)
                }
                if (summary.scoredMax > 0 && summary.gradedShare < 100 - 0.5) {
                    VText(
                        "On track: ${cutoffSafePercent(summary.gradedPercentage, scale)}% on what's graded so far",
                        Modifier.padding(top = 2.dp),
                        vtext(TypeScale.Caption).tnum(),
                        c.textSecondary,
                    )
                }
            } else {
                VText("No grade yet", style = vtext(TypeScale.Title, Weight.Black, Tracking.Tight), color = c.textPrimary)
            }
            Row(
                Modifier.padding(top = 16.dp).fillMaxWidth().semantics { contentDescription = if (hasGrades) "Grade $grade of 5" else "No grade yet" },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (g in 1..5) {
                    val color by animateColorAsState(
                        when {
                            !hasGrades || g > grade -> c.borderSubtle
                            g == grade -> tones.fill
                            else -> tones.dim
                        },
                        tween(500),
                        label = "gradeBar",
                    )
                    Box(
                        Modifier.weight(1f).height(10.dp).clip(CircleShape).background(color)
                            .then(if (hasGrades && g == grade) Modifier.drawBehind {
                                drawLine(rgba(255, 255, 255, 0.35f), Offset(5.dp.toPx(), 0.5.dp.toPx()), Offset(size.width - 5.dp.toPx(), 0.5.dp.toPx()), 1.dp.toPx())
                            } else Modifier),
                    )
                }
            }
            Row(Modifier.padding(top = 6.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (g in 1..5) {
                    val lit = hasGrades && g == grade
                    VText(
                        g.toString(),
                        Modifier.weight(1f),
                        vtext(TypeScale.Caption, if (lit) Weight.Extrabold else Weight.Semibold).tnum(),
                        if (lit) tones.text else c.textMuted,
                        align = TextAlign.Center,
                    )
                }
            }
            if (!sharesUnknown) Column(Modifier.padding(top = 18.dp).fillMaxWidth().topRule(c.borderSubtle).padding(top = 16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    VText(
                        buildAnnotatedString {
                            withStyle(SpanStyle(fontSize = 15.sp, fontWeight = Weight.Extrabold, color = c.textPrimary)) {
                                append(if (weighted) "${cutoffSafePercent(summary.overallPercentage, scale)}%" else formatNumber(summary.totalEarned))
                            }
                            withStyle(SpanStyle(fontSize = 13.sp, color = c.textSecondary)) {
                                append(if (weighted) " of the grade secured" else " / ${formatNumber(totalPoints)} pts")
                            }
                        },
                        Modifier.weight(1f).alignByBaseline(),
                        vtext(15.sp to 22.sp).tnum(),
                    )
                    VText(
                        when {
                            !hasGrades -> "Nothing logged"
                            weighted && toCome > 0 -> "${roundHalfUpToInt(toCome)}% still to come"
                            !weighted && toCome > 0 -> "${formatNumber(toCome)} pts still to come"
                            ungraded > 0 -> "$ungraded not graded yet"
                            else -> "All graded"
                        },
                        Modifier.alignByBaseline(),
                        vtext(TypeScale.Meta13).tnum(),
                        c.textSecondary,
                    )
                }
                val width by animateFloatAsState((fill / 100).toFloat(), tween(700), label = "course")
                Box(
                    Modifier.padding(top = 8.dp).fillMaxWidth().height(6.dp).clip(CircleShape).background(c.borderSubtle)
                        .semantics {
                            contentDescription = if (weighted) "${roundHalfUpToInt(fill)} percent of the weighted grade"
                            else "${formatNumber(summary.totalEarned)} of ${formatNumber(totalPoints)} points, ${roundHalfUpToInt(fill)} percent"
                        },
                ) {
                    Box(Modifier.fillMaxWidth(width).fillMaxHeight().clip(CircleShape).background(if (hasGrades) tones.fill else c.accentPrimary))
                }
            }
            if (unweightedCount > 0) {
                VText(
                    when {
                        unweightedCount == 1 -> "1 assessment has no weight, so it doesn't count toward the grade. Add its weight from the syllabus."
                        else -> "$unweightedCount assessments have no weight, so they don't count toward the grade. Add their weights from the syllabus."
                    },
                    Modifier.padding(top = 12.dp),
                    vtext(TypeScale.Caption, lineHeight = 19.5.sp),
                    c.tints.amber.text,
                )
            }
        }

        if (summary.hasFailedMustPass) {
            Row(
                Modifier.fillMaxWidth().background(c.tints.red.bg, shape).border(1.dp, c.tints.red.border, shape).padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                VIcon(RemixIcons.ShieldCrossLine, Modifier.padding(top = 2.dp), size = 20.dp, tint = c.tints.red.text)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    VText("Must-pass requirement missed", style = vtext(TypeScale.Caption, Weight.Bold), color = c.tints.red.text)
                    VText(
                        buildAnnotatedString {
                            append("Below the minimum on ")
                            summary.failedMustPassItems.forEachIndexed { i, item ->
                                withStyle(SpanStyle(fontWeight = Weight.Semibold, color = c.tints.red.text)) {
                                    append(if (i > 0) ", " else "")
                                    append("${item.name} (${formatNumber(item.earnedPoints)} / ${formatNumber(item.maxPoints)} pts${item.minPassPoints?.let { ", needs ${formatNumber(it)}" }.orEmpty()})")
                                }
                            }
                            append(". The course counts as Grade 1 until it is improved or retaken.")
                        },
                        style = vtext(TypeScale.Caption, lineHeight = 19.5.sp),
                        color = c.textSecondary,
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // A section title with the count set right after the word, on its baseline.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                    VText("Assessments", style = vtext(TypeScale.BodyLarge, Weight.Extrabold, Tracking.Tight), color = c.textPrimary)
                    if (hasGrades) {
                        VText(assessments.size.toString(), Modifier.padding(start = 8.dp, bottom = 2.dp), vtext(TypeScale.Body, Weight.Semibold).tnum(), c.textMuted)
                    }
                }
                AddPill { editing = null; showSheet = true }
            }
            if (!hasGrades) {
                Column(Modifier.fillMaxWidth().plannerCard(shape).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    VIcon(RemixIcons.AwardLine, size = 32.dp, tint = c.textMuted)
                    VText("Nothing logged yet", Modifier.padding(top = 12.dp), vtext(TypeScale.BodyLarge, Weight.Extrabold, Tracking.Tight), c.textPrimary, align = TextAlign.Center)
                    VText(
                        "Add the midterm, homework or project once you know its points.",
                        Modifier.padding(top = 4.dp).widthIn(max = 320.dp),
                        vtext(TypeScale.Body),
                        c.textSecondary,
                        align = TextAlign.Center,
                    )
                }
            } else {
                // One card, the assessments as rows by date, hairlines between them.
                Column(Modifier.fillMaxWidth().plannerCard(Radius.Card).clip(Radius.Card)) {
                    assessments.sortedWith(compareBy(nullsLast()) { it.date }).forEachIndexed { i, item ->
                        key(item.id) {
                            AssessmentRow(
                                item = item,
                                weighted = weighted,
                                onUpdate = { transform -> onUpdateAssessment(item.id, transform) },
                                onEdit = { editing = item; showSheet = true },
                                first = i == 0,
                            )
                        }
                    }
                }
            }
        }
    }

    val current = editing
    AddAssessmentDialog(
        open = showSheet,
        onDismiss = { showSheet = false },
        onExited = { editing = null },
        item = current,
        onSave = { next -> if (current != null) onUpdateAssessment(current.id) { next } else onAddAssessment(next) },
        onDelete = if (current != null) { { removeAssessment(current); showSheet = false } } else null,
        useWeightedCategories = weighted,
        courseName = tracker.courseName,
        existingWeightTotal = weightTotal,
        online = online,
        toast = toast,
    )
}
