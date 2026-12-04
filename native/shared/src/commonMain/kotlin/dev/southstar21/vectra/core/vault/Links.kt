package dev.southstar21.vectra.core.vault

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.network.CryptoClient
import dev.southstar21.vectra.core.network.VectraJson
import dev.southstar21.vectra.core.network.isCiphertext
import dev.southstar21.vectra.core.util.runSuspendCatching
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** What linking Moodle leaves behind: the site and the key Moodle issued for the mobile service. */
@Serializable
internal data class MoodleLink(
    val site: String,
    val token: String,
    /** Moodle's private token, when the site sent one (needed to open files on some sites). */
    val privateToken: String? = null,
    val siteName: String = "",
    val userId: Long = 0,
    val fullName: String = "",
)

/** The server didn't keep a sealed link: it predates the field (an older backend). Nothing was lost. */
internal class LinkNotStoredException :
    IllegalStateException("The server can't store this link yet. Nothing was changed; try again after the next server update.")

/**
 * The account's links to outside services, sealed with the [Vault] so only linked devices can
 * read them. The Neptun link moves here from the old server-encrypted field the first time a
 * device that can seal reads it.
 */
internal class Links(private val vault: Vault, private val auth: AuthRepository, private val crypto: CryptoClient) {
    private val migrating = Mutex()

    /** The Neptun calendar URL, or null when there is none or this device cannot open it. */
    suspend fun neptunUrl(): String? {
        val profile = auth.currentProfile() ?: return null
        profile.neptunLinkE2e?.ifBlank { null }?.let { return vault.open(NEPTUN, it) }
        val legacy = profile.neptunIcsUrl?.trim()?.ifEmpty { null } ?: return null
        val url = crypto.decryptUrl(legacy)?.takeUnless(::isCiphertext)?.ifBlank { null } ?: return null
        runSuspendCatching { moveNeptun(url) }
        return url
    }

    /** Seals the old link into the new field and drops the copy the server could read. */
    private suspend fun moveNeptun(url: String) = migrating.withLock {
        if (!auth.currentProfile()?.neptunLinkE2e.isNullOrBlank()) return@withLock
        // A device that is not linked yet leaves the move to one that is.
        val sealed = try {
            vault.seal(NEPTUN, url)
        } catch (_: VaultLockedException) {
            return@withLock
        }
        // The old field goes only once the server has kept the new one.
        writeSealed(NEPTUN, sealed)
        auth.updateProfile(mapOf(LEGACY_NEPTUN to JsonNull))
    }

    val vaultState: StateFlow<VaultState> get() = vault.state

    /** Saves (sealed) or, with null, removes the Neptun link, with any [extra] profile fields. */
    suspend fun setNeptunUrl(url: String?, extra: Map<String, JsonElement> = emptyMap()) {
        val value = url?.trim()?.ifEmpty { null }?.let { vault.seal(NEPTUN, it) }.orEmpty()
        if (value.isNotEmpty()) writeSealed(NEPTUN, value)
        auth.updateProfile(mapOf(NEPTUN to JsonPrimitive(value), LEGACY_NEPTUN to JsonNull) + extra)
    }

    /** The Moodle link, or null when there is none or this device cannot open it. */
    suspend fun moodle(): MoodleLink? {
        val sealed = auth.currentProfile()?.moodleLinkE2e?.ifBlank { null } ?: return null
        val plain = vault.open(MOODLE, sealed) ?: return null
        return runCatching { VectraJson.decodeFromString(MoodleLink.serializer(), plain) }.getOrNull()
    }

    suspend fun setMoodle(link: MoodleLink?) {
        val value = link?.let { vault.seal(MOODLE, VectraJson.encodeToString(MoodleLink.serializer(), it)) }.orEmpty()
        if (value.isNotEmpty()) writeSealed(MOODLE, value) else auth.updateProfile(mapOf(MOODLE to JsonPrimitive(value)))
    }

    /**
     * Writes a sealed [value] to [field] and checks the server kept it: a server older than the
     * field drops it without an error, and nothing that depends on it may go ahead then.
     */
    private suspend fun writeSealed(field: String, value: String) {
        auth.updateProfile(mapOf(field to JsonPrimitive(value)))
        val profile = auth.currentProfile()
        val stored = when (field) {
            NEPTUN -> profile?.neptunLinkE2e
            MOODLE -> profile?.moodleLinkE2e
            else -> null
        }
        if (stored != value) throw LinkNotStoredException()
    }

    companion object {
        const val NEPTUN = "neptun_link_e2e"
        const val MOODLE = "moodle_link_e2e"
        const val LEGACY_NEPTUN = "neptun_ics_url"
    }
}
