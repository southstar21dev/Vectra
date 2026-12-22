package dev.southstar21.vectra.core.vault

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.network.AuthState
import dev.southstar21.vectra.core.network.AuthStore
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.VectraJson
import dev.southstar21.vectra.core.network.createHttpClient
import dev.southstar21.vectra.core.network.json
import dev.southstar21.vectra.core.platform.NoDeviceLinking
import dev.southstar21.vectra.core.platform.PlainSecretCipher
import dev.southstar21.vectra.core.platform.PushRegistrar
import dev.southstar21.vectra.core.platform.PushToken
import dev.southstar21.vectra.features.coursetracker.FakeDataStore
import dev.southstar21.vectra.features.linking.namedDate
import dev.southstar21.vectra.navigation.DeepLinks
import dev.southstar21.vectra.navigation.LinkSheet
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private const val Uid = "user-1"

/** The devices collection and the push route, as much as LinkedDevices uses. */
private class DevicesServer {
    val rows = mutableMapOf<String, MutableMap<String, JsonElement>>()
    val pushCalls = mutableListOf<Pair<String, JsonObject>>()
    /** A proxy in front of the server answering 404 to row lookups (a deploy). */
    var proxyNotFound = false
    /** The session is no longer accepted: refreshing it fails. */
    var sessionDead = false
    private var next = 0
    private val lock = Mutex()

    private fun body(req: HttpRequestData): JsonObject =
        VectraJson.parseToJsonElement((req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject

    fun engine() = MockEngine { req ->
        val path = req.url.encodedPath
        lock.withLock {
            when {
                path == "/api/collections/users/auth-refresh" ->
                    if (sessionDead) respond("{\"message\":\"invalid\"}", HttpStatusCode.Unauthorized)
                    else json(JsonObject(mapOf("token" to JsonPrimitive("tok2"), "record" to JsonObject(mapOf("id" to JsonPrimitive(Uid))))).toString())
                proxyNotFound && path.startsWith("/api/collections/devices/records/") -> respond("<html>Not Found</html>", HttpStatusCode.NotFound)
                path == "/api/collections/devices/records" && req.method == HttpMethod.Post -> {
                    val id = "dev${next++}"
                    rows[id] = (body(req) + ("id" to JsonPrimitive(id))).toMutableMap()
                    json(JsonObject(rows.getValue(id)).toString())
                }
                path == "/api/collections/devices/records" -> json(
                    JsonObject(
                        mapOf(
                            "page" to JsonPrimitive(1),
                            "perPage" to JsonPrimitive(500),
                            "totalItems" to JsonPrimitive(rows.size),
                            "totalPages" to JsonPrimitive(1),
                            "items" to JsonArray(rows.values.map { JsonObject(it) }),
                        ),
                    ).toString(),
                )
                path.startsWith("/api/collections/devices/records/") -> {
                    val row = rows[path.substringAfterLast('/')] ?: return@MockEngine respond("{}", HttpStatusCode.NotFound)
                    if (req.method == HttpMethod.Patch) row += body(req)
                    json(JsonObject(row).toString())
                }
                path.startsWith("/api/vectra/devices/") -> route(this, req)
                else -> error("unexpected ${req.method} $path")
            }
        }
    }

    private fun route(on: MockRequestHandleScope, req: HttpRequestData): HttpResponseData {
        val (id, action) = req.url.encodedPath.removePrefix("/api/vectra/devices/").split('/')
        if (action == "sign-out") {
            rows.remove(id)
            return on.json("""{"token":"tok-after","record":{"id":"$Uid"}}""")
        }
        pushCalls += id to body(req)
        return on.respond("", HttpStatusCode.NoContent)
    }
}

private class FakePush(var current: PushToken?) : PushRegistrar {
    var stopped = false
    override fun stop() { stopped = true }
    override val isConfigured = true
    override suspend fun token(): PushToken? = current
}

private fun withDevices(
    push: PushRegistrar,
    forgotKeys: MutableList<String> = mutableListOf(),
    test: suspend (DevicesServer, LinkedDevices) -> Unit,
) = withDevicesAndAuth(push, forgotKeys) { server, devices, _ -> test(server, devices) }

private fun withDevicesAndAuth(
    push: PushRegistrar,
    forgotKeys: MutableList<String> = mutableListOf(),
    test: suspend (DevicesServer, LinkedDevices, AuthRepository) -> Unit,
) = runTest {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val server = DevicesServer()
        val kv = KeyValueStore(FakeDataStore())
        val store = AuthStore(kv, PlainSecretCipher)
        val pb = PocketBaseClient(createHttpClient(HttpClient(server.engine())), "https://pb.test", store)
        val auth = AuthRepository(pb, store, kv, scope, lazyOf(emptyList()))
        store.save(AuthState("tok", JsonObject(mapOf("id" to JsonPrimitive(Uid)))))
        test(server, LinkedDevices(pb, auth, kv, NoDeviceLinking, push, forgetVaultKey = { forgotKeys += it }), auth)
    } finally {
        scope.cancel()
    }
}

class LinkedDevicesTest {
    @Test fun checkInsStartedTogetherAddThisDeviceOnce() = withDevices(FakePush(null)) { server, devices ->
        coroutineScope { repeat(3) { launch { devices.checkIn() } } }
        assertEquals(1, server.rows.size)
        assertEquals(server.rows.keys.single(), devices.thisDeviceId())
    }

