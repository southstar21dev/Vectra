package dev.southstar21.vectra.core.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

import dev.southstar21.vectra.core.network.OneOrManySerializer
import kotlinx.serialization.Serializable

/** System notifications. */
interface Notifier {
    fun permissionGranted(): Boolean
    /** Returns false when the system refused to show it. */
    fun show(title: String, body: String, url: String? = null, tag: String? = null): Boolean

    /** Takes the "new sign-in" notification about [deviceId] away once it has been acted on. */
    fun clearNewSignIn(deviceId: String) {}

    /**
     * Whether the app gets to run when a scheduled notification fires (Android), so a
     * [ScheduledNotification.departures] query can be answered with live times then. Where it
     * can't (iOS), the body must be final when it is scheduled.
     */
    val resolvesAtFireTime: Boolean get() = false

    /** Replaces everything scheduled through this before with [notifications]; empty cancels them all. */
    fun replaceScheduled(notifications: List<ScheduledNotification>) {}

    /**
     * A quiet wake-up at [atMs] that replans the reminders, so the planning horizon keeps rolling
     * forward when the app is not opened (Android; iOS has a background refresh task). Null cancels it.
     */
    fun scheduleReplan(atMs: Long?) {}
}

/** The two kinds of reminder; Android shows them on separate channels the user can mute apart. */
@Serializable
enum class ReminderChannel { Classes, Commute, Deadlines }

/** A notification set to appear at [atMs], whether or not the app is running then. */
@Serializable
data class ScheduledNotification(
    val id: String,
    val atMs: Long,
    val title: String,
    val body: String,
    val url: String? = null,
    val channel: ReminderChannel = ReminderChannel.Classes,
    /** Departures to add below [body] when it fires, a line each; empty when the body is already complete. */
    @Serializable(with = DepartureQueryList::class)
    val departures: List<DepartureQuery> = emptyList(),
    /** When it stops being useful (its class has started); Android removes it then. */
    val expiresAtMs: Long? = null,
)

/** One saved tracker stop, enough to fetch and describe its next departures without the tracker list. */
@Serializable
data class DepartureQuery(
    val stopId: String,
    val stopName: String,
    val routeId: String,
    val headsign: String? = null,
    /** "Tram 6", "M4". */
    val lineLabel: String,
)

/** Alarms set before several lines were allowed carry a single query. */
internal object DepartureQueryList : OneOrManySerializer<DepartureQuery>(DepartureQuery.serializer())

/**
 * Where the server sends this device's pushes: an FCM registration token (Android) or an APNs
 * device token ([kind] `apns`, or `apns_sandbox` for builds run from Xcode) with the app's bundle
 * id as [topic].
 */
data class PushToken(val token: String, val kind: String, val topic: String? = null)

/** The platform's push registration (FCM on Android, APNs on iOS). */
interface PushRegistrar {
    /** False when this build has no push set up (no Firebase config, say). */
    val isConfigured: Boolean

    /** The current token, or null when there is none (yet). */
    suspend fun token(): PushToken?

    /** Registers with the system again after [stop]; does nothing while registered. */
    fun start() {}

    /** Signed out: pushes must stop reaching this device, also when the server can't be told. */
    fun stop() {}

    /** Ticks whenever the system issues a new token, so it is sent to the server again. */
    val changes: Flow<Unit> get() = emptyFlow()
}

object NoPush : PushRegistrar {
    override val isConfigured = false
    override suspend fun token(): PushToken? = null
}
