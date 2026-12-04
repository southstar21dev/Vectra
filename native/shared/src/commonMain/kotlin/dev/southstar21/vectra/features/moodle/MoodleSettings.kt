package dev.southstar21.vectra.features.moodle

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.components.VToggle
import dev.southstar21.vectra.features.reminders.rememberEnabler
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.features.settings.SettingsSection
import dev.southstar21.vectra.features.settings.StampTilt
import dev.southstar21.vectra.navigation.LocalNavigator
import dev.southstar21.vectra.navigation.LinkSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** Settings, Moodle (MO_01): not linked, linked, or linked elsewhere and closed on this device. */
@Composable
internal fun MoodleSettings(graph: AppGraph, modifier: Modifier = Modifier) {
    val c = Vectra.colors
    val navigator = LocalNavigator.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val repo = graph.moodleRepository
    val status by repo.status.collectAsStateWithLifecycle()
    val snapshot by repo.snapshot.collectAsStateWithLifecycle()
    val error by repo.error.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = Clock.System.now().toEpochMilliseconds()
        }
    }

    val rows: List<@Composable () -> Unit> = when (status) {
        MoodleStatus.None -> listOf(
            { SettingsRow(RemixIcons.BookOpenLine, "Moodle", "Not linked") },
            {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    VText("Bring in your courses", style = vtext(TypeScale.Body, Weight.Bold), color = c.textPrimary)
                    VText(
                        "Deadlines on your dashboard and in reminders, files and announcements in each Course Hub, and your Moodle grades next to your own.",
                        style = vtext(TypeScale.Caption),
                        color = c.textSecondary,
                    )
                    VButton("Link Moodle", { navigator.linkSheet = LinkSheet.Moodle() }, Modifier.fillMaxWidth().padding(top = 6.dp), ButtonVariant.Primary, icon = RemixIcons.LinkM)
                }
            },
        )
        MoodleStatus.Locked -> listOf {
            SettingsRow(RemixIcons.LockLine, "Moodle", "Linked on another device. Link this one to open it here.") {
                SettingsLink("Link", { navigator.linkSheet = LinkSheet.BringLinks })
            }
        }
        else -> listOfNotNull(
            {
                val snap = snapshot
                SettingsRow(RemixIcons.UserLine, snap?.userFullName?.ifBlank { null } ?: "Moodle", snap?.siteUrl?.substringAfter("://") ?: "Linked")
            },
            if (status == MoodleStatus.KeyExpired) {
                {
                    SettingsRow(RemixIcons.ErrorWarningLine, "Moodle needs you to sign in again", error ?: "The key Moodle gave Vectra stopped working.") {
                        SettingsLink("Sign in", { navigator.linkSheet = LinkSheet.Moodle() })
                    }
                }
            } else null,
            {
                val snap = snapshot
                val sub = when {
                    status == MoodleStatus.Syncing -> "Syncing…"
                    status == MoodleStatus.Error -> error ?: "Couldn't sync"
                    snap == null -> "Not synced yet"
                    else -> "${ago(snap.fetchedAtMs, now)}, ${plural(snap.courses.size, "course")}, ${plural(snap.deadlines.count { it.open }, "deadline")}"
                }
                SettingsRow(RemixIcons.TimeLine, "Last sync", sub) {
                    SettingsLink("Sync now", {
                        scope.launch {
                            if (!repo.refresh(force = true)) toaster.error("Couldn't sync Moodle", repo.error.value)
                        }
                    }, busy = status == MoodleStatus.Syncing)
                }
            },
            {
                val snap = snapshot
                val events = graph.scheduleRepository.events.collectAsStateWithLifecycle().value
                val total = snap?.courses?.size ?: 0
                val hidden = snap?.overrides?.count { it.value.isEmpty() } ?: 0
                val matched = snap?.courses?.count { matchCourse(it, events, snap.overrides) != null } ?: 0
                SettingsRow(
                    RemixIcons.BookOpenLine,
                    "Courses",
                    if (total == 0) "None yet" else listOfNotNull(
                        "$matched matched",
                        (total - matched - hidden).takeIf { it > 0 }?.let { "$it Moodle only" },
                        hidden.takeIf { it > 0 }?.let { "$it hidden" },
                    ).joinToString(", "),
                    onClick = { navigator.linkSheet = LinkSheet.Moodle(courses = true) },
                ) { VIcon(RemixIcons.ArrowRightSLine, size = 18.dp, tint = c.textMuted) }
            },
            {
                val enable = rememberEnabler(graph.notifier)
                // On by default, but shown on only while Vectra may notify; turning it on asks.
                var granted by remember { mutableStateOf(graph.notifier.permissionGranted()) }
                LifecycleResumeEffect(graph) {
                    granted = graph.notifier.permissionGranted()
                    onPauseOrDispose { }
                }
                val on = snapshot?.notify == true && granted
                SettingsRow(RemixIcons.Notification3Line, "Moodle notifications", "Deadlines a day and 2 hours ahead, new grades and announcements") {
                    VToggle(on, { next ->
                        if (next) enable { granted = true; scope.launch { repo.setNotify(true) } } else scope.launch { repo.setNotify(false) }
                    }, label = "Moodle notifications")
                }
            },
            { SettingsRow(RemixIcons.LockLine, "Moodle key", "End-to-end encrypted, only your devices can read it") },
        )
    }
    SettingsSection("Moodle", modifier, tilt = StampTilt.Left, rows = rows)
}

/** Danger zone: Unlink Moodle, while it is linked. */
internal fun moodleDangerRows(graph: AppGraph): List<@Composable () -> Unit> = listOf {
    val status by graph.moodleRepository.status.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    if (status != MoodleStatus.None) {
        SettingsRow(
            RemixIcons.LinkUnlinkM,
            "Unlink Moodle",
            if (status == MoodleStatus.Locked) "Linked on another device. Unlinking removes it from all your devices" else "Removes the key from all your devices",
            danger = true,
            onClick = { confirm = true },
        )
    }
    VDialog(confirm, { confirm = false }, title = "Unlink Moodle?") {
        DialogHeader {
            DialogTitle("Unlink Moodle?")
            DialogDescription(
                (if (status == MoodleStatus.Locked) "This device can't open the Moodle link, but unlinking here removes it from your account. " else "") +
                    "Deadlines, grades, files and announcements from Moodle disappear from Vectra on all your devices. Moodle itself is not changed.",
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            VButton("Cancel", { confirm = false }, variant = ButtonVariant.Ghost)
            VButton("Unlink", {
                busy = true
                scope.launch {
                    runSuspendCatching { graph.moodleRepository.unlink() }
                        .onSuccess { toaster.success("Moodle unlinked") }
                        .onFailure { toaster.error("Couldn't unlink Moodle", "Check your connection and try again.") }
                    busy = false
                    confirm = false
                }
            }, variant = ButtonVariant.Destructive, loading = busy)
        }
    }
}

internal fun plural(n: Int, word: String) = "$n ${if (n == 1) word else "${word}s"}"

/** "just now", "12 min ago", "3 h ago", "2 days ago". */
internal fun ago(ms: Long, now: Long): String {
    val min = (now - ms) / 60_000
    return when {
        min < 1 -> "Just now"
        min < 60 -> "$min min ago"
        min < 24 * 60 -> "${min / 60} h ago"
        else -> plural((min / (24 * 60)).toInt(), "day") + " ago"
    }
}
