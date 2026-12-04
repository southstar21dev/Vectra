package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.time.nowInBudapest
import dev.southstar21.vectra.features.schedule.TrackerCourses
import dev.southstar21.vectra.features.schedule.getBaseCourseCode
import dev.southstar21.vectra.features.schedule.isGroupOnlyCode
import dev.southstar21.vectra.features.schedule.normalizeTime
import kotlin.time.Instant

/**
 * The pure tracker-store layer plus the mutations the repository applies
 * through `write`. The map is keyed by
 * [resolveCourseKey]; trackers left under older mangled keys are adopted and
 * rekeyed on their next write.
 */

private fun markedAtMs(session: AttendanceSession): Long =
    session.markedAt?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() } ?: 0L

private fun updatedAtMs(tracker: CourseTracker): Long =
    runCatching { Instant.parse(tracker.updatedAt).toEpochMilliseconds() }.getOrDefault(0L)

/**
 * Local vs cloud: the newest version of each tracker wins its fields (local on a tie), but the
 * attendance marks of both sides are combined (see [mergeAttendanceMarks]), so two devices that
 * each marked something in the same course before syncing keep both. Trackers on one side only
 * are kept. A stale cloud snapshot must never revert a just-applied local update whose upload
 * is still in flight.
 */
internal fun mergeTrackerData(local: CourseTrackerData, cloud: CourseTrackerData): CourseTrackerData {
    val trackers = LinkedHashMap(cloud.trackers)
    for ((key, localTracker) in local.trackers) {
        val cloudTracker = trackers[key]
        trackers[key] = when {
            cloudTracker == null -> localTracker
            updatedAtMs(localTracker) >= updatedAtMs(cloudTracker) -> mergeAttendanceMarks(localTracker, cloudTracker)
            else -> mergeAttendanceMarks(cloudTracker, localTracker)
        }
    }
    return CourseTrackerData(1, trackers)
}

/**
 * [newer] with the student's own work from [older] added back: a session both copies have takes
 * the status changed last (by [AttendanceSession.markedAt]; the newer copy on a tie or without
 * clocks), and a marked or custom session only [older] has is kept unless the newer copy deleted
 * that slot. Unmarked generated sessions are not carried over; the reconciler regenerates them.
 */
private fun mergeAttendanceMarks(newer: CourseTracker, older: CourseTracker): CourseTracker {
    val removed = newer.attendance.removedSessionKeys.toSet()
    val olderWork = older.attendance.sessions.filter { (it.isCustom == true || it.status != AttendanceStatus.Unmarked) && sessionSlotKey(it) !in removed }
    val olderById = older.attendance.sessions.associateBy { it.id }
    val olderBySlot = older.attendance.sessions.associateBy { sessionSlotKey(it) }
    val merged = newer.attendance.sessions.map { s ->
        val counterpart = olderById[s.id] ?: olderBySlot[sessionSlotKey(s)]
        if (counterpart != null && markedAtMs(counterpart) > markedAtMs(s)) counterpart.copy(id = s.id) else s
    }
    val have = merged.map { it.id }.toSet() + merged.map { sessionSlotKey(it) }.toSet()
    val extra = olderWork.filter { it.id !in have && sessionSlotKey(it) !in have }
    val unchanged = merged == newer.attendance.sessions && extra.isEmpty()
    return if (unchanged) newer else newer.copy(attendance = newer.attendance.copy(sessions = deduplicateSessions(merged + extra)))
}

private fun splitCourseKey(key: String): Pair<String, String> {
    val idx = key.lastIndexOf('_')
    return if (idx > 0 && idx < key.length - 1) key.substring(0, idx) to key.substring(idx + 1) else key to ""
}

private val DateLike = Regex("^\\d{4}-\\d{2}-\\d{2}$")

private fun isDateLike(value: String) = DateLike.matches(value)

/**
 * Trackers under other keys for the same course and semester (never another semester), by code or
 * title. When several fit, only those matching by code or whose code can't tell a course apart
 * either (a lecture and a seminar that once had a tracker each) are combined, so two real courses
 * that share a title never are; with none of those, the first fit is adopted alone, as before.
 */
private fun findLegacyTrackers(trackers: Map<String, CourseTracker>, canonicalKey: String, identity: CourseIdentity): List<Pair<String, CourseTracker>> {
    val semester = splitCourseKey(canonicalKey).second
    val like = SameCourse(identity)
    if (like.baseCode.isEmpty() && like.baseTitle.isEmpty()) return emptyList()
    val fits = trackers.entries.filter { (key, t) ->
        val storedSem = splitCourseKey(key).second
        key != canonicalKey && (storedSem.isEmpty() || storedSem == semester) && (like.byCode(t) || like.byTitle(t))
    }.map { it.key to it.value }
    if (fits.size <= 1) return fits
    return fits.filter { (_, t) -> like.byCode(t) || isGroupOnlyCode(t.courseCode) }.ifEmpty { fits.take(1) }
}

