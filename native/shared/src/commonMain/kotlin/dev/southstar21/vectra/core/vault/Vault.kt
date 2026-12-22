package dev.southstar21.vectra.core.vault

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.data.UserKeys
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.PocketBaseException
import dev.southstar21.vectra.core.network.string
import dev.southstar21.vectra.core.platform.SecretCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive

/** Where this device stands with the account's vault key. */
internal sealed interface VaultState {
    /** Signed out, or the profile has not loaded yet. */
    data object Unknown : VaultState

    /** The account has no vault key yet: the first link saved on any device makes one. */
    data object Empty : VaultState

    /** This device holds the account's key. */
    data class Ready(val keyId: String) : VaultState

    /** The account has a key this device does not: link it from another device, or start over. */
    data object Locked : VaultState
}

/** The account has a vault key this device lacks; nothing can be sealed or opened until it is linked. */
internal class VaultLockedException : IllegalStateException("This device is not linked yet")

/**
 * The per-account vault key: made on the first device, kept wrapped by the platform keystore
 * ([SecretCipher]) under a per-user key, and handed to new devices by [Pairing]. The server only
 * ever sees its fingerprint (`vault_key_id`) and values sealed with it.
 */
internal class Vault(
    private val pb: PocketBaseClient,
    private val auth: AuthRepository,
    private val kv: KeyValueStore,
    private val cipher: SecretCipher,
    scope: CoroutineScope,
) {
    private val lock = Mutex()
    private val localKeyId = MutableStateFlow<Pair<String, String?>?>(null)
    private var memo: Triple<String, String, ByteArray>? = null

    val state: StateFlow<VaultState> = combine(auth.profile, localKeyId) { profile, local ->
        val uid = profile?.id?.ifEmpty { null } ?: return@combine VaultState.Unknown
        if (local == null || local.first != uid) return@combine VaultState.Unknown
        val accountId = profile.vaultKeyId?.ifEmpty { null }
        when {
            accountId == null -> VaultState.Empty
            accountId == local.second -> VaultState.Ready(accountId)
            else -> VaultState.Locked
        }
    }.stateIn(scope, SharingStarted.Eagerly, VaultState.Unknown)

    init {
        scope.launch {
            auth.currentUserId.collect { uid ->
                memo = null
                localKeyId.value = uid?.let { it to loadKey(it)?.let { k -> VaultCrypto.keyId(k) } }
            }
        }
    }

    private suspend fun loadKey(uid: String): ByteArray? {
        memo?.takeIf { it.first == uid }?.let { return it.third }
        val wrapped = kv.get(vaultStorageKey(uid)) ?: return null
        val key = cipher.decrypt(wrapped)?.let(::unb64)?.takeIf { it.size == VaultCrypto.KeyBytes } ?: return null
        memo = Triple(uid, VaultCrypto.keyId(key), key)
        return key
    }

    private suspend fun storeKey(uid: String, key: ByteArray) {
        kv.set(vaultStorageKey(uid), cipher.encrypt(b64(key)))
        val id = VaultCrypto.keyId(key)
        memo = Triple(uid, id, key)
        localKeyId.value = uid to id
    }

    /** The account's key as this device holds it, or null when it has none or a stale one. */
    suspend fun key(): ByteArray? = lock.withLock {
        val uid = auth.uid()
        val key = loadKey(uid) ?: return@withLock null
        // The profile's copy: reading a link must not cost a round trip each time.
        val accountId = auth.currentProfile()?.vaultKeyId?.ifEmpty { null }
        key.takeIf { accountId == VaultCrypto.keyId(it) }
    }

    /**
     * The key to seal with: this device's when it matches the account's, a new one when the account
     * has none yet. Throws [VaultLockedException] when the account's key lives on other devices only.
     * It asks the server first, and offline it fails rather than make one the account would not
     * know about.
     */
    suspend fun ensureKey(): ByteArray = lock.withLock {
        val uid = auth.uid()
        val accountId = serverKeyId(pb, uid)
        val local = loadKey(uid)
        when {
            local != null && accountId == VaultCrypto.keyId(local) -> local
            accountId != null -> throw VaultLockedException()
            else -> {
                val key = VaultCrypto.newKey()
                storeKey(uid, key)
                // The server refuses it when another device got there first (both found none a moment
                // ago): that key is the account's then, and this one is dropped.
                if (!claim(pb, auth, uid, VaultCrypto.keyId(key))) {
                    dropKey(uid)
                    throw VaultLockedException()
                }
                key
            }
        }
    }

    /**
     * The key to hand to another device: checked against the server, because the account may have
     * started over elsewhere since the profile was last read. Null when this device holds an old one.
     */
    suspend fun keyToShare(): ByteArray? = lock.withLock {
        val uid = auth.uid()
        val key = loadKey(uid) ?: return@withLock null
        key.takeIf { syncKeyId(pb, auth, uid) == VaultCrypto.keyId(it) }
    }

    /** Takes the key another device sent, once it is confirmed to be the account's. */
    suspend fun adopt(key: ByteArray): Boolean = lock.withLock {
        val uid = auth.uid()
        if (key.size != VaultCrypto.KeyBytes || serverKeyId(pb, uid) != VaultCrypto.keyId(key)) return@withLock false
        storeKey(uid, key)
        true
    }

    /** Drops this device's copy of [uid]'s key: it was removed from the account's devices. */
    suspend fun forget(uid: String) = lock.withLock { dropKey(uid) }

    private suspend fun dropKey(uid: String) {
        kv.set(vaultStorageKey(uid), null)
        if (memo?.first == uid) memo = null
        if (localKeyId.value?.first == uid) localKeyId.value = uid to null
    }

    /**
     * Starts over with a new key when no linked device is left. Links sealed with the old key can
     * no longer be opened, so they are cleared and must be linked again from their source. The
     * account takes the new key first: when that fails (offline), this device keeps the key it had.
     */
    suspend fun reset() = lock.withLock {
        val uid = auth.uid()
        val key = VaultCrypto.newKey()
        auth.updateProfile(
            mapOf(
                "vault_key_id" to JsonPrimitive(VaultCrypto.keyId(key)),
                "neptun_link_e2e" to JsonPrimitive(""),
                "moodle_link_e2e" to JsonPrimitive(""),
            ),
        )
        storeKey(uid, key)
    }

    /** Seals [plain] for [field] of the signed-in account. */
    suspend fun seal(field: String, plain: String): String = VaultCrypto.seal(ensureKey(), plain, "${auth.uid()}:$field")

    /** Opens [sealed] for [field], or null when this device cannot (not linked, or another key). */
    suspend fun open(field: String, sealed: String?): String? {
        if (sealed.isNullOrBlank()) return null
        val key = key() ?: return null
        // Tied to the account and the field, so a value can't be moved to another one.
        return VaultCrypto.open(key, sealed, "${auth.uid()}:$field")
    }
}

