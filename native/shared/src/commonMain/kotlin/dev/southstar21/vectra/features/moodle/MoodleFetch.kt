package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.vault.MoodleLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Reads a student's Moodle through its web services and turns the answers into a [MoodleSnapshot]. */
internal class MoodleFetcher(private val api: MoodleApi, private val clockMs: () -> Long) {
    /** Everything for the snapshot; a part that fails keeps what [prev] had, when [prev] is from the same site. */
    suspend fun snapshot(link: MoodleLink, prev: MoodleSnapshot?): MoodleSnapshot = coroutineScope {
        val site = link.site
        val token = link.token
        val info = api.call(site, token, "core_webservice_get_site_info") as JsonObject
        val userId = info.long("userid") ?: link.userId
        val offered = info.arr("functions").mapNotNull { it.str("name") }.toSet()
        val features = MoodleFeature.entries.filter { offered.isEmpty() || it.function in offered }.toSet()
        val courses = courses(site, token, userId)
        val same = prev?.takeIf { it.siteUrl == site }
        val deadlines = async { if (MoodleFeature.Deadlines in features) runSuspendCatching { fetchDeadlines(site, token) }.getOrNull() else emptyList() }
        val grades = async { if (MoodleFeature.Grades in features) runSuspendCatching { fetchGrades(site, token, userId, courses, same?.grades.orEmpty()) }.getOrNull() else emptyList() }
        val news = async {
            if (MoodleFeature.Announcements in features) runSuspendCatching { fetchAnnouncements(site, token, courses) }.getOrNull() else emptyList()
        }
        MoodleSnapshot(
            siteUrl = site,
            siteName = info.str("sitename")?.let(::stripTags) ?: link.siteName,
            userFullName = info.str("fullname") ?: link.fullName,
            courses = courses,
            deadlines = deadlines.await() ?: same?.deadlines.orEmpty(),
            grades = grades.await() ?: same?.grades.orEmpty(),
            announcements = news.await() ?: same?.announcements.orEmpty(),
            materials = same?.materials.orEmpty().filterKeys { id -> courses.any { it.id == id } },
            features = features,
            overrides = same?.overrides.orEmpty(),
            seenAnnouncements = same?.seenAnnouncements.orEmpty(),
            notify = prev?.notify ?: true,
            fetchedAtMs = clockMs(),
        )
    }

    /** The courses the student is enrolled in, without hidden ones and ones that ended a while ago. */
    private suspend fun courses(site: String, token: String, userId: Long): List<MoodleCourse> =
        (api.call(site, token, "core_enrol_get_users_courses", mapOf("userid" to userId.toString())) as JsonArray)
            .mapNotNull { it as? JsonObject }
            .filter { it.bool("visible") != false && it.bool("hidden") != true }
            .map {
                MoodleCourse(
                    id = it.long("id") ?: 0,
                    shortName = it.str("shortname")?.let(::stripTags).orEmpty(),
                    fullName = it.str("fullname")?.let(::stripTags).orEmpty(),
                    idNumber = it.str("idnumber").orEmpty(),
                    endDate = it.long("enddate") ?: 0,
                )
            }
            .filter { it.endDate == 0L || it.endDate * 1000 > clockMs() - PAST_COURSE_GRACE_MS }

    /** What the student still has to do (open), and what else is due in the coming weeks. */
    private suspend fun fetchDeadlines(site: String, token: String): List<MoodleDeadline> {
        val from = clockMs() / 1000 - 7 * DAY_S
        val to = clockMs() / 1000 + 60 * DAY_S
        val open = (api.call(
            site, token, "core_calendar_get_action_events_by_timesort",
            mapOf("timesortfrom" to from.toString(), "timesortto" to to.toString(), "limitnum" to "50"),
        ) as JsonObject).arr("events")
        val openIds = open.mapNotNull { it.long("id") }.toSet()
        val upcoming = runSuspendCatching {
            (api.call(site, token, "core_calendar_get_calendar_upcoming_view") as JsonObject).arr("events")
        }.getOrDefault(emptyList())
        return (open + upcoming.filter { it.long("id") !in openIds && it.str("eventtype") in DueTypes })
            .mapNotNull { e ->
                val id = e.long("id") ?: return@mapNotNull null
                val due = e.long("timesort") ?: e.long("timestart") ?: return@mapNotNull null
                MoodleDeadline(
                    id = id,
                    courseId = (e["course"] as? JsonObject)?.long("id") ?: e.long("courseid") ?: 0,
                    name = stripTags(e.str("activityname") ?: e.str("name").orEmpty()),
                    module = e.str("modulename").orEmpty(),
                    dueAt = due,
                    url = e.str("url") ?: (e["action"] as? JsonObject)?.str("url").orEmpty(),
                    open = id in openIds,
                    description = e.str("description")?.let(::stripTags).orEmpty().take(2000),
                )
            }
            .distinctBy { it.id }
            .sortedBy { it.dueAt }
    }

