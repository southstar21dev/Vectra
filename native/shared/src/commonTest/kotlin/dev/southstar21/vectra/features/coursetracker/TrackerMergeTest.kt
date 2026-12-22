package dev.southstar21.vectra.features.coursetracker

import kotlin.test.Test
import kotlin.test.assertEquals

class TrackerMergeTest {
    private val identity = CourseIdentity(courseCode = "ABC1", courseName = "Algebra", semester = "2026/27/1")
    private val lecture = session("l1", "2026-11-02", AttendanceStatus.Unmarked, type = SessionType.Lecture, startTime = "10:00")
    private val seminar = session("s1", "2026-11-03", AttendanceStatus.Unmarked, type = SessionType.Seminar, startTime = "12:00")

    private fun base(): CourseTrackerData =
        applySessions(createEmptyTrackerData(), identity, listOf(lecture, seminar), "2026-11-01T08:00:00Z")

    private fun status(data: CourseTrackerData, id: String): AttendanceStatus =
        data.trackers.values.single().attendance.sessions.first { it.id == id }.status

    @Test fun marksOnTwoDevicesBothSurvive() {
        val phone = applySetAttendanceStatus(base(), identity, "l1", AttendanceStatus.Present, now = "2026-11-02T10:00:00Z")
        val tablet = applySetAttendanceStatus(base(), identity, "s1", AttendanceStatus.Present, now = "2026-11-03T14:00:00Z")
        val merged = mergeTrackerData(phone, tablet)
        assertEquals(AttendanceStatus.Present, status(merged, "l1"))
        assertEquals(AttendanceStatus.Present, status(merged, "s1"))
        val other = mergeTrackerData(tablet, phone)
        assertEquals(AttendanceStatus.Present, status(other, "l1"))
        assertEquals(AttendanceStatus.Present, status(other, "s1"))
    }

    @Test fun aLaterUnmarkBeatsAnEarlierMark() {
        val marked = applySetAttendanceStatus(base(), identity, "l1", AttendanceStatus.Absent, now = "2026-11-02T10:00:00Z")
        val unmarked = applySetAttendanceStatus(marked, identity, "l1", AttendanceStatus.Unmarked, now = "2026-11-02T11:00:00Z")
        assertEquals(AttendanceStatus.Unmarked, status(mergeTrackerData(unmarked, marked), "l1"))
    }

    @Test fun regeneratingSessionsDoesNotBumpTheClock() {
        val start = base()
        val before = start.trackers.values.single().updatedAt
        val after = applySessions(start, identity, listOf(lecture), "2026-12-01T00:00:00Z").trackers.values.single().updatedAt
        assertEquals(before, after)
    }

    private fun midterm(points: Double = 25.0) = AssessmentItem(id = "mid", name = "Midterm", earnedPoints = points, maxPoints = 30.0)
    private fun CourseTrackerData.add(item: AssessmentItem, now: String) = applyAssessments(this, identity, now) { it + item }
    private fun CourseTrackerData.items() = trackers.values.single().points.assessments
    private fun both(a: CourseTrackerData, b: CourseTrackerData, check: (CourseTrackerData) -> Unit) {
        check(mergeTrackerData(a, b))
        check(mergeTrackerData(b, a))
    }

    @Test fun aBlankCourseNeverReplacesARealOne() {
        val real = applyLimits(base().add(midterm(), "2026-11-05T10:00:00Z"), identity, TrackerLimits(5, 70.0), "2026-11-05T11:00:00Z")
        both(applySessions(createEmptyTrackerData(), identity, listOf(lecture)), real) {
            assertEquals(listOf("mid"), it.items().map { i -> i.id })
            assertEquals(5, it.trackers.values.single().attendance.maxAbsencesAllowed)
        }
        // The same when the first thing done on that device is a mark.
        val marked = applySetAttendanceStatus(createEmptyTrackerData(), identity, "2026-11-02", AttendanceStatus.Present, "10:00", now = "2026-11-06T10:00:00Z")
        both(marked, real) {
            assertEquals(listOf("mid"), it.items().map { i -> i.id })
            assertEquals(5, it.trackers.values.single().attendance.maxAbsencesAllowed)
            assertEquals(AttendanceStatus.Present, it.trackers.values.single().attendance.sessions.first { s -> s.date == "2026-11-02" }.status)
        }
    }

