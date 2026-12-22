package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.time.parseIsoDate
import dev.southstar21.vectra.features.schedule.getSemesterFromYearMonth
import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
/**
 * The sessions that count now. A course without a semester (a manual class kept for all of them)
 * starts afresh each semester, or last autumn's absences would use up this spring's.
 */
internal fun sessionsThisSemester(tracker: CourseTracker, today: String): List<AttendanceSession> {
    val sessions = tracker.attendance.sessions
    val current = parseIsoDate(today)?.let(::semesterOf) ?: return sessions
    if (tracker.semester.isNotBlank()) return sessions
    return sessions.filter { s -> parseIsoDate(s.date)?.let(::semesterOf).let { it == null || it == current } }
}

private fun semesterOf(date: LocalDate) = getSemesterFromYearMonth(date.year, date.month.number)
