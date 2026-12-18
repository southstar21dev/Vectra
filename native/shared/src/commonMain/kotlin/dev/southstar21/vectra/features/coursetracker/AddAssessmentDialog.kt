package dev.southstar21.vectra.features.coursetracker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.DatePickerSheet
import dev.southstar21.vectra.core.designsystem.components.SheetInputHeight
import dev.southstar21.vectra.core.designsystem.components.SheetSize
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VInput
import dev.southstar21.vectra.core.designsystem.components.VSheet
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.components.formatLongDate
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.Radius
import dev.southstar21.vectra.core.designsystem.theme.Tracking
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.tappable
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.time.nowInBudapest
import dev.southstar21.vectra.core.time.ymd
import dev.southstar21.vectra.core.util.roundHalfUpToInt
import dev.southstar21.vectra.features.linking.FlowActions
import dev.southstar21.vectra.features.linking.FlowGutter
import dev.southstar21.vectra.features.linking.FlowLabel
import dev.southstar21.vectra.features.linking.FlowNav
import kotlinx.datetime.LocalDate

/**
 * Log a result, or change one: what it was, what you got and when, in a floating sheet as tall as
 * its content. An empty score means not graded yet. Must-pass rules stay as they were on an item
 * being edited. No grade is shown for one result.
 */
@Composable
internal fun AddAssessmentDialog(
    open: Boolean,
    onDismiss: () -> Unit,
    onExited: () -> Unit,
    item: AssessmentItem?,
    onSave: (AssessmentItem) -> Unit,
    onDelete: (() -> Unit)?,
    useWeightedCategories: Boolean,
    courseName: String?,
    existingWeightTotal: Double,
    online: Boolean,
    toast: UndoToastState,
) {
    val generation = rememberOpenGeneration(open)
    VSheet(open, onDismiss, title = item?.name ?: "Log a result", onExited = onExited, floating = true, size = SheetSize.Fit) {
        key(generation, item?.id) {
            val today = remember { nowInBudapest().date }
            val draft = remember { AssessmentDraft(item, today) }
            AssessmentForm(draft, onDismiss, onSave, onDelete, useWeightedCategories, courseName, existingWeightTotal, online, toast)
        }
    }
}

/** What the sheet holds while it is open, before Save. */
@Stable
private class AssessmentDraft(val item: AssessmentItem?, val today: LocalDate) {
    val editing get() = item != null
    var name by mutableStateOf(item?.name.orEmpty())
    var earned by mutableStateOf(if (item?.isScored == true) formatNumber(item.earnedPoints) else "")
    var maxPoints by mutableStateOf(item?.maxPoints?.let(::formatNumber).orEmpty())
    var weight by mutableStateOf(item?.weightPercent?.let(::formatNumber).orEmpty())
    var date by mutableStateOf(item?.date ?: if (editing) "" else today.ymd())
    var nameError by mutableStateOf<String?>(null)
    var maxError by mutableStateOf<String?>(null)
    /** A minus was typed in the points: scores are never below 0, so it was left out. */
    var minusDropped by mutableStateOf(false)

    val earnedValue get() = parseFiniteNumber(earned)
    val maxValue get() = parseFiniteNumber(maxPoints)?.takeIf { it > 0 }

    /** The item to save, or null after flagging what is missing. */
    fun build(showWeight: Boolean): AssessmentItem? {
        val n = name.trim()
        if (n.isEmpty()) nameError = "Give it a name, like “Quiz 4” or “Midterm”."
        val max = maxValue
        if (max == null) maxError = if (parseFiniteNumber(maxPoints) == null) "How many points was it out of?" else "It has to be out of more than 0 points."
        if (n.isEmpty() || max == null) return null
        val score = earnedValue?.let { clampNumber(it, 0.0, 10000.0) }
        return (item ?: AssessmentItem(genId(), n, 0.0, 0.0)).copy(
            name = n,
            earnedPoints = score ?: 0.0,
            maxPoints = clampNumber(max, 0.1, 10000.0),
            isCompleted = score != null,
            date = date.nonEmpty(),
            weightPercent = if (showWeight) parseFiniteNumber(weight)?.let { clampNumber(it, 0.0, 100.0) } else item?.weightPercent,
        )
    }
}

@Composable
private fun ColumnScope.AssessmentForm(
    draft: AssessmentDraft,
    onClose: () -> Unit,
    onSave: (AssessmentItem) -> Unit,
    onDelete: (() -> Unit)?,
    useWeightedCategories: Boolean,
    courseName: String?,
    existingWeightTotal: Double,
    online: Boolean,
    toaster: UndoToastState,
) {
    fun submit() {
        val next = draft.build(useWeightedCategories) ?: return
        onSave(next)
        val result = if (next.isScored) "${formatScore(next.earnedPoints)} / ${formatScore(next.maxPoints)} pts" else "not graded yet"
        toaster.success(
            if (draft.editing) "Assessment updated" else "Result logged",
            "${next.name}, $result${if (online) "" else ", saved on this device, syncs when online"}",
        )
        onClose()
    }

    FlowNav(null)
    SheetTitle(draft.item?.name ?: "Log a result", courseName, onDelete)
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        NameSection(draft)
        Spacer(Modifier.height(18.dp))
        ScoreSection(draft)
        if (useWeightedCategories) {
            Spacer(Modifier.height(18.dp))
            WeightSection(draft, existingWeightTotal)
        }
        Spacer(Modifier.height(14.dp))
        WhenRow(draft)
    }
    FlowActions(secondary = { VButton("Cancel", onClose, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg) }) {
        VButton(if (draft.editing) "Save" else "Add", ::submit, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg)
    }
}

