package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.features.schedule.ScheduleEvent
import dev.southstar21.vectra.features.schedule.isExam
import dev.southstar21.vectra.features.schedule.isExamSummary

/**
 * The pure core of schedule reconciliation: populate every course found in a
 * synced schedule with its generated sessions, keeping marked attendance,
 * custom sessions and assessments. [CourseTrackerRepository.syncFromScheduleEvents]
 * wraps it with the cache/cloud I/O.
 */

/**
 * True once the student has put real work into a tracker. Exam trackers an old
 * sync seeded have none; a tracker for "Exam Skills" the student worked on
 * does, so the exam cleanup must never delete it.
 */
internal fun trackerHasUserWork(tracker: CourseTracker?): Boolean {
    if (tracker == null) return false
    if (tracker.settingsConfirmed) return true
    if (tracker.attendance.removedSessionKeys.isNotEmpty()) return true
    if (tracker.attendance.sessions.any { it.isCustom == true || it.status != AttendanceStatus.Unmarked }) return true
    if (tracker.points.assessments.isNotEmpty()) return true
    if (tracker.points.useWeightedCategories) return true
    return false
}

internal data class ReconcileResult(
    val data: CourseTrackerData,
    /** Trackers deliberately removed (stale exam trackers, rekeyed legacy keys); the upload must not resurrect them. */
    val dropKeys: List<String>,
    /** Whether anything changed (a sync that changed nothing does not write). */
    val changed: Boolean,
)

internal fun reconcileTrackersWithSchedule(existing: CourseTrackerData, events: List<ScheduleEvent>, now: String = nowIso()): ReconcileResult {
    // Exams are not attendance-tracked (including exams imported as 'class').
    val classEvents = events.filter { !it.isExam() }

    // Trackers an earlier sync created for exams are stale data, not user work. A class still on the
    // schedule keeps its tracker even when its name reads like an exam ("Exam prep seminar"), or every
    // sync would drop and recreate it.
    val classKeys = classEvents.filter { it.courseName.isNotEmpty() }.map { resolveCourseKey(it) }.toSet()
    var next: Map<String, CourseTracker> = existing.trackers.filterNot { (key, t) ->
        key !in classKeys && isExamSummary(t.courseName) && !trackerHasUserWork(t)
    }
    val pruned = next.size != existing.trackers.size
    if (classEvents.isEmpty() && !pruned) return ReconcileResult(existing, emptyList(), false)

    data class Info(val name: String, val code: String, val semester: String, val instructor: String, val location: String, val color: String)
    val courses = LinkedHashMap<String, Info>()
    for (evt in classEvents) {
        if (evt.courseName.isEmpty()) continue
        val key = resolveCourseKey(evt)
        if (key !in courses) courses[key] = Info(evt.courseName, evt.courseCode, evt.semester, evt.instructor, evt.location, evt.color)
    }

    for ((key, info) in courses) {
        val identity = CourseIdentity(courseCode = info.code, courseName = info.name, semester = info.semester)
        val found = findTrackerInStore(next, key, identity).let { f ->
            val strays = if (f.tracker != null && f.legacyKeys.isEmpty()) findStrayTrackers(next, key, identity, courses.keys) else emptyList()
            if (strays.isEmpty()) f else TrackerLookup(key, combineTrackers(listOf(f.tracker!!) + strays.map { it.second }), strays.map { it.first })
        }
        val tracker = found.tracker
        val existingSessions = tracker?.attendance?.sessions.orEmpty()
        val generated = generateSessionsFromScheduleEvents(
            courseName = info.name,
            courseCode = info.code,
            semester = info.semester,
            scheduleEvents = classEvents,
            existingSessions = existingSessions,
            removedSessionKeys = tracker?.attendance?.removedSessionKeys.orEmpty(),
        )
        if (tracker != null) {
            val merged = tracker.copy(
                courseKey = key,
                instructor = tracker.instructor.nonEmpty() ?: info.instructor.nonEmpty(),
                location = tracker.location.nonEmpty() ?: info.location.nonEmpty(),
                color = tracker.color.nonEmpty() ?: info.color.nonEmpty(),
                attendance = tracker.attendance.copy(sessions = generated),
            )
            // Only a tracker whose content changed gets a fresh updatedAt: bumping
            // every tracker would make this device win merges it should lose.
            val changed = found.legacyKeys.isNotEmpty() ||
                tracker.courseKey != key ||
                merged.instructor != tracker.instructor ||
                merged.location != tracker.location ||
                merged.color != tracker.color ||
                generated != existingSessions
            if (changed) next = commitTracker(next, key, merged.withClocks().copy(updatedAt = now), found.legacyKeys)
        } else {
            val created = createDefaultTracker(info.name, info.code, info.semester, info.instructor.nonEmpty(), info.location.nonEmpty(), info.color.nonEmpty())
            next = LinkedHashMap(next).apply { put(key, created.copy(courseKey = key, attendance = created.attendance.copy(sessions = generated))) }
        }
    }

    val dropKeys = existing.trackers.keys.filter { it !in next }
    val changedAny = dropKeys.isNotEmpty() || next.any { (k, t) -> existing.trackers[k] !== t }
    return ReconcileResult(CourseTrackerData(1, next), dropKeys, changedAny)
}
