package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.auth.AuthRepository
import dev.southstar21.vectra.core.auth.SessionListener
import dev.southstar21.vectra.core.data.KeyValueStore
import dev.southstar21.vectra.core.data.OfflineCache
import dev.southstar21.vectra.core.data.UserKeys
import dev.southstar21.vectra.core.platform.Connectivity
import dev.southstar21.vectra.core.platform.Notifier
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.vault.Links
import dev.southstar21.vectra.core.vault.MoodleLink
import dev.southstar21.vectra.core.vault.VaultState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/** Where the Moodle link stands on this device. */
internal enum class MoodleStatus { None, Locked, Ready, Syncing, KeyExpired, Error }

/** The deadline or announcement open in the detail sheet (MO_09). */
internal sealed interface MoodleSelection {
    data class Deadline(val id: Long) : MoodleSelection
    data class Announcement(val id: Long) : MoodleSelection
}

/**
 * Moodle on this device: the link (sealed in the account's vault), a snapshot of courses,
 * deadlines, grades and announcements fetched over the device's own connection, and the
 * notifications for what is new since the last fetch.
 */
internal class MoodleRepository(
    private val api: MoodleApi,
    private val links: Links,
    private val auth: AuthRepository,
    kv: KeyValueStore,
    private val connectivity: Connectivity,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Files opened from Moodle; their copies go when Moodle is unlinked. */
    private val files: MoodleFiles? = null,
    /** Forgets the university sign-in in the app's own browser. */
    private val forgetSignIn: suspend () -> Unit = {},
) : SessionListener {
    private val fetcher = MoodleFetcher(api, clockMs)
    private val cache = OfflineCache(kv, UserKeys.MOODLE, MoodleSnapshot.serializer())
    private val lock = Mutex()

    /**
     * Guards writes of the snapshot (a fetch's result, the user's edits, unlinking) without
     * waiting for a fetch, which [lock] holds for as long as Moodle takes to answer.
     */
    private val writeLock = Mutex()

    /** Bumped when the link is replaced or removed, so a fetch already under way drops its result. */
    private var generation = 0

    private val _snapshot = MutableStateFlow<MoodleSnapshot?>(null)
    val snapshot: StateFlow<MoodleSnapshot?> = _snapshot.asStateFlow()

    /** Whose cached snapshot is in [snapshot] (or known to be missing); null while it is being read. */
    private val _loadedUser = MutableStateFlow<String?>(null)
    val loadedUser: StateFlow<String?> = _loadedUser.asStateFlow()

    private val _status = MutableStateFlow(MoodleStatus.None)
    val status: StateFlow<MoodleStatus> = _status.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _selection = MutableStateFlow<MoodleSelection?>(null)
    val selection: StateFlow<MoodleSelection?> = _selection.asStateFlow()

    /** Opens the detail sheet; an announcement counts as read. */
    fun select(item: MoodleSelection?) {
        _selection.value = item
        if (item is MoodleSelection.Announcement) scope.launch { markSeen(item.id) }
    }

    init {
        scope.launch {
            auth.currentUserId.collect { uid ->
                _loadedUser.value = null
                _snapshot.value = uid?.let { cache.read(it) }
                _loadedUser.value = uid
            }
        }
        scope.launch {
            combine(auth.profile, _loadedUser) { profile, loaded -> profile?.takeIf { it.id == loaded } }.collect { profile ->
                updateStatus()
                // Unlinked on another device: what this one fetched goes too.
                if (profile?.hasMoodleLink == false && _snapshot.value != null) dropData()
                ensureFresh()
            }
        }
        scope.launch { links.vaultState.collect { updateStatus(); if (it is VaultState.Ready) ensureFresh() } }
    }

    /** With [afterSync], a sync that ended without a result leaves Syncing for that status first. */
    private fun updateStatus(afterSync: MoodleStatus? = null) {
        val profile = auth.profile.value
        val current = _status.value.let { if (it == MoodleStatus.Syncing && afterSync != null) afterSync else it }
        _status.value = when {
            profile?.hasMoodleLink != true -> MoodleStatus.None
            links.vaultState.value is VaultState.Locked -> MoodleStatus.Locked
            current == MoodleStatus.Syncing || current == MoodleStatus.KeyExpired || current == MoodleStatus.Error -> current
            else -> MoodleStatus.Ready
        }
    }

    /** Fetches again when the snapshot is over 30 minutes old (or there is none). */
    fun ensureFresh() {
        // Not before the cache is read: "no snapshot" would look like a first sync and lose the user's choices.
        if (_loadedUser.value == null || _loadedUser.value != auth.currentUserId.value) return
        val snap = _snapshot.value
        if (snap != null && clockMs() - snap.fetchedAtMs < STALE_MS) return
        if (auth.profile.value?.hasMoodleLink != true || !connectivity.online.value) return
        scope.launch { runSuspendCatching { refresh() } }
    }

    /** Signs in with what [MoodleLogin] got and saves the link, then fetches everything. */
    suspend fun link(link: MoodleLink) {
        links.setMoodle(link)
        writeLock.withLock { generation++ }
        _status.value = MoodleStatus.Ready
        _error.value = null
        refresh(force = true)
    }

    /** Removes the link and everything fetched with it. */
    suspend fun unlink() {
        writeLock.withLock { generation++ }
        links.setMoodle(null)
        dropData()
    }

    private suspend fun dropData() {
        writeLock.withLock {
            // A fetch that started while the link was being removed must not bring it back either.
            generation++
            auth.currentUserId.value?.let { cache.clear(it) }
            _snapshot.value = null
            _status.value = MoodleStatus.None
            _error.value = null
            _selection.value = null
        }
        files?.clear()
        runSuspendCatching { forgetSignIn() }
    }

    /** Fetches courses, deadlines, grades and announcements. Returns false when it could not. */
    suspend fun refresh(force: Boolean = false): Boolean = lock.withLock {
        val uid = auth.currentUserId.value ?: return@withLock false
        // The cached snapshot first: without it this would pass for a first sync.
        combine(_loadedUser, auth.currentUserId) { loaded, now -> loaded == uid || now != uid }.first { it }
        val prev = _snapshot.value
        if (!force && prev != null && clockMs() - prev.fetchedAtMs < MIN_REFRESH_MS) return@withLock true
        val link = links.moodle() ?: run {
            updateStatus()
            _error.value = "Vectra couldn't read your Moodle link. Link Moodle again."
            return@withLock false
        }
        val started = writeLock.withLock { generation }
        val before = _status.value
        _status.value = MoodleStatus.Syncing
        val fetched = try {
            runSuspendCatching { fetcher.snapshot(link, prev) }
        } catch (e: CancellationException) {
            // The caller went away mid-fetch (a closed sheet): back to how it was, not stuck at Syncing.
            updateStatus(afterSync = before)
            throw e
        }
        writeLock.withLock {
            // Unlinked, linked again or signed out meanwhile: this result belongs to nothing on screen.
            if (generation != started || auth.currentUserId.value != uid) {
                // Not left at Syncing when the unlink that dropped it failed.
                updateStatus(afterSync = MoodleStatus.Ready)
                return@withLock false
            }
            val fresh = fetched.getOrElse { return@withLock failed(it) }
            val next = withEditsSince(_snapshot.value, prev, fresh)
            cache.write(uid, next)
            _snapshot.value = next
            _status.value = MoodleStatus.Ready
            _error.value = null
            if (prev != null && prev.siteUrl == next.siteUrl && next.notify) notifyChanges(notifier, prev, next)
            true
        }
    }

    /** A sync that failed: a refused key asks to sign in again; anything else keeps the last data. */
    private fun failed(e: Throwable): Boolean {
        val moodle = e as? MoodleException
        _status.value = if (moodle?.keyExpired == true) MoodleStatus.KeyExpired else MoodleStatus.Error
        _error.value = moodle?.message ?: "Couldn't reach Moodle. Showing what was fetched last."
        return false
    }

    /** A course's sections and files, fetched when the course is first opened (MO_07 Materials). */
    suspend fun materials(courseId: Long, force: Boolean = false): List<MoodleSection>? {
        val snap = _snapshot.value ?: return null
        val known = snap.materials[courseId]
        if ((known != null && !force) || MoodleFeature.Materials !in snap.features) return known
        val fetched = links.moodle()?.let { link -> runSuspendCatching { fetcher.materials(link, courseId) }.getOrNull() }
        if (fetched != null) edit { it.copy(materials = it.materials + (courseId to fetched)) }
        return fetched ?: known
    }

    /** Changes the stored snapshot (the user's own choices); nothing is fetched. */
    suspend fun edit(change: (MoodleSnapshot) -> MoodleSnapshot) = writeLock.withLock {
        val uid = auth.currentUserId.value ?: return@withLock
        val next = change(_snapshot.value ?: return@withLock)
        _snapshot.value = next
        cache.write(uid, next)
    }

    override suspend fun onSessionCleared() {
        _snapshot.value = null
        _status.value = MoodleStatus.None
        _error.value = null
        runSuspendCatching { forgetSignIn() }
    }

    companion object {
        const val STALE_MS = 30 * 60 * 1000L
        /** "Sync now" more often than this just shows what is there. */
        const val MIN_REFRESH_MS = 20 * 1000L
    }
}

