package dev.southstar21.vectra.core.vault

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.auth.SessionListener
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.data.UserKeys
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.PocketBaseException
import dev.southstar21.vectra.core.network.RecordService
import dev.southstar21.vectra.core.network.pbString
import dev.southstar21.vectra.core.network.string
import dev.southstar21.vectra.core.platform.DeviceLinking
import dev.southstar21.vectra.core.platform.NoPush
import dev.southstar21.vectra.core.platform.PushRegistrar
import io.ktor.http.HttpMethod
import dev.southstar21.vectra.core.util.runSuspendCatching
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlin.time.Clock
import kotlin.time.Instant

/** One row of Settings, Linked devices. */
internal data class LinkedDevice(
    val id: String,
    val name: String,
    val platform: String,
    val lastSeen: Instant?,
    val created: Instant?,
    val isThis: Boolean,
    /** Signed in without the account's links yet: another device can hand them over. */
    val needsLink: Boolean = false,
)

/**
 * The account's devices. Each device adds itself once (its row id kept per user), refreshes its
 * last-seen stamp at most daily, and finds out it was removed when its row is gone: it then
 * signs out, which wipes the vault key and every link on it.
 */
internal class LinkedDevices(
    private val pb: PocketBaseClient,
    private val auth: AuthRepository,
    private val kv: KeyValueStore,
    private val platform: DeviceLinking,
    private val push: PushRegistrar = NoPush,
    /** Drops this device's copy of the account's vault key (a removed device keeps nothing). */
    private val forgetVaultKey: suspend (uid: String) -> Unit = {},
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : SessionListener {
    private val records get() = pb.collection("devices")
    private val _devices = MutableStateFlow<List<LinkedDevice>?>(null)
    val devices: StateFlow<List<LinkedDevice>?> = _devices.asStateFlow()

    /** Keeps check-ins one at a time: two at once on sign-in would each add a row for this device. */
    private val checkInLock = Mutex()

    /**
     * Run when the app comes to the foreground while signed in and online. Signs out (and returns
     * false) when this device was removed from another one. The row is looked up on every run, so
     * a removed device notices on its next open; last seen is only stamped every [CheckMs].
     */
    suspend fun checkIn(): Boolean = checkInLock.withLock {
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: return true
        val stored = kv.get(key(uid))?.let { parseStored(it) }
        if (stored == null) {
            register(uid)
            // A list already on screen shows this device as soon as it is added.
            if (_devices.value != null) runSuspendCatching { refresh() }
            return true
        }
        try {
            if (nowMs() - stored.checkedAt < CheckMs) {
                records.getOne(stored.id)
                if (stored.carried) kv.set(key(uid), "${stored.id}|${stored.checkedAt}")
            } else {
                records.update(stored.id, JsonObject(mapOf("last_seen" to JsonPrimitive(Instant.fromEpochMilliseconds(nowMs()).toString()))))
                kv.set(key(uid), "${stored.id}|${nowMs()}")
                // The server drops a push address by itself (a dead token, a password change), so it is
                // sent again with every stamp rather than only when it changes here.
                kv.set(pushKey(uid), "")
            }
        } catch (e: PocketBaseException) {
            if (e.status != 404 || !isGone(auth, records, uid, stored.id)) return true
            if (stored.carried) {
                // Removed while this device was signed out: the new sign-in makes it a new device,
                // without the account's key, rather than signing it straight out again.
                forgetVaultKey(uid)
                kv.set(key(uid), null)
                register(uid)
                return true
            }
            // Removed on another device: this one keeps nothing of the account, but uploads what it can first.
            auth.flushPendingWrites()
            auth.signOut()
            return false
        }
        true
    }

    private suspend fun register(uid: String) {
        val record = records.create(
            JsonObject(
                mapOf(
                    "user" to JsonPrimitive(uid),
                    "name" to JsonPrimitive(platform.deviceName.take(80)),
                    "platform" to JsonPrimitive(platform.devicePlatform),
                    "last_seen" to JsonPrimitive(Instant.fromEpochMilliseconds(nowMs()).toString()),
                ),
            ),
        )
        record.string("id")?.let { kv.set(key(uid), "$it|${nowMs()}") }
        // A new row starts without needs_link or a push address: the next sync writes both.
        kv.set(needsKey(uid), "")
        kv.set(pushKey(uid), "")
    }

    suspend fun refresh(): List<LinkedDevice> {
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: return emptyList()
        val mine = kv.get(key(uid))?.let { parseStored(it) }?.id
        val list = records.getFullList(filter = "user = ${pbString(uid)}", sort = "-last_seen").map { row ->
            val id = row.string("id").orEmpty()
            LinkedDevice(
                id = id,
                name = row.string("name").orEmpty(),
                platform = row.string("platform").orEmpty(),
                lastSeen = row.string("last_seen")?.let(::parseStamp),
                created = row.string("created_at")?.let(::parseStamp),
                isThis = id == mine,
                needsLink = row["needs_link"]?.let { (it as? JsonPrimitive)?.booleanOrNull } == true,
            )
        }.sortedByDescending { it.isThis }
        _devices.value = list
        return list
    }

    /**
     * Marks this device as waiting for its links (true) or as linked (false). The server tells the
     * account's other devices when one starts waiting, so they can offer to hand the links over.
     */
    suspend fun setNeedsLink(needs: Boolean) {
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: return
        val id = kv.get(key(uid))?.let { parseStored(it) }?.id ?: return
        if (kv.get(needsKey(uid)) == needs.toString()) return
        records.update(id, JsonObject(mapOf("needs_link" to JsonPrimitive(needs))))
        kv.set(needsKey(uid), needs.toString())
    }

    /**
     * Stores where this device gets its pushes on its row, when it changed since the last time
     * (the server sends new sign-ins there). Builds without push send nothing.
     */
    suspend fun syncPush() {
        if (!push.isConfigured) return
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: return
        val id = kv.get(key(uid))?.let { parseStored(it) }?.id ?: return
        push.start()
        val token = push.token() ?: return
        val sent = "$id|${token.kind}|${token.topic.orEmpty()}|${token.token}"
        if (kv.get(pushKey(uid)) == sent) return
        pb.send(
            "/api/vectra/devices/$id/push",
            HttpMethod.Post,
            buildJsonObject {
                put("token", JsonPrimitive(token.token))
                put("kind", JsonPrimitive(token.kind))
                token.topic?.let { put("topic", JsonPrimitive(it)) }
            },
        )
        kv.set(pushKey(uid), sent)
    }

    /** This device's row id, once it has registered. */
    suspend fun thisDeviceId(): String? {
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: return null
        return kv.get(key(uid))?.let { parseStored(it) }?.id
    }

    /** Removes another device: it signs out the next time it opens or comes back to the foreground. */
    suspend fun remove(id: String) {
        records.delete(id)
        _devices.value = _devices.value?.filterNot { it.id == id }
    }

    /**
     * Ends another device's session at once, for a sign-in that wasn't the user's. The server ends
     * every session of the account with it and answers with a new one for this device; the user's
     * other devices ask to sign in again and keep their data.
     */
    suspend fun signOutNow(id: String) {
        val res = pb.send("/api/vectra/devices/$id/sign-out", HttpMethod.Post, buildJsonObject {}) as? JsonObject
        val token = res?.string("token") ?: error("No new session")
        auth.adoptSession(token, res["record"] as? JsonObject ?: error("No new session"))
        // The server forgot every push address along with the sessions.
        auth.currentProfile()?.id?.let { kv.set(pushKey(it), "") }
        _devices.value = _devices.value?.filterNot { it.id == id }
    }

    /** An explicit sign-out takes this device off the list; signing in again adds it back. */
    override suspend fun beforeSignOut() {
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: return
        val id = kv.get(key(uid))?.let { parseStored(it) }?.id ?: return
        runSuspendCatching { records.delete(id) }
    }

    override suspend fun onSessionCleared() {
        _devices.value = null
        // On the device itself: signed out offline, the row stays and the server would keep sending here.
        push.stop()
    }

    /**
     * The session lapsed, so the row id stays for the next sign-in (no second row for this
     * device), marked as carried over: the row may be removed before then.
     */
    override suspend fun onSessionKept(userId: String) {
        val stored = kv.get(key(userId))?.let { parseStored(it) } ?: return
        kv.set(key(userId), "${stored.id}|${stored.checkedAt}|$CarriedMark")
    }

    private companion object {
        /** How often a device stamps last seen on its row. */
        const val CheckMs = 60L * 60 * 1000
    }
}

/** Where this device's row id and last check-in are kept, per account. */
private fun key(uid: String) = "${UserKeys.DEVICE_ID}_$uid"

/** The needs_link value last written for this device. */
private fun needsKey(uid: String) = "${UserKeys.DEVICE_ID}_needs_$uid"

/** The push address last sent for this device. */
private fun pushKey(uid: String) = "${UserKeys.DEVICE_ID}_push_$uid"

/** This device's row id, when it last checked in, and whether the id outlived a lapsed session. */
private data class StoredDevice(val id: String, val checkedAt: Long, val carried: Boolean)

private const val CarriedMark = "kept"

private fun parseStored(value: String): StoredDevice? {
    val parts = value.split('|')
    val id = parts[0].ifBlank { return null }
    return StoredDevice(id, parts.getOrNull(1)?.toLongOrNull() ?: 0L, parts.getOrNull(2) == CarriedMark)
}

private fun parseStamp(stamp: String): Instant? =
    runCatching { Instant.parse(stamp) }.getOrNull() ?: runCatching { Instant.parse(stamp.replace(' ', 'T')) }.getOrNull()

/**
 * A 404 alone does not prove the row is gone: a proxy answers 404 during a deploy, and a session
 * the server no longer accepts is served as a guest, which cannot see the row either. It is gone
 * when the session still refreshes and the account's own list of devices lacks it.
 */
private suspend fun isGone(auth: AuthRepository, records: RecordService, uid: String, id: String): Boolean = runSuspendCatching {
    auth.refreshToken() != null &&
        records.getFullList(filter = "user = ${pbString(uid)}").none { it.string("id") == id }
}.getOrDefault(false)

/**
 * Whether no other device can hand over the account's links, so signing out here loses them. The
 * last list seen counts when the server can't be asked; without one, it counts as the only one.
 */
internal suspend fun LinkedDevices.isLastLinked(): Boolean {
    val list = withTimeoutOrNull(4_000) { runSuspendCatching { refresh() }.getOrNull() } ?: devices.value.orEmpty()
    return list.none { !it.isThis && !it.needsLink }
}