/** Where this device keeps [uid]'s vault key (wrapped by the platform's key store). */
private fun vaultStorageKey(uid: String) = "${UserKeys.VAULT_KEY}_$uid"

private fun AuthRepository.uid(): String = currentProfile()?.id?.ifEmpty { null } ?: error("Not authenticated")

/** The account's key id as the server has it right now (null: the account has none). */
private suspend fun serverKeyId(pb: PocketBaseClient, uid: String): String? = pb.collection("users").getOne(uid).string("vault_key_id")

/** The account's key id from the server, brought into the profile when that had an older one. */
private suspend fun syncKeyId(pb: PocketBaseClient, auth: AuthRepository, uid: String): String? {
    val id = serverKeyId(pb, uid)
    if (id != auth.currentProfile()?.vaultKeyId?.ifEmpty { null }) auth.refreshProfile()
    return id
}

/** Makes [keyId] the account's key; false when the account already has another one. */
private suspend fun claim(pb: PocketBaseClient, auth: AuthRepository, uid: String, keyId: String): Boolean = try {
    auth.updateProfile(mapOf("vault_key_id" to JsonPrimitive(keyId)))
    true
} catch (e: PocketBaseException) {
    if (e.status != 400 || syncKeyId(pb, auth, uid).let { it == null || it == keyId }) throw e
    false
}
