package dev.southstar21.vectra.features.coursetracker

import kotlin.time.Instant

/** When each part of a tracker last changed, for merging two devices' copies (TrackerMerge.kt). */

internal fun isoMs(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }

internal fun markedAtMs(session: AttendanceSession): Long = isoMs(session.markedAt) ?: 0L

internal fun updatedAtMs(tracker: CourseTracker): Long = isoMs(tracker.updatedAt) ?: 0L

internal fun isWork(session: AttendanceSession) = session.isCustom == true || session.status != AttendanceStatus.Unmarked

/**
 * The tracker with a time on every part that has none yet: its last edit so far. Called before
 * each edit bumps `updatedAt`, or untouched parts would look as new as the edit.
 */
internal fun CourseTracker.withClocks(): CourseTracker = copy(
    rulesUpdatedAt = rulesUpdatedAt ?: updatedAt,
    attendance = attendance.copy(
        slotChangedAt = attendance.removedSessionKeys.associateWith { updatedAt } + attendance.slotChangedAt,
    ),
    points = points.copy(assessments = points.assessments.map { if (it.updatedAt == null) it.copy(updatedAt = updatedAt) else it }),
)