    @Test fun aDeviceRemovedElsewhereSignsOutOnItsNextCheckIn() = withDevices(FakePush(null)) { server, devices ->
        assertTrue(devices.checkIn())
        // Checked in a moment ago, so last seen is not stamped again, but the row is still looked up.
        assertTrue(devices.checkIn())
        server.rows.clear()
        assertFalse(devices.checkIn())
    }

    @Test fun aNotFoundFromAProxyOrADeadSessionDoesNotSignOut() = withDevicesAndAuth(FakePush(null)) { server, devices, auth ->
        assertTrue(devices.checkIn())
        server.proxyNotFound = true
        assertTrue(devices.checkIn())
        server.proxyNotFound = false
        // A session the server no longer accepts sees no rows: the watchdog ends it, not this.
        server.rows.clear()
        server.sessionDead = true
        assertTrue(devices.checkIn())
        assertEquals(Uid, auth.userId)
    }

    @Test fun aRowRemovedWhileSignedOutMakesTheNextSignInANewDevice() {
        val forgot = mutableListOf<String>()
        withDevicesAndAuth(FakePush(null), forgot) { server, devices, auth ->
            assertTrue(devices.checkIn())
            val old = devices.thisDeviceId()
            // The session lapsed (id kept), then the row was removed on another device.
            devices.onSessionKept(Uid)
            server.rows.clear()
            assertTrue(devices.checkIn())
            assertEquals(Uid, auth.userId)
            assertEquals(listOf(Uid), forgot)
            val new = devices.thisDeviceId()
            assertTrue(new != null && new != old)
            assertEquals(setOf(new), server.rows.keys)
            // Its new row is not carried over any more: removing it now signs out.
            server.rows.clear()
            assertFalse(devices.checkIn())
        }
    }

    @Test fun aKeptRowThatStillExistsIsUsedAgain() = withDevices(FakePush(null)) { server, devices ->
        devices.checkIn()
        val id = devices.thisDeviceId()
        devices.onSessionKept(Uid)
        assertTrue(devices.checkIn())
        assertEquals(id, devices.thisDeviceId())
        assertEquals(1, server.rows.size)
    }

    @Test fun needsLinkIsWrittenOnceAndReadBack() = withDevices(FakePush(null)) { server, devices ->
        devices.checkIn()
        val id = devices.thisDeviceId()!!
        devices.setNeedsLink(true)
        assertEquals(JsonPrimitive(true), server.rows.getValue(id)["needs_link"])
        // Unchanged: no second write.
        server.rows.getValue(id).remove("needs_link")
        devices.setNeedsLink(true)
        assertNull(server.rows.getValue(id)["needs_link"])
        devices.setNeedsLink(false)
        assertEquals(JsonPrimitive(false), server.rows.getValue(id)["needs_link"])

        server.rows["other"] = mutableMapOf("id" to JsonPrimitive("other"), "user" to JsonPrimitive(Uid), "name" to JsonPrimitive("iPad"), "needs_link" to JsonPrimitive(true))
        val list = devices.refresh()
        assertTrue(list.first { it.id == "other" }.needsLink)
        assertFalse(list.first { it.id == id }.needsLink)
        assertTrue(list.first { it.id == id }.isThis)
    }

