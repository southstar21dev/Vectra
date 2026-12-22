package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.platform.ReminderChannel
import dev.southstar21.vectra.core.platform.ScheduledNotification
import dev.southstar21.vectra.core.time.Budapest
import dev.southstar21.vectra.core.time.ymd
import dev.southstar21.vectra.features.schedule.ScheduleEvent
import dev.southstar21.vectra.features.widgets.WidgetKind
import dev.southstar21.vectra.features.widgets.WidgetSession
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * MO_10: a reminder a day and two hours before each open deadline in the next week, while
 * Moodle notifications are on. Nothing for one already past or handed in.
 */
internal fun planDeadlineReminders(snapshot: MoodleSnapshot?, events: List<ScheduleEvent>, nowMs: Long): List<ScheduledNotification> {
    val snap = snapshot ?: return emptyList()
    if (!snap.notify || MoodleFeature.Deadlines !in snap.features) return emptyList()
    val horizonMs = nowMs + HorizonMs
    return snap.deadlineViews(events)
        .filter { it.deadline.open && it.deadline.dueAt * 1000 > nowMs && it.deadline.dueAt * 1000 - DayMs <= horizonMs }
        .flatMap { v ->
            val dueMs = v.deadline.dueAt * 1000
            val local = Instant.fromEpochMilliseconds(dueMs).toLocalDateTime(Budapest)
            val time = "${local.hour.toString().padStart(2, '0')}:${local.minute.toString().padStart(2, '0')}"
            val body = listOf(v.courseName, "due $time").filter { it.isNotBlank() }.joinToString(", ")
            listOf(
                Triple("1d", dueMs - DayMs, "Due tomorrow: ${v.deadline.name}"),
                Triple("2h", dueMs - TwoHoursMs, "Due in 2 hours: ${v.deadline.name}"),
            ).filter { it.second > nowMs }.map { (tag, at, title) ->
                ScheduledNotification(
                    id = "moodle:${v.deadline.id}:$tag",
                    atMs = at,
                    title = title,
                    body = body,
                    url = "/schedule",
                    channel = ReminderChannel.Deadlines,
                    expiresAtMs = dueMs,
                )
            }
        }
        .sortedBy { it.atMs }
}

/** Whether any open deadline is still to come, however far off, while Moodle notifications are on. */
internal fun hasDeadlinesAhead(snapshot: MoodleSnapshot?, nowMs: Long): Boolean =
    snapshot != null && snapshot.notify && MoodleFeature.Deadlines in snapshot.features &&
        snapshot.deadlines.any { it.open && it.dueAt * 1000 > nowMs }

private const val DayMs = 24 * 60 * 60 * 1000L
private const val TwoHoursMs = 2 * 60 * 60 * 1000L
private const val HorizonMs = 7 * DayMs

/** MO_11: open deadlines between [fromMs] and [untilMs] as the widgets' task rows, in the course's colour. */
internal fun deadlineWidgetSessions(snapshot: MoodleSnapshot?, events: List<ScheduleEvent>, fromMs: Long, untilMs: Long): List<WidgetSession> {
    val snap = snapshot ?: return emptyList()
    if (MoodleFeature.Deadlines !in snap.features) return emptyList()
    return snap.deadlineViews(events)
        .filter { it.deadline.open && it.deadline.dueAt * 1000 in fromMs until untilMs }
        .map { v ->
            val dueMs = v.deadline.dueAt * 1000
            WidgetSession(
                title = v.deadline.name,
                location = v.courseName,
                kind = WidgetKind.Task,
                startMs = dueMs,
                endMs = dueMs,
                day = v.due.date.ymd(),
                color = v.colorHex,
            )
        }
}
