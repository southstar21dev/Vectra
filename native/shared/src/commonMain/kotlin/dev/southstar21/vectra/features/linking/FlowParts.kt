package dev.southstar21.vectra.features.linking

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import dev.southstar21.vectra.core.designsystem.components.FloatingInset
import dev.southstar21.vectra.core.designsystem.components.LocalButtonShape
import dev.southstar21.vectra.core.designsystem.components.concentricCorner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.Tracking
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.vtext

/*
 * The pieces of the linking sheets (Moodle, bringing links to a new device, linking a new one):
 * floating sheets as tall as their content, with a title block, flat rows on the sheet's own
 * surface (never cards in it) and a pair of buttons under the content.
 */

/** Side padding of the sheets' text and rows. */
internal val FlowGutter = 24.dp

/** Back (when there is a step to go back to) and the step segments, in one row at the top. */
@Composable
internal fun FlowNav(onBack: (() -> Unit)?, step: Int? = null, steps: Int = 0) {
    val c = Vectra.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 8.dp).padding(start = 16.dp, end = FlowGutter, bottom = if (onBack != null || step != null) 10.dp else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            VButton(onBack, variant = ButtonVariant.Ghost, size = ButtonSize.Icon, contentDescription = "Back") {
                VIcon(RemixIcons.ArrowLeftLine, size = 18.dp, tint = c.textSecondary)
            }
        } else if (step != null) {
            Spacer(Modifier.width(8.dp))
        }
        if (step != null && steps > 0) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(steps) { i ->
                    Box(
                        Modifier.weight(1f).height(4.dp)
                            .background(if (i < step) c.accentPrimary else c.borderSubtle, CircleShape),
                    )
                }
            }
        }
    }
}

/** The small accent line over a sheet's title ("Step 1 of 3", "New device"). */
@Composable
internal fun FlowEyebrow(text: String, color: Color = Vectra.colors.tints.purple.text) {
    VText(text, Modifier.padding(horizontal = FlowGutter).padding(bottom = 6.dp), vtext(TypeScale.Meta13, Weight.Bold), color)
}

/** The sheet's title and the line under it. */
@Composable
internal fun FlowTitle(title: String, body: String? = null) {
    val c = Vectra.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = FlowGutter).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        VText(title, Modifier.semantics { heading() }, vtext(TypeScale.Headline, Weight.Extrabold, Tracking.Heading), c.textPrimary)
        if (body != null) VText(body, style = vtext(TypeScale.Body), color = c.textSecondary)
    }
}

/** A row on the sheet's surface: a 24dp leading slot, title and subtitle, an optional trailing slot. */
@Composable
internal fun FlowRow(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    subtitleColor: Color = Vectra.colors.textSecondary,
    leading: @Composable () -> Unit = {},
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val c = Vectra.colors
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = 60.dp).padding(horizontal = FlowGutter, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { leading() }
        Column(Modifier.weight(1f)) {
            VText(title, style = vtext(TypeScale.Body, Weight.Semibold), color = c.textPrimary)
            if (subtitle != null) VText(subtitle, Modifier.padding(top = 2.dp), vtext(TypeScale.Caption), subtitleColor)
        }
        trailing?.invoke(this)
    }
}

/** A row's leading icon. */
@Composable
internal fun FlowIcon(icon: androidx.compose.ui.graphics.vector.ImageVector) =
    VIcon(icon, size = 18.dp, tint = Vectra.colors.textSecondary)

/** The hairline between two [FlowRow]s, starting under their text. */
@Composable
internal fun FlowHairline() {
    Box(Modifier.fillMaxWidth().padding(start = FlowGutter + 38.dp, end = FlowGutter).height(1.dp).background(Vectra.colors.borderSubtle))
}

/** A small caption line, such as the label over a group of rows. */
@Composable
internal fun FlowLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    val c = Vectra.colors
    Row(modifier.fillMaxWidth().padding(horizontal = FlowGutter).padding(top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        VText(text, Modifier.weight(1f), vtext(TypeScale.Meta13, Weight.Bold), c.textSecondary)
        if (trailing != null) VText(trailing, style = vtext(TypeScale.Meta13, Weight.Bold), color = c.tints.purple.text)
    }
}

/** How far the bottom buttons sit from a floating sheet's sides and bottom edge. */
private val ActionsGap = 12.dp

/**
 * The buttons under a sheet's content: an optional secondary one on the left, the primary on the
 * right. They sit the same distance from the floating sheet's sides and bottom, with corners that
 * follow the sheet's own, so the two curves share a centre.
 */
@Composable
internal fun FlowActions(
    modifier: Modifier = Modifier,
    secondary: (@Composable RowScope.() -> Unit)? = null,
    primary: @Composable RowScope.() -> Unit,
) {
    // The sheet pads its content above the navigation bar and floats FloatingInset above the window's
    // bottom; what is left of the gap goes under the buttons.
    val navigation = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottom = (ActionsGap + FloatingInset - navigation).coerceAtLeast(0.dp)
    CompositionLocalProvider(LocalButtonShape provides RoundedCornerShape(concentricCorner(ActionsGap))) {
        Row(
            modifier.fillMaxWidth().padding(start = FloatingInset + ActionsGap, end = FloatingInset + ActionsGap, top = 20.dp, bottom = bottom),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            secondary?.invoke(this)
            primary()
        }
    }
}

/** A radio circle for a row to pick from: an accent ring with a white centre once chosen. */
@Composable
internal fun FlowRadio(on: Boolean) {
    val c = Vectra.colors
    Box(
        Modifier.size(22.dp).border(if (on) 6.dp else 1.5.dp, if (on) c.accentPrimary else c.borderSubtle, CircleShape)
            .background(if (on) Color.White else Color.Transparent, CircleShape),
    )
}
