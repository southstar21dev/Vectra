package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.SafeList
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.network.AuthState
import dev.southstar21.vectra.core.network.AuthStore
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.VectraJson
import dev.southstar21.vectra.core.network.createHttpClient
import dev.southstar21.vectra.core.network.json
import dev.southstar21.vectra.core.platform.Connectivity
import dev.southstar21.vectra.core.platform.Notifier
import dev.southstar21.vectra.core.platform.PlainSecretCipher
import dev.southstar21.vectra.core.vault.E2ePrefix
import dev.southstar21.vectra.core.vault.MoodleLink
import dev.southstar21.vectra.core.vault.testLinks
import dev.southstar21.vectra.features.coursetracker.FakeDataStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

private const val Owner = "user-1"
private const val Site = "https://moodle.example"
private const val Token = "secret-moodle-token"

/** Vectra's server (the users row) and a Moodle site, both answering from memory. */
private class Backends {
    val user = mutableMapOf<String, JsonElement>("id" to JsonPrimitive(Owner))
    var tokenValid = true
    var midterm = "8.00"
    var announcements = listOf(41L)
    var forumDown = false
    val calls = SafeList<String>()

    /** While set, a fetch stops at the course list until it completes ([held] says one is waiting). */
    @Volatile var hold: CompletableDeferred<Unit>? = null
    @Volatile var held = false
    private val lock = Mutex()
    private val now = Clock.System.now().epochSeconds

    fun pb() = MockEngine { req ->
        lock.withLock {
            val path = req.url.encodedPath
            when {
                path == "/api/collections/users/records/$Owner" && req.method == HttpMethod.Patch -> {
                    user += VectraJson.parseToJsonElement((req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                    json(JsonObject(user).toString())
                }
                path == "/api/collections/users/records/$Owner" -> json(JsonObject(user).toString())
                else -> error("unexpected ${req.method} $path")
            }
        }
    }

    fun moodle() = MockEngine { req ->
        val form = (req.body as FormDataContent).formData
        val fn = form["wsfunction"].orEmpty()
        calls += fn
        if (fn == "core_enrol_get_users_courses") hold?.let { held = true; it.await() }
        if (!tokenValid || form["wstoken"] != Token) {
            return@MockEngine json("""{"exception":"moodle_exception","errorcode":"invalidtoken","message":"Invalid token"}""")
        }
        json(answer(fn))
    }

    private fun answer(fn: String): String = when (fn) {
        "core_webservice_get_site_info" -> """{"userid":5,"sitename":"Example U","fullname":"Ada Student","functions":[]}"""
        "core_enrol_get_users_courses" -> """[{"id":1,"shortname":"MAT101","fullname":"Linear Algebra","visible":1},{"id":2,"shortname":"OLD","fullname":"Old course","enddate":1000}]"""
        "core_calendar_get_action_events_by_timesort" ->
            """{"events":[{"id":11,"name":"Problem set 1 is due","activityname":"Problem set 1","modulename":"assign","timesort":${now + 86_400},"course":{"id":1},"url":"$Site/mod/assign/view.php?id=3"}]}"""
        "core_calendar_get_calendar_upcoming_view" ->
            """{"events":[{"id":11,"activityname":"Problem set 1","modulename":"assign","eventtype":"due","timesort":${now + 86_400},"courseid":1},""" +
                """{"id":12,"activityname":"Quiz 1","modulename":"quiz","eventtype":"close","timesort":${now + 2 * 86_400},"courseid":1},""" +
                """{"id":13,"name":"Department party","eventtype":"site","timesort":${now + 3 * 86_400}}]}"""
        "gradereport_user_get_grade_items" ->
            """{"usergrades":[{"gradeitems":[{"id":21,"itemname":"Midterm","itemtype":"mod","gradeformatted":"$midterm","grademax":10,"graderaw":8},""" +
                """{"id":22,"itemname":null,"itemtype":"course","gradeformatted":"$midterm"},{"id":23,"itemname":"Final","itemtype":"mod","gradeformatted":"-"}]}]}"""
        "mod_forum_get_forums_by_courses" -> """[{"id":31,"course":1,"type":"news"},{"id":32,"course":1,"type":"general"}]"""
        "mod_forum_get_forum_discussions" -> if (forumDown) """{"exception":"x","errorcode":"down","message":"Down"}""" else """{"discussions":[${announcements.joinToString(",") { """{"id":$it,"discussion":$it,"subject":"Room change $it","message":"<p>Room C</p>","userfullname":"Dr. Lee","created":$now}""" }}]}"""
        else -> error("unexpected Moodle call $fn")
    }
}

private class Shown : Notifier {
    val titles = SafeList<String>()
    override fun permissionGranted() = true
    override fun show(title: String, body: String, url: String?, tag: String?): Boolean {
        titles += title
        return true
    }
}

private class Phone(backends: Backends, scope: CoroutineScope, private val kv: KeyValueStore = KeyValueStore(FakeDataStore())) {
    private val store = AuthStore(kv, PlainSecretCipher)
    private val pb = PocketBaseClient(createHttpClient(HttpClient(backends.pb())), "https://pb.test", store)
    val auth = AuthRepository(pb, store, kv, scope, lazyOf(emptyList()))
    val links = testLinks(pb, auth, kv, scope)
    val notifier = Shown()
    @Volatile var signInsForgotten = 0

    /** The app started again on the same phone. */
    fun restarted(backends: Backends, scope: CoroutineScope) = Phone(backends, scope, kv)

    /** The profile as another device left it. */
    suspend fun profileNow(user: Map<String, JsonElement>) = store.updateRecord(JsonObject(user))
    val repo = MoodleRepository(
        MoodleApi(HttpClient(backends.moodle())),
        links,
        auth,
        kv,
        object : Connectivity { override val online = MutableStateFlow(true) },
        notifier,
        scope,
        forgetSignIn = { signInsForgotten++ },
    )

    suspend fun signIn(user: Map<String, JsonElement>) {
        store.save(AuthState("tok", JsonObject(user)))
        until { auth.currentUserId.value != null }
    }
}

private fun scenario(test: suspend (Backends, Phone) -> Unit) = scenarioIn { b, p, _ -> test(b, p) }

private fun scenarioIn(test: suspend (Backends, Phone, CoroutineScope) -> Unit) = runTest {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        withContext(Dispatchers.Default) {
            withTimeout(30_000) {
                val backends = Backends()
                val phone = Phone(backends, scope)
                phone.signIn(backends.user.toMap())
                phone.repo.link(MoodleLink(site = Site, token = Token, siteName = "Example U", userId = 5, fullName = "Ada Student"))
                until { phone.repo.snapshot.value != null }
                test(backends, phone, scope)
            }
        }
    } finally {
        scope.cancel()
    }
}

private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(2) }

