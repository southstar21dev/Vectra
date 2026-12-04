package dev.southstar21.vectra.features.coursetracker

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.theme.Palette
import dev.southstar21.vectra.core.designsystem.theme.Radius
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.glass
import dev.southstar21.vectra.core.designsystem.theme.tappable
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.features.linking.FlowGutter
import dev.southstar21.vectra.features.linking.FlowRadio

/* The small pieces of the assessment sheet (AddAssessmentDialog.kt). */

/** The sheet's number box: glass, centred, black weight, tabular figures. */
@Composable
internal fun ScoreBox(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    invalid: Boolean = false,
    /** A minus was typed: it is left out (no score is negative), and the sheet can say so. Called after [onChange]. */
    onMinus: () -> Unit = {},
) {
    val shape = Radius.Control
    Box(modifier.height(52.dp).glass(shape, hairlineInLight = true)) {
        DraftField(
            value = value,
            onValueChange = {
                onChange(normalizeDecimalInput(it).take(8))
                if ('-' in it || '\u2212' in it) onMinus()
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            style = vtext(TypeScale.BodyLarge, Weight.Black).tnum(),
            shape = shape,
            background = Color.Transparent,
            border = if (invalid) Palette.Rose500.copy(alpha = 0.5f) else null,
            placeholder = placeholder,
            contentDescription = label,
        )
    }
}

/** Under a suggestion: its part when the name doesn't say it, else what the part is worth. */
internal fun suggestionDetail(s: LogSuggestion): String? = when {
    s.name != s.part.name -> s.part.name
    s.part.weightPercent != null -> "${formatNumber(s.part.weightPercent)}% of the grade"
    s.part.maxPoints != null -> "${formatScore(s.part.maxPoints)} pts"
    else -> null
}

/** A row to pick from, straight on the sheet: name and detail, a radio on the right. */
@Composable
internal fun ChoiceRow(title: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    val c = Vectra.colors
    Row(
        Modifier.fillMaxWidth()
            .semantics { this.selected = selected }
            .tappable(role = Role.RadioButton, onClick = onClick)
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = FlowGutter, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            VText(title, style = vtext(TypeScale.Body, if (selected) Weight.Bold else Weight.Semibold), color = c.textPrimary, maxLines = 2)
            if (subtitle != null) VText(subtitle, Modifier.padding(top = 2.dp), vtext(TypeScale.Caption), c.textSecondary, maxLines = 1)
        }
        FlowRadio(selected)
    }
}

/** The hairline between two pick rows, on the sheet's gutter. */
@Composable
internal fun ChoiceHairline() {
    Box(Modifier.fillMaxWidth().padding(horizontal = FlowGutter).height(1.dp).background(Vectra.colors.borderSubtle))
}

/** A short line under a question: a hint, a warning or an error. */
@Composable
internal fun SheetNote(text: String, color: Color) {
    VText(text, Modifier.padding(horizontal = FlowGutter).padding(top = 8.dp), vtext(TypeScale.Caption), color)
}