/**
 * For a course keyed by its title (its code names only a group): trackers of it left under old
 * group-code keys that no current course uses, such as one an older build uploaded again after
 * they were combined. Only trackers whose own code names a group, in the same semester.
 */
internal fun findStrayTrackers(
    trackers: Map<String, CourseTracker>,
    canonicalKey: String,
    identity: CourseIdentity,
    liveKeys: Set<String>,
): List<Pair<String, CourseTracker>> {
    if (!isGroupOnlyCode(identity.courseCode)) return emptyList()
    val semester = splitCourseKey(canonicalKey).second
    val like = SameCourse(identity)
    return trackers.entries.filter { (key, t) ->
        key != canonicalKey && key !in liveKeys && splitCourseKey(key).second == semester &&
            t.courseCode.isNotEmpty() && isGroupOnlyCode(t.courseCode) && like.byTitle(t)
    }.map { it.key to it.value }
}

/** Whether a stored tracker is [identity]'s course, by base code or by base title. */
private class SameCourse(identity: CourseIdentity) {
    val baseCode = getBaseCourseCode(identity.courseCode)
    val baseTitle = TrackerCourses.baseTitle(identity.courseName)
    fun byCode(t: CourseTracker) = baseCode.length >= 4 && t.courseCode.isNotEmpty() && getBaseCourseCode(t.courseCode) == baseCode
    fun byTitle(t: CourseTracker) = baseTitle.length >= 3 && t.courseName.isNotEmpty() && TrackerCourses.baseTitle(t.courseName) == baseTitle
}

/**
 * One course's trackers combined into one, losing nothing the student entered: every attendance
 * mark (the one changed last where both have the slot), every points item, deleted slots that
 * nobody marked, and the limits and scale of the copy the student confirmed (else the newest).
 */
internal fun combineTrackers(trackers: List<CourseTracker>): CourseTracker {
    val sorted = trackers.sortedByDescending(::updatedAtMs)
    return sorted.drop(1).fold(sorted.first()) { acc, older -> absorb(acc, older) }
}

private fun absorb(newer: CourseTracker, older: CourseTracker): CourseTracker {
    // A mark in one copy beats a deletion of that slot in the other: merge marks first, then apply
    // the deletions nobody marked.
    val marks = mergeAttendanceMarks(newer.copy(attendance = newer.attendance.copy(removedSessionKeys = emptyList())), older)
    fun isWork(it: AttendanceSession) = it.isCustom == true || it.status != AttendanceStatus.Unmarked
    val keptSlots = marks.attendance.sessions.filter(::isWork).map { sessionSlotKey(it) }.toSet()
    val removed = (newer.attendance.removedSessionKeys + older.attendance.removedSessionKeys).distinct().filter { it !in keptSlots }.toSet()
    val sessions = marks.attendance.sessions.filter { isWork(it) || sessionSlotKey(it) !in removed }
    val rules = if (!newer.settingsConfirmed && older.settingsConfirmed) older else newer
    val assessmentIds = newer.points.assessments.map { it.id }.toSet()
    return marks.copy(
        instructor = newer.instructor.nonEmpty() ?: older.instructor.nonEmpty(),
        location = newer.location.nonEmpty() ?: older.location.nonEmpty(),
        color = newer.color.nonEmpty() ?: older.color.nonEmpty(),
        settingsConfirmed = newer.settingsConfirmed || older.settingsConfirmed,
        attendance = marks.attendance.copy(
            maxAbsencesAllowed = rules.attendance.maxAbsencesAllowed,
            minAttendancePercent = rules.attendance.minAttendancePercent,
            sessions = sessions,
            removedSessionKeys = removed.toList(),
        ),
        points = rules.points.copy(
            assessments = newer.points.assessments + older.points.assessments.filter { it.id !in assessmentIds },
            dismissedMoodleItems = (newer.points.dismissedMoodleItems + older.points.dismissedMoodleItems).distinct(),
        ),
    )
}

/** [tracker] at [key]; [legacyKeys] are the keys it was combined from, removed when it is stored. */
internal data class TrackerLookup(val key: String, val tracker: CourseTracker?, val legacyKeys: List<String> = emptyList())

