package org.ssm.flightradar.persistence

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.bson.types.ObjectId
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

interface FlightStore {
    suspend fun loadAll(): List<FlightCacheDocument>

    /** Inserts or replaces the document with this id. */
    suspend fun save(doc: FlightCacheDocument)
}

/**
 * All known flights by callsign, in memory, saved to [store] in the background.
 *
 * FerretDB can only look documents up by _id. Any other filter reads the whole collection, which
 * takes seconds on a Raspberry Pi. This process is the only writer, so memory is always current.
 */
class FlightIndex(
    private val store: FlightStore,
    scope: CoroutineScope,
    private val retryMs: Long = 30_000
) {
    private val log = LoggerFactory.getLogger(FlightIndex::class.java)
    private val flights = ConcurrentHashMap<String, FlightCacheDocument>()
    private val loaded = CompletableDeferred<Unit>()
    private val unsaved = ConcurrentHashMap.newKeySet<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            load()
            for (signal in wake) saveAll()
        }
    }

    /** Suspends until the flights are loaded, so callers never mistake "not loaded" for "unknown". */
    suspend fun get(callsign: String): FlightCacheDocument? {
        loaded.await()
        return flights[callsign]
    }

    /** [change] gets the current document, or null, and returns the new one, or null to do nothing. */
    suspend fun update(callsign: String, change: (FlightCacheDocument?) -> FlightCacheDocument?) {
        loaded.await()
        flights.compute(callsign) { _, old ->
            change(old)?.let { it.copy(id = old?.id ?: it.id ?: ObjectId()) } ?: old
        }
        unsaved += callsign
        wake.trySend(Unit)
    }

    private suspend fun load() {
        while (true) {
            try {
                val started = System.nanoTime()
                // Should a callsign exist twice, keep the one that knows the route.
                store.loadAll().forEach { doc ->
                    flights.merge(doc.callsign, doc) { a, b -> if (a.departureIcao == null && b.departureIcao != null) b else a }
                }
                log.info("Loaded {} saved flights in {} ms", flights.size, (System.nanoTime() - started) / 1_000_000)
                loaded.complete(Unit)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Cache load failed, retrying: {}", e.message)
                delay(retryMs)
            }
        }
    }

    private suspend fun saveAll() {
        for (callsign in unsaved.toList()) {
            unsaved -= callsign // before reading, so that a change made meanwhile is saved again
            try {
                flights[callsign]?.let { store.save(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unsaved += callsign // goes out with the next change
                log.warn("Cache save failed for {}: {}", callsign, e.message)
                return
            }
        }
    }
}
