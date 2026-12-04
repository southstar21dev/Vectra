package dev.southstar21.vectra.features.moodle

import androidx.compose.foundation.background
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.FlatGroup
import dev.southstar21.vectra.core.designsystem.components.SectionTitle
import dev.southstar21.vectra.core.designsystem.components.SettingsLink
import dev.southstar21.vectra.core.designsystem.components.SettingsRow
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.time.Budapest
import dev.southstar21.vectra.features.coursetracker.CourseHubMoodle
import dev.southstar21.vectra.features.schedule.rememberMinuteClock
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** The Moodle courses matched to the timetable course [courseKey]. */
@Composable
private fun rememberMoodleCourseIds(graph: AppGraph, courseKey: String): List<Long> {
    val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
    val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
    return remember(snapshot, events, courseKey) { snapshot?.courseIdsByKey(events)?.get(courseKey).orEmpty() }
}

/** What Moodle adds to the Course Hub; given to it from the app root. */
internal fun courseHubMoodle(graph: AppGraph) = CourseHubMoodle(
    has = { key -> rememberMoodleCourseIds(graph, key).isNotEmpty() },
    tab = { key -> MoodleHubTab(graph, key) },
    grades = { key -> MoodleGradesBlock(graph, key) },
    syllabus = { key, name, applied, onApply ->
        val ids = rememberMoodleCourseIds(graph, key)
        val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
        if (ids.isNotEmpty() && MoodleFeature.Materials in snapshot?.features.orEmpty()) {
            MoodleSyllabusCard(graph, ids, name, applied, onApply)
        }
    },
)

/** MO_07: the course's deadlines, announcements and materials from Moodle. */
@Composable
internal fun MoodleHubTab(graph: AppGraph, courseKey: String) {
    val c = Vectra.colors
    val repo = graph.moodleRepository
    val snapshot by repo.snapshot.collectAsStateWithLifecycle()
    val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
    val ids = rememberMoodleCourseIds(graph, courseKey)
    val snap = snapshot ?: return
    val nowS = rememberMinuteClock() / 1000

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (MoodleFeature.Deadlines in snap.features) {
            val due = remember(snap, events, ids) {
                snap.deadlineViews(events).filter { it.deadline.courseId in ids && (it.deadline.open || it.deadline.dueAt > nowS - 14 * 86_400) }
                    .sortedWith(compareBy({ !it.deadline.open }, { it.deadline.dueAt }))
            }
            SectionTitle("Due")
            if (due.isEmpty()) {
                EmptyLine("Nothing due in this course.")
            } else {
                FlatGroup(rows = due.map { v -> @Composable { DueRow(v, nowS, flat = true) { repo.select(MoodleSelection.Deadline(v.deadline.id)) } } })
            }
        }

        if (MoodleFeature.Announcements in snap.features) {
            val news = remember(snap, ids) { snap.announcements.filter { it.courseId in ids }.sortedByDescending { it.postedAt } }
            var allNews by remember { mutableStateOf(false) }
            SectionTitle("Announcements", Modifier.padding(top = 8.dp))
            if (news.isEmpty()) {
                EmptyLine("No announcements yet.")
            } else {
                val shown = if (allNews || news.size <= 3) news else news.take(3)
                FlatGroup(
                    rows = shown.map { a ->
                        @Composable {
                            val unread = a.id !in snap.seenAnnouncements
                            val at = Instant.fromEpochSeconds(a.postedAt).toLocalDateTime(Budapest)
                            SettingsRow(
                                RemixIcons.MegaphoneLine,
                                a.subject,
                                listOf(a.author, dueLabel(at, nowS)).filter { it.isNotBlank() }.joinToString(", "),
                                titleStyle = vtext(TypeScale.Body, if (unread) Weight.Bold else Weight.Semibold),
                                onClick = { repo.select(MoodleSelection.Announcement(a.id)) },
                            ) {
                                if (unread) Box(Modifier.size(8.dp).background(c.accentPrimary, CircleShape))
                            }
                        }
                    } + if (shown.size < news.size) listOf { SettingsLink("Show all ${news.size}", { allNews = true }, Modifier.padding(horizontal = 12.dp)) } else emptyList(),
                )
            }
        }

        if (MoodleFeature.Materials in snap.features) {
            SectionTitle("Materials", Modifier.padding(top = 8.dp))
            ids.forEach { id ->
                var loading by remember(id) { mutableStateOf(snap.materials[id] == null) }
                LaunchedEffect(id) {
                    repo.materials(id)
                    loading = false
                }
                val sections = snap.materials[id]
                when {
                    sections == null && loading -> EmptyLine("Fetching the course's files…")
                    sections.isNullOrEmpty() || sections.all { it.items.isEmpty() } -> EmptyLine("This course has no files or links.")
                    else -> sections.filter { it.items.isNotEmpty() }.forEach { section ->
                        if (ids.size > 1 || section.name.isNotBlank()) {
                            VText(section.name.ifBlank { snap.course(id)?.fullName.orEmpty() }, Modifier.padding(start = 4.dp, top = 4.dp), vtext(TypeScale.Caption, Weight.Bold), c.textSecondary)
                        }
                        FlatGroup(
                            rows = section.items.map { m ->
                                @Composable { MoodleMaterialRow(graph.moodleFiles, m, materialIcon(m), materialDetail(m)) }
                            },
                        )
                    }
                }
            }
        }

        VText(
            "From ${snap.siteName.ifBlank { "Moodle" }}, ${ago(snap.fetchedAtMs, nowS * 1000).replaceFirstChar { it.lowercase() }}. " +
                if (graph.moodleFiles.available) "Files open in your phone's apps, links on Moodle." else "Files open in Moodle.",
            Modifier.padding(start = 4.dp, top = 8.dp),
            vtext(TypeScale.Caption),
            c.textMuted,
        )
    }
}