private fun adoptLegacy(trackers: Map<String, CourseTracker>, canonicalKey: String, identity: CourseIdentity): TrackerLookup? {
    val legacy = findLegacyTrackers(trackers, canonicalKey, identity)
    if (legacy.isEmpty()) return null
    return TrackerLookup(canonicalKey, combineTrackers(legacy.map { it.second }), legacy.map { it.first })
}

/** Canonical key, else adopt (and combine) legacy trackers, else a fresh one under the canonical key. */
internal fun getOrCreateTrackerFromStore(trackers: Map<String, CourseTracker>, canonicalKey: String, identity: CourseIdentity): TrackerLookup {
    trackers[canonicalKey]?.let { return TrackerLookup(canonicalKey, it) }
    adoptLegacy(trackers, canonicalKey, identity)?.let { return it }
    val created = createDefaultTracker(
        courseName = identity.courseName.nonEmpty() ?: canonicalKey,
        courseCode = identity.courseCode,
        semester = identity.semester,
        instructor = identity.instructor,
        location = identity.location,
        color = identity.color,
    ).copy(courseKey = canonicalKey)
    return TrackerLookup(canonicalKey, created)
}

/** Read-only lookup: exact canonical key first, then legacy adoption. */
internal fun findTrackerInStore(trackers: Map<String, CourseTracker>, canonicalKey: String, identity: CourseIdentity? = null): TrackerLookup {
    if (canonicalKey.isEmpty()) return TrackerLookup(canonicalKey, null)
    trackers[canonicalKey]?.let { return TrackerLookup(canonicalKey, it) }
    if (identity != null) adoptLegacy(trackers, canonicalKey, identity)?.let { return it }
    return TrackerLookup(canonicalKey, null)
}

/** Places a tracker at its canonical key, dropping the legacy keys it replaced. */
internal fun commitTracker(trackers: Map<String, CourseTracker>, key: String, tracker: CourseTracker, legacyKeys: List<String> = emptyList()): Map<String, CourseTracker> {
    val next = LinkedHashMap(trackers)
    for (legacy in legacyKeys) if (legacy != key) next.remove(legacy)
    next[key] = tracker
    return next
}

/**
 * [base] plus every tracker that [live] changed after [before] was read: an edit made while
 * a sync was busy with the network. The newest `updatedAt` wins, as in [mergeTrackerData].
 */
internal fun withEditsSince(before: CourseTrackerData, live: CourseTrackerData, base: CourseTrackerData): CourseTrackerData {
    val edited = live.trackers.filter { (key, tracker) -> before.trackers[key] !== tracker }
    return if (edited.isEmpty()) base else mergeTrackerData(CourseTrackerData(1, edited), base)
}

/** Mark the session identified by [identifier] (a session id or a date). */
internal fun applySetAttendanceStatus(
    data: CourseTrackerData,
    identity: CourseIdentity,
    identifier: String,
    status: AttendanceStatus,
    startTime: String? = null,
    endTime: String? = null,
    title: String? = null,
    sessionType: SessionType? = null,
    now: String = nowIso(),
): CourseTrackerData {
    val canonicalKey = resolveCourseKey(identity)
    val found = getOrCreateTrackerFromStore(data.trackers, canonicalKey, identity)
    val tracker = found.tracker!!
    val sessions = deduplicateSessions(tracker.attendance.sessions)
    // Zero-padded HH:mm so `8:00` and `08:00` never diverge.
    val normStart = normalizeTime(startTime)
    val normEnd = normalizeTime(endTime)
    val isDate = isDateLike(identifier)

    var target = sessions.firstOrNull { it.id == identifier }
    if (target == null && isDate && normStart != null) {
        target = sessions.firstOrNull { it.date == identifier && it.startTime.nonEmpty() != null && normalizeTime(it.startTime) == normStart }
    }
    if (target == null && isDate && normStart == null) {
        target = sessions.filter { it.date == identifier }.singleOrNull()
    }

    val nextSessions: List<AttendanceSession>
    val changedSlot: String
    if (target != null) {
        val updated = target.copy(startTime = target.startTime.nonEmpty() ?: normStart, endTime = target.endTime.nonEmpty() ?: normEnd, status = status, markedAt = now)
        changedSlot = sessionSlotKey(updated)
        nextSessions = sessions.map { if (it.id == target.id) updated else it }
    } else {
        val date = if (isDate) identifier else nowInBudapest().ymd
        val created = AttendanceSession(
            id = if (isDate) "${date}_${normStart ?: "00-00"}_${genId()}" else identifier,
            date = date,
            startTime = normStart,
            endTime = normEnd,
            title = title.nonEmpty() ?: tracker.courseName.nonEmpty() ?: "Class Session",
            sessionType = sessionType ?: SessionType.Lecture,
            status = status,
            markedAt = now,
        )
        changedSlot = sessionSlotKey(created)
        nextSessions = deduplicateSessions(sessions + created)
    }
    // Marking a slot again is an explicit "I want this session": drop its tombstone.
    val removed = if (status == AttendanceStatus.Unmarked) tracker.attendance.removedSessionKeys
    else tracker.attendance.removedSessionKeys.filter { it != changedSlot }
    return data.copy(
        trackers = commitTracker(
            data.trackers,
            canonicalKey,
            tracker.copy(attendance = tracker.attendance.copy(sessions = nextSessions, removedSessionKeys = removed), updatedAt = now),
            found.legacyKeys,
        ),
    )
}

