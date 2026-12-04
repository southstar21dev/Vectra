package dev.southstar21.vectra.navigation

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * In-app paths opened from outside (notification taps carry `data.url`).
 * Consumed once by the shell.
 */
object DeepLinks {
    val pending = MutableStateFlow<String?>(null)

    /**
     * `/link-device?d=<device id>` (the new sign-in notification) opens "Link this phone?";
     * `&scan=1` (its "Scan its code" action) goes straight to the camera, `&signout=1` (its
     * "Wasn't me" action) to signing that device out.
     */
    internal fun linkSheetFor(path: String): LinkSheet? {
        if (path.substringBefore('?').trimEnd('/') != "/link-device") return null
        val query = path.substringAfter('?', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val id = query["d"]?.takeIf { it.isNotBlank() && it.all { ch -> ch.isLetterOrDigit() } } ?: return LinkSheet.LinkDevice
        return LinkSheet.NewDevice(id, scan = query["scan"] == "1", signOut = query["signout"] == "1")
    }

    /** Section paths (from notification and app links) → routes; sub-paths render their section. */
    internal fun routeFor(path: String): Route? {
        val p = path.substringBefore('?').substringBefore('#').trimEnd('/').ifEmpty { "/" }
        return when {
            p == "/" -> Route.Dashboard
            p == "/schedule" || p.startsWith("/schedule/") -> Route.Schedule
            p == "/transit" || p.startsWith("/transit/") -> Route.Transit
            p == "/settings" || p.startsWith("/settings/") -> Route.Settings
            else -> null
        }
    }
}
