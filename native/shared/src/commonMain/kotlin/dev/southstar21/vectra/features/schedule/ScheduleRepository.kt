package dev.southstar21.vectra.features.schedule

import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.network.CryptoClient
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.platform.Connectivity
import dev.southstar21.vectra.core.time.nowInBudapest
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.vault.Links
import dev.southstar21.vectra.core.vault.VaultState
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The schedule as screens see it. Classes ([ScheduleEventsRepository]), personal items
 * ([ScheduleItemsSync]) and Neptun ([NeptunSyncService]) each live in their own class; this
 * ties them to the session and the connection, and works out what needs all of them.
 */
internal class ScheduleRepository(
    pb: PocketBaseClient,
    crypto: CryptoClient,
    kv: KeyValueStore,
    private val connectivity: Connectivity,
    private val auth: AuthRepository,
    http: HttpClient,
    private val scope: CoroutineScope,
    neptunSync: NeptunSyncListener,
    links: Links,
) {
    private val session = ScheduleSession(auth, connectivity)
    private val classes = ScheduleEventsRepository(pb, crypto, kv, session)
    private val itemsSync = ScheduleItemsSync(pb, crypto, kv, session, classes, scope)
    private val neptun = NeptunSyncService(links, kv, auth, http, session, classes, neptunSync, ::onScheduleReplaced)

    val isOnline: StateFlow<Boolean> get() = connectivity.online

    /** Every class: manual ones from the cloud and this device's Neptun ones, tagged by source. */
    val events: StateFlow<List<ScheduleEvent>> get() = classes.events
    val eventsLoading: StateFlow<Boolean> get() = classes.eventsLoading
    val eventsError: StateFlow<String?> get() = classes.eventsError
    val isCreatingEvent: StateFlow<Boolean> get() = classes.isCreatingEvent

    private val _localReady = MutableStateFlow(false)
    /** The signed-in user's cached classes and items are in memory (whether or not any exist). */
    val localReady: StateFlow<Boolean> = _localReady.asStateFlow()

    val itemsState: StateFlow<ScheduleItemsState> get() = itemsSync.itemsState
    val items: StateFlow<List<StoredScheduleItem>> get() = itemsSync.items
    val itemsLoading: StateFlow<Boolean> get() = itemsSync.itemsLoading
    val itemSyncError: StateFlow<String?> get() = itemsSync.itemSyncError
    val isSavingItem: StateFlow<Boolean> get() = itemsSync.isSavingItem

    /** Active clashes between personal items and classes, worked out once here and off Main for every screen. */
    val conflicts: StateFlow<List<ScheduleConflict>> = combine(items, events) { items, events -> items to events }
        .conflate().map { (items, events) ->
            getScheduleConflicts(items.map { it.toItem() }, events)
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val neptunSyncStatus: StateFlow<NeptunSyncStatus> get() = neptun.neptunSyncStatus
    val neptunSyncError: StateFlow<String?> get() = neptun.neptunSyncError

    init {
        scope.launch {
            auth.currentUserId.collect { uid -> onUserChanged(uid) }
        }
        // Read now, not in the collector: a reconnect before it subscribes would otherwise
        // arrive as its first value and be skipped, leaving the offline queue unsent.
        var wasOnline = connectivity.online.value
        scope.launch {
            connectivity.online.collect { isOnline ->
                val reconnected = isOnline && !wasOnline
                wasOnline = isOnline
                val uid = session.userId
                if (reconnected && uid != null) {
                    // Refetch on reconnect, and replay whatever was queued while offline.
                    refreshAll(uid, replay = true)
                }
            }
        }
        scope.launch {
            auth.profile.collect { maybeAutoSync() }
        }
        // A device that was just linked can open the Neptun link now: its first sync starts at once.
        scope.launch {
            links.vaultState.collect { if (it is VaultState.Ready) maybeAutoSync() }
        }
    }

    private suspend fun onUserChanged(uid: String?) {
        neptun.onUserChanged()
        classes.onUserChanged(uid)
        itemsSync.onUserChanged(uid)
        if (uid == null) {
            _localReady.value = false
            return
        }
        _localReady.value = true
        neptun.restoreStatus()
        // A process started for an alarm or a widget only reads the caches: the forced refetches and the
        // Neptun auto-sync wait until a screen is shown ([onForeground]).
        if (!foreground) return
        refreshAll(uid)
        maybeAutoSync()
    }

    /** The forced refetch of classes and items for [uid], dropped if that account signs out meanwhile. */
    private fun refreshAll(uid: String, replay: Boolean = false) {
        val sessions = session.sessions
        sessions.launchFor(uid) { runSuspendCatching { classes.refreshEvents(force = true) } }
        sessions.launchFor(uid) {
            itemsSync.refreshItems(force = true)
            if (replay) itemsSync.executeSync()
        }
    }

    @Volatile private var foreground = false

    private fun maybeAutoSync() {
        if (foreground) neptun.maybeAutoSync()
    }

    /**
     * The app is on screen (startup finished): do the network work a background-started process
     * skipped. Safe to call more than once.
     */
    fun onForeground() {
        if (foreground) return
        foreground = true
        val uid = session.userId ?: return
        refreshAll(uid)
        neptun.maybeAutoSync()
    }

    /** Refresh when stale (15 min for classes, 1 min for items). Screens call this on entry. */
    fun ensureFresh() {
        classes.ensureFresh()
        itemsSync.ensureFresh()
    }

    /** Classes were replaced wholesale, which also changes what the items clash with. */
    private fun onScheduleReplaced() {
        val uid = session.userId ?: return
        session.sessions.launchFor(uid) { classes.invalidateEvents() }
        session.sessions.launchFor(uid) {
            itemsSync.refreshItems(force = true)
            if (session.online) itemsSync.executeSync()
        }
    }

    // ---- classes ---------------------------------------------------------------

    suspend fun refreshEvents(force: Boolean = false) = classes.refreshEvents(force)
    suspend fun fetchEventsFromCloud(uid: String): List<ScheduleEvent> = classes.fetchEventsFromCloud(uid)
    suspend fun createEvent(data: ScheduleFormData): ScheduleEvent = classes.createEvent(data)
    suspend fun updateEvent(id: String, data: ScheduleFormData): ScheduleEvent = classes.updateEvent(id, data)
    suspend fun deleteEvent(id: String) = classes.deleteEvent(id)

    /** Delete every manual and Neptun class (items stay). */
    suspend fun clearAllEvents() {
        neptun.invalidateRunningSyncs()
        classes.deleteAll()
        onScheduleReplaced()
    }

    // ---- personal items ----------------------------------------------------------

    suspend fun refreshItems(force: Boolean = false) = itemsSync.refreshItems(force)
    suspend fun executeSync() = itemsSync.executeSync()

    /** Before an explicit sign-out: true when no personal-item change is left only on this device. */
    suspend fun flushPendingWrites(): Boolean = itemsSync.flushPending()
    suspend fun saveItem(candidate: ScheduleItem, startedFrom: JsonObject? = null): StoredScheduleItem = itemsSync.saveItem(candidate, startedFrom)
    suspend fun deleteItem(id: String) = itemsSync.deleteItem(id)
    suspend fun toggleTaskCompleted(item: ScheduleItem): ScheduleItem = itemsSync.toggleTaskCompleted(item)
    fun resolveSyncConflict(id: String, resolution: String) = itemsSync.resolveSyncConflict(id, resolution)

    // ---- Neptun -----------------------------------------------------------------

    suspend fun fetchNeptunIcs(url: String, maxRetries: Int = 3): String = neptun.fetchNeptunIcs(url, maxRetries)
    suspend fun parseIcs(text: String): ParseIcsResult = neptun.parseIcs(text)
    suspend fun pickNeptunSyncSemester(events: List<ParsedIcsEvent>, at: Instant = Clock.System.now()): String? =
        neptun.pickNeptunSyncSemester(events, at)
    suspend fun persistNeptunEvents(events: List<NeptunSyncEvent>) = neptun.persistNeptunEvents(events)
    suspend fun clearNeptunEvents() = neptun.clearNeptunEvents()
    suspend fun importNeptunEvents(events: List<NeptunSyncEvent>) = neptun.importNeptunEvents(events)
    suspend fun runSync(url: String, isAutoSync: Boolean = false): String? = neptun.runSync(url, isAutoSync)
    /** Whether this device holds the account's key, so it can open the Neptun link. */
    val vaultState: StateFlow<VaultState> = links.vaultState

    suspend fun savedNeptunUrl(): String = neptun.savedNeptunUrl()
    suspend fun saveNeptunUrl(url: String, claimFirstSync: Boolean = false) = neptun.saveNeptunUrl(url, claimFirstSync)
    suspend fun verifyNeptunLink(url: String): Boolean = neptun.verifyNeptunLink(url)
    suspend fun checkSyncRateLimit(nowMs: Long = Clock.System.now().toEpochMilliseconds()): RateLimit = neptun.checkSyncRateLimit(nowMs)

    data class RateLimit(val allowed: Boolean, val remainingMinutes: Int)

    companion object {
        const val MAX_SYNCS_PER_HOUR = NeptunSyncService.MAX_SYNCS_PER_HOUR
    }
}

/**
 * Today's classes that actually meet today
 * (odd/even weeks, date ranges, holidays). The dashboard's timeline input.
 */
internal fun scheduleTodayEvents(events: List<ScheduleEvent>, at: Instant = Clock.System.now()): List<ScheduleEvent> {
    val now = nowInBudapest(at)
    val index = ScheduleEventIndex(events)
    return events.filter { it.dayOfWeek == now.dayOfWeek }
        .filter { classOccursOnDate(it, now.ymd, index) }
}

/** Unique semesters, chronologically. */
internal fun scheduleSemesters(events: List<ScheduleEvent>): List<String> =
    events.map { it.semester }.filter { it.isNotEmpty() }.distinct().sorted()
