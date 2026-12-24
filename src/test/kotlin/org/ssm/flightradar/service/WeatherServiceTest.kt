package org.ssm.flightradar.service

import kotlinx.coroutines.runBlocking
import org.ssm.flightradar.api.dto.HourDto
import org.ssm.flightradar.api.dto.WeatherDto
import org.ssm.flightradar.datasource.OpenMeteoResponse
import org.ssm.flightradar.datasource.RadarClient
import org.ssm.flightradar.datasource.RadarFrame
import kotlin.test.*

class WeatherServiceTest {
    private var now = 1_800_000_000L
    private var calls = 0
    private var fail = false
    private var frames: List<RadarFrame>? = null   // null = radar down
    private var radarCalls = 0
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
    }, { radarCalls++; frames ?: error("radar down") }) { now }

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

    // ── Radar ──

    private val t0 = 1_800_000_000L
    private fun radar(vararg mmH: Double) = mmH.mapIndexed { i, v -> RadarFrame(t0 + i * 300L, v) }
    private fun weather(code: Int, temp: Double = 8.0, cloud: Int = 100, hourly: List<HourDto> = emptyList()) =
        WeatherDto(temp, temp, 90, 10.0, cloud, code, WeatherService.condition(code), true, null, null, 0.0, t0, hourly)
    private fun hour(time: String, code: Int, pct: Int) = HourDto(time, 8.0, pct, code, true)

    @Test
    fun `radar decides whether it is raining now`() {
        fun code(model: Int, mmH: Double, temp: Double = 8.0, cloud: Int = 100) =
            WeatherService.withRadar(weather(model, temp, cloud), radar(mmH, mmH, mmH, mmH), t0).code
        assertEquals(61, code(3, 1.0), "model missed the rain")
        assertEquals(3, code(63, 0.0), "model rain that isn't there")
        assertEquals(1, code(80, 0.0, cloud = 10))
        assertEquals(53, code(53, 0.12), "trace: keep drizzle")
        assertEquals(73, code(3, 1.0, temp = -2.0))
        assertEquals(95, code(95, 5.0), "keep the thunderstorm")
        assertEquals(3, code(3, 0.0))
    }

    @Test
    fun `radar hints`() {
        fun hint(model: Int, vararg mmH: Double) = WeatherService.withRadar(weather(model), radar(*mmH), t0).hint
        assertEquals("Rain in 10 min", hint(3, 0.0, 0.0, 1.0, 1.0, 1.0))
        assertEquals("", hint(3, 0.0, 0.0, 1.0, 0.0, 0.0), "single echo")
        assertEquals("Dry in 15 min", hint(61, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0))
        assertEquals("", hint(61, 1.0, 0.0, 1.0, 1.0, 1.0), "short gap")
        assertEquals("Dry in 15 min", hint(55, 0.12, 0.12, 0.12, 0.0, 0.0, 0.0), "a trace is still drizzle")
    }

    @Test
    fun `hours covered by radar don't produce a hint, later ones do`() {
        val hours = listOf(hour("15:00", 61, 90), hour("16:00", 3, 0), hour("17:00", 61, 80))
        val dry = DoubleArray(24)
        assertEquals("Rain likely around 17:00", WeatherService.withRadar(weather(3, hourly = hours), radar(*dry), t0).hint)
        assertEquals("Rain likely around 15:00", WeatherService.withRadar(weather(3, hourly = hours), emptyList(), t0).hint)
    }

    @Test
    fun `radar outage falls back to the model, then to old frames`() = runBlocking {
        assertNull(service.current()!!.rainMmH)
        assertEquals(66, service.current()!!.code)
        assertEquals(1, radarCalls, "no hammering after a failure")
        frames = List(24) { RadarFrame(now + it * 300L, 0.0) }
        now += 60
        assertEquals(0.0, service.current()!!.rainMmH)
        assertEquals(3, service.current()!!.code)
        frames = null
        now += 1200
        assertEquals(0.0, service.current()!!.rainMmH)
    }

    @Test
    fun `parses the observer's square`() {
        val f = RadarClient.parse("""{"radar":[
            {"timestamp":"2026-12-24T22:30:00+00:00","source":"x","precipitation_5":[[0,0,0],[0,null,0],[0,0,0]]},
            {"timestamp":"2026-12-24T22:25:00+00:00","source":"x","precipitation_5":[[1,2,3],[4,50,6],[7,8,9]]}],
            "latlon_position":{"x":0.547,"y":0.867}}""")
        assertEquals(1, f.size)
        assertEquals(6.0, f[0].mmPerHour, 1e-9)
        assertEquals(1_798_151_100L, f[0].epoch)
    }
}
