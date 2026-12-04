package dev.southstar21.vectra.features.notifications

import dev.southstar21.vectra.core.platform.Notifier

/**
 * The device's notification permission and local test alert. Push from the server needs no switch
 * of its own: a device with notifications allowed registers its push address on its row in
 * Linked devices (LinkedDevices.syncPush).
 */
internal class NotificationsRepository(private val notifier: Notifier) {
    fun permissionGranted() = notifier.permissionGranted()

    fun showLocal(title: String, body: String) = notifier.show(title, body)
}