/**
 * Writes to the tracker the Course Hub shows: the canonical key, else a legacy-keyed tracker
 * (moved to the canonical key), else a new one when [create]. Without [create] a course with
 * no tracker is left alone. Machine-made changes pass `bumpUpdatedAt = false` so they never beat
 * another device's real edits.
 */
internal fun CourseTrackerData.withTracker(
    identity: CourseIdentity,
    now: String,
    create: Boolean = true,
    bumpUpdatedAt: Boolean = true,
    change: (CourseTracker) -> CourseTracker,
): CourseTrackerData {
    val canonicalKey = resolveCourseKey(identity)
    val found = if (create) getOrCreateTrackerFromStore(trackers, canonicalKey, identity) else findTrackerInStore(trackers, canonicalKey, identity)
    val tracker = found.tracker ?: return this
    val next = change(tracker).copy(courseKey = found.key, updatedAt = if (bumpUpdatedAt) now else tracker.updatedAt)
    return copy(trackers = commitTracker(trackers, found.key, next, found.legacyKeys))
}

/**
 * addAttendanceSession. Adding a session at a slot removed earlier is an explicit "I want this
 * session": its tombstone goes, or the next reconcile would delete it again (audit 04 #19).
 */
internal fun applyAddSession(data: CourseTrackerData, identity: CourseIdentity, session: AttendanceSession, now: String = nowIso()): CourseTrackerData {
    val slot = sessionSlotKey(session)
    return data.withTracker(identity, now) {
        it.copy(
            attendance = it.attendance.copy(
                sessions = deduplicateSessions(it.attendance.sessions + session),
                removedSessionKeys = it.attendance.removedSessionKeys.filter { k -> k != slot },
            ),
        )
    }
}

/** removeAttendanceSession: also tombstones the slot so the reconciler never regenerates it. */
internal fun applyRemoveSession(data: CourseTrackerData, identity: CourseIdentity, session: AttendanceSession, now: String = nowIso()) =
    data.withTracker(identity, now, create = false) {
        it.copy(
            attendance = it.attendance.copy(
                sessions = it.attendance.sessions.filter { s -> s.id != session.id },
                removedSessionKeys = (it.attendance.removedSessionKeys + sessionSlotKey(session)).distinct(),
            ),
        )
    }

/** restoreAttendanceSession (undo). */
internal fun applyRestoreSession(data: CourseTrackerData, identity: CourseIdentity, session: AttendanceSession, now: String = nowIso()): CourseTrackerData {
    val slot = sessionSlotKey(session)
    return data.withTracker(identity, now, create = false) {
        it.copy(
            attendance = it.attendance.copy(
                sessions = deduplicateSessions(it.attendance.sessions + session),
                removedSessionKeys = it.attendance.removedSessionKeys.filter { k -> k != slot },
            ),
        )
    }
}

/** The Course Hub's regenerated sessions for the course. */
internal fun applySessions(data: CourseTrackerData, identity: CourseIdentity, sessions: List<AttendanceSession>, now: String = nowIso()) =
    data.withTracker(identity, now, bumpUpdatedAt = false) { it.copy(attendance = it.attendance.copy(sessions = deduplicateSessions(sessions))) }

/** Assessment writes resolve the tracker the way the sheet reads it (canonical, then legacy). */
internal fun applyAssessments(
    data: CourseTrackerData,
    identity: CourseIdentity,
    now: String = nowIso(),
    mutate: (List<AssessmentItem>) -> List<AssessmentItem>,
): CourseTrackerData = data.withTracker(identity, now) { it.copy(points = it.points.copy(assessments = mutate(it.points.assessments)).withSplitParts()) }

