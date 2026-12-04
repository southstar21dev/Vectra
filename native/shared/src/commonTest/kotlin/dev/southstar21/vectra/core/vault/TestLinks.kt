package dev.southstar21.vectra.core.vault

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.network.CryptoClient
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.platform.PlainSecretCipher
import kotlinx.coroutines.CoroutineScope

/** The account's links as a test harness's own server and storage hold them. */
internal fun testLinks(pb: PocketBaseClient, auth: AuthRepository, kv: KeyValueStore, scope: CoroutineScope): Links =
    Links(Vault(pb, auth, kv, PlainSecretCipher, scope), auth, CryptoClient(pb, scope))
