package dev.southstar21.vectra.android

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import dev.southstar21.vectra.core.platform.PushRegistrar
import dev.southstar21.vectra.core.platform.PushToken
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * FCM registration. The Firebase app comes from build config (the vectra.fcm.* Gradle properties),
 * not google-services.json; a build without them has push off and never starts Firebase.
 */
class FcmPush(private val context: Context) : PushRegistrar {
    override val isConfigured: Boolean =
        BuildConfig.FCM_APP_ID.isNotEmpty() && BuildConfig.FCM_API_KEY.isNotEmpty() && BuildConfig.FCM_PROJECT_ID.isNotEmpty()

    private val firebase: FirebaseApp? by lazy {
        if (!isConfigured) return@lazy null
        runCatching {
            FirebaseApp.getApps(context).firstOrNull() ?: FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setApplicationId(BuildConfig.FCM_APP_ID)
                    .setApiKey(BuildConfig.FCM_API_KEY)
                    .setProjectId(BuildConfig.FCM_PROJECT_ID)
                    .setGcmSenderId(BuildConfig.FCM_SENDER_ID)
                    .build(),
            )
        }.getOrNull()
    }

    /** Sets up Firebase before anything needs it (a push can start the process with no activity). */
    override fun start() {
        firebase
    }

    override suspend fun token(): PushToken? {
        firebase ?: return null
        val token = suspendCancellableCoroutine<String?> { cont ->
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                cont.resume(if (task.isSuccessful) task.result else null)
            }
        } ?: return null
        return PushToken(token, kind = "fcm")
    }

    override val changes: SharedFlow<Unit> get() = Companion.changes

    companion object {
        private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        /** FCM issued a new token: the app sends it to the server on its next chance. */
        fun tokenChanged() {
            changes.tryEmit(Unit)
        }
    }
}