class MoodleRepositoryTest {
    @Test fun linkingFetchesEverythingAndStoresOnlyCiphertext() = scenario { backends, phone ->
        val stored = (backends.user["moodle_link_e2e"] as JsonPrimitive).content
        assertTrue(stored.startsWith(E2ePrefix))
        assertFalse(Token in stored)

        val snap = phone.repo.snapshot.value!!
        assertEquals("Ada Student", snap.userFullName)
        // A course that ended long ago is left out.
        assertEquals(listOf(1L), snap.courses.map { it.id })
        // The action event is open; the quiz from the upcoming view is listed but not "to do"; a site event is not a deadline.
        assertEquals(listOf(11L to true, 12L to false), snap.deadlines.map { it.id to it.open })
        assertEquals("Problem set 1", snap.deadlines[0].name)
        // Ungraded items ("-") are left out; the course total is marked.
        assertEquals(listOf("Midterm", "Course total"), snap.grades.map { it.name })
        assertTrue(snap.grades.last().isCourseTotal)
        // Only the news forum is read, as plain text.
        assertEquals(listOf("Room C"), snap.announcements.map { it.message })
        assertEquals("$Site/mod/forum/discuss.php?d=41", snap.announcements[0].url)
        assertEquals(MoodleStatus.Ready, phone.repo.status.value)
    }

    @Test fun newGradesAndAnnouncementsNotifyByDefaultAndNotWhenTurnedOff() = scenario { backends, phone ->
        assertTrue(phone.repo.snapshot.value!!.notify)
        phone.repo.setNotify(false)
        backends.midterm = "9.00"
        assertTrue(phone.repo.refresh(force = true))
        assertTrue(phone.notifier.titles.isEmpty())

        phone.repo.setNotify(true)
        backends.midterm = "9.50"
        backends.announcements = listOf(41L, 42L)
        assertTrue(phone.repo.refresh(force = true))
        assertEquals(listOf("New grade: 9.50", "Room change 42"), phone.notifier.titles)
    }

