package dev.southstar21.vectra.core.vault

import dev.whyoleg.cryptography.BinarySize.Companion.bits
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.CryptographySystem
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import dev.whyoleg.cryptography.algorithms.HKDF
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlin.io.encoding.Base64

/** Sealed values start with this; anything else is not ours to open. */
internal const val E2ePrefix = "e2e1:"

private val B64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

internal fun b64(bytes: ByteArray): String = B64.encode(bytes)
internal fun unb64(text: String): ByteArray? = runCatching { B64.decode(text) }.getOrNull()

/**
 * The end-to-end crypto behind the vault: one random 256-bit key per account seals each link
 * with AES-GCM, and a new device receives that key over an ECDH (P-256) handshake. Nothing here
 * touches the network or storage.
 */
internal object VaultCrypto {
    private val provider get() = CryptographyProvider.Default
    private val gcm get() = provider.get(AES.GCM)
    private val ecdh get() = provider.get(ECDH)

    const val KeyBytes = 32
    private const val PairInfo = "vectra-pair-v2"
    private const val KeyIdLabel = "vectra-vault-id"

    fun newKey(): ByteArray = CryptographySystem.getDefaultRandom().nextBytes(KeyBytes)

    /** A fingerprint of [key] the server may keep, so a device can tell it holds the wrong key or none. */
    suspend fun keyId(key: ByteArray): String =
        provider.get(SHA256).hasher().hash(KeyIdLabel.encodeToByteArray() + key).copyOf(16).toHex()

    /** `e2e1:` + base64url(iv ‖ ciphertext ‖ tag), bound to [aad]. */
    suspend fun seal(key: ByteArray, plain: String, aad: String): String {
        val k = gcm.keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, key)
        return E2ePrefix + b64(k.cipher().encrypt(plain.encodeToByteArray(), aad.encodeToByteArray()))
    }

    /** The plain text, or null when [sealed] is not ours, was made with another key or another [aad]. */
    suspend fun open(key: ByteArray, sealed: String, aad: String): String? {
        if (!sealed.startsWith(E2ePrefix)) return null
        val bytes = unb64(sealed.removePrefix(E2ePrefix)) ?: return null
        return runCatching {
            val k = gcm.keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, key)
            k.cipher().decrypt(bytes, aad.encodeToByteArray()).decodeToString()
        }.getOrNull()
    }

    /** One side of a pairing: a throwaway key pair, its public half as base64url (uncompressed point). */
    class Ephemeral internal constructor(internal val pair: ECDH.KeyPair, val publicKey: String)

    suspend fun ephemeral(): Ephemeral {
        val pair = ecdh.keyPairGenerator(EC.Curve.P256).generateKey()
        return Ephemeral(pair, b64(pair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW)))
    }

    /** The AES key both sides of a pairing derive from [code]'s secret, their own [mine] and the [theirs] public key. */
    suspend fun pairKey(mine: Ephemeral, theirs: String, code: PairingCode): ByteArray {
        val peer = ecdh.publicKeyDecoder(EC.Curve.P256)
            .decodeFromByteArray(EC.PublicKey.Format.RAW, unb64(theirs) ?: error("Bad public key"))
        val shared = mine.pair.privateKey.sharedSecretGenerator().generateSharedSecretToByteArray(peer)
        return provider.get(HKDF)
            .secretDerivation(SHA256, 256.bits, salt = code.pairingId.encodeToByteArray(), info = PairInfo.encodeToByteArray())
            .deriveSecretToByteArray(shared + code.secret.encodeToByteArray())
    }

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}
