package org.ssm.flightradar.service

import kotlinx.coroutines.runBlocking
import org.ssm.flightradar.datasource.OpenMeteoResponse
import kotlin.test.*

class WeatherServiceTest {
    private var now = 1_800_000_000L
    private var calls = 0
    private var fail = false
    private val service = WeatherService({
        calls++
        if (fail) error("down")
        OpenMeteoResponse(
            OpenMeteoResponse.Current(9.7, 6.9, 94, 17.6, 66, 0, 100),
            OpenMeteoResponse.Daily(listOf("2026-12-24T08:34"), listOf("2026-12-24T16:24")),
            OpenMeteoResponse.Hourly(
                time = listOf("2026-12-24T23:00", "2026-12-25T00:00", "2026-12-25T01:00"),
                temperature = listOf(10.0, 9.7, null),
                code = listOf(61, 55, 51),
                rainPct = listOf(100, null, 80),
                isDay = listOf(0, 0, 0)
            )
        )
    }) { now }

    @Test
    fun `maps and caches`() = runBlocking {
        val w = assertNotNull(service.current())
        assertEquals("Freezing rain", w.condition)
        assertEquals("08:34", w.sunrise)
        assertFalse(w.isDay)
        now += 599
        service.current()
        assertEquals(1, calls)
    }

    @Test
    fun `forecast skips the current hour and incomplete hours`() = runBlocking {
        val h = service.current()!!.hourly.single()
        assertEquals("00:00", h.time)
        assertEquals(9.7, h.temperatureC)
        assertNull(h.rainPct)
        assertFalse(h.isDay)
    }

    @Test
    fun `serves old value on failure until it is too old`() = runBlocking {
        service.current()
        fail = true
        now += 700
        assertNotNull(service.current())
        now += 3 * 3600
        assertNull(service.current())
    }

    @Test
    fun `moon phase matches known dates`() {
        assertEquals(0.5, WeatherService.moonPhase(1_737_757_620L - 11 * 86_400L), 0.04)  // full 2025-01-13
        val newMoon = WeatherService.moonPhase(1_738_154_160L)                             // new 2025-01-29
        assertTrue(newMoon < 0.04 || newMoon > 0.96)
    }
}
