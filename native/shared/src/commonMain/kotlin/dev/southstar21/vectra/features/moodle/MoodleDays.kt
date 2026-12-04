package dev.southstar21.vectra.features.moodle

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.Banner
import dev.southstar21.vectra.core.designsystem.components.BannerChevron
import dev.southstar21.vectra.core.designsystem.components.BannerTone
import dev.southstar21.vectra.core.designsystem.components.SettingsLink
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.navigation.LocalNavigator
import dev.southstar21.vectra.navigation.LinkSheet
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.theme.Palette
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.boxShadow
import dev.southstar21.vectra.core.designsystem.theme.parseHexColor
import dev.southstar21.vectra.core.designsystem.theme.specularBorder
import dev.southstar21.vectra.core.designsystem.theme.tappable
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.time.Budapest
import dev.southstar21.vectra.core.time.formatTime
import dev.southstar21.vectra.core.time.ymd
import dev.southstar21.vectra.features.coursetracker.LocalCourseHubMoodle
import dev.southstar21.vectra.features.coursetracker.resolveCourseKey
import dev.southstar21.vectra.features.schedule.DayDeadline
import dev.southstar21.vectra.features.schedule.DayDeadlineSource
import dev.southstar21.vectra.features.schedule.DayListHeader
import dev.southstar21.vectra.features.schedule.LocalDayDeadlines
import dev.southstar21.vectra.features.schedule.ScheduleEvent
import dev.southstar21.vectra.features.schedule.SmallShape
import dev.southstar21.vectra.features.schedule.rememberDayColors
import dev.southstar21.vectra.features.schedule.rememberMinuteClock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** A deadline with what the lists show next to it. */
internal data class DeadlineView(
    val deadline: MoodleDeadline,
    val courseName: String,
    val color: Color?,
    val due: LocalDateTime,
    /** The timetable course's colour as stored ("#rrggbb"), empty when unmatched. */
    val colorHex: String = "",
)

/** "ASSIGNMENT", "QUIZ"; the word a deadline card leads with. */
internal fun MoodleDeadline.typeWord(): String = when (module) {
    "assign" -> "ASSIGNMENT"
    "quiz" -> "QUIZ"
    "forum" -> "FORUM"
    "workshop" -> "WORKSHOP"
    "lesson" -> "LESSON"
    else -> "DUE"
}

private fun MoodleDeadline.kindWord(): String = typeWord().lowercase().takeIf { it != "due" } ?: "deadline"

/** Deadlines with their course (the timetable's name and colour when it is matched), hidden courses left out. */
internal fun MoodleSnapshot.deadlineViews(events: List<ScheduleEvent>): List<DeadlineView> {
    val byKey = events.groupBy { resolveCourseKey(it) }
    return deadlines.mapNotNull { d ->
        val course = course(d.courseId)
        if (course != null && overrides[course.id] == "") return@mapNotNull null
        val key = course?.let { matchCourse(it, events, overrides) }
        val match = key?.let { byKey[it]?.firstOrNull() }
        DeadlineView(
            deadline = d,
            courseName = match?.courseName ?: course?.fullName.orEmpty(),
            color = match?.color?.let { parseHexColor(it, opaque = true) },
            due = Instant.fromEpochSeconds(d.dueAt).toLocalDateTime(Budapest),
            colorHex = match?.color?.trim().orEmpty(),
        )
    }
}

/** Provides each day list with that day's deadlines, and the detail sheet on a tap. */
@Composable
internal fun MoodleDeadlinesProvider(graph: AppGraph, content: @Composable () -> Unit) {
    val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
    val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
    val source = remember(snapshot, events) {
        val views = snapshot?.deadlineViews(events).orEmpty()
        val byDate = views.groupBy { it.due.date.ymd() }
        DayDeadlineSource(
            on = { date ->
                byDate[date].orEmpty().map { v ->
                    DayDeadline(
                        id = v.deadline.id.toString(),
                        title = v.deadline.name,
                        subtitle = listOf(v.courseName, v.deadline.kindWord()).filter { it.isNotBlank() }.joinToString(", "),
                        typeWord = v.deadline.typeWord(),
                        dueTime = "${v.due.hour.toString().padStart(2, '0')}:${v.due.minute.toString().padStart(2, '0')}",
                        open = v.deadline.open,
                    )
                }
            },
            onClick = { dl -> dl.id.toLongOrNull()?.let { graph.moodleRepository.select(MoodleSelection.Deadline(it)) } },
        )
    }
    val hub = remember(graph) { courseHubMoodle(graph) }
    CompositionLocalProvider(LocalDayDeadlines provides source, LocalCourseHubMoodle provides hub, content = content)
}

