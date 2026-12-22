package dev.southstar21.vectra.features.settings

import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.SettingsRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.vault.VaultState
import dev.southstar21.vectra.core.vault.isLastLinked
import dev.southstar21.vectra.core.designsystem.components.ConfirmDialog
import dev.southstar21.vectra.core.designsystem.components.InlineLoader
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import kotlinx.coroutines.launch

/** What signing out now would lose, asked about first. */
private data class SignOutLoss(val unsynced: Boolean, val links: Boolean)

/**
 * Sign-out: uploads what only this device holds first (bounded), and asks before signing out
 * anyway when some of it could not be sent, or when no other device can open the account's links,
 * since signing out deletes both from the device.
 */
@Composable
internal fun SignOutRow(graph: AppGraph) {
    val c = Vectra.colors
    val auth = graph.auth
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    // Kept while the dialog closes.
    var loss by remember { mutableStateOf(SignOutLoss(unsynced = false, links = false)) }
    val signOut = {
        busy = true
        scope.launch {
            try {
                loss = SignOutLoss(unsynced = !auth.flushPendingWrites(), links = losesLinks(graph))
                if (loss.unsynced || loss.links) asking = true else auth.signOut()
            } finally {
                busy = false
            }
        }
        Unit
    }
    SettingsRow(RemixIcons.LogoutBoxRLine, "Sign out", "End your session on this device", enabled = !busy, onClick = signOut) {
        if (busy) InlineLoader(size = 14.dp) else VIcon(RemixIcons.ArrowRightSLine, size = 18.dp, tint = c.textMuted)
    }
    ConfirmDialog(
        open = asking,
        onClose = { asking = false },
        onConfirm = { auth.signOut() },
        title = if (loss.unsynced) "Sign out with unsynced changes?" else "Sign out of your only linked device?",
        description = listOfNotNull(
            "Some schedule or course tracker changes on this device haven't reached the server yet. Signing out deletes them. Stay signed in and go online to keep them."
                .takeIf { loss.unsynced },
            "No other device can open your Neptun and Moodle links, so you'll have to link them again after signing back in."
                .takeIf { loss.links },
        ).joinToString("\n\n"),
        confirmText = "Sign out anyway",
        cancelText = "Stay signed in",
    )
}

/** Whether the account has sealed links that only this device can open. */
private suspend fun losesLinks(graph: AppGraph): Boolean {
    val profile = graph.auth.profile.value ?: return false
    if (!profile.hasNeptunLink && !profile.hasMoodleLink) return false
    return graph.vault.state.value is VaultState.Ready && graph.linkedDevices.isLastLinked()
}
