package org.ssm.flightradar.persistence

import kotlinx.coroutines.*
import org.bson.types.ObjectId
import kotlin.test.*

class DailyBudgetTest {
    private class Store(vararg docs: DailyCounterDocument) : CounterStore {
        val saved = docs.associateBy { it.id!! }.toMutableMap()
        var findFailures = 0
        var saveFails = false
        override suspend fun find(date: String): DailyCounterDocument? {
            if (findFailures-- > 0) error("down")
            return saved.values.find { it.date == date }
        }
        override suspend fun save(doc: DailyCounterDocument) {
            if (saveFails) error("down")
            saved[doc.id!!] = doc
        }
    }

    private fun test(store: Store, block: suspend CoroutineScope.(DailyBudget) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try { withTimeout(5_000) { block(DailyBudget(store, scope, "2026-12-24", retryMs = 20)) } } finally { scope.cancel() }
    }

    @Test
    fun `continues today's count after a restart`() {
        val store = Store(DailyCounterDocument(ObjectId(), "2026-12-24", 13)).apply { findFailures = 2 }
        test(store) { b ->
            assertEquals(listOf(true, true, false), List(3) { b.tryAcquire("2026-12-24", 15) })
            assertEquals(15, store.saved.values.single().count)
        }
    }

    @Test
    fun `new day starts at zero in its own document`() {
        val store = Store(DailyCounterDocument(ObjectId(), "2026-12-24", 15))
        test(store) { b ->
            assertFalse(b.tryAcquire("2026-12-24", 15))
            assertTrue(b.tryAcquire("2026-12-25", 15))
            assertEquals(mapOf("2026-12-24" to 15, "2026-12-25" to 1), store.saved.values.associate { it.date to it.count })
        }
    }

    @Test
    fun `simultaneous requests can't exceed the limit`() = test(Store()) { b ->
        assertEquals(5, List(50) { async(Dispatchers.Default) { b.tryAcquire("2026-12-24", 5) } }.awaitAll().count { it })
    }

    @Test
    fun `no call without a saved count`() {
        val store = Store().apply { saveFails = true }
        test(store) { b ->
            assertFailsWith<IllegalStateException> { b.tryAcquire("2026-12-24", 5) }
            store.saveFails = false
            assertTrue(b.tryAcquire("2026-12-24", 5))
            assertEquals(1, store.saved.values.single().count)
        }
    }
}
