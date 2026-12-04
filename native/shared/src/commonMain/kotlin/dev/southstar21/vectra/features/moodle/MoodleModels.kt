package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.features.coursetracker.resolveCourseKey
import dev.southstar21.vectra.features.schedule.ScheduleEvent
import dev.southstar21.vectra.features.schedule.TrackerCourses
import dev.southstar21.vectra.features.schedule.getBaseCourseCode
import dev.southstar21.vectra.features.schedule.isExam
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class MoodleCourse(
    val id: Long,
    val shortName: String,
    val fullName: String,
    val idNumber: String = "",
    val endDate: Long = 0,
)

/** Something due: an assignment, a quiz closing, a forum post with a deadline. */
@Serializable
internal data class MoodleDeadline(
    val id: Long,
    val courseId: Long,
    val name: String,
    /** `assign`, `quiz`, `forum`, ... */
    val module: String,
    /** Epoch seconds. */
    val dueAt: Long,
    val url: String,
    /** Still waiting on the student (Moodle lists it among things to do). */
    val open: Boolean,
    val description: String = "",
)

@Serializable
internal data class MoodleGrade(
    val courseId: Long,
    val itemId: Long,
    val name: String,
    val grade: String,
    val percentage: String = "",
    val max: Double? = null,
    val raw: Double? = null,
    val gradedAt: Long = 0,
    val isCourseTotal: Boolean = false,
    val feedback: String = "",
    /** A category total (a sum of other items), not a graded piece of work. */
    val category: Boolean = false,
)

@Serializable
internal data class MoodleAnnouncement(
    val id: Long,
    val courseId: Long,
    val subject: String,
    val message: String,
    val author: String,
    /** Epoch seconds. */
    val postedAt: Long,
    val url: String,
)

@Serializable
internal data class MoodleMaterial(
    val id: Long,
    val name: String,
    /** `resource`, `url`, `folder`, `page`, ... */
    val kind: String,
    val url: String,
    val fileName: String = "",
    val fileSize: Long = 0,
    /** Where the file downloads from with the key (`webservice/pluginfile.php`), for a resource. */
    val fileUrl: String = "",
    val mimeType: String = "",
)

/** Text written on the course page itself: a section's description or a text block in it. */
@Serializable
internal data class MoodleText(val title: String, val text: String)

/** A section of the course page: its files and links ([items]) and the text on it ([texts]). */
@Serializable
internal data class MoodleSection(val name: String, val items: List<MoodleMaterial>, val texts: List<MoodleText> = emptyList())

/** Everything Vectra keeps from Moodle, on this device only. */
@Serializable
internal data class MoodleSnapshot(
    val siteUrl: String,
    val siteName: String,
    val userFullName: String = "",
    val courses: List<MoodleCourse> = emptyList(),
    val deadlines: List<MoodleDeadline> = emptyList(),
    val grades: List<MoodleGrade> = emptyList(),
    val announcements: List<MoodleAnnouncement> = emptyList(),
    /** Materials of the courses opened so far, by course id. */
    val materials: Map<Long, List<MoodleSection>> = emptyMap(),
    /** Which parts the site offers (MO_E03): a part it switched off is left out, not shown empty. */
    val features: Set<MoodleFeature> = MoodleFeature.entries.toSet(),
    /** The user's own course pairings: a Moodle course id to a timetable course key, or "" to hide it. */
    val overrides: Map<Long, String> = emptyMap(),
    /** Announcements the user has opened. */
    val seenAnnouncements: Set<Long> = emptySet(),
    /**
     * Moodle notifications on this device: deadline reminders, new grades and announcements. On
     * unless the user turned them off (stored under a new name, so caches from when they were
     * off by default start on).
     */
    @SerialName("notifications") val notify: Boolean = true,
    val fetchedAtMs: Long = 0,
) {
    fun course(id: Long): MoodleCourse? = courses.firstOrNull { it.id == id }
}

@Serializable
internal enum class MoodleFeature(val function: String) {
    Deadlines("core_calendar_get_action_events_by_timesort"),
    Grades("gradereport_user_get_grade_items"),
    Announcements("mod_forum_get_forum_discussions"),
    Materials("core_course_get_contents"),
}

/**
 * Which timetable course a Moodle course is: the user's own pairing first, then the same name
 * (Moodle's "Course (CODE) Előadás (E01)" read as "Course"), then a course code inside the Moodle
 * names, then the course tracker's rules, then one timetable name that contains the other.
 * Exams never match. Returns the tracker course key, or null for no match (MO_E04).
 */
