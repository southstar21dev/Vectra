package dev.southstar21.vectra.features.coursetracker

/**
 * Merging two copies of the tracker data. Each part carries its own time (marks, points items,
 * deletions, the course's rules), so devices that changed different things in one course keep both.
 * A copy without those times was last written by an app version that doesn't know them.
 */

/**
 * Local vs cloud, tracker by tracker (see [mergeTracker]). Trackers on one side only are kept.
 * A stale cloud snapshot must never revert a just-applied local update whose upload is still in
 * flight.
 */
internal fun mergeTrackerData(local: CourseTrackerData, cloud: CourseTrackerData): CourseTrackerData {
    val trackers = LinkedHashMap(cloud.trackers)
    for ((key, localTracker) in local.trackers) {
        val cloudTracker = trackers[key]
        trackers[key] = when {
            cloudTracker == null -> localTracker
            updatedAtMs(localTracker) >= updatedAtMs(cloudTracker) -> mergeTracker(localTracker, cloudTracker)
            else -> mergeTracker(cloudTracker, localTracker)
        }
    }
    return CourseTrackerData(1, trackers)
}

/** [newer] with everything the student changed later, or only, in [older]. */
private fun mergeTracker(newer: CourseTracker, older: CourseTracker): CourseTracker {
    val rules = laterRules(newer, older)
    return newer.copy(attendance = mergeAttendance(newer, older), points = mergeItems(newer, older)).withRulesOf(rules)
}

/** Whose limits and scale count: confirmed ones over seeded defaults, else the ones changed last. */
private fun laterRules(newer: CourseTracker, older: CourseTracker): CourseTracker = when {
    newer.settingsConfirmed != older.settingsConfirmed -> if (newer.settingsConfirmed) newer else older
    (isoMs(older.rulesUpdatedAt) ?: updatedAtMs(older)) > (isoMs(newer.rulesUpdatedAt) ?: updatedAtMs(newer)) -> older
    else -> newer
}

private fun CourseTracker.withRulesOf(rules: CourseTracker): CourseTracker = if (rules === this) this else copy(
    settingsConfirmed = rules.settingsConfirmed,
    rulesUpdatedAt = rules.rulesUpdatedAt,
    attendance = attendance.copy(
        maxAbsencesAllowed = rules.attendance.maxAbsencesAllowed,
        minAttendancePercent = rules.attendance.minAttendancePercent,
    ),
    points = points.copy(
        useWeightedCategories = rules.points.useWeightedCategories,
        gradingScale = rules.points.gradingScale,
        totalPoints = rules.points.totalPoints,
    ),
)

/** Every item of both copies, the later version of each, without those deleted since. */
private fun mergeItems(newer: CourseTracker, older: CourseTracker): TrackerPoints {
    val removed = LinkedHashMap(newer.points.removedAssessments)
    for ((id, at) in older.points.removedAssessments) if ((isoMs(at) ?: 0L) > (isoMs(removed[id]) ?: -1L)) removed[id] = at
    val olderById = older.points.assessments.associateBy { it.id }
    val newerIds = newer.points.assessments.map { it.id }.toSet()
    val latest = newer.points.assessments.map { item ->
        val other = olderById[item.id]
        val otherIsLater = other != null && (isoMs(other.updatedAt) ?: updatedAtMs(older)) > (isoMs(item.updatedAt) ?: updatedAtMs(newer))
        if (otherIsLater) other else item
    } + older.points.assessments.filter { it.id !in newerIds }
    // An item without a time next to a tombstone is a stale copy from an app version without tombstones.
    val kept = latest.filter { item -> removed[item.id].let { it == null || (isoMs(item.updatedAt) ?: -1L) > (isoMs(it) ?: 0L) } }
    return newer.points.copy(assessments = kept, removedAssessments = removed - kept.map { it.id }.toSet())
}

/**
 * The sessions of [newer] with the student's own work from [older] added back (see [mergeMarks]),
 * without the slots whose latest change was a deletion. A mark made after the deletion keeps its slot.
 */
private fun mergeAttendance(newer: CourseTracker, older: CourseTracker): TrackerAttendance {
    val a = newer.attendance
    val b = older.attendance
    val sessions = mergeMarks(a.sessions, b.sessions)
    val workAt = sessions.filter(::isWork).groupBy(::sessionSlotKey).mapValues { (_, s) -> s.maxOf(::markedAtMs) }
    val removed = (a.removedSessionKeys + b.removedSessionKeys).distinct().filter { slot ->
        val inA = slotChangedMs(newer, slot)
        val inB = slotChangedMs(older, slot)
        val removedLast = if (inB > inA) slot in b.removedSessionKeys else slot in a.removedSessionKeys
        removedLast && (workAt[slot] ?: -1L) <= maxOf(inA, inB)
    }
    val gone = removed.toSet()
    val clocks = LinkedHashMap(a.slotChangedAt)
    for ((slot, at) in b.slotChangedAt) if ((isoMs(at) ?: 0L) > (isoMs(clocks[slot]) ?: -1L)) clocks[slot] = at
    val kept = if (gone.isEmpty()) sessions else sessions.filter { sessionSlotKey(it) !in gone }
    return a.copy(sessions = kept, removedSessionKeys = removed, slotChangedAt = clocks)
}

/** When [slot] was last deleted or brought back in [tracker]; -1 when it never was. */
private fun slotChangedMs(tracker: CourseTracker, slot: String): Long =
    isoMs(tracker.attendance.slotChangedAt[slot]) ?: if (slot in tracker.attendance.removedSessionKeys) updatedAtMs(tracker) else -1L

/**
 * A session both lists have takes the status changed last (by [AttendanceSession.markedAt]; the
 * newer copy on a tie or without clocks), and a marked or custom session only [older] has is kept.
 * Unmarked generated sessions are not carried over; the reconciler regenerates them.
 */
private fun mergeMarks(newer: List<AttendanceSession>, older: List<AttendanceSession>): List<AttendanceSession> {
    val olderById = older.associateBy { it.id }
    val olderBySlot = older.associateBy(::sessionSlotKey)
    val merged = newer.map { s ->
        val counterpart = olderById[s.id] ?: olderBySlot[sessionSlotKey(s)]
        if (counterpart != null && markedAtMs(counterpart) > markedAtMs(s)) counterpart.copy(id = s.id) else s
    }
    val have = merged.map { it.id }.toSet() + merged.map(::sessionSlotKey).toSet()
    val extra = older.filter { isWork(it) && it.id !in have && sessionSlotKey(it) !in have }
    return if (merged == newer && extra.isEmpty()) newer else deduplicateSessions(merged + extra)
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
    val marks = mergeMarks(newer.attendance.sessions, older.attendance.sessions)
    val keptSlots = marks.filter(::isWork).map(::sessionSlotKey).toSet()
    val removed = (newer.attendance.removedSessionKeys + older.attendance.removedSessionKeys).distinct().filter { it !in keptSlots }.toSet()
    return newer.copy(
        instructor = newer.instructor.nonEmpty() ?: older.instructor.nonEmpty(),
        location = newer.location.nonEmpty() ?: older.location.nonEmpty(),
        color = newer.color.nonEmpty() ?: older.color.nonEmpty(),
        attendance = newer.attendance.copy(
            sessions = marks.filter { isWork(it) || sessionSlotKey(it) !in removed },
            removedSessionKeys = removed.toList(),
            slotChangedAt = older.attendance.slotChangedAt + newer.attendance.slotChangedAt,
        ),
        points = mergeItems(newer, older),
    ).withRulesOf(laterRules(newer, older))
}