@Composable
private fun EmptyLine(text: String) {
    VText(text, Modifier.padding(start = 4.dp), vtext(TypeScale.Body), Vectra.colors.textSecondary)
}

private fun materialIcon(m: MoodleMaterial) = when {
    m.kind == "folder" -> RemixIcons.FolderLine
    m.kind == "url" -> RemixIcons.GlobalLine
    m.fileName.endsWith(".pdf", ignoreCase = true) -> RemixIcons.FilePdf2Line
    else -> RemixIcons.FileTextLine
}

private fun materialDetail(m: MoodleMaterial): String? {
    val ext = m.fileName.substringAfterLast('.', "").uppercase().takeIf { it.isNotEmpty() && it.length <= 5 }
    val size = m.fileSize.takeIf { it > 0 }?.let { bytes ->
        when {
            bytes >= 1_000_000 -> "${(bytes / 100_000) / 10.0} MB"
            bytes >= 1_000 -> "${bytes / 1_000} KB"
            else -> "$bytes B"
        }
    }
    return when (m.kind) {
        "url" -> "Link"
        "folder" -> "Folder"
        "page" -> "Page"
        else -> listOfNotNull(ext, size).joinToString(", ").ifEmpty { null }
    }
}

/**
 * MO_08: Moodle's course total under the points. Its graded items are in the points themselves
 * (see [MoodleGradeSync]); category totals and items it could not import are listed here too.
 */
@Composable
internal fun MoodleGradesBlock(graph: AppGraph, courseKey: String) {
    val c = Vectra.colors
    val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
    val ids = rememberMoodleCourseIds(graph, courseKey)
    val snap = snapshot ?: return
    if (MoodleFeature.Grades !in snap.features) return
    val grades = remember(snap, ids) {
        snap.grades.filter { it.courseId in ids && (it.isCourseTotal || it.category || it.raw == null || (it.max ?: 0.0) <= 0) }
    }
    if (grades.isEmpty()) return
    val (totals, items) = grades.partition { it.isCourseTotal }
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("From Moodle", icon = RemixIcons.GraduationCapLine)
        FlatGroup(
            rows = (items + totals).map { g ->
                @Composable {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            VText(
                                if (g.isCourseTotal) "Course total" else g.name,
                                style = vtext(TypeScale.Body, if (g.isCourseTotal) Weight.Bold else Weight.Semibold),
                                color = c.textPrimary,
                            )
                            if (g.feedback.isNotBlank()) VText(g.feedback, style = vtext(TypeScale.Caption), color = c.textSecondary)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            VText(g.grade, style = vtext(TypeScale.Body, Weight.Bold, mono = true).tnum(), color = c.textPrimary, maxLines = 1)
                            g.max?.takeIf { g.raw != null }?.let { max ->
                                VText("of ${formatPoints(max)}", style = vtext(TypeScale.Caption).tnum(), color = c.textMuted, maxLines = 1)
                            }
                        }
                    }
                }
            },
        )
        VText("Read-only, as Moodle shows it. Your own points above stay yours.", Modifier.padding(start = 4.dp), vtext(TypeScale.Caption), c.textMuted)
    }
}

private fun formatPoints(v: Double): String = if (v == kotlin.math.floor(v)) v.toLong().toString() else ((v * 10).toLong() / 10.0).toString()