/** Deletes an assessment; a Moodle one is remembered, so the Moodle sync doesn't add it back. */
internal fun applyRemoveAssessment(data: CourseTrackerData, identity: CourseIdentity, itemId: String, now: String = nowIso()) =
    data.withTracker(identity, now, create = false) { t ->
        val removed = t.points.assessments.firstOrNull { it.id == itemId }
        val dismissed = removed?.moodleItemId?.let { (t.points.dismissedMoodleItems + it).distinct() } ?: t.points.dismissedMoodleItems
        t.copy(points = t.points.copy(assessments = t.points.assessments.filter { it.id != itemId }, dismissedMoodleItems = dismissed).withSplitParts())
    }

/** Adds an assessment; adding a Moodle one back (undo) lets the Moodle sync keep it again. */
internal fun applyAddAssessment(data: CourseTrackerData, identity: CourseIdentity, item: AssessmentItem, now: String = nowIso()) =
    data.withTracker(identity, now) { t ->
        t.copy(points = t.points.copy(assessments = t.points.assessments + item, dismissedMoodleItems = t.points.dismissedMoodleItems - setOfNotNull(item.moodleItemId)).withSplitParts())
    }

internal fun applyGradingScale(data: CourseTrackerData, identity: CourseIdentity, scale: List<GradingScaleTier>, now: String = nowIso()) =
    data.withTracker(identity, now) { it.copy(settingsConfirmed = true, points = it.points.copy(gradingScale = scale)) }

/** Marks the attendance limits + grading scale as checked against the syllabus. */
internal fun applyConfirmSettings(data: CourseTrackerData, identity: CourseIdentity, now: String = nowIso()) =
    data.withTracker(identity, now) { it.copy(settingsConfirmed = true) }

internal data class TrackerLimits(
    val maxAbsencesAllowed: Int?,
    val minAttendancePercent: Double?,
    val useWeightedCategories: Boolean? = null,
    val totalPoints: Double? = null,
)

internal fun applyLimits(data: CourseTrackerData, identity: CourseIdentity, limits: TrackerLimits, now: String = nowIso()) =
    data.withTracker(identity, now) {
        it.copy(
            settingsConfirmed = true,
            attendance = it.attendance.copy(maxAbsencesAllowed = limits.maxAbsencesAllowed, minAttendancePercent = limits.minAttendancePercent),
            points = it.points.copy(
                useWeightedCategories = limits.useWeightedCategories ?: it.points.useWeightedCategories,
                totalPoints = limits.totalPoints ?: it.points.totalPoints,
            ),
        )
    }

/** getTracker: the tracker for a course (canonical or legacy) with deduplicated sessions, or null. */
internal fun findTracker(data: CourseTrackerData, identity: CourseIdentity): CourseTracker? {
    if (identity.courseCode.isNullOrEmpty() && identity.courseName.isNullOrEmpty()) return null
    val t = findTrackerInStore(data.trackers, resolveCourseKey(identity), identity).tracker ?: return null
    return t.copy(attendance = t.attendance.copy(sessions = deduplicateSessions(t.attendance.sessions)))
}

/** getOrCreateTracker: never null; a fresh tracker until the first write stores it. */
internal fun findOrCreateTracker(data: CourseTrackerData, identity: CourseIdentity): CourseTracker {
    val key = resolveCourseKey(identity)
    val t = getOrCreateTrackerFromStore(data.trackers, key, identity).tracker!!
    return t.copy(courseKey = key, attendance = t.attendance.copy(sessions = deduplicateSessions(t.attendance.sessions)))
}

/**
 * isSessionHoliday: whether the class at [dateStr] (and [startTime]) was marked
 * "No class". A cancelled 08:00 lecture must not hide the same course's 14:00 seminar.
 */
internal fun isSessionHoliday(
    data: CourseTrackerData,
    courseName: String,
    courseCode: String?,
    semester: String?,
    dateStr: String?,
    startTime: String?,
): Boolean {
    if (dateStr.isNullOrEmpty()) return false
    val tracker = findTracker(data, CourseIdentity(courseCode = courseCode, courseName = courseName, semester = semester)) ?: return false
    val cancelled = tracker.attendance.sessions.filter { it.date == dateStr && it.status == AttendanceStatus.Cancelled }
    if (cancelled.isEmpty()) return false
    val norm = normalizeTime(startTime)
    if (!startTime.isNullOrEmpty() && norm != null) {
        if (cancelled.any { it.startTime.nonEmpty() != null && normalizeTime(it.startTime) == norm }) return true
        val otherTimed = tracker.attendance.sessions.any { it.date == dateStr && it.startTime.nonEmpty() != null && normalizeTime(it.startTime) != norm }
        if (otherTimed) return cancelled.any { it.startTime.nonEmpty() == null }
    }
    return true
}