/**
 * [fresh] with the user's own choices made in [live] while it was fetched from [prev]: pairings,
 * what was read, notifications and opened materials.
 */
private fun withEditsSince(live: MoodleSnapshot?, prev: MoodleSnapshot?, fresh: MoodleSnapshot): MoodleSnapshot {
    if (live == null || live === prev || live.siteUrl != fresh.siteUrl) return fresh
    return fresh.copy(
        overrides = live.overrides,
        seenAnnouncements = live.seenAnnouncements,
        notify = live.notify,
        materials = live.materials.filterKeys { id -> fresh.courses.any { it.id == id } },
    )
}

/** MO_10: a new grade or announcement since the last fetch. */
private fun notifyChanges(notifier: Notifier, prev: MoodleSnapshot, next: MoodleSnapshot) {
    val oldGrades = prev.grades.associate { (it.courseId to it.itemId) to it.grade }
    next.grades.filter { !it.isCourseTotal && oldGrades[it.courseId to it.itemId] != it.grade }.take(3).forEach { g ->
        val course = next.course(g.courseId)?.fullName.orEmpty()
        notifier.show("New grade: ${g.grade}", listOf(g.name, course).filter { it.isNotBlank() }.joinToString(", "), url = "/schedule", tag = "moodle-grade-${g.itemId}")
    }
    val oldNews = prev.announcements.map { it.id }.toSet()
    next.announcements.filter { it.id !in oldNews }.take(3).forEach { a ->
        val course = next.course(a.courseId)?.fullName.orEmpty()
        notifier.show(a.subject, listOf(course, a.author).filter { it.isNotBlank() }.joinToString(", "), url = "/schedule", tag = "moodle-news-${a.id}")
    }
}

/** Pairs a Moodle course with a timetable course ([courseKey]), or hides it with "". */
internal suspend fun MoodleRepository.setOverride(courseId: Long, courseKey: String?) = edit {
    it.copy(overrides = if (courseKey == null) it.overrides - courseId else it.overrides + (courseId to courseKey))
}

/** Turns Moodle notifications on this device on or off. */
internal suspend fun MoodleRepository.setNotify(on: Boolean) = edit { it.copy(notify = on) }

internal suspend fun MoodleRepository.markSeen(announcementId: Long) = edit { it.copy(seenAnnouncements = it.seenAnnouncements + announcementId) }
