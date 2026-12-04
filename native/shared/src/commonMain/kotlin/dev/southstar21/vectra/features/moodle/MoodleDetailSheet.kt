package dev.southstar21.vectra.features.moodle

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.SheetFooter
import dev.southstar21.vectra.core.designsystem.components.SheetHeader
import dev.southstar21.vectra.core.designsystem.components.SheetSize
import dev.southstar21.vectra.core.designsystem.components.SurfaceGutter
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VSheet
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.VType
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.time.Budapest
import dev.southstar21.vectra.features.schedule.rememberMinuteClock
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** What the sheet shows, resolved from the selection and the snapshot. */
private data class DetailContent(
    val typeWord: String,
    val title: String,
    val course: String,
    val lines: List<Pair<String, Boolean>>,
    val body: String,
    val url: String,
)

/** MO_09: a deadline or announcement, with "Open in Moodle". Lives once at the app's root. */
@Composable
internal fun MoodleDetailHost(graph: AppGraph) {
    val repo = graph.moodleRepository
    val selection by repo.selection.collectAsStateWithLifecycle()
    val snapshot by repo.snapshot.collectAsStateWithLifecycle()
    val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
    val nowS = rememberMinuteClock() / 1000
    val c = Vectra.colors
    val uri = LocalUriHandler.current
    // Kept while the sheet slides away, so it doesn't empty mid-exit.
    var shown by remember { mutableStateOf<DetailContent?>(null) }
    val snap = snapshot
    val current = when (val sel = selection) {
        is MoodleSelection.Deadline -> snap?.deadlineViews(events)?.firstOrNull { it.deadline.id == sel.id }?.let { v ->
            val (rel, relColor) = relativeDue(v.deadline.dueAt - nowS, c.tints.red.text, c.tints.amber.text, c.textSecondary)
            DetailContent(
                typeWord = v.deadline.typeWord(),
                title = v.deadline.name,
                course = v.courseName,
                lines = listOf(
                    "Due ${dueLabel(v.due, nowS)}, $rel" to (relColor != c.textSecondary),
                    (if (v.deadline.open) "Still to do" else "Done in Moodle") to false,
                ),
                body = v.deadline.description,
                url = v.deadline.url,
            )
        }
        is MoodleSelection.Announcement -> snap?.announcements?.firstOrNull { it.id == sel.id }?.let { a ->
            val at = Instant.fromEpochSeconds(a.postedAt).toLocalDateTime(Budapest)
            DetailContent(
                typeWord = "ANNOUNCEMENT",
                title = a.subject,
                course = snap.course(a.courseId)?.fullName.orEmpty(),
                lines = listOf(listOf(a.author, dueLabel(at, nowS)).filter { it.isNotBlank() }.joinToString(", ") to false),
                body = a.message,
                url = a.url,
            )
        }
        null -> null
    }
    if (current != null) shown = current
    val content = shown ?: return
    val close = { repo.select(null) }
    VSheet(
        open = current != null,
        onDismiss = close,
        size = if (content.body.length > 400) SheetSize.Expandable else SheetSize.Fit,
        title = content.title,
        onExited = { shown = null },
    ) {
        SheetHeader(content.title, close, subtitle = content.course.ifBlank { null })
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = SurfaceGutter),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VText(content.typeWord, style = VType.TypeWord, color = Vectra.colors.tints.purple.text)
            for ((line, alert) in content.lines) {
                VText(line, style = vtext(TypeScale.Body, Weight.Semibold), color = if (alert) c.tints.amber.text else c.textSecondary)
            }
            if (content.body.isNotBlank()) {
                // Full text; Moodle's HTML is already plain text here, and nothing is cut short.
                VText(content.body, Modifier.padding(top = 8.dp), vtext(TypeScale.Body), c.textPrimary)
            }
            VText(
                "Files and submissions open in Moodle, where you are signed in.",
                Modifier.padding(top = 8.dp),
                vtext(TypeScale.Caption),
                c.textMuted,
            )
        }
        SheetFooter(
            secondary = { VButton("Close", close, variant = ButtonVariant.Ghost) },
            primary = {
                VButton("Open in Moodle", { runCatching { uri.openUri(content.url) } }, icon = RemixIcons.ExternalLinkLine)
            },
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
}