    @Test fun theUsersChoicesSurviveASync() = scenario { _, phone ->
        phone.repo.setOverride(1, "")
        phone.repo.markSeen(41)
        phone.repo.setNotify(true)
        assertTrue(phone.repo.refresh(force = true))
        val snap = phone.repo.snapshot.value!!
        assertEquals(mapOf(1L to ""), snap.overrides)
        assertEquals(setOf(41L), snap.seenAnnouncements)
        assertTrue(snap.notify)
    }

    @Test fun aRevokedKeyAsksToSignInAgainAndKeepsTheLastData() = scenario { backends, phone ->
        backends.tokenValid = false
        assertFalse(phone.repo.refresh(force = true))
        assertEquals(MoodleStatus.KeyExpired, phone.repo.status.value)
        assertNotNull(phone.repo.error.value)
        assertEquals(1, phone.repo.snapshot.value?.courses?.size)
    }

    @Test fun unlinkingClearsTheKeyAndTheData() = scenario { backends, phone ->
        phone.repo.unlink()
        assertNull(phone.repo.snapshot.value)
        assertEquals(MoodleStatus.None, phone.repo.status.value)
        assertEquals("", (backends.user["moodle_link_e2e"] as? JsonPrimitive)?.content.orEmpty())
        assertNull(phone.links.moodle())
    }

    @Test fun unlinkingOnAnotherDeviceClearsTheDataHereToo() = scenario { backends, phone ->
        backends.user["moodle_link_e2e"] = JsonPrimitive("")
        phone.profileNow(backends.user.toMap())
        until { phone.repo.snapshot.value == null && phone.signInsForgotten > 0 }
        assertEquals(MoodleStatus.None, phone.repo.status.value)
    }

    @Test fun aColdStartReadsItsCacheBeforeItSyncs() = scenarioIn { backends, phone, scope ->
        phone.repo.setNotify(false)
        phone.repo.setOverride(1, "MAT101")
        val again = phone.restarted(backends, scope)
        again.signIn(backends.user.toMap())
        // Straight away, before the cached snapshot had a chance to load.
        assertTrue(again.repo.refresh(force = true))
        val snap = again.repo.snapshot.value!!
        assertFalse(snap.notify)
        assertEquals(mapOf(1L to "MAT101"), snap.overrides)
    }

    @Test fun aForumThatFailsKeepsItsAnnouncementsAndDoesNotRepeatThem() = scenario { backends, phone ->
        backends.forumDown = true
        assertTrue(phone.repo.refresh(force = true))
        assertEquals(listOf(41L), phone.repo.snapshot.value!!.announcements.map { it.id })
        backends.forumDown = false
        assertTrue(phone.repo.refresh(force = true))
        assertTrue(phone.notifier.titles.isEmpty())
    }

    @Test fun unlinkingDuringASyncDoesNotBringTheDataBack() = scenario { backends, phone ->
        coroutineScope {
            backends.hold = CompletableDeferred()
            val sync = async { phone.repo.refresh(force = true) }
            until { backends.held }
            phone.repo.unlink()
            backends.hold!!.complete(Unit)
            assertFalse(sync.await())
        }
        assertNull(phone.repo.snapshot.value)
        assertEquals(MoodleStatus.None, phone.repo.status.value)
    }

    @Test fun aSyncWhoseCallerGoesAwayIsNotLeftSyncing() = scenario { backends, phone ->
        coroutineScope {
            backends.hold = CompletableDeferred()
            val sync = launch { phone.repo.refresh(force = true) }
            until { backends.held }
            assertEquals(MoodleStatus.Syncing, phone.repo.status.value)
            sync.cancel()
            sync.join()
        }
        backends.hold!!.complete(Unit)
        assertEquals(MoodleStatus.Ready, phone.repo.status.value)
    }

    @Test fun choicesMadeDuringASyncAreKept() = scenario { backends, phone ->
        coroutineScope {
            backends.hold = CompletableDeferred()
            val sync = async { phone.repo.refresh(force = true) }
            until { backends.held }
            phone.repo.setOverride(1, "MAT101")
            phone.repo.markSeen(41)
            phone.repo.setNotify(false)
            backends.hold!!.complete(Unit)
            assertTrue(sync.await())
        }
        val snap = phone.repo.snapshot.value!!
        assertEquals(mapOf(1L to "MAT101"), snap.overrides)
        assertEquals(setOf(41L), snap.seenAnnouncements)
        assertFalse(snap.notify)
    }
}