    /**
     * Each course's grades. A course whose grades fail to load keeps the ones [prev] had: an empty list
     * would read as Moodle no longer listing them, so the tracker would drop them and the next good
     * fetch would bring them back as new grades.
     */
    private suspend fun fetchGrades(
        site: String,
        token: String,
        userId: Long,
        courses: List<MoodleCourse>,
        prev: List<MoodleGrade>,
    ): List<MoodleGrade> = coroutineScope {
        courses.map { course ->
            async {
                runSuspendCatching {
                    val res = api.call(
                        site, token, "gradereport_user_get_grade_items",
                        mapOf("courseid" to course.id.toString(), "userid" to userId.toString()),
                    ) as JsonObject
                    res.arr("usergrades").flatMap { it.arr("gradeitems") }.mapNotNull { g ->
                        val formatted = g.str("gradeformatted")?.let(::stripTags)?.takeIf { it != "-" } ?: return@mapNotNull null
                        val total = g.str("itemtype") == "course"
                        MoodleGrade(
                            courseId = course.id,
                            itemId = g.long("id") ?: 0,
                            name = if (total) "Course total" else stripTags(g.str("itemname").orEmpty()).ifBlank { "Grade" },
                            grade = formatted,
                            percentage = g.str("percentageformatted")?.let(::stripTags)?.takeIf { it != "-" }.orEmpty(),
                            max = g.dbl("grademax"),
                            raw = g.dbl("graderaw"),
                            gradedAt = g.long("gradedategraded") ?: 0,
                            isCourseTotal = total,
                            category = g.str("itemtype") == "category",
                            feedback = g.str("feedback")?.let(::stripTags).orEmpty().take(1000),
                        )
                    }
                }.getOrElse { prev.filter { it.courseId == course.id } }
            }
        }.awaitAll().flatten()
    }

    private suspend fun fetchAnnouncements(site: String, token: String, courses: List<MoodleCourse>): List<MoodleAnnouncement> = coroutineScope {
        if (courses.isEmpty()) return@coroutineScope emptyList()
        val params = courses.mapIndexed { i, c -> "courseids[$i]" to c.id.toString() }.toMap()
        val forums = (api.call(site, token, "mod_forum_get_forums_by_courses", params) as JsonArray)
            .mapNotNull { it as? JsonObject }
            .filter { it.str("type") == "news" }
        forums.map { forum ->
            async {
                runSuspendCatching {
                    val res = api.call(
                        site, token, "mod_forum_get_forum_discussions",
                        mapOf("forumid" to forum.long("id").toString(), "page" to "0", "perpage" to "10"),
                    ) as JsonObject
                    res.arr("discussions").map { d ->
                        val discussion = d.long("discussion") ?: d.long("id") ?: 0
                        MoodleAnnouncement(
                            id = d.long("id") ?: discussion,
                            courseId = forum.long("course") ?: 0,
                            subject = stripTags(d.str("subject") ?: d.str("name").orEmpty()),
                            message = stripTags(d.str("message").orEmpty()).take(4000),
                            author = d.str("userfullname").orEmpty(),
                            postedAt = d.long("created") ?: d.long("timemodified") ?: 0,
                            url = "$site/mod/forum/discuss.php?d=$discussion",
                        )
                    }
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten().sortedByDescending { it.postedAt }
    }

    /**
     * A course's sections: their files and links, and the text written on the page (section
     * descriptions, text blocks), which some teachers use for the syllabus. Empty sections are left out.
     */
    suspend fun materials(link: MoodleLink, courseId: Long): List<MoodleSection> =
        (api.call(link.site, link.token, "core_course_get_contents", mapOf("courseid" to courseId.toString())) as JsonArray)
            .mapNotNull { it as? JsonObject }
            .filter { it.bool("visible") != false }
            .map { s ->
                val name = stripTags(s.str("name").orEmpty())
                val modules = s.arr("modules").filter { it.bool("visible") != false }
                MoodleSection(
                    name = name,
                    items = modules
                        .filter { it.str("modname") !in HiddenModules }
                        .map { m ->
                            val file = m.arr("contents").firstOrNull { it.str("type") == "file" }
                            MoodleMaterial(
                                id = m.long("id") ?: 0,
                                name = stripTags(m.str("name").orEmpty()),
                                kind = m.str("modname").orEmpty(),
                                url = m.str("url").orEmpty(),
                                fileName = file?.str("filename").orEmpty(),
                                fileSize = file?.long("filesize") ?: 0,
                                fileUrl = file?.str("fileurl").orEmpty(),
                                mimeType = file?.str("mimetype").orEmpty(),
                            )
                        },
                    texts = listOfNotNull(
                        s.str("summary")?.let { MoodleText(name, pageText(it)) },
                    ) + modules.filter { it.str("modname") == "label" }.mapNotNull { m ->
                        m.str("description")?.let { MoodleText(stripTags(m.str("name").orEmpty()).take(TextTitleChars).ifBlank { name }, pageText(it)) }
                    }.filter { it.text.isNotBlank() },
                )
            }
            .map { it.copy(texts = it.texts.filter { t -> t.text.isNotBlank() }) }
            .filter { it.items.isNotEmpty() || it.texts.isNotEmpty() }

    private companion object {
        const val DAY_S = 24 * 60 * 60L

        /** Courses that ended more than this long ago are left out. */
        const val PAST_COURSE_GRACE_MS = 30L * 24 * 60 * 60 * 1000
        val DueTypes = setOf("due", "close", "expectcompletionon", "gradingdue")
        val HiddenModules = setOf("label", "qbank")
        const val TextTitleChars = 80
    }
}
