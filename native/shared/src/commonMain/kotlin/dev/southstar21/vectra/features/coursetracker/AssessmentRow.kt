package dev.southstar21.vectra.features.coursetracker

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.StatusLabel
import dev.southstar21.vectra.core.designsystem.components.StatusTone
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.Radius
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.tappable
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext

/** Where a row's text starts: past the date column, so hairlines leave the dates clear. */
private val TextStart = 64.dp

/**
 * One assessment as a row of the assessments card: the date as plain text in a column on the left,
 * the name and what it counts in, and the score in its grade's colour. Tapping the row opens the
 * full sheet; tapping the score (or "Not graded yet") opens a quick score editor under it.
 */
@Composable
internal fun AssessmentRow(
    item: AssessmentItem,
    gradingScale: List<GradingScaleTier>,
    weighted: Boolean,
    onUpdate: ((AssessmentItem) -> AssessmentItem) -> Unit,
    onEdit: () -> Unit,
    /** The syllabus part it counts in, when the course is graded by parts. */
    component: String? = null,
    /** False for a mock exam or anything else left out of the grade. */
    counted: Boolean = true,
    /** The first row has no hairline above it. */
    first: Boolean = false,
) {
    val c = Vectra.colors
    var editing by remember { mutableStateOf(false) }
    val completed = item.isScored
    val percent = item.earnedPoints / (if (item.maxPoints == 0.0) 1.0 else item.maxPoints) * 100
    val tones = gradeTone(gradeForPercent(percent, gradingScale), c)
    val details = listOfNotNull(
        when {
            !counted -> if (isPracticeName(item.name)) "Practice, not counted" else "Not counted"
            component != null -> component
            weighted && item.weightPercent != null -> "${formatNumber(item.weightPercent)}% of grade"
            else -> null
        },
        if (completed) null else "${formatScore(item.maxPoints)} pts",
        if (item.isFromMoodle) "from Moodle" else null,
    ).joinToString(", ").replaceFirstChar { it.uppercase() }
    val rule = c.borderSubtle
    Column(
        Modifier.fillMaxWidth()
            .drawBehind {
                if (!first) drawLine(rule, Offset(TextStart.toPx(), 0f), Offset(size.width, 0f), 1.dp.toPx())
            }
            .tappable(role = Role.Button, onClick = onEdit)
            .semantics { contentDescription = "Edit ${item.name}" }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DateColumn(item.date, muted = !counted)
            Column(Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    VText(item.name, Modifier.weight(1f, fill = false), vtext(TypeScale.Body, Weight.Bold), if (counted) c.textPrimary else c.textSecondary, maxLines = 3)
                    if (item.isMustPass == true) StatusLabel("Must-pass", tone = StatusTone.Red)
                }
                if (details.isNotEmpty()) VText(details, Modifier.padding(top = 2.dp), vtext(TypeScale.Caption), if (counted) c.textSecondary else c.textMuted)
                if (!item.notes.isNullOrEmpty()) VText(item.notes, Modifier.padding(top = 2.dp), vtext(TypeScale.Caption), c.textMuted, maxLines = 1)
            }
            val scoreModifier = Modifier
                .offset(x = 6.dp)
                .clip(Radius.Control)
                .tappable(role = Role.Button) { editing = !editing }
                .padding(6.dp)
            if (completed) {
                VText(
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = if (counted) tones.text else c.textMuted, fontSize = 17.sp, fontWeight = Weight.Black)) { append(formatScore(item.earnedPoints)) }
                        withStyle(SpanStyle(color = c.textSecondary, fontSize = 13.sp, fontWeight = Weight.Bold)) { append(" / ${formatScore(item.maxPoints)}") }
                    },
                    scoreModifier.semantics { contentDescription = "${item.name}: ${formatScore(item.earnedPoints)} of ${formatScore(item.maxPoints)} points. Edit score" },
                    vtext(TypeScale.Body).tnum(),
                    maxLines = 1,
                    align = TextAlign.End,
                )
            } else {
                VText(
                    "Not graded yet",
                    scoreModifier.semantics { contentDescription = "Add a score for ${item.name}" },
                    vtext(TypeScale.Meta13, Weight.Semibold),
                    c.textMuted,
                )
            }
        }

        AnimatedVisibility(editing, enter = fadeIn(tween(200)), exit = fadeOut(tween(0))) {
            QuickScore(item, completed, onUpdate, onEdit = { editing = false; onEdit() }, onDone = { editing = false })
        }
    }
}

/** The date as plain text, day over month ("12", "Sep"); a calendar mark when there is none. */
@Composable
private fun DateColumn(date: String?, muted: Boolean) {
    val c = Vectra.colors
    val parts = tileParts(date)
    Column(Modifier.width(36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (parts == null) {
            VIcon(RemixIcons.CalendarLine, size = 18.dp, tint = c.textMuted)
        } else {
            VText(parts.day, style = vtext(17.sp to 20.sp, Weight.Extrabold).tnum(), color = if (muted) c.textSecondary else c.textPrimary)
            VText(parts.month.lowercase().replaceFirstChar { it.uppercase() }, style = vtext(12.sp to 14.sp, Weight.Semibold), color = c.textSecondary)
        }
    }
}

/** The score typed in place, under the row, with the way to the full sheet. */
@Composable
private fun QuickScore(item: AssessmentItem, completed: Boolean, onUpdate: ((AssessmentItem) -> AssessmentItem) -> Unit, onEdit: () -> Unit, onDone: () -> Unit) {
    val c = Vectra.colors
    Column(Modifier.padding(start = TextStart - 16.dp, top = 10.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            VText("Score", Modifier.weight(1f), vtext(TypeScale.Caption, Weight.Semibold), c.textSecondary)
            ScoreField(item.earnedPoints, 0.0, 10000.0, "${item.name} points earned", blank = !completed) { v -> onUpdate { it.copy(earnedPoints = v, isCompleted = true) } }
            VText("/", style = vtext(TypeScale.Meta13, Weight.Semibold), color = c.textSecondary)
            ScoreField(item.maxPoints, 0.1, 10000.0, "${item.name} maximum points") { v -> onUpdate { it.copy(maxPoints = v) } }
            VText("pts", style = vtext(TypeScale.Meta13, Weight.Semibold), color = c.textSecondary)
        }
        if (item.earnedPoints > item.maxPoints) {
            // Allowed (bonus points exist) but usually a typo.
            VText(
                "More than the ${formatScore(item.maxPoints)} pt maximum. Fine for bonus points, otherwise check for a typo.",
                style = vtext(TypeScale.Caption),
                color = c.tints.amber.text,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            VButton("Edit details", onEdit, Modifier.offset(x = (-8).dp), ButtonVariant.Ghost, ButtonSize.Sm, icon = RemixIcons.PencilLine)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (completed) {
                    VButton("Not graded yet", { onUpdate { it.copy(isCompleted = false) }; onDone() }, variant = ButtonVariant.Ghost, size = ButtonSize.Sm)
                }
                VButton("Done", onDone, size = ButtonSize.Sm)
            }
        }
    }
}
