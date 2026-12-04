package dev.southstar21.vectra.features.linking

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.DialogDescription
import dev.southstar21.vectra.core.designsystem.components.DialogHeader
import dev.southstar21.vectra.core.designsystem.components.DialogTitle
import dev.southstar21.vectra.core.designsystem.components.LocalToaster
import dev.southstar21.vectra.core.designsystem.components.SettingsLink
import dev.southstar21.vectra.core.designsystem.components.SettingsRow
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VDialog
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.time.monthName
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.vault.LinkedDevice
import dev.southstar21.vectra.core.vault.VaultState
import dev.southstar21.vectra.features.settings.SettingsSection
import dev.southstar21.vectra.features.settings.StampTilt
import dev.southstar21.vectra.navigation.LinkSheet
import dev.southstar21.vectra.navigation.LocalNavigator
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Settings, Linked devices (PR_04): the account's devices, linking a new one and removing one. */
@Composable
internal fun LinkedDevicesSection(graph: AppGraph, modifier: Modifier = Modifier) {
    val c = Vectra.colors
    val toaster = LocalToaster.current
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val devices by graph.linkedDevices.devices.collectAsStateWithLifecycle()
    val vaultState by graph.vault.state.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf<LinkedDevice?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    fun load() {
        scope.launch { loadFailed = runSuspendCatching { graph.linkedDevices.refresh() }.isFailure }
    }
    // Every time Settings comes back, so the list follows devices linked or removed meanwhile.
    LifecycleResumeEffect(graph) {
        load()
        onPauseOrDispose { }
    }

    val ready = vaultState is VaultState.Ready || vaultState is VaultState.Empty
    val rows = buildList<@Composable () -> Unit> {
        if (vaultState is VaultState.Locked) add {
            SettingsRow(RemixIcons.LockLine, "This device isn't linked yet", "Your Neptun and Moodle links stay closed here") {
                SettingsLink("Link", { navigator.linkSheet = LinkSheet.BringLinks })
            }
        }
        devices.orEmpty().forEach { d ->
            add {
                SettingsRow(deviceIcon(d.platform), d.name.ifBlank { "Device" }, deviceSubtitle(d)) {
                    when {
                        d.isThis -> Unit
                        d.needsLink && ready -> SettingsLink("Link", { navigator.linkSheet = LinkSheet.NewDevice(d.id) })
                        else -> SettingsLink("Remove", { removing = d })
                    }
                }
            }
        }
        if (devices == null) {
            add {
                if (loadFailed) {
                    SettingsRow(RemixIcons.SmartphoneLine, "Couldn't load your devices", "Check your connection and try again.") {
                        SettingsLink("Try again", ::load)
                    }
                } else {
                    SettingsRow(RemixIcons.SmartphoneLine, "Linked devices", "Checking your devices…")
                }
            }
        }
        add {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                VButton(
                    "Link a device", { navigator.linkSheet = LinkSheet.LinkDevice }, Modifier.fillMaxWidth(), ButtonVariant.Primary,
                    enabled = ready, icon = RemixIcons.QrScanLine,
                )
                VText(
                    "Only these devices can read your Neptun and Moodle links. Removing one signs it out and wipes the links on it.",
                    style = vtext(TypeScale.Caption),
                    color = c.textMuted,
                )
            }
        }
    }
    SettingsSection("Linked devices", modifier, tilt = StampTilt.Right, rows = rows)

    RemoveDialog(removing, onDismiss = { removing = null }) { d ->
        scope.launch {
            runSuspendCatching { graph.linkedDevices.remove(d.id) }
                .onSuccess { toaster.success("${d.name} removed", "It signs out the next time it opens.") }
                .onFailure { toaster.error("Couldn't remove ${d.name}", "Check your connection and try again.") }
            removing = null
        }
    }
}

private fun deviceIcon(platform: String): ImageVector = when (platform) {
    "mac" -> RemixIcons.MacbookLine
    else -> RemixIcons.SmartphoneLine
}

/** `3 December`, with the year when it isn't this one, on this device's calendar. */
internal fun namedDate(at: Instant, now: Instant, zone: TimeZone = TimeZone.currentSystemDefault()): String {
    val date = at.toLocalDateTime(zone).date
    val year = if (date.year != now.toLocalDateTime(zone).year) " ${date.year}" else ""
    return "${date.day} ${monthName(date.month.number)}$year"
}

private fun deviceSubtitle(d: LinkedDevice): String {
    val now = Clock.System.now()
    val seen = d.lastSeen
    return when {
        d.isThis -> d.created?.let { "This device, since ${namedDate(it, now)}" } ?: "This device"
        d.needsLink -> "Waiting for its links"
        seen == null -> "Linked"
        now - seen < 1.days -> "Used today"
        now - seen < 2.days -> "Used yesterday"
        now - seen < 14.days -> "Last used ${(now - seen).inWholeDays} days ago"
        else -> "Last used ${namedDate(seen, now)}"
    }
}

@Composable
private fun RemoveDialog(device: LinkedDevice?, onDismiss: () -> Unit, onRemove: (LinkedDevice) -> Unit) {
    var shown by remember { mutableStateOf<LinkedDevice?>(null) }
    if (device != null) shown = device
    val d = shown ?: return
    VDialog(device != null, onDismiss, onExited = { shown = null }) {
        DialogHeader {
            DialogTitle("Remove ${d.name}?")
            DialogDescription("It signs out of Vectra and the Neptun and Moodle links on it are wiped. You can link it again later.")
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
            VButton("Cancel", onDismiss, variant = ButtonVariant.Ghost)
            VButton("Remove", { onRemove(d) }, variant = ButtonVariant.Destructive)
        }
    }
}
