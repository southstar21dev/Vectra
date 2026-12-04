package dev.southstar21.vectra.core.auth

import dev.southstar21.vectra.core.network.obj
import dev.southstar21.vectra.core.network.string
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The users auth record. */
internal data class Profile(
    val id: String,
    val email: String?,
    val fullName: String?,
    val avatarUrl: String?,
    val appearance: JsonElement?,
    /** Encrypted at rest (vc3:…); decrypt before use. */
    val neptunIcsUrl: String?,
    val neptunLastSync: String?,
    /** The Neptun link sealed with the account's vault key (e2e1:…); only a linked device can open it. */
    val neptunLinkE2e: String? = null,
    /** The Moodle site and key, sealed like [neptunLinkE2e]. */
    val moodleLinkE2e: String? = null,
    /** Fingerprint of the account's vault key; empty while the account has none. */
    val vaultKeyId: String? = null,
    val preferences: JsonObject?,
    val raw: JsonObject,
) {
    val displayName: String get() = fullName?.takeIf { it.isNotBlank() } ?: email?.substringBefore('@') ?: "there"
    /** Whether the account has a Neptun link, sealed or still in the old server-encrypted field. */
    val hasNeptunLink: Boolean get() = !neptunLinkE2e.isNullOrBlank() || !neptunIcsUrl.isNullOrBlank()
    val hasMoodleLink: Boolean get() = !moodleLinkE2e.isNullOrBlank()
    val initial: Char get() = (fullName?.takeIf { it.isNotBlank() } ?: email ?: "U").first().uppercaseChar()

    companion object {
        fun from(record: JsonObject) = Profile(
            id = record.string("id").orEmpty(),
            email = record.string("email"),
            fullName = record.string("full_name"),
            avatarUrl = record.string("avatar_url"),
            appearance = record["appearance"],
            neptunIcsUrl = record.string("neptun_ics_url"),
            neptunLastSync = record.string("neptun_last_sync"),
            neptunLinkE2e = record.string("neptun_link_e2e"),
            moodleLinkE2e = record.string("moodle_link_e2e"),
            vaultKeyId = record.string("vault_key_id"),
            preferences = record.obj("preferences"),
            raw = record,
        )
    }
}
