package org.ssm.flightradar.persistence

import kotlinx.coroutines.*
import org.bson.types.ObjectId
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

class FlightIndexTest {
    private class Store(vararg docs: FlightCacheDocument) : FlightStore {
        val saved = ConcurrentHashMap(docs.associateBy { it.id!! })
        @Volatile var loadFailures = 0
        @Volatile var saveFailures = 0
        override suspend fun loadAll(): List<FlightCacheDocument> {
            if (loadFailures-- > 0) error("down")
            return saved.values.toList()
        }
        override suspend fun save(doc: FlightCacheDocument) {
            if (saveFailures-- > 0) error("down")
            saved[doc.id!!] = doc
        }
    }

    private fun doc(route: String? = null) = FlightCacheDocument(
        id = ObjectId(), callsign = "DLH1", icao24 = "a", departureIcao = route, firstSeenEpoch = 1, cachedAtEpoch = 1
    )

    private fun test(store: Store, block: suspend (FlightIndex) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try { withTimeout(5_000) { block(FlightIndex(store, scope, retryMs = 20)) } } finally { scope.cancel() }
    }

    private suspend fun eventually(check: () -> Boolean) { while (!check()) delay(5) }

    @Test
    fun `known flight is updated under its existing id`() {
        val old = doc("EDDF"); val store = Store(old)
        test(store) { index ->
            index.update("DLH1") { it!!.copy(lastSeenEpoch = 9) }
            assertEquals("EDDF", index.get("DLH1")!!.departureIcao)
            eventually { store.saved[old.id]?.lastSeenEpoch == 9L }
            assertEquals(1, store.saved.size)
        }
    }

    @Test
    fun `new flight gets an id, null change does nothing`() {
        val store = Store()
        test(store) { index ->
            index.update("DLH1") { null }
            assertNull(index.get("DLH1"))
            index.update("DLH1") { doc().copy(id = null) }
            eventually { store.saved.size == 1 }
        }
    }

    @Test
    fun `duplicate callsign keeps the known route`() =
        test(Store(doc(), doc("EDDF"), doc())) { assertEquals("EDDF", it.get("DLH1")!!.departureIcao) }

    @Test
    fun `failed load is retried and never looks like an unknown flight`() =
        test(Store(doc("EDDF")).apply { loadFailures = 2 }) { assertEquals("EDDF", it.get("DLH1")!!.departureIcao) }

    @Test
    fun `failed save goes out with the next change`() {
        val store = Store().apply { saveFailures = 1 }
        test(store) { index ->
            index.update("DLH1") { doc() }
            eventually { store.saveFailures <= 0 }
            index.update("DLH2") { doc().copy(callsign = "DLH2") }
            eventually { store.saved.size == 2 }
        }
    }
}
