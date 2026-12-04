package dev.southstar21.vectra.core.vault

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.PocketBaseException
import dev.southstar21.vectra.core.network.string
import dev.southstar21.vectra.core.util.runSuspendCatching
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

/** How long a pairing code works; the server deletes the record after the same time. */
internal const val PairingLifetimeMs = 2 * 60 * 1000L

/** What a pairing QR code holds. */
internal data class PairingCode(val pairingId: String, val userId: String, val publicKey: String) {
    fun encode(): String = "$Prefix$pairingId:$userId:$publicKey"

    companion object {
        private const val Prefix = "vectra:pair:1:"

        fun parse(text: String): PairingCode? {
            if (!text.startsWith(Prefix)) return null
            val parts = text.removePrefix(Prefix).split(':')
            if (parts.size != 3 || parts.any { it.isBlank() }) return null
            return PairingCode(parts[0], parts[1], parts[2])
        }
    }
}

/** Why scanning a code went nowhere. */
internal enum class PairingProblem { NotACode, OtherAccount, Expired, NotLinked }

internal class PairingException(val problem: PairingProblem) : IllegalStateException(problem.name)

/**
 * Moves the vault key to a new device. The new device shows a code with a throwaway public key;
 * a linked device scans it, derives a shared AES key (ECDH P-256, HKDF) and drops the vault key,
 * sealed with it, into a short-lived `device_pairings` record. The public key travels by camera,
 * not through the server, so the server can only pass along what it cannot read.
 */
internal class Pairing(
    private val pb: PocketBaseClient,
    private val auth: AuthRepository,
    private val vault: Vault,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val records get() = pb.collection("device_pairings")

    /** A code on show on the new device. */
    class Offer internal constructor(val code: PairingCode, val expiresAtMs: Long, internal val mine: VaultCrypto.Ephemeral)

    /** New device: a fresh code, valid for [PairingLifetimeMs]. */
    suspend fun offer(deviceName: String): Offer {
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: error("Not authenticated")
        val mine = VaultCrypto.ephemeral()
        val record = records.create(
            JsonObject(
                mapOf(
                    "user" to JsonPrimitive(uid),
                    "device_name" to JsonPrimitive(deviceName.take(80)),
                    "new_pub" to JsonPrimitive(mine.publicKey),
                ),
            ),
        )
        val id = record.string("id") ?: error("Pairing was not created")
        return Offer(PairingCode(id, uid, mine.publicKey), nowMs() + PairingLifetimeMs, mine)
    }

    /**
     * New device: waits for a linked device to answer [offer]. True once the vault key is in;
     * false when the code ran out first.
     */
    suspend fun await(offer: Offer, pollMs: Long = 2000): Boolean {
        while (nowMs() < offer.expiresAtMs) {
            val record = try {
                records.getOne(offer.code.pairingId)
            } catch (e: PocketBaseException) {
                if (e.status == 404) return false else null
            }
            val sealed = record?.string("sealed")
            val theirs = record?.string("sender_pub")
            if (sealed != null && theirs != null) {
                val shared = VaultCrypto.pairKey(offer.mine, theirs, offer.code.pairingId)
                val key = VaultCrypto.open(shared, sealed, aad(offer.code))?.let(::unb64)
                runSuspendCatching { records.delete(offer.code.pairingId) }
                return key != null && vault.adopt(key)
            }
            delay(pollMs)
        }
        runSuspendCatching { records.delete(offer.code.pairingId) }
        return false
    }

    /** Cancels a code no one scanned. */
    suspend fun withdraw(offer: Offer) {
        runSuspendCatching { records.delete(offer.code.pairingId) }
    }

    /** What a linked device learns from a scanned code before it asks to send. */
    class Request internal constructor(val code: PairingCode, val deviceName: String)

    /** Linked device: reads the scanned [text]; throws [PairingException] when it cannot be answered. */
    suspend fun inspect(text: String): Request {
        val code = PairingCode.parse(text.trim()) ?: fail(PairingProblem.NotACode)
        val uid = auth.currentProfile()?.id?.ifEmpty { null } ?: error("Not authenticated")
        if (code.userId != uid) fail(PairingProblem.OtherAccount)
        val record = expiredWhenGone { records.getOne(code.pairingId) }
        // The code on screen is what counts; a record that disagrees with it is not answered.
        if (record.string("new_pub") != code.publicKey) fail(PairingProblem.Expired)
        return Request(code, record.string("device_name").orEmpty())
    }

    /** Linked device: seals the vault key to the new device and sends it. */
    suspend fun send(request: Request) {
        val key = vault.key() ?: fail(PairingProblem.NotLinked)
        val mine = VaultCrypto.ephemeral()
        val shared = VaultCrypto.pairKey(mine, request.code.publicKey, request.code.pairingId)
        val sealed = VaultCrypto.seal(shared, b64(key), aad(request.code))
        expiredWhenGone {
            records.update(
                request.code.pairingId,
                JsonObject(mapOf("sender_pub" to JsonPrimitive(mine.publicKey), "sealed" to JsonPrimitive(sealed))),
            )
        }
    }

    private fun fail(problem: PairingProblem): Nothing = throw PairingException(problem)

    /** A record that is gone, or no longer readable (past its expiry), means the code has expired. */
    private inline fun <T> expiredWhenGone(block: () -> T): T = try {
        block()
    } catch (e: PocketBaseException) {
        if (e.status == 404 || e.status == 403) fail(PairingProblem.Expired)
        throw e
    }

    private fun aad(code: PairingCode) = "pair:${code.pairingId}:${code.userId}"
}
