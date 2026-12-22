package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.features.schedule.ScheduleEvent
import dev.southstar21.vectra.features.schedule.TrackerCourses
import dev.southstar21.vectra.features.schedule.classOccursOnDate
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManualClassParityTest {
    private fun manual(frequency: String): ScheduleEvent =
        event("Odd Lab", dayOfWeek = 1, startTime = "10:00", endTime = "12:00", semester = "2026/27/1", source = "manual")
            .copy(csvMetadata = JsonObject(mapOf("frequency" to JsonPrimitive(frequency))))

    private fun datesOn(today: String, frequency: String): List<String> {
        val e = manual(frequency)
        return generateSessionsFromScheduleEvents(
            courseName = e.courseName,
            semester = e.semester,
            scheduleEvents = listOf(e),
            today = LocalDate.parse(today),
        ).map { it.date }
    }

    @Test fun oddWeeksAreCountedFromSemesterWeekOneRegardlessOfMonth() {
        // Week one is Mon 31 Aug 2026, so odd weeks are 31 Aug, 14 Sep, ... 9 Nov, 23 Nov.
        val november = datesOn("2026-11-24", "odd")
        val december = datesOn("2026-12-03", "odd")
        assertEquals(november, december)
        assertTrue("2026-11-09" in november && "2026-11-23" in november)
        assertTrue("2026-11-02" !in november && "2026-11-16" !in november)
    }

    @Test fun aClassWithoutSemesterFollowsTheTimetablesOfficialWeekOne() {
        // Neptun's term starts on Mon 7 Sep, a week after the nominal 1 Sep, and the timetable counts
        // a semester-less class from that official start.
        val neptun = event("Micro", dayOfWeek = 3, startTime = "08:00", endTime = "09:30", semester = "2026/27/1",
            semesterStart = "2026-09-07", semesterEnd = "2026-12-12", source = "neptun")
        val odd = event("Odd Lab", dayOfWeek = 1, startTime = "10:00", endTime = "12:00", source = "manual")
            .copy(csvMetadata = JsonObject(mapOf("frequency" to JsonPrimitive("odd"))))
        val all = listOf(neptun, odd)
        val generated = generateSessionsFromScheduleEvents(
            courseName = odd.courseName,
            scheduleEvents = all,
            today = LocalDate.parse("2026-11-24"),
        ).map { it.date }.filter { it.startsWith("2026-11") }
        val timetable = listOf("2026-11-02", "2026-11-09", "2026-11-16", "2026-11-23", "2026-11-30")
            .filter { classOccursOnDate(odd, it, all) }
        assertEquals(listOf("2026-11-02", "2026-11-16", "2026-11-30"), timetable)
        assertEquals(timetable, generated)
    }

    @Test fun aManualClassNamedLikeAnExamKeepsItsTrackerAcrossSyncs() {
        val prep = event("Exam prep seminar", dayOfWeek = 1, startTime = "10:00", endTime = "12:00", semester = "2026/27/1", source = "manual")
        val first = reconcileTrackersWithSchedule(createEmptyTrackerData(), listOf(prep), now = "2026-11-24T10:00:00Z")
        assertEquals(1, first.data.trackers.size)
        val second = reconcileTrackersWithSchedule(first.data, listOf(prep), now = "2026-11-24T11:00:00Z")
        assertFalse(second.changed)
        assertEquals(first.data, second.data)
    }

    @Test fun weeklyManualClassStartsAtSemesterWeekOne() {
        assertEquals("2026-08-31", datesOn("2026-11-24", "weekly").first())
    }

    private val old = CourseIdentity(courseName = "Drawing", semester = "2026/27/1")
    private val new = CourseIdentity(courseName = "Figure drawing", semester = "2026/27/1")

    private fun drawing(): CourseTrackerData {
        val marked = applySetAttendanceStatus(createEmptyTrackerData(), old, "2026-11-02", AttendanceStatus.Absent, "10:00", now = "2026-11-02T12:00:00Z")
        return applyAssessments(marked, old, "2026-11-03T12:00:00Z") { it + AssessmentItem(id = "a", name = "Portfolio", earnedPoints = 8.0, maxPoints = 10.0) }
    }

    @Test fun aRenamedClassTakesItsAttendanceAndPointsAlong() {
        val tracker = applyMoveTracker(drawing(), old, new, "2026-11-04T12:00:00Z").trackers.values.single()
        assertEquals(resolveCourseKey(new), tracker.courseKey)
        assertEquals("Figure drawing", tracker.courseName)
        assertEquals(AttendanceStatus.Absent, tracker.attendance.sessions.single().status)
        assertEquals(listOf("a"), tracker.points.assessments.map { it.id })
    }

    @Test fun movingOntoACourseThatHasATrackerKeepsBoth() {
        val both = applySetAttendanceStatus(drawing(), new, "2026-11-09", AttendanceStatus.Present, "10:00", now = "2026-11-09T12:00:00Z")
        val tracker = applyMoveTracker(both, old, new, "2026-11-10T12:00:00Z").trackers.values.single()
        assertEquals(setOf("2026-11-02", "2026-11-09"), tracker.attendance.sessions.map { it.date }.toSet())
        assertEquals(listOf("a"), tracker.points.assessments.map { it.id })
    }

    @Test fun aClassWithoutSemesterStartsEachSemesterAfresh() {
        val always = CourseIdentity(courseName = "Drawing")
        var data = applySetAttendanceStatus(createEmptyTrackerData(), always, "2026-11-02", AttendanceStatus.Absent, "10:00", now = "2026-11-02T12:00:00Z")
        data = applySetAttendanceStatus(data, always, "2027-03-01", AttendanceStatus.Absent, "10:00", now = "2027-03-01T12:00:00Z")
        val tracker = data.trackers.values.single()
        assertEquals(listOf("2027-03-01"), sessionsThisSemester(tracker, "2027-03-02").map { it.date })
        assertEquals(2, sessionsThisSemester(tracker.copy(semester = "2026/27/2"), "2027-03-02").size)
    }

    @Test fun equalTitlesWithDifferentCodesAreTwoCourses() {
        assertFalse(TrackerCourses.isSameCourse("Statistics", "STAT101-E01", "Statistics", "MATH220-E01"))
        assertTrue(TrackerCourses.isSameCourse("Statistics", "STAT101-E01", "Statistics", "STAT101-G02"))
        assertTrue(TrackerCourses.isSameCourse("Statistics", "E01", "Statistics", "G02"))
    }
}
