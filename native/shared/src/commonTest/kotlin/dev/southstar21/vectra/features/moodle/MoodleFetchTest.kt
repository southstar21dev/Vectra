package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.network.json
import dev.southstar21.vectra.core.vault.MoodleLink
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.forms.FormDataContent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

private const val FetchSite = "https://moodle.example"

/** A site with two courses whose grade report for course 2 can be made to fail. */
private class TwoCourses {
    var failCourse2 = false

    val api = MoodleApi(
        HttpClient(
            MockEngine { req ->
                val form = (req.body as FormDataContent).formData
                when (form["wsfunction"]) {
                    "core_webservice_get_site_info" -> json("""{"userid":5,"sitename":"Example U","fullname":"Ada","functions":[]}""")
                    "core_enrol_get_users_courses" ->
                        json("""[{"id":1,"shortname":"FIN-L","fullname":"Finance lecture","visible":1},{"id":2,"shortname":"FIN-S","fullname":"Finance seminar","visible":1}]""")
                    "gradereport_user_get_grade_items" -> {
                        val course = form["courseid"]
                        if (course == "2" && failCourse2) {
                            json("""{"exception":"moodle_exception","errorcode":"timeout","message":"Try again"}""")
                        } else {
                            val id = if (course == "1") 101 else 201
                            json("""{"usergrades":[{"gradeitems":[{"id":$id,"itemname":"Quiz $course","itemtype":"mod","gradeformatted":"8.00","grademax":10,"graderaw":8}]}]}""")
                        }
                    }
                    else -> json("[]")
                }
            },
        ),
    )
}

class MoodleFetchTest {
    private val link = MoodleLink(FetchSite, "tok")

    @Test fun aCourseWhoseGradesFailToLoadKeepsTheGradesItHad() = runTest {
        val site = TwoCourses()
        val fetcher = MoodleFetcher(site.api) { 0L }
        val first = fetcher.snapshot(link, null)
        assertEquals(listOf(101L, 201L), first.grades.map { it.itemId }.sorted())

        site.failCourse2 = true
        val second = fetcher.snapshot(link, first)
        assertEquals(listOf(101L, 201L), second.grades.map { it.itemId }.sorted(), "course 2's grades are kept, not dropped")
        assertEquals(first.grades.toSet(), second.grades.toSet())
    }

    @Test fun aPartThatFailsKeepsOnlyTheSameSitesData() = runTest {
        // The mock's calendar answer is not an object, so deadlines fail on every fetch.
        val fetcher = MoodleFetcher(TwoCourses().api) { 0L }
        val deadline = MoodleDeadline(id = 9, courseId = 1, name = "Essay", module = "assign", dueAt = 100, url = "", open = true)
        val first = fetcher.snapshot(link, null)
        val kept = fetcher.snapshot(link, first.copy(deadlines = listOf(deadline)))
        assertEquals(listOf(deadline), kept.deadlines)

        val otherSite = first.copy(siteUrl = "https://old.example", deadlines = listOf(deadline))
        assertEquals(emptyList(), fetcher.snapshot(link, otherSite).deadlines, "a relink to another site drops the old site's deadlines")
    }
}