    @Test fun thePushTokenGoesToThisDevicesRowOnlyWhenItChanges() = withDevices(FakePush(PushToken("abc", "apns", "dev.southstar21.vectra"))) { server, devices ->
        devices.syncPush()
        assertTrue(server.pushCalls.isEmpty(), "no row yet, nothing to attach it to")
        devices.checkIn()
        val id = devices.thisDeviceId()!!
        devices.syncPush()
        devices.syncPush()
        assertEquals(1, server.pushCalls.size)
        val (row, body) = server.pushCalls.single()
        assertEquals(id, row)
        assertEquals(JsonPrimitive("abc"), body["token"])
        assertEquals(JsonPrimitive("apns"), body["kind"])
        assertEquals(JsonPrimitive("dev.southstar21.vectra"), body["topic"])
    }

    @Test fun aNewTokenIsSentAgainWithoutATopicForFcm() {
        val push = FakePush(PushToken("one", "fcm"))
        withDevices(push) { server, devices ->
            devices.checkIn()
            devices.syncPush()
            push.current = PushToken("two", "fcm")
            devices.syncPush()
            assertEquals(listOf("one", "two"), server.pushCalls.map { (it.second["token"] as JsonPrimitive).content })
            assertNull(server.pushCalls.last().second["topic"])
        }
    }

    @Test fun signingAnotherDeviceOutKeepsThisOneSignedInAndSendsItsPushTokenAgain() {
        val push = FakePush(PushToken("abc", "fcm"))
        withDevicesAndAuth(push) { server, devices, auth ->
            devices.checkIn()
            devices.syncPush()
            server.rows["stolen"] = mutableMapOf("id" to JsonPrimitive("stolen"), "name" to JsonPrimitive("Unknown"))
            devices.signOutNow("stolen")
            assertFalse("stolen" in server.rows)
            assertEquals("tok-after", auth.session.value?.token)
            // Ending the sessions made the server forget every push address.
            devices.syncPush()
            assertEquals(2, server.pushCalls.size)
        }
    }

    @Test fun signingOutStopsPushesOnTheDeviceItself() {
        val push = FakePush(null)
        withDevices(push) { _, devices ->
            // No server involved: signed out offline, this is all that keeps the pushes away.
            devices.onSessionCleared()
            assertTrue(push.stopped)
        }
    }

    @Test fun onlyALinkedDeviceCountsAsOneThatCanHandTheLinksOver() = withDevices(FakePush(null)) { server, devices ->
        // Real time: the test clock would skip straight to the lookup's timeout.
        withContext(Dispatchers.Default) { lastLinked(server, devices) }
    }

    private suspend fun lastLinked(server: DevicesServer, devices: LinkedDevices) {
        devices.checkIn()
        assertTrue(devices.isLastLinked())
        server.rows["new"] = mutableMapOf("id" to JsonPrimitive("new"), "needs_link" to JsonPrimitive(true))
        assertTrue(devices.isLastLinked())
        server.rows["old"] = mutableMapOf("id" to JsonPrimitive("old"))
        assertFalse(devices.isLastLinked())
    }
}

class LinkedDeviceDateTest {
    @Test fun datesNameTheMonthAndAddTheYearOnlyWhenItDiffers() {
        val now = Instant.parse("2026-12-04T10:00:00Z")
        assertEquals("3 December", namedDate(Instant.parse("2026-12-03T09:00:00Z"), now, TimeZone.UTC))
        assertEquals("28 November 2025", namedDate(Instant.parse("2025-11-28T09:00:00Z"), now, TimeZone.UTC))
        // Late evening UTC is already the next day in Budapest.
        assertEquals("4 December", namedDate(Instant.parse("2026-12-03T23:30:00Z"), now, TimeZone.of("Europe/Budapest")))
    }
}

class LinkDeviceDeepLinkTest {
    @Test fun theSignInNotificationOpensItsSheet() {
        assertEquals(LinkSheet.NewDevice("abc123"), DeepLinks.linkSheetFor("/link-device?d=abc123"))
        assertEquals(LinkSheet.NewDevice("abc123", scan = true), DeepLinks.linkSheetFor("/link-device?d=abc123&scan=1"))
        assertEquals(LinkSheet.NewDevice("abc123", signOut = true), DeepLinks.linkSheetFor("/link-device/?d=abc123&signout=1"))
    }

    @Test fun withoutAUsableIdItOpensLinkADevice() {
        assertEquals(LinkSheet.LinkDevice, DeepLinks.linkSheetFor("/link-device"))
        assertEquals(LinkSheet.LinkDevice, DeepLinks.linkSheetFor("/link-device?d=../users"))
    }

    @Test fun otherPathsAreNotLinkSheets() {
        assertNull(DeepLinks.linkSheetFor("/schedule"))
        assertNull(DeepLinks.linkSheetFor("/link-devices?d=abc"))
    }
}
