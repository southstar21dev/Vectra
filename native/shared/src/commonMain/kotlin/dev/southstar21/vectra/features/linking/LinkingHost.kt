package dev.southstar21.vectra.features.linking

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.data.UserKeys
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.vault.VaultState
import dev.southstar21.vectra.navigation.AppNavigator
import dev.southstar21.vectra.navigation.LinkSheet
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** Accounts this process already offered to link (the sheet shows once per sign-in, then lives in Settings). */
private val offered = mutableSetOf<String>()

/** A device that waits this long for its links is no longer offered on the others. */
private val NewDeviceWindow = 1.days

/**
 * While signed in: the device checks in (registers, stamps last seen, and signs out when it was
 * removed elsewhere) and says whether it still waits for its links. A device that is not linked
 * yet is offered the "Bring your data over" sheet once; a linked one offers to link a device of
 * the account that waits.
 */
@Composable
internal fun LinkingHost(graph: AppGraph, navigator: AppNavigator) {
    val uid by graph.auth.currentUserId.collectAsStateWithLifecycle()
    val online by graph.connectivity.online.collectAsStateWithLifecycle()
    val vaultState by graph.vault.state.collectAsStateWithLifecycle()

    suspend fun sync() {
        if (graph.auth.currentUserId.value == null || !graph.connectivity.online.value) return
        runSuspendCatching { graph.linkedDevices.checkIn() }
        runSuspendCatching { graph.linkedDevices.syncPush() }
        when (graph.vault.state.value) {
            is VaultState.Locked -> runSuspendCatching { graph.linkedDevices.setNeedsLink(true) }
            is VaultState.Ready, is VaultState.Empty -> {
                runSuspendCatching { graph.linkedDevices.setNeedsLink(false) }
                offerWaitingDevice(graph, navigator)
            }
            else -> Unit
        }
    }

    LaunchedEffect(uid, online, vaultState) { sync() }
    // A new push token (the system rotates them) goes to the server straight away.
    LaunchedEffect(graph) { graph.push.changes.collect { sync() } }
    LifecycleResumeEffect(graph) {
        graph.scope.launch { sync() }
        graph.moodleRepository.ensureFresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(uid, vaultState) {
        val user = uid ?: return@LaunchedEffect
        if (vaultState is VaultState.Locked && offered.add(user) && navigator.linkSheet == null) {
            navigator.linkSheet = LinkSheet.BringLinks
        }
    }
}

/** Opens "Link this phone?" for a device of the account that signed in recently and waits for its links. */
private suspend fun offerWaitingDevice(graph: AppGraph, navigator: AppNavigator) {
    if (navigator.linkSheet != null) return
    val list = runSuspendCatching { graph.linkedDevices.refresh() }.getOrNull() ?: return
    val dismissed = dismissedNewDevices(graph)
    val now = Clock.System.now()
    val waiting = list.firstOrNull { d ->
        !d.isThis && d.needsLink && d.id !in dismissed && (d.created?.let { now - it < NewDeviceWindow } ?: true)
    } ?: return
    if (navigator.linkSheet == null) navigator.linkSheet = LinkSheet.NewDevice(waiting.id)
}

private suspend fun dismissedKey(graph: AppGraph) = graph.auth.currentUserId.value?.let { "${UserKeys.DEVICE_ID}_offered_$it" }

private suspend fun dismissedNewDevices(graph: AppGraph): Set<String> =
    dismissedKey(graph)?.let { graph.kv.get(it) }?.split(',')?.filter { it.isNotBlank() }?.toSet().orEmpty()

/** Remembers that the pop-up for [deviceId] was shown, so it doesn't come back on every resume. */
internal suspend fun dismissNewDevice(graph: AppGraph, deviceId: String) {
    val key = dismissedKey(graph) ?: return
    val kept = (dismissedNewDevices(graph) + deviceId).toList().takeLast(20)
    graph.kv.set(key, kept.joinToString(","))
}
