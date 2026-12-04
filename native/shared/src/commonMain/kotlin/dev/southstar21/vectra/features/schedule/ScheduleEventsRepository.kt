package dev.southstar21.vectra.features.schedule

import dev.southstar21.vectra.core.data.UserKeys
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.data.OfflineCache
import dev.southstar21.vectra.core.data.SingleFlight
import dev.southstar21.vectra.core.data.StaleGate
import dev.southstar21.vectra.core.network.EncryptedColumns
import dev.southstar21.vectra.core.network.CryptoClient
import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.int
import dev.southstar21.vectra.core.network.pbString
import dev.southstar21.vectra.core.network.string
import dev.southstar21.vectra.core.platform.Connectivity
import dev.southstar21.vectra.core.util.rethrowIfOwnCancellation
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.auth.SessionScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/** This device's Neptun classes and when it last fetched them (0: carried over, never fetched here). */
@Serializable
internal data class LocalNeptun(val events: List<ScheduleEvent>, val syncedAtMs: Long = 0)

/** Who the schedule belongs to right now and whether the network is reachable. */
internal class ScheduleSession(private val auth: AuthRepository, private val connectivity: Connectivity) {
    val userId: String? get() = auth.userId
    /** Scopes for per-user async work: cancelled when the signed-in user changes. */
    val sessions: SessionScope get() = auth.sessionScope
    val online: Boolean get() = connectivity.online.value
    fun requireUserId(): String = userId ?: error("Not authenticated")
}

/** The class editor's output. */
internal data class ScheduleFormData(
    val courseName: String,
    val attendanceType: String?,
    val courseCode: String,
    val instructor: String,
    val location: String,
    val dayOfWeek: Int,
    val startTime: String,
    val endTime: String,
    val color: String,
    val semester: String,
    val semesterStart: String? = null,
    val semesterEnd: String? = null,
    val frequency: ScheduleFrequency = ScheduleFrequency.Weekly,
)

/**
 * Every class: manual `schedule_events` plus `neptun_schedule_events`, decrypted and cached
 * per user. Other parts of the schedule read and publish through here so there is one list.
 */
