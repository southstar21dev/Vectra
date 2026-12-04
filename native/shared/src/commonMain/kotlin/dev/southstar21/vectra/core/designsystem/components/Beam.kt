package dev.southstar21.vectra.core.designsystem.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import kotlin.math.max
import kotlin.math.pow

/*
 * The beam: a coloured light travelling around an edge, the mark of Vectra's AI features. The
 * colours sit still around the border (pink and orange along the top, violet and blue at the
 * bottom, green on the left); a window of light moves over them with a bright core, and a soft
 * glow falls inward from the lit part. Only the draw phase reads the animation.
 */

/** A beam's animation: where the light is, and how much of it shows (it fades in and out). */
@Stable
internal class BeamState(private val angle: State<Float>, private val shown: State<Float>, private val still: Boolean) {
    /** 0..1 around the border. */
    internal val position: Float get() = if (still) StillPosition else angle.value
    internal val opacity: Float get() = shown.value
}

private const val StillPosition = 0.62f

/** A beam that travels while [active] and fades out when it stops; [periodMs] is one lap. */
@Composable
internal fun rememberBeam(active: Boolean = true, periodMs: Int = 2600): BeamState {
    val still = Vectra.reduceMotion
    val lap = rememberInfiniteTransition(label = "beam")
    val angle = lap.animateFloat(0f, 1f, infiniteRepeatable(tween(periodMs, easing = LinearEasing)), label = "beamAngle")
    val shown = animateFloatAsState(if (active) 1f else 0f, tween(if (active) 600 else 500, easing = FastOutSlowInEasing), label = "beamShown")
    return remember(angle, shown, still) { BeamState(angle, shown, still) }
}

/** Colours fixed around the border, by turn from the right edge, clockwise. */
private val Palette = listOf(
    0.00f to Color(0xFFF032B4), // magenta, right
    0.10f to Color(0xFFB428F0), // violet
    0.24f to Color(0xFF6446FF), // indigo, bottom
    0.36f to Color(0xFF288CFF), // blue
    0.50f to Color(0xFF32C850), // green, left
    0.58f to Color(0xFF1EB9AA), // teal
    0.68f to Color(0xFF288CFF), // blue, top left
    0.79f to Color(0xFFFF3264), // pink, top
    0.90f to Color(0xFFFF7828), // orange, top right
    1.00f to Color(0xFFF032B4),
)

private fun paletteAt(t: Float): Color {
    val i = Palette.indexOfLast { it.first <= t }.coerceIn(0, Palette.size - 2)
    val (a, ca) = Palette[i]
    val (b, cb) = Palette[i + 1]
    return lerp(ca, cb, ((t - a) / (b - a)).coerceIn(0f, 1f))
}

/** Piecewise-linear profile through (at, value) points; 0 outside them. */
private fun profile(u: Float, points: List<Pair<Float, Float>>): Float {
    if (u <= points.first().first || u >= points.last().first) return 0f
    val i = points.indexOfLast { it.first <= u }
    val (a, va) = points[i]
    val (b, vb) = points[i + 1]
    return va + (vb - va) * (u - a) / (b - a)
}

/** The lit window, as a share of a lap behind the beam's position. */
private val Window = listOf(0.22f to 0f, 0.28f to 0.12f, 0.36f to 0.4f, 0.46f to 1f, 0.82f to 1f, 0.88f to 0.4f, 0.94f to 0.12f, 0.97f to 0f)

/** The bright core in the middle of the window. */
private val Core = listOf(0.54f to 0f, 0.57f to 0.1f, 0.60f to 0.3f, 0.63f to 0.6f, 0.66f to 0.75f, 0.69f to 0.6f, 0.72f to 0.3f, 0.75f to 0.1f, 0.78f to 0f)

private const val Samples = 72

private fun beamBrush(position: Float, center: Offset, dark: Boolean, withCore: Boolean): Brush {
    val stops = Array(Samples + 1) { i ->
        val t = i.toFloat() / Samples
        val u = ((t - position) % 1f + 1f) % 1f
        val window = profile(u, Window)
        val core = if (withCore) profile(u, Core) else 0f
        val base = paletteAt(t)
        // Dark: the core runs white-hot; light: it deepens the colour instead.
        val color = if (dark) lerp(base, Color.White, core * 0.85f) else base
        t to color.copy(alpha = max(window, core).coerceIn(0f, 1f))
    }
    return Brush.sweepGradient(*stops, center = center)
}

private const val GlowSteps = 6

/**
 * Draws [beam] around the element's edge, a rounded rectangle with [corner] radius: a [width]
 * line with an inward glow [glow] deep. [strength] scales it (0..1).
 */
internal fun Modifier.beamBorder(
    beam: BeamState,
    corner: Dp,
    dark: Boolean,
    width: Dp = 1.5.dp,
    glow: Dp = 12.dp,
    strength: Float = 1f,
): Modifier = drawWithContent {
    drawContent()
    val shown = beam.opacity * strength
    if (shown <= 0f) return@drawWithContent
    val brush = beamBrush(beam.position, center, dark, withCore = true)
    val glowBrush = beamBrush(beam.position, center, dark, withCore = false)
    val r = corner.toPx()
    // Inner glow: thin bands, fainter the further in.
    val step = glow.toPx() / GlowSteps
    val inner = if (dark) 0.34f else 0.22f
    for (i in 0 until GlowSteps) {
        val inset = (i + 0.5f) * step
        val fade = (1f - i.toFloat() / GlowSteps).pow(2)
        band(glowBrush, inset, step, r, inner * fade * shown)
    }
    val w = width.toPx()
    band(brush, w / 2, w, r, (if (dark) 1f else 0.85f) * shown)
}

private fun DrawScope.band(brush: Brush, inset: Float, strokeWidth: Float, corner: Float, alpha: Float) {
    if (size.width <= inset * 2 || size.height <= inset * 2) return
    drawRoundRect(
        brush = brush,
        topLeft = Offset(inset, inset),
        size = Size(size.width - inset * 2, size.height - inset * 2),
        cornerRadius = CornerRadius(max(0f, corner - inset)),
        alpha = alpha.coerceIn(0f, 1f),
        style = Stroke(strokeWidth),
    )
}
