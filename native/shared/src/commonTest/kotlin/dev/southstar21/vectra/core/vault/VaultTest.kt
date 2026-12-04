package dev.southstar21.vectra.core.vault

import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.network.AuthState
import dev.southstar21.vectra.core.network.AuthStore
import dev.southstar21.vectra.core.network.CryptoClient
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.VectraJson
import dev.southstar21.vectra.core.network.createHttpClient
import dev.southstar21.vectra.core.network.json
import dev.southstar21.vectra.core.platform.PlainSecretCipher
import dev.southstar21.vectra.features.coursetracker.FakeDataStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val Owner = "user-1"
private const val NeptunFeed = "https://neptun.example/feed.ics"

/** The account's server: its users row and the pairing records, shared by every simulated device. */
private class FakeServer {
    val user = mutableMapOf<String, kotlinx.serialization.json.JsonElement>("id" to JsonPrimitive(Owner))
    val pairings = mutableMapOf<String, MutableMap<String, kotlinx.serialization.json.JsonElement>>()
    private var nextId = 0

    /** A server from before the new fields: PocketBase drops fields it does not know, without an error. */
    var oldSchema = false

    /** The users row refuses every change (the device is offline, or the server is down). */
    var refuseUpdates = false
    private val newFields = setOf("neptun_link_e2e", "moodle_link_e2e", "vault_key_id")
    private val lock = Mutex()

