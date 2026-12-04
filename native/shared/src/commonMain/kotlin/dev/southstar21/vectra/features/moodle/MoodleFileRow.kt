package dev.southstar21.vectra.features.moodle

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.core.designsystem.components.LocalToaster
import dev.southstar21.vectra.core.designsystem.components.SettingsRow
import dev.southstar21.vectra.core.designsystem.components.Spinner
import dev.southstar21.vectra.core.designsystem.components.ToastAction
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.util.runSuspendCatching
import kotlinx.coroutines.launch

/**
 * A course material. A file downloads with the Moodle key and opens in the phone's own app (or
 * its choice of apps, or the system viewer), showing how far the download is; links, folders and
 * pages open on Moodle in the browser.
 */
@Composable
internal fun MoodleMaterialRow(files: MoodleFiles, m: MoodleMaterial, icon: ImageVector, detail: String?) {
    val uri = LocalUriHandler.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    // null: not opening; otherwise the share downloaded, -1 while the size is unknown.
    var progress by remember(m.fileUrl) { mutableStateOf<Float?>(null) }
    val openOnMoodle = { runCatching { uri.openUri(m.url) } }

    fun open() {
        if (progress != null) return
        progress = -1f
        scope.launch {
            val result = runSuspendCatching { files.open(m) { share -> progress = share ?: -1f } }
            progress = null
            val failure = result.exceptionOrNull()
            when {
                failure != null -> toaster.error(
                    "Couldn't open ${m.name}",
                    (failure as? MoodleException)?.message ?: "Check your connection and try again.",
                    ToastAction("Open on Moodle") { openOnMoodle() },
                )
                result.getOrNull() == FileOpen.NoApp -> toaster.warning(
                    "No app opens this file",
                    "Nothing on this phone opens ${extensionOf(m)} files. You can still see it on Moodle.",
                    ToastAction("Open on Moodle") { openOnMoodle() },
                )
            }
        }
    }

    val opening = progress
    SettingsRow(
        icon,
        m.name,
        when {
            opening == null -> detail
            opening < 0f -> "Downloading"
            else -> "Downloading, ${(opening * 100).toInt()}%"
        },
        onClick = { if (files.canOpen(m)) open() else openOnMoodle() },
    ) {
        when {
            opening != null -> Spinner(size = 16.dp, thickness = 2.dp)
            files.canOpen(m) -> VIcon(RemixIcons.ArrowRightSLine, size = 18.dp, tint = Vectra.colors.textMuted)
            else -> VIcon(RemixIcons.ExternalLinkLine, size = 16.dp, tint = Vectra.colors.textMuted)
        }
    }
}

/** "PPTX", or "these" when the file has no extension. */
private fun extensionOf(m: MoodleMaterial): String =
    m.fileName.substringAfterLast('.', "").uppercase().takeIf { it.isNotEmpty() && it.length <= 5 } ?: "these"
