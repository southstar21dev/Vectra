package dev.southstar21.vectra.core.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.theme.Vectra

/**
 * The dotted globe ([OrbEngine]) on its own, turning while something loads: the same orb as the
 * map's loading cover, without the cover. [dark] mirrors the ink for a dark substrate (the theme's
 * by default; pass false on a white surface such as a QR code's). Reduced motion holds a still frame.
 */
@Composable
internal fun ThinkingOrb(
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    dark: Boolean = Vectra.colors.isDark,
    label: String? = null,
) {
    val engine = remember(size) { OrbEngine(size.value.toDouble()) }
    val reduced = Vectra.reduceMotion
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(reduced) {
        if (reduced) return@LaunchedEffect
        while (true) withFrameNanos { frame = it }
    }
    // Its own layer, so each frame redraws just the orb.
    Canvas(
        modifier
            .size(size)
            .graphicsLayer()
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
    ) {
        engine.compute(if (reduced || frame == 0L) 0.6 else frame / 1e9 * engine.speed)
        drawOrb(engine, Offset(this.size.width / 2, this.size.height / 2), density, dark)
    }
}