/** MO_E01: Moodle stopped accepting the key; tapping signs in again. */
@Composable
internal fun MoodleKeyBanner(graph: AppGraph, modifier: Modifier = Modifier) {
    val status by graph.moodleRepository.status.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.current
    if (status != MoodleStatus.KeyExpired) return
    Banner(
        BannerTone.Amber,
        RemixIcons.ErrorWarningLine,
        "Moodle needs you to sign in again",
        modifier.padding(bottom = 16.dp),
        body = "Deadlines and grades are from the last sync until you do.",
        trailing = { BannerChevron(BannerTone.Amber) },
        onClick = { navigator.linkSheet = LinkSheet.Moodle() },
    )
}

/** MO_05: the dashboard's "Due" section, open deadlines soonest first, late ones on top. */
@Composable
internal fun DueSection(graph: AppGraph, modifier: Modifier = Modifier) {
    val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
    val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
    val nowMs = rememberMinuteClock()
    var all by remember { mutableStateOf(false) }
    val snap = snapshot ?: return
    if (MoodleFeature.Deadlines !in snap.features) return
    val nowS = nowMs / 1000
    val open = remember(snap, events, nowS / 60) {
        snap.deadlineViews(events).filter { it.deadline.open && it.deadline.dueAt > nowS - LateWindowS }.sortedBy { it.deadline.dueAt }
    }
    if (open.isEmpty()) return
    val shown = if (all || open.size <= FoldAfter) open else open.take(FoldAfter)
    Column(modifier.fillMaxWidth().padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DayListHeader("Due", if (open.size == 1) "1 open" else "${open.size} open")
        shown.forEach { v -> DueRow(v, nowS) { graph.moodleRepository.select(MoodleSelection.Deadline(v.deadline.id)) } }
        if (shown.size < open.size) {
            SettingsLink("Show all ${open.size}", { all = true }, Modifier.padding(start = 4.dp))
        }
    }
}

/** One compact deadline: the course's dot, title and course, then the due time and how far off it is. */
@Composable
internal fun DueRow(v: DeadlineView, nowS: Long, flat: Boolean = false, onClick: () -> Unit) {
    val d = rememberDayColors()
    val c = Vectra.colors
    val left = v.deadline.dueAt - nowS
    val (rel, relColor) = relativeDue(left, c.tints.red.text, c.tints.amber.text, d.muted)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            // On a page it is a small card; inside the Course Hub sheet it is a plain row ([flat]).
            .then(if (flat) Modifier else Modifier.boxShadow(SmallShape, d.smallShadow).background(d.card, SmallShape).specularBorder(SmallShape, d.border, d.smallBorderTop))
            .tappable(SmallShape, role = Role.Button, onClickLabel = "Open ${v.deadline.name}", onClick = onClick)
            .padding(start = 13.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(8.dp).background(v.color ?: Palette.Purple500, CircleShape))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            // Long titles wrap; never an ellipsis.
            VText(v.deadline.name, style = vtext(14.sp to 17.sp, Weight.Bold), color = d.room, maxLines = 3, overflow = TextOverflow.Clip)
            VText(
                listOf(v.courseName, v.deadline.kindWord()).filter { it.isNotBlank() }.joinToString(", "),
                style = vtext(11.sp to 13.sp, Weight.Semibold),
                color = d.muted,
                maxLines = 2,
                overflow = TextOverflow.Clip,
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
            VText(dueLabel(v.due, nowS), style = vtext(12.sp to 16.sp, Weight.Bold, mono = true).tnum(), color = d.text, maxLines = 1)
            VText(rel, style = vtext(11.sp to 13.sp, Weight.Semibold), color = relColor, maxLines = 1)
        }
    }
}

/** "18:00" today, "Fri 23:59" this week, "12 Dec 23:59" further off. */
@Composable
internal fun dueLabel(due: LocalDateTime, nowS: Long): String {
    val today = Instant.fromEpochSeconds(nowS).toLocalDateTime(Budapest).date
    val time = formatTime("${due.hour.toString().padStart(2, '0')}:${due.minute.toString().padStart(2, '0')}", Vectra.appearance.timeFormat)
    val days = due.date.toEpochDays() - today.toEpochDays()
    return when {
        days == 0L -> time
        days in -6L..6L -> "${due.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} $time"
        else -> "${due.day} ${due.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} $time"
    }
}

/** "in 4 h" (amber within a day), "2 days late" (red), "in 3 days". */
internal fun relativeDue(leftS: Long, late: Color, soon: Color, calm: Color): Pair<String, Color> {
    val h = leftS / 3600
    return when {
        leftS < 0 -> {
            val lateH = -leftS / 3600
            (if (lateH < 24) "${maxOf(1, lateH)} h late" else plural((lateH / 24).toInt(), "day") + " late") to late
        }
        leftS < 3600 -> "in ${maxOf(1, leftS / 60)} min" to soon
        h < 24 -> "in $h h" to soon
        else -> "in " + plural((h / 24).toInt(), "day") to calm
    }
}

/** Late deadlines stay on the dashboard for a week. */
private const val LateWindowS = 7 * 24 * 3600L

/** More than this many fold behind "Show all" (MO_E05). */
private const val FoldAfter = 5