internal class ScheduleEventsRepository(
    private val pb: PocketBaseClient,
    private val crypto: CryptoClient,
    kv: KeyValueStore,
    private val session: ScheduleSession,
) {
    private val eventsCache = OfflineCache(kv, UserKeys.SCHEDULE_EVENTS, ListSerializer(ScheduleEvent.serializer()))

    /** Neptun classes stay on the device: each one fetches the calendar itself. */
    private val neptunStore = OfflineCache(kv, UserKeys.NEPTUN_EVENTS, LocalNeptun.serializer())

    private val userId: String? get() = session.userId
    private val sessions get() = session.sessions
    private val online: Boolean get() = session.online

    private val _events = MutableStateFlow<List<ScheduleEvent>>(emptyList())
    val events: StateFlow<List<ScheduleEvent>> = _events.asStateFlow()

    private val _eventsLoading = MutableStateFlow(true)
    val eventsLoading: StateFlow<Boolean> = _eventsLoading.asStateFlow()

    private val _eventsError = MutableStateFlow<String?>(null)
    val eventsError: StateFlow<String?> = _eventsError.asStateFlow()

    private val _isCreating = MutableStateFlow(false)
    val isCreatingEvent: StateFlow<Boolean> = _isCreating.asStateFlow()

    // Written from whichever Default thread a coroutine lands on.
    @Volatile private var eventsFetchedAt = 0L
    private val staleGate = StaleGate(EVENTS_STALE_MS)

    /** The load in flight, keyed by the write epoch it began in. */
    private val loadFlight = SingleFlight<Int, Unit>()

    /** The cloud fetch in flight, keyed by the account and write epoch it began in. */
    private val fetchFlight = SingleFlight<Pair<String, Int>, List<ScheduleEvent>>()

    /**
     * Bumped by every write. A load or fetch that started before a write may have read the
     * collection without it, so it is never joined or published after the bump.
     */
    @Volatile private var writeEpoch = 0

    /** Forget the previous account; a new one paints its cached classes first. */
    suspend fun onUserChanged(uid: String?) {
        eventsFetchedAt = 0L
        // The previous account's load and fetch were cancelled with its session scope.
        _eventsError.value = null
        if (uid == null) {
            _events.value = emptyList()
            _eventsLoading.value = true
            return
        }
        val cached = cachedView(uid)
        _events.value = cached.orEmpty()
        _eventsLoading.value = cached == null && online
    }

    /** Refresh when stale (15 min). */
    fun ensureFresh() {
        val uid = userId ?: return
        if (staleGate.isStale(eventsFetchedAt)) sessions.launchFor(uid) { runSuspendCatching { refreshEvents() } }
    }

    suspend fun cached(uid: String): List<ScheduleEvent>? = cachedView(uid)

    /** The last full list, with this device's own Neptun classes when it has fetched them since. */
    private suspend fun cachedView(uid: String): List<ScheduleEvent>? {
        val cached = eventsCache.read(uid)
        val local = neptunStore.read(uid) ?: return cached
        return sortEvents(cached.orEmpty().filter { it.source != "neptun" } + local.events)
    }

    suspend fun localNeptun(uid: String): LocalNeptun? = neptunStore.read(uid)

    /**
     * Keeps [events] as this device's Neptun classes, then drops the copy older versions kept on
     * the server (best effort: the device's own copy is what counts from now on).
     */
    suspend fun replaceNeptun(uid: String, events: List<ScheduleEvent>, syncedAtMs: Long) {
        writeEpoch++
        neptunStore.write(uid, LocalNeptun(withNeptunIds(events), syncedAtMs))
        dropServerNeptunRows(uid)
    }

    /** No Neptun classes on this device (the link was removed or the classes cleared). */
    suspend fun clearNeptun(uid: String) {
        writeEpoch++
        val syncedAt = neptunStore.read(uid)?.syncedAtMs ?: 0
        neptunStore.write(uid, LocalNeptun(emptyList(), syncedAt))
        dropServerNeptunRows(uid)
    }

    private suspend fun dropServerNeptunRows(uid: String) = runSuspendCatching {
        val rows = pb.collection(LEGACY_NEPTUN).getFullList(filter = "user = ${pbString(uid)}")
        coroutineScope { rows.map { row -> async { pb.collection(LEGACY_NEPTUN).delete(row.string("id").orEmpty()) } }.awaitAll() }
    }

    /** Ids that stay put across syncs while the class does: what it is, when and where. */
    private fun withNeptunIds(events: List<ScheduleEvent>): List<ScheduleEvent> {
        val seen = HashMap<String, Int>()
        return events.map { e ->
            val base = listOf(e.courseCode, e.courseName, e.dayOfWeek, e.startTime, e.endTime, e.eventType, e.location, e.semester)
                .joinToString("|").hashCode().toUInt().toString(16)
            val n = seen.getOrElse(base) { 0 }
            seen[base] = n + 1
            e.copy(id = if (n == 0) "neptun-$base" else "neptun-$base-$n", source = "neptun")
        }
    }

    /** Classes just read from the cloud by someone else. */
    fun show(latest: List<ScheduleEvent>) {
        _events.value = latest
    }

    /** As [show], and they count as a fresh load. */
    fun publish(latest: List<ScheduleEvent>) {
        show(latest)
        eventsFetchedAt = Clock.System.now().toEpochMilliseconds()
    }

    /** The fetch: cache offline; cloud otherwise, falling back to a non-empty cache. */
    suspend fun refreshEvents(force: Boolean = false) {
        val uid = userId ?: return
        // A write bumps the epoch, so a load that began before it is never joined.
        val epoch = writeEpoch
        if (!force && loadFlight.running(epoch) == null && !staleGate.isStale(eventsFetchedAt)) return
        loadFlight.join(epoch, sessions.scopeFor(uid)) { loadEvents(uid) }.await()
    }

    private suspend fun loadEvents(uid: String) {
        try {
            if (!online) {
                _events.value = cachedView(uid).orEmpty()
                return
            }
            try {
                val epoch = writeEpoch
                val fresh = fetchShared(uid)
                // A write landed meanwhile: its own reload publishes the newer list.
                if (writeEpoch != epoch) return
                currentCoroutineContext().ensureActive()
                _events.value = fresh
                _eventsError.value = null
                eventsFetchedAt = Clock.System.now().toEpochMilliseconds()
            } catch (e: Throwable) {
                // The fetch is shared: a cancellation that is not this load's own falls back to the cache like a failure.
                rethrowIfOwnCancellation(e)
                val cached = cachedView(uid)
                if (!cached.isNullOrEmpty()) _events.value = cached
                else _eventsError.value = EVENTS_LOAD_FAILED
            }
        } finally {
            _eventsLoading.value = false
        }
    }

    /**
     * The cloud fetch, joined by anyone asking while one is in flight: cold start, pull to
     * refresh and a save all want the same data, and each would otherwise pay for it.
     */
    internal suspend fun fetchShared(uid: String): List<ScheduleEvent> =
        fetchFlight.join(uid to writeEpoch, sessions.scopeFor(uid)) { fetchEventsFromCloud(uid) }.await()

    /**
     * Manual classes from the cloud, Neptun classes from this device. Until a device has fetched
     * Neptun itself it shows the copy older versions kept on the server.
     */
    suspend fun fetchEventsFromCloud(uid: String): List<ScheduleEvent> {
        val owner = "user = ${pbString(uid)}"
        val local = neptunStore.read(uid)
        val (manualRows, neptunRows) = coroutineScope {
            val manual = async { pb.collection("schedule_events").getFullList(filter = owner, sort = "day_of_week,start_time") }
            val neptun = async {
                if (local != null) emptyList() else runSuspendCatching { pb.collection(LEGACY_NEPTUN).getFullList(filter = owner) }.getOrDefault(emptyList())
            }
            manual.await() to neptun.await()
        }
        val clear = crypto.decryptAll(
            manualRows.flatMap { row -> ManualColumns.ciphertexts(row) } +
                neptunRows.flatMap { row -> NeptunColumns.ciphertexts(row) },
        )
        val manualFieldCount = manualRows.size * ManualColumns.names.size
        val manual = manualRows.mapIndexed { i, row ->
            val c = ManualColumns.clear(clear, i)
            if (c.hasCiphertext) error("Could not decrypt the latest class schedule.")
            adaptManualRow(row, c["course_name"], c["instructor"], c["location"])
        }
        val neptunClear = clear.drop(manualFieldCount)
        val neptun = local?.events ?: neptunRows.mapIndexed { i, row ->
            val c = NeptunColumns.clear(neptunClear, i)
            if (c.hasCiphertext) error("Could not decrypt the latest Neptun schedule.")
            adaptNeptunRow(row, c)
        }
        val all = sortEvents(manual + neptun)
        eventsCache.write(uid, all)
        return all
    }

    private fun sortEvents(events: List<ScheduleEvent>) =
        events.sortedWith(compareBy<ScheduleEvent> { it.dayOfWeek }.thenBy { it.startTime })

    private fun adaptManualRow(row: JsonObject, name: String?, instructor: String?, location: String?) = ScheduleEvent(
        id = row.string("id").orEmpty(),
        userId = row.string("user").orEmpty(),
        courseName = name.orEmpty(),
        courseCode = row.string("course_code").orEmpty(),
        instructor = instructor.orEmpty(),
        location = location.orEmpty(),
        dayOfWeek = row.int("day_of_week") ?: 0,
        startTime = row.string("start_time").orEmpty(),
        endTime = row.string("end_time").orEmpty(),
        color = row.string("color").orEmpty(),
        semester = row.string("semester").orEmpty(),
        semesterStart = row.string("semester_start"),
        semesterEnd = row.string("semester_end"),
        eventType = row.string("event_type").orEmpty(),
        attendanceType = row.string("attendance_type"),
        csvMetadata = row["csv_metadata"]?.takeIf { it !is JsonNull },
        createdAt = row.string("created_at").orEmpty(),
        updatedAt = row.string("updated_at").orEmpty(),
        source = "manual",
    )

    /**
     * The row body create and update share: [ManualColumns] encrypted, the rest of the editor's output
     * in the clear. [extra] adds what differs between the two.
     */
    private suspend fun manualBody(data: ScheduleFormData, extra: JsonObjectBuilder.() -> Unit): JsonObject {
        val enc = ManualColumns.encrypt(
            mapOf("course_name" to data.courseName, "instructor" to data.instructor, "location" to data.location),
        ) { crypto.encrypt(it) }
        return buildJsonObject {
            for (name in ManualColumns.names) put(name, enc.getValue(name))
            put("course_code", data.courseCode)
            put("day_of_week", data.dayOfWeek)
            put("start_time", data.startTime)
            put("end_time", data.endTime)
            put("color", data.color)
            put("semester", data.semester)
            // Frequency rides along in csv_metadata: there is no column for it. An edit replaces
            // csv_metadata outright, so only the frequency survives.
            put("csv_metadata", setFrequencyInMetadata(null, data.frequency))
            extra()
        }
    }

    suspend fun createEvent(data: ScheduleFormData): ScheduleEvent {
        _isCreating.value = true
        try {
            val uid = session.requireUserId()
            val body = manualBody(data) {
                put("semester_start", data.semesterStart)
                put("semester_end", data.semesterEnd)
                put("attendance_type", data.attendanceType ?: "unknown")
                put("user", uid)
            }
            val record = pb.collection("schedule_events").create(body)
            return adaptManualRow(record, data.courseName, data.instructor, data.location)
        } finally {
            _isCreating.value = false
            invalidateEvents()
        }
    }

    suspend fun updateEvent(id: String, data: ScheduleFormData): ScheduleEvent {
        session.requireUserId()
        val body = manualBody(data) {
            // The editor has no date fields: a PATCH without them keeps the dates the class already has.
            data.semesterStart?.let { put("semester_start", it) }
            data.semesterEnd?.let { put("semester_end", it) }
            put("attendance_type", data.attendanceType)
        }
        try {
            val record = pb.collection("schedule_events").update(id, body)
            return adaptManualRow(record, data.courseName, data.instructor, data.location)
        } finally {
            invalidateEvents()
        }
    }

    suspend fun deleteEvent(id: String) {
        session.requireUserId()
        try {
            pb.collection("schedule_events").delete(id)
        } finally {
            invalidateEvents()
        }
    }

    /** Delete every manual and Neptun class. */
    suspend fun deleteAll() {
        val uid = session.requireUserId()
        val owner = "user = ${pbString(uid)}"
        coroutineScope {
            pb.collection("schedule_events").getFullList(filter = owner)
                .map { row -> async { pb.collection("schedule_events").delete(row.string("id").orEmpty()) } }.awaitAll()
        }
        clearNeptun(uid)
    }

    suspend fun invalidateEvents() {
        writeEpoch++
        eventsFetchedAt = 0L
        runSuspendCatching { refreshEvents(force = true) }
    }

    private companion object {
        const val EVENTS_STALE_MS = 15L * 60 * 1000
        const val EVENTS_LOAD_FAILED = "Could not load your classes. Pull down to try again."
        /** The encrypted columns of `schedule_events`, shared by create, update and the fetch. */
        val ManualColumns = EncryptedColumns(listOf("course_name", "instructor", "location"))

        /** Where older versions kept Neptun classes; read until a device fetches its own, then emptied. */
        const val LEGACY_NEPTUN = "neptun_schedule_events"
    }
}