    private fun body(req: HttpRequestData): JsonObject =
        VectraJson.parseToJsonElement((req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject

    fun engine() = MockEngine { req ->
        val path = req.url.encodedPath
        lock.withLock {
            when {
                path == "/api/vectra/crypto" -> {
                    val b = body(req)
                    val values = (b.getValue("values") as JsonArray).map { (it as JsonPrimitive).content }
                    json(JsonObject(mapOf("values" to JsonArray(values.map { JsonPrimitive(it.removePrefix("vc3:")) }))).toString())
                }
                path == "/api/collections/users/records/$Owner" && req.method == HttpMethod.Patch -> {
                    check(!refuseUpdates) { "offline" }
                    user += body(req).filterKeys { !oldSchema || it !in newFields }
                    json(JsonObject(user).toString())
                }
                path == "/api/collections/users/records/$Owner" -> json(JsonObject(user).toString())
                path == "/api/collections/device_pairings/records" && req.method == HttpMethod.Post -> {
                    val id = "pair${nextId++}"
                    pairings[id] = (body(req) + ("id" to JsonPrimitive(id))).toMutableMap()
                    json(JsonObject(pairings.getValue(id)).toString())
                }
                path.startsWith("/api/collections/device_pairings/records/") -> {
                    val id = path.substringAfterLast('/')
                    val row = pairings[id] ?: return@MockEngine respond("{}", HttpStatusCode.NotFound)
                    when (req.method) {
                        HttpMethod.Patch -> { row += body(req); json(JsonObject(row).toString()) }
                        HttpMethod.Delete -> { pairings.remove(id); respond("", HttpStatusCode.NoContent) }
                        else -> json(JsonObject(row).toString())
                    }
                }
                else -> error("unexpected ${req.method} $path")
            }
        }
    }

    fun field(name: String): String? = (user[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.ifEmpty { null }
}

/** One phone or tablet signed in to the account: its own storage, the shared server. */
private class Device(private val server: FakeServer, scope: CoroutineScope) {
    private val kv = KeyValueStore(FakeDataStore())
    private val store = AuthStore(kv, PlainSecretCipher)
    private val pb = PocketBaseClient(createHttpClient(HttpClient(server.engine())), "https://pb.test", store)
    val auth = AuthRepository(pb, store, kv, scope, lazyOf(emptyList()))
    val vault = Vault(pb, auth, kv, PlainSecretCipher, scope)
    val links = Links(vault, auth, CryptoClient(pb, scope))
    val pairing = Pairing(pb, auth, vault)

    suspend fun signIn() {
        store.save(AuthState("tok", JsonObject(server.user.toMap())))
        until { vault.state.value != VaultState.Unknown }
    }
}

private fun scenario(test: suspend Scope.() -> Unit) = runTest {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        withContext(Dispatchers.Default) { withTimeout(30_000) { Scope(FakeServer(), scope).test() } }
    } finally {
        scope.cancel()
    }
}

private class Scope(val server: FakeServer, val scope: CoroutineScope) {
    suspend fun device(): Device = Device(server, scope).also { it.signIn() }
}

private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(2) }

class VaultCryptoTest {
    @Test fun sealedTextOpensWithTheSameKeyAndLabel() = runTest {
        val key = VaultCrypto.newKey()
        val sealed = VaultCrypto.seal(key, NeptunFeed, "u:neptun")
        assertTrue(sealed.startsWith(E2ePrefix))
        assertFalse(NeptunFeed in sealed)
        assertEquals(NeptunFeed, VaultCrypto.open(key, sealed, "u:neptun"))
    }

    @Test fun anotherKeyAnotherFieldOrAnotherAccountCannotOpenIt() = runTest {
        val key = VaultCrypto.newKey()
        val sealed = VaultCrypto.seal(key, NeptunFeed, "u:neptun")
        assertNull(VaultCrypto.open(VaultCrypto.newKey(), sealed, "u:neptun"))
        assertNull(VaultCrypto.open(key, sealed, "u:moodle"))
        assertNull(VaultCrypto.open(key, sealed, "other:neptun"))
        assertNull(VaultCrypto.open(key, "vc3:abc", "u:neptun"))
        // One bit of the ciphertext flipped (rewriting base64 text could leave the bytes as they were).
        val tampered = unb64(sealed.removePrefix(E2ePrefix))!!.also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertNull(VaultCrypto.open(key, E2ePrefix + b64(tampered), "u:neptun"))
    }

    @Test fun sealingTwiceGivesDifferentText() = runTest {
        val key = VaultCrypto.newKey()
        assertNotEquals(VaultCrypto.seal(key, "x", "a"), VaultCrypto.seal(key, "x", "a"))
    }

    @Test fun keyIdIsStableLowercaseHexAndDiffersPerKey() = runTest {
        val key = VaultCrypto.newKey()
        val id = VaultCrypto.keyId(key)
        assertEquals(32, id.length)
        assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(id, VaultCrypto.keyId(key.copyOf()))
        assertNotEquals(id, VaultCrypto.keyId(VaultCrypto.newKey()))
    }

    @Test fun bothSidesOfAPairingDeriveTheSameKey() = runTest {
        val a = VaultCrypto.ephemeral()
        val b = VaultCrypto.ephemeral()
        val ab = VaultCrypto.pairKey(a, b.publicKey, "pair1")
        assertTrue(ab.contentEquals(VaultCrypto.pairKey(b, a.publicKey, "pair1")))
        assertFalse(ab.contentEquals(VaultCrypto.pairKey(b, a.publicKey, "pair2")))
        assertFalse(ab.contentEquals(VaultCrypto.pairKey(VaultCrypto.ephemeral(), a.publicKey, "pair1")))
    }

    @Test fun pairingCodesRoundTripAndRejectOtherText() {
        val code = PairingCode("abc123", Owner, "pubKEY_-x")
        assertEquals(code, PairingCode.parse(code.encode()))
        assertNull(PairingCode.parse("https://example.com"))
        assertNull(PairingCode.parse("vectra:pair:1:a:b"))
        assertNull(PairingCode.parse("vectra:pair:1:a::c"))
    }
}

class VaultTest {
    @Test fun theFirstLinkMakesTheKeyAndTheServerOnlySeesCiphertext() = scenario {
        val phone = device()
        assertEquals(VaultState.Empty, phone.vault.state.value)
        phone.links.setNeptunUrl(NeptunFeed)
        val stored = server.field("neptun_link_e2e")!!
        assertTrue(stored.startsWith(E2ePrefix))
        assertFalse(NeptunFeed in stored)
        assertNull(server.field("neptun_ics_url"))
        until { phone.vault.state.value is VaultState.Ready }
        assertEquals(NeptunFeed, phone.links.neptunUrl())
    }

    @Test fun aSecondDeviceIsLockedUntilPairedThenReadsTheLinks() = scenario {
        val phone = device()
        phone.links.setNeptunUrl(NeptunFeed)
        phone.links.setMoodle(MoodleLink(site = "https://moodle.example", token = "tok123", siteName = "Example"))

        val tablet = device()
        assertEquals(VaultState.Locked, tablet.vault.state.value)
        assertNull(tablet.links.neptunUrl())
        assertFailsWith<VaultLockedException> { tablet.links.setNeptunUrl("https://other") }

        val offer = tablet.pairing.offer("iPad")
        val waiting = scope.async { tablet.pairing.await(offer, pollMs = 20) }
        val request = phone.pairing.inspect(offer.code.encode())
        assertEquals("iPad", request.deviceName)
        phone.pairing.send(request)
        assertTrue(waiting.await())

        until { tablet.vault.state.value is VaultState.Ready }
        assertEquals(NeptunFeed, tablet.links.neptunUrl())
        assertEquals("tok123", tablet.links.moodle()?.token)
        // The record is gone once the key is in.
        assertTrue(server.pairings.isEmpty())
    }

    @Test fun whatTheServerRelaysCannotOpenTheVaultKey() = scenario {
        val phone = device()
        phone.links.setNeptunUrl(NeptunFeed)
        val tablet = device()
        val offer = tablet.pairing.offer("iPad")
        phone.pairing.send(phone.pairing.inspect(offer.code.encode()))
        val row = server.pairings.getValue(offer.code.pairingId)
        val sealed = (row.getValue("sealed") as JsonPrimitive).content
        val senderPub = (row.getValue("sender_pub") as JsonPrimitive).content
        // Someone with the record but not the new device's private key derives a different key.
        val eavesdropper = VaultCrypto.ephemeral()
        val guess = VaultCrypto.pairKey(eavesdropper, senderPub, offer.code.pairingId)
        assertNull(VaultCrypto.open(guess, sealed, "pair:${offer.code.pairingId}:$Owner"))
    }

    @Test fun aCodeWhoseRecordWasSwappedIsNotAnswered() = scenario {
        val phone = device()
        phone.links.setNeptunUrl(NeptunFeed)
        val tablet = device()
        val offer = tablet.pairing.offer("iPad")
        server.pairings.getValue(offer.code.pairingId)["new_pub"] = JsonPrimitive(VaultCrypto.ephemeral().publicKey)
        val e = assertFailsWith<PairingException> { phone.pairing.inspect(offer.code.encode()) }
        assertEquals(PairingProblem.Expired, e.problem)
    }

    @Test fun anotherAccountsCodeIsRefusedBeforeAnythingIsSent() = scenario {
        val phone = device()
        phone.links.setNeptunUrl(NeptunFeed)
        val foreign = PairingCode("pairX", "someone-else", VaultCrypto.ephemeral().publicKey).encode()
        assertEquals(PairingProblem.OtherAccount, assertFailsWith<PairingException> { phone.pairing.inspect(foreign) }.problem)
        assertEquals(PairingProblem.NotACode, assertFailsWith<PairingException> { phone.pairing.inspect("hello") }.problem)
    }

    @Test fun anExpiredCodeEndsTheWait() = scenario {
        val tablet = device()
        val offer = tablet.pairing.offer("iPad")
        server.pairings.clear()
        assertFalse(tablet.pairing.await(offer, pollMs = 20))
    }

    @Test fun theOldServerEncryptedLinkMovesIntoTheVaultOnFirstRead() = scenario {
        server.user["neptun_ics_url"] = JsonPrimitive("vc3:$NeptunFeed")
        val phone = device()
        assertEquals(NeptunFeed, phone.links.neptunUrl())
        assertTrue(server.field("neptun_link_e2e")!!.startsWith(E2ePrefix))
        assertNull(server.field("neptun_ics_url"))
        assertTrue(server.field("vault_key_id")!!.isNotEmpty())
    }

    @Test fun anOlderServerKeepsTheOldLinkAndRefusesNewOnes() = scenario {
        server.oldSchema = true
        server.user["neptun_ics_url"] = JsonPrimitive("vc3:$NeptunFeed")
        val phone = device()
        // The link still reads, and the copy the server dropped never costs the old one.
        assertEquals(NeptunFeed, phone.links.neptunUrl())
        assertEquals("vc3:$NeptunFeed", server.field("neptun_ics_url"))
        assertFailsWith<LinkNotStoredException> { phone.links.setNeptunUrl("https://neptun.example/other.ics") }
        assertEquals("vc3:$NeptunFeed", server.field("neptun_ics_url"))
        assertFailsWith<LinkNotStoredException> { phone.links.setMoodle(MoodleLink(site = "https://moodle.example", token = "t")) }
        assertNull(phone.links.moodle())
    }

    @Test fun aLockedDeviceReadsTheOldLinkWithoutMovingIt() = scenario {
        // Another device already made the account's key, but has not moved the link yet.
        server.user["vault_key_id"] = JsonPrimitive(VaultCrypto.keyId(VaultCrypto.newKey()))
        server.user["neptun_ics_url"] = JsonPrimitive("vc3:$NeptunFeed")
        val tablet = device()
        assertEquals(VaultState.Locked, tablet.vault.state.value)
        assertEquals(NeptunFeed, tablet.links.neptunUrl())
        assertEquals("vc3:$NeptunFeed", server.field("neptun_ics_url"))
        assertNull(server.field("neptun_link_e2e"))
    }

    @Test fun startingOverMakesANewKeyAndClearsLinksNobodyCanOpen() = scenario {
        val phone = device()
        phone.links.setNeptunUrl(NeptunFeed)
        val oldId = server.field("vault_key_id")
        val tablet = device()
        tablet.vault.reset()
        assertNotEquals(oldId, server.field("vault_key_id"))
        assertNull(server.field("neptun_link_e2e"))
        until { tablet.vault.state.value is VaultState.Ready }
        tablet.links.setNeptunUrl(NeptunFeed)
        assertEquals(NeptunFeed, tablet.links.neptunUrl())
    }

    @Test fun startingOverThatTheServerRefusesKeepsTheKeyThisDeviceHad() = scenario {
        val phone = device()
        phone.links.setNeptunUrl(NeptunFeed)
        val oldId = server.field("vault_key_id")
        server.refuseUpdates = true
        assertFails { phone.vault.reset() }
        assertEquals(oldId, server.field("vault_key_id"))
        assertEquals(VaultState.Ready(oldId!!), phone.vault.state.value)
        assertEquals(NeptunFeed, phone.links.neptunUrl())
    }
}
