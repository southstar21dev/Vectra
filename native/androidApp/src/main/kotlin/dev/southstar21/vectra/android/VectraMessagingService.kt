package dev.southstar21.vectra.android

import android.app.ActivityManager
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.southstar21.vectra.navigation.DeepLinks
import dev.southstar21.vectra.platform.ReminderRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pushes from the server. They are data-only, so this builds the notification itself (with its
 * actions) and, with the app open, shows the sheet instead of a notification.
 */
class VectraMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = FcmPush.tokenChanged()

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        if (data["type"] != "new_device") return
        val id = data["device_id"]?.takeIf { it.isNotBlank() } ?: return
        val url = data["url"]?.takeIf { it.startsWith("/link-device") } ?: "/link-device?d=$id"
        // The server may not know yet that this device signed out (it was offline).
        if (!signedIn()) return
        if (inForeground()) {
            DeepLinks.pending.value = url
            return
        }
        (application as VectraApplication).notifier.postNewSignIn(
            id,
            data["title"] ?: "New sign-in on your account",
            data["body"] ?: "Link it to bring over your timetable and Moodle.",
            url,
        )
    }

    /** Runs on Firebase's own thread, which may wait; a push can also start the process, with no session read yet. */
    private fun signedIn(): Boolean = runBlocking {
        withTimeoutOrNull(5_000) { ReminderRuntime.scheduler?.invoke()?.hasSession() } ?: false
    }

    private fun inForeground(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
}
