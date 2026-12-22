package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.features.schedule.scheduleEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A lecture "E01-GM-EoA" and a seminar "G05-GM-EoA" of one course: one tracker, nothing lost. */
class GroupCodeMergeTest {
    private val sem = "2026/27/1"
    private val lecture = scheduleEvent(id = "a1", courseName = "Elements of Accounting", courseCode = "E01-GM-EoA", dayOfWeek = 1, startTime = "10:00", endTime = "11:30")
    private val seminar = scheduleEvent(id = "a2", courseName = "Elements of Accounting", courseCode = "G05-GM-EoA", dayOfWeek = 2, startTime = "12:00", endTime = "13:30")

    private fun old(key: String, code: String, updatedAt: String, sessions: List<AttendanceSession>, change: (CourseTracker) -> CourseTracker = { it }): CourseTracker {
        val t = createDefaultTracker("Elements of Accounting", code, sem)
        return change(t.copy(courseKey = key, updatedAt = updatedAt, attendance = t.attendance.copy(sessions = sessions)))
    }

    @Test fun theLectureAndSeminarShareOneKey() {
        assertEquals(resolveCourseKey(lecture), resolveCourseKey(seminar))
        // Codes that name the course keep keying by code.
        assertEquals(resolveCourseKey(scheduleEvent(courseName = "A", courseCode = "PSBV096NABB")), resolveCourseKey(scheduleEvent(courseName = "B", courseCode = "PSBV096NABB-G05")))
        assertTrue(resolveCourseKey(scheduleEvent(courseName = "Marketing", courseCode = "293NMARK370B")).startsWith("293nmark370b"))
    }

    @Test fun bothOldTrackersAreCombinedWithEveryMarkAndPoint() {
        val lectureMark = session("l", "2026-09-07", AttendanceStatus.Present, type = SessionType.Lecture, startTime = "10:00").copy(markedAt = "2026-09-07T11:00:00Z")
        val seminarMark = session("s", "2026-09-08", AttendanceStatus.Absent, type = SessionType.Seminar, startTime = "12:00").copy(markedAt = "2026-09-08T13:00:00Z")
        val extra = session("x", "2026-10-01", AttendanceStatus.Present, title = "Consultation", startTime = "15:00", isCustom = true)
        val quiz = AssessmentItem("q1", "Quiz 1", earnedPoints = 8.0, maxPoints = 10.0)
        val a = old("e01gmeoa_2026-27-1", "E01-GM-EoA", "2026-09-07T11:00:00Z", listOf(lectureMark)) {
            it.copy(points = it.points.copy(assessments = listOf(quiz)))
        }
        val b = old("g05gmeoa_2026-27-1", "G05-GM-EoA", "2026-10-01T16:00:00Z", listOf(seminarMark, extra)) {
            it.copy(settingsConfirmed = true, attendance = it.attendance.copy(maxAbsencesAllowed = 3))
        }
        val data = CourseTrackerData(1, linkedMapOf(a.courseKey to a, b.courseKey to b))

        val result = reconcileTrackersWithSchedule(data, listOf(lecture, seminar), now = "2026-11-01T00:00:00Z")

        val key = resolveCourseKey(lecture)
        assertEquals(setOf(key), result.data.trackers.keys)
        assertEquals(setOf(a.courseKey, b.courseKey), result.dropKeys.toSet())
        val t = result.data.trackers.getValue(key)
        val sessions = t.attendance.sessions
        assertEquals(AttendanceStatus.Present, sessions.single { it.date == "2026-09-07" && it.startTime == "10:00" }.status)
        assertEquals(AttendanceStatus.Absent, sessions.single { it.date == "2026-09-08" && it.startTime == "12:00" }.status)
        assertTrue(sessions.any { it.isCustom == true && it.title == "Consultation" })
        assertEquals(listOf(quiz), t.points.assessments.map { it.copy(updatedAt = null) })
        assertTrue(t.settingsConfirmed)
        assertEquals(3, t.attendance.maxAbsencesAllowed)
        // Both kinds of class are generated for the whole semester under the one tracker.
        assertTrue(sessions.any { it.date == "2026-12-07" } && sessions.any { it.date == "2026-12-08" })

        // A second run changes nothing.
        val again = reconcileTrackersWithSchedule(result.data, listOf(lecture, seminar), now = "2026-11-02T00:00:00Z")
        assertEquals(result.data, again.data)
    }

    @Test fun anOldTrackerUploadedAgainIsFoldedBackIn() {
        val combined = reconcileTrackersWithSchedule(createEmptyTrackerData(), listOf(lecture, seminar), now = "2026-11-01T00:00:00Z").data
        val late = session("s", "2026-09-15", AttendanceStatus.Present, type = SessionType.Seminar, startTime = "12:00").copy(markedAt = "2026-11-03T00:00:00Z")
        val stray = old("g05gmeoa_2026-27-1", "G05-GM-EoA", "2026-11-03T00:00:00Z", listOf(late))
        val data = CourseTrackerData(1, combined.trackers + (stray.courseKey to stray))
        val result = reconcileTrackersWithSchedule(data, listOf(lecture, seminar), now = "2026-11-04T00:00:00Z")
        assertEquals(setOf(resolveCourseKey(lecture)), result.data.trackers.keys)
        assertEquals(listOf(stray.courseKey), result.dropKeys)
        val kept = result.data.trackers.values.single().attendance.sessions.single { it.date == "2026-09-15" && it.startTime == "12:00" }
        assertEquals(AttendanceStatus.Present, kept.status)
    }

    @Test fun aMarkInOneCopyBeatsTheOtherCopysDeletion() {
        val mark = session("l", "2026-09-07", AttendanceStatus.Present, startTime = "10:00").copy(markedAt = "2026-09-07T11:00:00Z")
        val a = old("e01gmeoa_2026-27-1", "E01-GM-EoA", "2026-09-07T11:00:00Z", listOf(mark))
        val b = old("g05gmeoa_2026-27-1", "G05-GM-EoA", "2026-10-01T00:00:00Z", emptyList()) {
            it.copy(attendance = it.attendance.copy(removedSessionKeys = listOf(sessionSlotKey(mark), "2026-09-14_10:00_lecture")))
        }
        val t = combineTrackers(listOf(a, b))
        assertEquals(AttendanceStatus.Present, t.attendance.sessions.single().status)
        assertEquals(listOf("2026-09-14_10:00_lecture"), t.attendance.removedSessionKeys)
        assertTrue(sessionSlotKey(mark) !in t.attendance.removedSessionKeys)
    }

    @Test fun twoRealCoursesWithOneTitleAreNotCombined() {
        val x = old("abc1234_2026-27-1", "ABC1234", "2026-09-01T00:00:00Z", emptyList())
        val y = old("xyz9876_2026-27-1", "XYZ9876", "2026-09-01T00:00:00Z", emptyList())
        val data = CourseTrackerData(1, linkedMapOf(x.courseKey to x, y.courseKey to y))
        val result = reconcileTrackersWithSchedule(data, listOf(lecture, seminar), now = "2026-11-01T00:00:00Z")
        // One is adopted as before; the other stays where it was.
        assertEquals(2, result.data.trackers.size)
        assertEquals(1, result.dropKeys.size)
    }
}