internal fun matchCourse(course: MoodleCourse, events: List<ScheduleEvent>, overrides: Map<Long, String> = emptyMap()): String? {
    val candidates = events.filter { !it.isExam() }.distinctBy { resolveCourseKey(it) }
    // The user's own pairing, unless the course it names is gone (a key from before course keys changed).
    val chosen = overrides[course.id]
    if (chosen == "") return null
    if (chosen != null && candidates.any { resolveCourseKey(it) == chosen }) return chosen
    val title = moodleTitle(course.fullName).ifEmpty { moodleTitle(course.shortName) }
    val match = candidates.firstOrNull { title.isNotEmpty() && moodleTitle(it.courseName) == title }
        ?: codeInNames(course, candidates)
        ?: sameByTrackerRules(course, candidates)
        ?: containedTitle(title, candidates)
    return match?.let(::resolveCourseKey)
}

/** A timetable code inside the Moodle names ("Algebra (ALG101)", "ALG101-E01 2025/26/1"). */
private fun codeInNames(course: MoodleCourse, candidates: List<ScheduleEvent>): ScheduleEvent? {
    val haystack = listOf(course.fullName, course.shortName, course.idNumber).joinToString(" ").lowercase().replace(NonAlphanumeric, "")
    return candidates.firstOrNull { e ->
        val code = getBaseCourseCode(e.courseCode)
        code.length >= 4 && haystack.contains(code)
    }
}

private fun sameByTrackerRules(course: MoodleCourse, candidates: List<ScheduleEvent>): ScheduleEvent? {
    val names = listOf(course.fullName, course.shortName).filter { it.isNotBlank() }
    val codes = listOf(course.idNumber, course.shortName).filter { it.isNotBlank() } + ""
    return candidates.firstOrNull { e ->
        names.any { name -> codes.any { code -> TrackerCourses.isSameCourse(name, code.ifEmpty { null }, e.courseName, e.courseCode) } }
    }
}

/** "Marketing" and "Marketing basics": only when exactly one timetable course fits, whole words. */
private fun containedTitle(title: String, candidates: List<ScheduleEvent>): ScheduleEvent? {
    if (title.length < MinContainedTitle) return null
    val padded = " $title "
    return candidates.filter { e ->
        val other = moodleTitle(e.courseName)
        other.length >= MinContainedTitle && (padded.contains(" $other ") || " $other ".contains(padded))
    }.singleOrNull()
}

private val Parenthesised = Regex("""[(\[][^)\]]*[)\]]""")
private val NonAlphanumeric = Regex("[^a-z0-9]+")
private const val MinContainedTitle = 6

/** A course name as a comparable title: no bracketed codes, groups or semesters, no session words. */
internal fun moodleTitle(name: String): String = TrackerCourses.baseTitle(name.replace(Parenthesised, " "))

/**
 * A course name to show: [moodleTitle]'s cleanup (no bracketed codes, groups or session words)
 * with the name's own capitals kept. The full name when nothing is left.
 */
internal fun moodleDisplayTitle(name: String): String {
    val cleaned = name.replace(Parenthesised, " ")
        .replace(DisplaySessionWords, " ")
        .replace(DisplayGroupSuffix, " ")
        .replace(Spaces, " ")
        .trim { it.isWhitespace() || it in "-_/,.:;" }
    return cleaned.ifEmpty { name.trim() }
}

private val DisplaySessionWords = Regex(
    """(?<![\p{L}\d])(lecture|seminar|lab|laboratory|labor|practice|consultation|exam|előadás|eloadas|gyakorlat|gyak|laboratórium|laboratorium|ea|gy)(?![\p{L}\d])""",
    RegexOption.IGNORE_CASE,
)
private val DisplayGroupSuffix = Regex("""[-_/\s]+[egl]\d*(?![\p{L}\d])""", RegexOption.IGNORE_CASE)
private val Spaces = Regex("""\s+""")

/** Moodle course ids by tracker course key, for the course hub and the day plan. */
internal fun MoodleSnapshot.courseIdsByKey(events: List<ScheduleEvent>): Map<String, List<Long>> {
    val siblings = sameCourseKeys(events)
    val out = LinkedHashMap<String, MutableList<Long>>()
    for (c in courses) {
        val key = matchCourse(c, events, overrides) ?: continue
        for (k in siblings[key] ?: listOf(key)) out.getOrPut(k) { mutableListOf() } += c.id
    }
    return out
}

/**
 * Timetable course keys grouped with the others of the same course in the same semester: a
 * lecture and a seminar whose codes carry the group in front ("E01-GM-EoA", "G05-GM-EoA") get a
 * key each, but are one course to Moodle. Every key maps to its whole group.
 */
internal fun sameCourseKeys(events: List<ScheduleEvent>): Map<String, List<String>> =
    events.filter { !it.isExam() && it.courseName.isNotBlank() }
        .groupBy({ moodleTitle(it.courseName) to it.semester }, ::resolveCourseKey)
        .values
        .flatMap { group -> group.distinct().let { keys -> keys.map { it to keys } } }
        .toMap()
