package org.ssm.flightradar.service

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.ssm.flightradar.datasource.AeroApiClient
import org.ssm.flightradar.datasource.AeroApiClient.AeroApiFlight
import org.ssm.flightradar.domain.AircraftImageType
import org.ssm.flightradar.domain.NearbyFlight
import org.ssm.flightradar.service.enrichment.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FlightEnrichmentServiceTest {

    private val cache = FakeCache()
    private val flight = NearbyFlight(
        icao24 = "aaa111", callsign = "DLH123", altitude = 10_000.0, lat = 51.5, lon = 7.5,
        velocity = 250.0, trueTrack = 90.0, distanceKm = 5.0, bearingDeg = 0.0, elevationDeg = 60.0
    )
    private val route = Lookup.Found(RouteInfo("DLH", null, "EDDF", "EGLL"))

    @Test
    fun `photo follows the airframe, not the callsign`() = runBlocking {
        val s = enrichmentService(cache, photo = { Lookup.Found("https://img/$it") })
        assertEquals("https://img/aaa111", s.enrich(flight, 1000).aircraftImageUrl)
        assertEquals("https://img/bbb222", s.enrich(flight.copy(icao24 = "bbb222"), 90_000).aircraftImageUrl)
    }

    @Test
    fun `missing photo is not requested on every poll`() = runBlocking {
        var calls = 0
        val s = enrichmentService(cache, photo = { calls++; Lookup.NotFound })
        repeat(5) { assertEquals(AircraftImageType.SILHOUETTE, s.enrich(flight, 1000L + it * 15).aircraftImageType) }
        assertEquals(1, calls)
    }

    @Test
    fun `transient route failure is retried, unknown flight is not`() = runBlocking {
        var result: Lookup<RouteInfo> = Lookup.Failed
        var calls = 0
        val s = enrichmentService(cache, route = { calls++; result })

        s.enrich(flight, 1000)
        s.enrich(flight, 1100)
        assertEquals(1, calls, "short cooldown after a failure")

        result = route
        assertEquals("EDDF", s.enrich(flight, 1700).departure)
        assertEquals(2, calls)

        result = Lookup.NotFound
        val other = flight.copy(callsign = "DLH999")
        s.enrich(other, 2000)
        s.enrich(other, 2000 + 10 * 86_400)
        assertEquals(3, calls)
    }

    @Test
    fun `slow route lookup is retried after a minute`() = runBlocking {
        var calls = 0
        val s = enrichmentService(cache, route = { if (++calls == 1) kotlinx.coroutines.delay(60_000); route })
        assertNull(s.enrich(flight, 1000).departure)
        s.enrich(flight, 1030)
        assertEquals(1, calls)
        assertEquals("EDDF", s.enrich(flight, 1061).departure)
        assertEquals(2, calls)
    }

    @Test
    fun `simultaneous requests pay for one route lookup`() = runBlocking {
        var calls = 0
        val s = enrichmentService(cache, route = { calls++; kotlinx.coroutines.delay(20); route })
        List(5) { async { s.enrich(flight, 1000) } }.awaitAll()
        assertEquals(1, calls)
        assertEquals(1, cache.slotsUsed)
    }

    @Test
    fun `without an API key no attempt or budget is consumed`() = runBlocking {
        val s = enrichmentService(cache, testConfig.copy(aeroApiKey = ""), route = { error("must not be called") })
        assertNull(s.enrich(flight, 1000).departure)
        assertEquals(0, cache.slotsUsed)
        assertEquals(0, cache.docs.getValue("DLH123").aeroApiAttemptCount)
    }

    @Test
    fun `database outage still returns the flight and makes no paid call`() = runBlocking {
        val s = enrichmentService(FakeCache(broken = true), route = { error("must not be called") })
        assertEquals("DLH123", s.enrich(flight, 1000).callsign)
    }

    @Test
    fun `airborne flight is preferred over tomorrow's`() {
        val scheduled = AeroApiFlight(ident = "tomorrow")
        val airborne = AeroApiFlight(ident = "now", actualOff = "2026-12-24T10:00:00Z")
        val landed = AeroApiFlight(ident = "past", actualOff = "x", actualOn = "y")
        assertEquals("now", AeroApiClient.pickCurrent(listOf(scheduled, airborne, landed))?.ident)
        assertEquals("tomorrow", AeroApiClient.pickCurrent(listOf(scheduled, landed))?.ident)
        assertNull(AeroApiClient.pickCurrent(emptyList()))
    }
}
