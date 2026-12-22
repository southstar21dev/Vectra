package dev.southstar21.vectra.features.transit.data

import dev.southstar21.vectra.features.transit.normalizeStopIdToStation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Minutes of arrivals every per-stop query asks for. */
internal const val ArrivalsMinutesAfter = 90

/** How long requests are collected before the batch goes out. */
internal const val BatchWindowMs = 25L

/**
 * Request coalescing for per-stop arrivals. Stops
 * requested within [BatchWindowMs] go out as one `stop-arrivals` batch call, even a window with
 * a single stop: only that endpoint is cached and collapsed on the server (audit C1-03).
 */
internal class ArrivalsLoader(
    private val scope: CoroutineScope,
    private val fetchBatch: suspend (stationIds: List<String>, minutesAfter: Int) -> StopArrivalsBatch,
) {
    private val lock = Mutex()
    private var queue = LinkedHashMap<String, MutableList<CompletableDeferred<FutarArrivalsResponse>>>()
    private var timer: Job? = null

    private suspend fun flush() {
        val batch = lock.withLock {
            val b = queue
            queue = LinkedHashMap()
            timer = null
            b
        }
        val ids = batch.keys.toList()
        if (ids.isEmpty()) return
        try {
            val (responses, errors) = fetchBatch(ids, ArrivalsMinutesAfter)
            for (id in ids) {
                val r = responses[id]
                batch[id]?.forEach { w ->
                    if (r != null) w.complete(r) else w.completeExceptionally(FutarException(errors[id] ?: "Arrivals unavailable"))
                }
            }
        } catch (t: Throwable) {
            for (id in ids) batch[id]?.forEach { it.completeExceptionally(t) }
        }
    }

    /** Arrivals for one stop, coalesced with every other stop requested in the same window. */
    suspend fun load(stopId: String): FutarArrivalsResponse {
        val stationId = normalizeStopIdToStation(stopId)
        val waiter = CompletableDeferred<FutarArrivalsResponse>()
        lock.withLock {
            queue.getOrPut(stationId) { mutableListOf() }.add(waiter)
            if (timer == null) {
                timer = scope.launch {
                    delay(BatchWindowMs)
                    flush()
                }
            }
        }
        return waiter.await()
    }

    suspend fun reset() = lock.withLock {
        timer?.cancel()
        timer = null
        queue = LinkedHashMap()
    }
}
