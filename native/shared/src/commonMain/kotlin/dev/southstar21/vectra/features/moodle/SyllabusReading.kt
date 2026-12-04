package dev.southstar21.vectra.features.moodle

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.Spinner
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.components.beamBorder
import dev.southstar21.vectra.core.designsystem.components.rememberBeam
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.platform.renderPdfFirstPage
import dev.southstar21.vectra.features.coursetracker.SyllabusRules
import dev.southstar21.vectra.features.coursetracker.formatNumber
import dev.southstar21.vectra.features.linking.FlowGutter
import dev.southstar21.vectra.features.linking.FlowTitle
import kotlinx.coroutines.delay

/** The syllabus [files] on their way: [downloaded] as they come in, [rules] once they're read. */
internal class SyllabusProgress(val files: List<SyllabusFile>, val downloaded: List<ByteArray> = emptyList(), val rules: SyllabusRules? = null) {
    val allDownloaded: Boolean get() = downloaded.size >= files.size

    /** The first PDF among them, to show its first page; Word files have none to draw. */
    val pdf: ByteArray? get() = files.zip(downloaded).firstOrNull { it.first.format == SyllabusFormat.Pdf }?.second
}

/** How long each found rule takes to tick off once the answer is in. */
internal const val SyllabusTickMs = 260L

/** A ticked list's last tick, plus a moment to see it, before the rules show. */
internal fun syllabusRevealMs(reduceMotion: Boolean): Long = if (reduceMotion) 0 else SyllabusTickMs * ChecklistRules + 450

private const val ChecklistRules = 3
private const val PreviewWidthPx = 360
private const val PageAspect = 1 / 1.414f

/**
 * While the syllabus is downloaded and read: its first page with a line moving down it, what
 * Vectra looks for (ticked off with what was found once the answer is in) and the time so far.
 * The answer arrives all at once; nothing here pretends to know more before it does.
 */
@Composable
internal fun ColumnScope.SyllabusReadingView(progress: SyllabusProgress) {
    val c = Vectra.colors
    val reduceMotion = Vectra.reduceMotion
    val rules = progress.rules
    val page by produceState<ImageBitmap?>(null, progress.pdf) { value = progress.pdf?.let { renderPdfFirstPage(it, PreviewWidthPx) } }
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(rules == null) {
        while (rules == null) {
            delay(1000)
            seconds++
        }
    }
    // Found rules tick off one after another.
    var ticked by remember { mutableIntStateOf(0) }
    LaunchedEffect(rules) {
        if (rules == null) return@LaunchedEffect
        for (i in 1..ChecklistRules) {
            if (!reduceMotion) delay(SyllabusTickMs)
            ticked = i
        }
    }

    FlowTitle(if (rules == null) "Reading the syllabus" else "Got it", fileNames(progress.files).replaceFirstChar { it.uppercase() })
    Row(
        Modifier.fillMaxWidth().padding(horizontal = FlowGutter).padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        PagePreview(page, reading = rules == null)
        Column(Modifier.weight(1f).padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val n = progress.files.size
            val got = progress.allDownloaded
            Check(
                "From Moodle",
                when {
                    !got && n > 1 -> "Downloading ${progress.downloaded.size + 1} of $n"
                    !got -> "Downloading"
                    n > 1 -> "$n files, ${formatNumber(roundKb(progress.downloaded.sumOf { it.size }))} KB"
                    else -> "${formatNumber(roundKb(progress.downloaded.sumOf { it.size }))} KB"
                },
                if (got) Mark.Done else Mark.Working,
            )
            val reading = if (got) Mark.Working else Mark.Waiting
            Check("Graded parts", if (ticked >= 1 && rules != null) partsLine(rules) else null, if (ticked >= 1) Mark.Done else reading)
            Check("Grade cutoffs", if (ticked >= 2 && rules != null) cutoffsLine(rules) else null, if (ticked >= 2) Mark.Done else reading)
            Check("Absence limit", if (ticked >= 3 && rules != null) absencesLine(rules) else null, if (ticked >= 3) Mark.Done else reading)
            if (rules == null) {
                VText(
                    "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}, usually under a minute",
                    style = vtext(TypeScale.Caption).tnum(),
                    color = c.textMuted,
                )
            }
        }
    }
    VText(
        if (progress.files.size > 1) "The files go to Vectra's server, where Claude, an AI model, reads them together. Nothing else is sent."
        else "The file goes to Vectra's server, where Claude, an AI model, reads it. Nothing else is sent.",
        Modifier.padding(horizontal = FlowGutter).padding(top = 8.dp),
        vtext(TypeScale.Caption),
        c.textMuted,
    )
}

private fun roundKb(bytes: Int): Double = kotlin.math.round(bytes / 1024.0).coerceAtLeast(1.0)

