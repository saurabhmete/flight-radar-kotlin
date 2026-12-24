package org.ssm.flightradar.service

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.ssm.flightradar.datasource.OpenSkyDataSource
import org.ssm.flightradar.datasource.OpenSkyException
import org.ssm.flightradar.domain.FeedStatus
import org.ssm.flightradar.domain.FlightState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlightServiceTest {

    private var now = 1_000_000L
    private var calls = 0
    private var upstream: () -> List<FlightState> = { emptyList() }

    private val openSky = object : OpenSkyDataSource {
        override suspend fun getStatesInBoundingBox(
            lamin: Double, lomin: Double, lamax: Double, lomax: Double
        ): List<FlightState> { calls++; return upstream() }
    }
    private val service = FlightService(openSky, testConfig, enrichmentService()) { now }

    // At 10 000 m the effective visibility radius is ~89 km, well above the 40 km cap.
    private val close = FlightState("aa", "CSE1", 51.52, 7.47, 10_000.0, 250.0, 90.0)  // ~1 km
    private val far = FlightState("bb", "CSE2", 51.65, 7.70, 10_000.0, 250.0, 45.0)    // ~22 km

    @Test
    fun `sorted by distance, limited to closest`() = runBlocking {
        upstream = { listOf(far, close) }
        assertEquals(listOf("CSE1", "CSE2"), service.nearby(10).flights.map { it.callsign })
        assertEquals(listOf("CSE1"), service.nearby(1).flights.map { it.callsign })
    }

    @Test
    fun `filters low altitude and non-airline callsigns`() = runBlocking {
        upstream = { listOf(close.copy(altitude = 100.0), close.copy(callsign = "DEACV")) }
        assertEquals(emptyList(), service.nearby(10).flights)
    }

    @Test
    fun `max distance narrows but never widens the configured cap`() = runBlocking {
        val outside = close.copy(callsign = "CSE3", lat = 52.0) // ~54 km
        upstream = { listOf(close, far, outside) }
        assertEquals(1, service.nearby(10, 10.0).flights.size)
        assertEquals(2, service.nearby(10, 500.0).flights.size)
    }

    @Test
    fun `concurrent and repeated requests share one upstream call`() = runBlocking {
        upstream = { listOf(close) }
        List(10) { async { service.nearby(3) } }.awaitAll()
        now += 24
        service.nearby(3)
        assertEquals(1, calls)
        now += 1
        service.nearby(3)
        assertEquals(2, calls)
    }

    @Test
    fun `failure serves stale data, then reports unavailable rather than an empty sky`() = runBlocking {
        upstream = { listOf(close.copy(velocity = 0.0)) }
        assertEquals(FeedStatus.OK, service.nearby(3).status)

        upstream = { throw OpenSkyException("503") }
        now += 30
        service.nearby(3).let {
            assertEquals(FeedStatus.STALE, it.status)
            assertEquals(1, it.flights.size)
        }
        now += 100
        service.nearby(3).let {
            assertEquals(FeedStatus.UNAVAILABLE, it.status)
            assertEquals(0, it.flights.size)
        }
        upstream = { emptyList() }
        now += 30
        assertEquals(FeedStatus.OK, service.nearby(3).status)
    }

    @Test
    fun `honours rate limit back-off`() = runBlocking {
        upstream = { throw OpenSkyException("429", retryAfterSeconds = 600) }
        service.nearby(3)
        now += 599
        service.nearby(3)
        assertEquals(1, calls)
        now += 1
        service.nearby(3)
        assertEquals(2, calls)
    }

    @Test
    fun `cached positions are projected forward along the track`() = runBlocking {
        upstream = { listOf(close) } // 250 m/s due east
        val first = service.nearby(1).flights.single()
        now += 20
        val later = service.nearby(1).flights.single()
        assertEquals(1, calls)
        assertTrue(later.lon > first.lon)
        assertEquals(first.lat, later.lat, 1e-3)
        assertEquals(5.0, org.ssm.flightradar.util.Geo.haversineKm(first.lat, first.lon, later.lat, later.lon), 0.01)
    }
}
