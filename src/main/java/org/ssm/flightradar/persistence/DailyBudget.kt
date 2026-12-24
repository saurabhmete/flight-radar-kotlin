package org.ssm.flightradar.persistence

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bson.types.ObjectId
import org.slf4j.LoggerFactory

interface CounterStore {
    suspend fun find(date: String): DailyCounterDocument?

    /** Inserts or replaces the document with this id. */
    suspend fun save(doc: DailyCounterDocument)
}

/**
 * Counts paid API calls per day. Today's count is read once at startup, since searching by date is
 * slow in FerretDB (see [FlightIndex]). This process is the only writer.
 */
class DailyBudget(
    private val store: CounterStore,
    scope: CoroutineScope,
    today: String,
    private val retryMs: Long = 30_000
) {
    private val log = LoggerFactory.getLogger(DailyBudget::class.java)
    private val mutex = Mutex()
    private val loaded = CompletableDeferred<Unit>()
    private var current: DailyCounterDocument? = null

    init {
        scope.launch {
            while (!loaded.isCompleted) {
                try {
                    current = store.find(today)
                    log.info("Paid lookups used today: {}", current?.count ?: 0)
                    loaded.complete(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Budget load failed, retrying: {}", e.message)
                    delay(retryMs)
                }
            }
        }
    }

    /** True only once the call is saved, so neither a restart nor an outage can exceed the limit. */
    suspend fun tryAcquire(date: String, maxPerDay: Int): Boolean {
        loaded.await()
        return mutex.withLock {
            val doc = current?.takeIf { it.date == date } ?: DailyCounterDocument(ObjectId(), date, 0)
            if (doc.count >= maxPerDay) return@withLock false
            val next = doc.copy(count = doc.count + 1)
            // Remember the id first: if this is cut short after saving, a retry must not add a second document.
            current = doc
            store.save(next)
            current = next
            true
        }
    }
}