/** The big title (the result's name, or "Log a result"), the course under it, delete on the right. */
@Composable
private fun SheetTitle(title: String, courseName: String?, onDelete: (() -> Unit)?) {
    val c = Vectra.colors
    // Long names wrap rather than being cut; without the delete button the text keeps the sheet's margin.
    Row(Modifier.fillMaxWidth().padding(start = FlowGutter, end = if (onDelete != null) 12.dp else FlowGutter, bottom = 16.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f).padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            VText(title, Modifier.semantics { heading() }, vtext(TypeScale.Headline, Weight.Extrabold, Tracking.Heading), c.textPrimary)
            if (!courseName.isNullOrEmpty()) VText(courseName, style = vtext(TypeScale.Body), color = c.textSecondary)
        }
        if (onDelete != null) {
            VButton(onDelete, variant = ButtonVariant.Ghost, size = ButtonSize.Icon, contentDescription = "Delete assessment") {
                VIcon(RemixIcons.DeleteBinLine, size = 20.dp, tint = c.textSecondary)
            }
        }
    }
}

/** "What was it?": the result's name. */
@Composable
private fun NameSection(draft: AssessmentDraft) {
    val c = Vectra.colors
    FlowLabel("What was it?")
    VInput(
        draft.name,
        { draft.name = it; draft.nameError = null },
        Modifier.padding(horizontal = FlowGutter).padding(top = 6.dp, bottom = 4.dp),
        placeholder = "Quiz 4, Midterm, Essay",
        height = SheetInputHeight,
        textSize = TypeScale.BodyLarge,
    )
    draft.nameError?.let { SheetNote(it, c.tints.red.text) }
}

/** "What did you get?": points out of the maximum; empty points mean not graded yet. */
@Composable
private fun ScoreSection(draft: AssessmentDraft) {
    val c = Vectra.colors
    FlowLabel("What did you get?")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = FlowGutter).padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The minus note lasts until the next edit without a minus.
        ScoreBox(draft.earned, { draft.earned = it; draft.minusDropped = false }, "Your points", Modifier.weight(1f), placeholder = "-", onMinus = { draft.minusDropped = true })
        VText("out of", style = vtext(TypeScale.Body, Weight.Semibold), color = c.textSecondary)
        ScoreBox(draft.maxPoints, { draft.maxPoints = it; draft.maxError = null; draft.minusDropped = false }, "Out of", Modifier.weight(1f), invalid = draft.maxError != null)
    }
    val earned = draft.earnedValue
    val max = draft.maxValue
    when {
        draft.maxError != null -> SheetNote(draft.maxError!!, c.tints.red.text)
        draft.minusDropped -> SheetNote("Points can't be negative, so the minus was left out.", c.tints.amber.text)
        earned != null && max != null && earned > max -> SheetNote("More than the maximum. Fine for bonus points, otherwise check for a typo.", c.tints.amber.text)
        earned != null && max != null -> SheetNote("That's ${roundHalfUpToInt(earned / max * 100)}%.", c.textMuted)
        earned == null -> SheetNote(if (draft.editing) "Not graded yet." else "No result yet? Leave it empty and add it later.", c.textMuted)
    }
}

/** A weighted course's item: its share of the grade. */
@Composable
private fun WeightSection(draft: AssessmentDraft, existingWeightTotal: Double) {
    val c = Vectra.colors
    FlowLabel("Share of the final grade")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = FlowGutter).padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ScoreBox(draft.weight, { draft.weight = it.take(5) }, "Share of the final grade", Modifier.widthIn(max = 112.dp), placeholder = "25")
        VText("%", style = vtext(TypeScale.Body, Weight.Semibold), color = c.textSecondary)
    }
    val total = existingWeightTotal + (parseFiniteNumber(draft.weight) ?: 0.0)
    if (total > 100) SheetNote("Over 100% in total. Check the weights on your syllabus.", c.tints.amber.text)
    else SheetNote("With this one the weights add up to ${formatNumber(total)}%.", c.textMuted)
}

/** "When?" with the day in the accent on the right; tapping it opens the calendar. */
@Composable
private fun WhenRow(draft: AssessmentDraft) {
    val c = Vectra.colors
    var open by remember { mutableStateOf(false) }
    val parsed = runCatching { LocalDate.parse(draft.date) }.getOrNull()
    val accent = c.tints.purple.text
    Row(Modifier.fillMaxWidth().padding(start = FlowGutter, end = FlowGutter - 6.dp), verticalAlignment = Alignment.CenterVertically) {
        VText("When?", Modifier.weight(1f), vtext(TypeScale.Meta13, Weight.Bold), c.textSecondary)
        Row(
            Modifier.clip(Radius.Control).tappable(role = Role.Button) { open = true }.padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VText(
                when (parsed) {
                    null -> "Add a date"
                    draft.today -> "Today"
                    else -> formatLongDate(parsed)
                },
                style = vtext(TypeScale.Body, Weight.Bold),
                color = accent,
            )
            VIcon(RemixIcons.ArrowDownSLine, size = 18.dp, tint = accent)
        }
    }
    DatePickerSheet(
        open = open,
        title = "When?",
        selected = parsed,
        onDismiss = { open = false },
        onPick = { draft.date = it.ymd(); open = false },
        onClear = { draft.date = ""; open = false },
    )
}