    @Test fun aLaterMarkKeepsScoresAndRulesFromTheOtherDevice() {
        val phone = applyLimits(base().add(midterm(), "2026-11-05T10:00:00Z"), identity, TrackerLimits(5, 70.0, totalPoints = 60.0), "2026-11-05T10:01:00Z")
        val tablet = applySetAttendanceStatus(base(), identity, "l1", AttendanceStatus.Present, now = "2026-11-06T10:00:00Z")
        both(phone, tablet) {
            assertEquals(listOf("mid"), it.items().map { i -> i.id })
            assertEquals(60.0, it.trackers.values.single().points.totalPoints)
            assertEquals(AttendanceStatus.Present, status(it, "l1"))
        }
    }

    @Test fun theLaterEditOfAnItemWinsAndADeletedOneStaysDeleted() {
        val start = base().add(midterm(), "2026-11-05T10:00:00Z")
        val edited = applyAssessments(start, identity, "2026-11-06T10:00:00Z") { l -> l.map { it.copy(earnedPoints = 28.0) } }
        val marked = applySetAttendanceStatus(start, identity, "l1", AttendanceStatus.Present, now = "2026-11-07T10:00:00Z")
        both(edited, marked) { assertEquals(28.0, it.items().single().earnedPoints) }
        val deleted = applyAssessments(edited, identity, "2026-11-06T12:00:00Z") { emptyList() }
        both(deleted, marked) { assertEquals(emptyList(), it.items()) }
        // Undo puts the same item back with a new time.
        both(deleted.add(midterm(28.0), "2026-11-06T12:00:05Z"), deleted) { assertEquals(1, it.items().size) }
    }

    @Test fun dataWrittenBeforeItemsHadTimesStillMergesByWhatChanged() {
        val old = base().add(midterm(), "2026-11-05T10:00:00Z").let { d ->
            d.copy(trackers = d.trackers.mapValues { (_, t) -> t.copy(rulesUpdatedAt = null, points = t.points.copy(assessments = t.points.assessments.map { it.copy(updatedAt = null) })) })
        }
        val edited = applyAssessments(old, identity, "2026-11-06T10:00:00Z") { l -> l.map { it.copy(earnedPoints = 28.0) } }
        val marked = applySetAttendanceStatus(old, identity, "l1", AttendanceStatus.Present, now = "2026-11-07T10:00:00Z")
        both(edited, marked) { assertEquals(28.0, it.items().single().earnedPoints) }
    }

    @Test fun aSessionDeletedOnOneDeviceStaysDeletedUntilItIsRestored() {
        val removed = applyRemoveSession(base(), identity, lecture, "2026-11-05T10:00:00Z")
        val marked = applySetAttendanceStatus(base(), identity, "s1", AttendanceStatus.Present, now = "2026-11-06T10:00:00Z")
        both(removed, marked) { assertEquals(listOf("s1"), it.trackers.values.single().attendance.sessions.map { s -> s.id }) }
        val restored = applyRestoreSession(removed, identity, lecture, "2026-11-05T10:00:05Z")
        both(restored, removed) {
            assertEquals(emptyList(), it.trackers.values.single().attendance.removedSessionKeys)
            assertEquals(listOf("l1", "s1"), it.trackers.values.single().attendance.sessions.map { s -> s.id })
        }
    }

    @Test fun mergingAgainChangesNothing() {
        val phone = base().add(midterm(), "2026-11-05T10:00:00Z")
        val tablet = applyRemoveSession(base(), identity, lecture, "2026-11-06T10:00:00Z")
        val merged = mergeTrackerData(phone, tablet)
        assertEquals(merged, mergeTrackerData(tablet, merged))
        assertEquals(merged, mergeTrackerData(phone, merged))
        assertEquals(merged, parseTrackerData(serializeTrackerData(merged)))
    }
}
