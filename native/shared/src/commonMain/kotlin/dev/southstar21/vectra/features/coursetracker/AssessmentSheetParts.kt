package dev.southstar21.vectra.features.coursetracker

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.theme.Palette
import dev.southstar21.vectra.core.designsystem.theme.Radius
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.glass
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.features.linking.FlowGutter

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

/** A short line under a question: a hint, a warning or an error. */
@Composable
internal fun SheetNote(text: String, color: Color) {
    VText(text, Modifier.padding(horizontal = FlowGutter).padding(top = 8.dp), vtext(TypeScale.Caption), color)
}
