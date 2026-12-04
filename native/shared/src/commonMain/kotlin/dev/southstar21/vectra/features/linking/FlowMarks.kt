package dev.southstar21.vectra.features.linking

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.ThinkingOrb
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.VectraEasing
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.vtext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A numbered step: the number in an outline, never a filled tile. */
@Composable
internal fun StepNumber(n: Int) {
    val c = Vectra.colors
    Box(Modifier.size(24.dp).border(1.5.dp, c.borderSubtle, CircleShape), contentAlignment = Alignment.Center) {
        VText(n.toString(), style = vtext(TypeScale.Caption, Weight.Bold), color = c.textSecondary)
    }
}

/** A loading line: the thinking orb and what it is doing, centred. */
@Composable
internal fun FlowThinking(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = FlowGutter, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ThinkingOrb(size = 64.dp, label = text)
        VText(text, style = vtext(TypeScale.Body, Weight.Semibold), color = Vectra.colors.textSecondary)
    }
}

/** A green tick for something that came through. */
@Composable
internal fun FlowCheck() = VIcon(RemixIcons.CheckboxCircleFill, size = 18.dp, tint = Vectra.colors.tints.emerald.text)

private val RewardGreen = Color(0xFF34D399)
private val RewardInk = Color(0xFF052E1F)
private val OrbitEase = CubicBezierEasing(0.5f, 0f, 0.3f, 1f)
private val TickEase = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)

private fun phase(t: Float, from: Float, to: Float, easing: androidx.compose.animation.core.Easing = LinearEasing): Float =
    easing.transform(((t - from) / (to - from)).coerceIn(0f, 1f))

private fun lerp(a: Float, b: Float, f: Float) = a + (b - a) * f

/**
 * The check-in reward at sheet size, for "linked": three lights circle and spiral in, the green
 * disc springs 0 > 1.14 > 1 and its tick draws itself. Reduced motion shows the finished disc.
 */
@Composable
internal fun LinkedReward(modifier: Modifier = Modifier, size: Dp = 72.dp) {
    val reduced = Vectra.reduceMotion
    val clock = remember { Animatable(if (reduced) 1000f else 0f) }
    val accent = Vectra.colors.accentPrimary
    val haptics = Vectra.haptics
    LaunchedEffect(Unit) {
        if (reduced) return@LaunchedEffect
        clock.animateTo(1000f, tween(1000, easing = LinearEasing))
    }
    LaunchedEffect(Unit) {
        if (!reduced) kotlinx.coroutines.delay(520)
        haptics.confirm()
    }
    Canvas(modifier.size(size).graphicsLayer()) {
        val t = clock.value
        val c = Offset(this.size.width / 2, this.size.height / 2)
        val r = this.size.minDimension / 2
        val orbit = phase(t, 0f, 600f, OrbitEase)
        if (orbit < 1f) {
            val entering = orbit < 0.15f
            val radius = r * (if (entering) lerp(1.1f, 1f, orbit / 0.15f) else lerp(1f, 0f, (orbit - 0.15f) / 0.85f))
            val alpha = when {
                entering -> orbit / 0.15f
                orbit > 0.85f -> 1f - (orbit - 0.85f) / 0.15f
                else -> 1f
            }
            val dotScale = if (entering) lerp(0.4f, 1f, orbit / 0.15f) else lerp(1f, 0.3f, (orbit - 0.15f) / 0.85f)
            listOf(RewardGreen, Color(0xFFF0FDF4), accent).forEachIndexed { i, dot ->
                val angle = (i * 120f + lerp(0f, 330f, orbit)) * PI.toFloat() / 180f
                val p = c + Offset(cos(angle) * radius, sin(angle) * radius)
                drawCircle(dot.copy(alpha = alpha * 0.35f), radius = 10.dp.toPx() * dotScale, center = p)
                drawCircle(dot.copy(alpha = alpha), radius = 5.dp.toPx() * dotScale, center = p)
            }
        }
        val fill = when {
            t < 520f -> 0f
            t < 620f -> lerp(0f, 1.14f, phase(t, 520f, 620f, VectraEasing.Decelerate))
            else -> lerp(1.14f, 1f, phase(t, 620f, 720f, VectraEasing.Soft))
        }
        if (fill > 0f) {
            scale(fill, pivot = c) {
                drawCircle(RewardGreen, radius = r, center = c)
                drawCircle(Color.White.copy(alpha = 0.45f), radius = r - 0.5.dp.toPx(), center = c, style = Stroke(1.dp.toPx()))
            }
        }
        val draw = phase(t, 700f, 1000f, TickEase)
        if (draw > 0f) {
            val u = this.size.minDimension / 48f
            val tick = Path().apply {
                moveTo(c.x - 9.5f * u, c.y + 0.5f * u)
                lineTo(c.x - 3f * u, c.y + 7f * u)
                lineTo(c.x + 10.5f * u, c.y - 6.5f * u)
            }
            val measure = PathMeasure().apply { setPath(tick, false) }
            val part = Path()
            measure.getSegment(0f, measure.length * draw, part, true)
            drawPath(part, RewardInk, style = Stroke(3.8f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** A lock and a quiet line on what end-to-end means here. */
@Composable
internal fun LockNote(text: String, modifier: Modifier = Modifier) {
    val c = Vectra.colors
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        VIcon(RemixIcons.LockLine, Modifier.padding(top = 1.dp), size = 14.dp, tint = c.textMuted)
        VText(text, style = vtext(TypeScale.Caption), color = c.textMuted)
    }
}
