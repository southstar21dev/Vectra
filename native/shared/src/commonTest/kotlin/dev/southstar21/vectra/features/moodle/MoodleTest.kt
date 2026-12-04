package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.platform.ReminderChannel
import dev.southstar21.vectra.features.schedule.DayDeadline
import dev.southstar21.vectra.features.schedule.DayEntry
import dev.southstar21.vectra.features.schedule.buildDayPlan
import dev.southstar21.vectra.features.schedule.minuteOf
import dev.southstar21.vectra.features.schedule.scheduleEvent
import dev.southstar21.vectra.features.widgets.WidgetKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun api(body: String) = MoodleApi(
    HttpClient(MockEngine { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json")) }),
)

private fun site(url: String = "https://moodle.example.edu") =
    MoodleSite(url, "Example", MoodleLoginType.Browser, "$url/admin/tool/mobile/launch.php", null)

private fun callback(signature: String, token: String = "tok123", private: String = "priv456") =
    "moodlemobile://token=" + Base64.Default.encode("$signature:::$token:::$private".encodeToByteArray())

class MoodleSiteUrlTest {
    @Test fun addsHttpsAndDropsTheTrailingSlash() {
        assertEquals("https://moodle.example.edu", normalizeSiteUrl(" moodle.example.edu/ "))
        assertEquals("http://localhost:8080", normalizeSiteUrl("http://localhost:8080/"))
    }

    @Test fun readsTheSchemeInAnyCaseAndUpgradesHttp() {
        assertEquals("https://School.MoodleDemo.net", normalizeSiteUrl("HTTPS://School.MoodleDemo.net/my/"))
        assertEquals("https://school.moodledemo.net", normalizeSiteUrl("http://school.moodledemo.net"))
        assertEquals("https://school.moodledemo.net", normalizeSiteUrl("Http://school.moodledemo.net/"))
        assertNull(normalizeSiteUrl("ftp://school.moodledemo.net"))
    }

    @Test fun onlyAnExactLocalHostStaysOnPlainHttp() {
        assertEquals("http://127.0.0.1:8080", normalizeSiteUrl("http://127.0.0.1:8080"))
        assertEquals("http://[::1]:8080", normalizeSiteUrl("http://[::1]:8080/"))
        assertEquals("https://localhost.evil.com", normalizeSiteUrl("http://localhost.evil.com"))
        assertNull(normalizeSiteUrl("http://localhost@evil.com"))
        assertNull(normalizeSiteUrl("http://localhostevil"))
    }

    @Test fun aLinkToAPageInsideMeansTheSite() {
        assertEquals("https://elearning.example.edu/moodle", normalizeSiteUrl("https://elearning.example.edu/moodle/my/courses.php"))
        assertEquals("https://moodle.example.edu", normalizeSiteUrl("moodle.example.edu/login/index.php"))
        assertEquals("https://moodle.example.edu", normalizeSiteUrl("moodle.example.edu/course/view.php?id=4"))
    }

    @Test fun refusesWhatCannotBeAnAddress() {
        assertNull(normalizeSiteUrl(""))
        assertNull(normalizeSiteUrl("my moodle"))
        assertNull(normalizeSiteUrl("moodle"))
    }

    @Test fun stripsHtmlToText() {
        assertEquals("Exam moved\n\nRoom C & D", stripTags("<p>Exam <b>moved</b></p><p></p><p>Room C &amp; D</p>"))
    }
}

class MoodleLoginTest {
    @Test fun readsTheLoginTypeFromThePublicConfig() = runTest {
        val password = api("""[{"error":false,"data":{"wwwroot":"https://moodle.example.edu","sitename":"<span>Example U</span>","typeoflogin":1}}]""")
            .site("moodle.example.edu")
        assertEquals(MoodleLoginType.Password, password.loginType)
        assertEquals("Example U", password.name)
        assertEquals("https://moodle.example.edu/admin/tool/mobile/launch.php", password.launchUrl)

        val sso = api("""[{"error":false,"data":{"wwwroot":"https://moodle.example.edu","typeoflogin":2,"launchurl":"https://moodle.example.edu/x/launch.php"}}]""")
            .site("https://moodle.example.edu")
        assertEquals(MoodleLoginType.Browser, sso.loginType)
        assertEquals("https://moodle.example.edu/x/launch.php", sso.launchUrl)
    }

    @Test fun aSiteWithoutTheMobileServiceIsRefused() = runTest {
        assertFailsWith<NotAMoodleSiteException> { api("""[{"error":true,"exception":{"errorcode":"webservicesnotenabled"}}]""").site("moodle.example.edu") }
        assertFailsWith<NotAMoodleSiteException> { api("<html>Hello</html>").site("example.com") }
    }

    @Test fun theCallbackMustCarryThisSignInsPassport() = runTest {
        // md5("The quick brown fox jumps over the lazy dog"), the textbook vector.
        val fox = site("The quick brown fox")
        val (token, private) = api("").keyFromCallback(fox, " jumps over the lazy dog", callback("9e107d9d372bb6826bd81d3542a419d6"))
        assertEquals("tok123", token)
        assertEquals("priv456", private)

        val e = assertFailsWith<MoodleException> { api("").keyFromCallback(fox, " a different passport", callback("9e107d9d372bb6826bd81d3542a419d6")) }
        assertFalse(e.keyExpired)
        assertFailsWith<MoodleException> { api("").keyFromCallback(site(), "p", "moodlemobile://token=") }
        assertFailsWith<MoodleException> { api("").keyFromCallback(site(), "p", "moodlemobile://token=" + Base64.Default.encode("nope".encodeToByteArray())) }
    }

    @Test fun anInvalidTokenMeansSignInAgain() = runTest {
        val e = assertFailsWith<MoodleException> {
            api("""{"exception":"moodle_exception","errorcode":"invalidtoken","message":"Invalid token - token expired"}""")
                .call("https://moodle.example.edu", "t", "core_webservice_get_site_info")
        }
        assertTrue(e.keyExpired)
        assertEquals("Invalid token - token expired", e.message)
    }
}

private val Algebra = scheduleEvent(id = "e1", courseName = "Linear Algebra", courseCode = "MAT101-E01", startTime = "08:00", endTime = "09:30").copy(color = "#22c55e")
private val Micro = scheduleEvent(id = "e2", courseName = "Microeconomics", courseCode = "ECO220-S02", startTime = "10:00", endTime = "11:30")

class MoodleMatchTest {
    @Test fun matchesByTheCourseCodeInsideTheMoodleNames() {
        val course = MoodleCourse(1, "MAT101 2026/27/1", "Linear Algebra (lecture and seminar)")
        assertEquals(matchCourse(course, listOf(Algebra, Micro)), matchCourse(MoodleCourse(9, "", "Linear Algebra"), listOf(Algebra, Micro)))
        assertTrue(matchCourse(course, listOf(Algebra, Micro)) != null)
    }

    @Test fun matchesByNameWhenThereIsNoCode() {
        assertTrue(matchCourse(MoodleCourse(2, "Micro", "Microeconomics"), listOf(Algebra, Micro)) != null)
    }

    @Test fun anUnrelatedCourseHasNoMatch() {
        assertNull(matchCourse(MoodleCourse(3, "LIB", "Library induction"), listOf(Algebra, Micro)))
    }

    @Test fun aLectureAndSeminarWithTheGroupInFrontAreOneMoodleCourse() {
        val lecture = scheduleEvent(id = "a1", courseName = "Elements of Accounting", courseCode = "E01-GM-EoA")
        val seminar = scheduleEvent(id = "a2", courseName = "Elements of Accounting", courseCode = "G05-GM-EoA")
        val other = scheduleEvent(id = "m1", courseName = "Marketing", courseCode = "E01-GM-MKT")
        val events = listOf(lecture, seminar, other)
        val lectureKey = dev.southstar21.vectra.features.coursetracker.resolveCourseKey(lecture)
        val seminarKey = dev.southstar21.vectra.features.coursetracker.resolveCourseKey(seminar)
        assertEquals(lectureKey, seminarKey)
        val snap = MoodleSnapshot("https://moodle.test", "Moodle", courses = listOf(MoodleCourse(7, "EoA", "Elements of Accounting (GM-EoA)")))
        val ids = snap.courseIdsByKey(events)
        assertEquals(listOf(7L), ids[lectureKey])
        assertEquals(listOf(7L), ids[seminarKey])
        assertNull(ids[dev.southstar21.vectra.features.coursetracker.resolveCourseKey(other)])
    }

    @Test fun gradedItemsGoToTheTrackerWithoutTotalsOrEmptyCourses() {
        val mkt = scheduleEvent(id = "m", courseName = "Marketing", courseCode = "G07")
        val law = scheduleEvent(id = "l", courseName = "Legal Studies", courseCode = "G06")
        val snap = MoodleSnapshot(
            "https://moodle.test", "Moodle",
            courses = listOf(MoodleCourse(1, "MKT", "Marketing"), MoodleCourse(2, "LAW", "Legal Studies")),
            grades = listOf(
                MoodleGrade(1, 10, "Final Presentation", "18.00", max = 20.0, raw = 18.0, gradedAt = 1_790_000_000),
                MoodleGrade(1, 11, "Course total", "28.00", max = 50.0, raw = 28.0, isCourseTotal = true),
                MoodleGrade(1, 12, "Not graded", "-", max = 10.0, raw = null),
            ),
        )
        val byKey = snap.gradesForTrackers(listOf(mkt, law))
        val key = dev.southstar21.vectra.features.coursetracker.resolveCourseKey(mkt)
        assertEquals(setOf(key), byKey.keys)
        val g = byKey.getValue(key).single()
        assertEquals(10L, g.itemId)
        assertEquals("2026-09-21", g.date)
        assertTrue(snap.copy(features = emptySet()).gradesForTrackers(listOf(mkt)).isEmpty())
    }

    @Test fun displayTitlesKeepTheNamesOwnCapitals() {
        assertEquals("Basics of Financial Markets", moodleDisplayTitle("Basics of Financial Markets (ABC0123NABB) Előadás (E01)"))
        assertEquals("Introduction to Legal Studies and Taxation", moodleDisplayTitle("Introduction to Legal Studies and Taxation (XYZ01) Gyakorlat (G05)"))
        assertEquals("Marketing", moodleDisplayTitle("Marketing lecture E01"))
        // Words that only contain a session word stay whole.
        assertEquals("Examination Theory", moodleDisplayTitle("Examination Theory"))
        assertEquals("(E01)", moodleDisplayTitle("(E01)"))
    }

    @Test fun readsMoodlesFullNamesWithCodeSessionAndGroup() {
        // Neptun gives the timetable only the group code; Moodle puts the course code in the name.
        val lecture = scheduleEvent(id = "f1", courseName = "Basics of Financial Markets", courseCode = "E01")
        val seminar = scheduleEvent(id = "f2", courseName = "Basics of Financial Markets", courseCode = "G05")
        val exam = scheduleEvent(id = "f3", courseName = "Basics of Financial Markets (Írásbeli)", courseCode = "", eventType = "exam")
        val marketing = scheduleEvent(id = "m1", courseName = "Marketing", courseCode = "E01")
        val events = listOf(exam, lecture, seminar, marketing)
        val key = matchCourse(MoodleCourse(1, "ABC0123NABB_Előadás:E01 (2026/27/1)", "Basics of Financial Markets (ABC0123NABB) Előadás (E01)"), events)
        assertEquals(dev.southstar21.vectra.features.coursetracker.resolveCourseKey(lecture), key)
        assertEquals(key, matchCourse(MoodleCourse(2, "ABC0123NABB_Gyakorlat:G05 (2026/27/1)", "Basics of Financial Markets (ABC0123NABB) Gyakorlat (G05)"), events))
        assertEquals(
            dev.southstar21.vectra.features.coursetracker.resolveCourseKey(marketing),
            matchCourse(MoodleCourse(3, "XYZ999_Előadás:E01 (2026/27/1)", "Marketing lecture E01"), events),
        )
        assertEquals(
            dev.southstar21.vectra.features.coursetracker.resolveCourseKey(marketing),
            matchCourse(MoodleCourse(4, "XYZ999_Gyakorlat:G07-Teacher (2026/27/1)", "Marketing (XYZ999) Gyakorlat (G07-Teacher)"), events),
        )
    }

    @Test fun aLongerNameMatchesOnlyWhenOneCourseFits() {
        val events = listOf(scheduleEvent(id = "a", courseName = "Corporate Finance", courseCode = "E01"))
        assertTrue(matchCourse(MoodleCourse(5, "", "Corporate Finance Seminar Group A (ABC1)"), events) != null)
        val two = events + scheduleEvent(id = "b", courseName = "Corporate Finance Advanced", courseCode = "E02")
        assertNull(matchCourse(MoodleCourse(6, "", "Finance"), two))
    }

    @Test fun theUsersOwnChoiceWins() {
        val course = MoodleCourse(3, "LIB", "Library induction")
        val key = dev.southstar21.vectra.features.coursetracker.resolveCourseKey(Algebra)
        assertEquals(key, matchCourse(course, listOf(Algebra), mapOf(3L to key)))
        // A pairing to a course key that no longer exists falls back to matching automatically.
        assertEquals(key, matchCourse(MoodleCourse(1, "MAT101", "Linear Algebra"), listOf(Algebra), mapOf(1L to "gone-key")))
        assertNull(matchCourse(MoodleCourse(1, "MAT101", "Linear Algebra"), listOf(Algebra), mapOf(1L to "")))
    }
}

/** 2026-12-07 12:00 in Budapest (11:00 UTC). */
private const val Now = 1_796_641_200_000L
private const val Hour = 3_600_000L

private fun snapshot(vararg deadlines: MoodleDeadline, notify: Boolean = true) = MoodleSnapshot(
    siteUrl = "https://moodle.example.edu",
    siteName = "Example",
    courses = listOf(MoodleCourse(1, "MAT101", "Linear Algebra"), MoodleCourse(2, "LIB", "Library induction")),
    deadlines = deadlines.toList(),
    notify = notify,
)

private fun deadline(id: Long, dueMs: Long, open: Boolean = true, course: Long = 1) =
    MoodleDeadline(id, course, "Problem set $id", "assign", dueMs / 1000, "https://moodle.example.edu/mod/assign/view.php?id=$id", open)

class MoodleRemindersTest {
    @Test fun aDayAndTwoHoursBeforeEachOpenDeadline() {
        val plan = planDeadlineReminders(snapshot(deadline(1, Now + 30 * Hour)), listOf(Algebra), Now)
        assertEquals(listOf("moodle:1:1d", "moodle:1:2h"), plan.map { it.id })
        assertEquals(listOf(Now + 6 * Hour, Now + 28 * Hour), plan.map { it.atMs })
        assertTrue(plan.all { it.channel == ReminderChannel.Deadlines && it.expiresAtMs == Now + 30 * Hour })
        assertEquals("Due tomorrow: Problem set 1", plan[0].title)
        // The matched timetable course names it; Moodle's time is shown in Budapest time.
        assertEquals("Linear Algebra, due 18:00", plan[0].body)
    }

    @Test fun nothingForPastHandedInOrFarOffDeadlines() {
        val snap = snapshot(
            deadline(1, Now + 3 * Hour),
            deadline(2, Now - Hour),
            deadline(3, Now + 30 * Hour, open = false),
            deadline(4, Now + 10 * 24 * Hour),
        )
        // Only the 2 h reminder of the first is still ahead.
        assertEquals(listOf("moodle:1:2h"), planDeadlineReminders(snap, emptyList(), Now).map { it.id })
    }

    @Test fun offUntilTheUserTurnsThemOn() {
        assertTrue(planDeadlineReminders(snapshot(deadline(1, Now + 30 * Hour), notify = false), emptyList(), Now).isEmpty())
        assertTrue(planDeadlineReminders(null, emptyList(), Now).isEmpty())
    }

    @Test fun aHiddenCourseRemindsOfNothing() {
        val snap = snapshot(deadline(1, Now + 30 * Hour, course = 2)).copy(overrides = mapOf(2L to ""))
        assertTrue(planDeadlineReminders(snap, emptyList(), Now).isEmpty())
    }

    @Test fun widgetsGetOpenDeadlinesAsTasksInTheCourseColour() {
        val snap = snapshot(deadline(1, Now + 30 * Hour), deadline(2, Now + 31 * Hour, open = false), deadline(3, Now + 40 * 24 * Hour))
        val rows = deadlineWidgetSessions(snap, listOf(Algebra), Now - 24 * Hour, Now + 14 * 24 * Hour)
        assertEquals(1, rows.size)
        assertEquals(WidgetKind.Task, rows[0].kind)
        assertEquals("2026-12-08", rows[0].day)
        assertEquals("#22c55e", rows[0].color)
        assertEquals(rows[0].startMs, rows[0].endMs)
    }
}

class DeadlineDayPlanTest {
    private fun due(id: String, time: String) = DayEntry.Deadline(DayDeadline(id, "Essay $id", "Algebra, assignment", "ASSIGNMENT", time, true), minuteOf(time)!!)

    @Test fun aDeadlineNeverClashesNorBecomesTheClassToCheckInTo() {
        val cls = DayEntry.Class(Algebra, 8 * 60, 9 * 60 + 30, false)
        val plan = buildDayPlan(listOf(cls, due("a", "09:00")), nowMinute = 8 * 60 + 50, collapseFinished = false)
        assertTrue(plan.overlaps.isEmpty())
        assertEquals(cls.key, plan.focusKey)

        val onlyDeadline = buildDayPlan(listOf(due("b", "10:00")), nowMinute = 9 * 60, collapseFinished = false)
        assertNull(onlyDeadline.focusKey)
    }

    @Test fun aDeadlineSitsAtItsDueTimeAmongTheClasses() {
        val plan = buildDayPlan(
            listOf(DayEntry.Class(Algebra, 8 * 60, 9 * 60 + 30, false), due("a", "23:59"), DayEntry.Class(Micro, 10 * 60, 11 * 60 + 30, false)),
            nowMinute = null,
            collapseFinished = false,
        )
        val titles = plan.rows.filterIsInstance<dev.southstar21.vectra.features.schedule.DayRow.Entry>().map { it.entry.title }
        assertEquals(listOf("Linear Algebra", "Microeconomics", "Essay a"), titles)
    }
}