private fun partsLine(r: SyllabusRules): String {
    val n = r.ordinary.size
    val total = r.ordinary.mapNotNull { it.weightPercent }.sum()
    val points = r.ordinary.mapNotNull { it.points }.sum()
    val retakes = r.components.size - n
    val parts = (if (n == 1) "1 part" else "$n parts") + when (retakes) {
        0 -> ""
        1 -> " and 1 retake"
        else -> " and $retakes retakes"
    }
    return when {
        n == 0 -> "Not stated"
        total > 0 -> "$parts, ${formatNumber(kotlin.math.round(total))}%"
        r.byPoints && points > 0 -> "$parts, ${formatNumber(points)} points"
        else -> parts
    }
}

private fun cutoffsLine(r: SyllabusRules): String = topCutoffText(r) ?: "Not stated"

private fun absencesLine(r: SyllabusRules): String = when {
    r.maxAbsences != null -> "At most ${r.maxAbsences}"
    r.minAttendancePercent != null -> "${formatNumber(r.minAttendancePercent)}% attendance"
    else -> "Not stated"
}

private enum class Mark { Waiting, Working, Done }

@Composable
private fun Check(title: String, detail: String?, mark: Mark) {
    val c = Vectra.colors
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 2.dp).size(18.dp), contentAlignment = Alignment.Center) {
            when (mark) {
                Mark.Waiting -> Box(Modifier.size(12.dp).border(1.5.dp, c.borderSubtle, CircleShape))
                Mark.Working -> Spinner(size = 14.dp, thickness = 2.dp)
                Mark.Done -> VIcon(RemixIcons.CheckLine, size = 18.dp, tint = c.tints.emerald.text)
            }
        }
        Column {
            val done = mark == Mark.Done
            VText(title, style = vtext(TypeScale.Body, Weight.Semibold), color = if (mark == Mark.Waiting) c.textMuted else c.textPrimary)
            if (detail != null) {
                val shown by animateFloatAsState(if (done) 1f else 0f, tween(220), label = "checkDetail")
                VText(detail, Modifier.graphicsLayer { alpha = shown }, vtext(TypeScale.Caption).tnum(), c.textSecondary)
            }
        }
    }
}

/**
 * The syllabus's first page, small, on white like paper; a blank page with faint lines until it
 * is drawn. While [scanning], a line in the accent colour sweeps down it.
 */
@Composable
private fun PagePreview(page: ImageBitmap?, reading: Boolean) {
    val c = Vectra.colors
    val scanning = reading && !Vectra.reduceMotion
    // The beam runs round the page while Claude reads it; the page is paper-white in both themes.
    val beam = rememberBeam(active = reading, periodMs = 2200)
    val shape = RoundedCornerShape(8.dp)
    val aspect = page?.let { it.width.toFloat() / it.height } ?: PageAspect
    val sweep = rememberInfiniteTransition(label = "scan")
    val y by sweep.animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart), label = "scanY")
    val scanAlpha by animateFloatAsState(if (scanning) 1f else 0f, tween(300), label = "scanAlpha")
    val accent = c.accentPrimary
    Box(
        Modifier.width(112.dp).aspectRatio(aspect.coerceIn(0.5f, 1.5f)).clip(shape).background(Color.White).border(1.dp, c.borderSubtle, shape)
            .beamBorder(beam, 8.dp, dark = false, width = 2.dp, glow = 10.dp)
            .semantics { contentDescription = "First page of the syllabus" }
            .drawWithContent {
                drawContent()
                if (scanAlpha > 0f) {
                    val lineY = y * size.height
                    val trail = size.height * 0.22f
                    drawRect(
                        Brush.verticalGradient(listOf(Color.Transparent, accent.copy(alpha = 0.16f * scanAlpha)), startY = lineY - trail, endY = lineY),
                        topLeft = Offset(0f, lineY - trail),
                        size = androidx.compose.ui.geometry.Size(size.width, trail),
                    )
                    drawLine(accent.copy(alpha = 0.85f * scanAlpha), Offset(0f, lineY), Offset(size.width, lineY), 2.dp.toPx())
                }
            },
    ) {
        if (page != null) {
            Image(page, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillWidth)
        } else {
            BlankPage()
        }
    }
}

/** Faint text lines standing in for the page until it is drawn. */
@Composable
private fun BlankPage() {
    val line = Color(0xFFE6E8EE)
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth(0.6f).height(6.dp).background(line, CircleShape))
        Box(Modifier.height(4.dp))
        for (w in listOf(1f, 0.92f, 0.97f, 0.7f, 1f, 0.85f, 0.95f, 0.6f, 1f, 0.9f)) {
            Box(Modifier.fillMaxWidth(w).height(4.dp).background(line, CircleShape))
        }
    }
}

/** Fades and lifts [content] in, [index] steps after the ones before it. */
@Composable
internal fun Revealed(index: Int, content: @Composable () -> Unit) {
    val reduceMotion = Vectra.reduceMotion
    val shown = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (reduceMotion) return@LaunchedEffect
        delay(RevealStepMs * index)
        shown.animateTo(1f, tween(260))
    }
    Box(Modifier.graphicsLayer { alpha = shown.value; translationY = (1 - shown.value) * 8.dp.toPx() }) { content() }
}

private const val RevealStepMs = 55L
