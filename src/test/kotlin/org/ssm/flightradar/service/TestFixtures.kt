package org.ssm.flightradar.service

import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.domain.AircraftImageType
import org.ssm.flightradar.persistence.FlightCacheDocument
import org.ssm.flightradar.persistence.FlightCacheRepository
import org.ssm.flightradar.service.enrichment.*
import org.ssm.flightradar.util.AirportLookupService

val testConfig = AppConfig(
    port = 8080,
    mongoUri = "mongodb://localhost:27017",
    mongoDb = "test",
    openskyClientId = "x",
    openskyClientSecret = "y",
    aeroApiKey = "x",
    aeroApiBaseUrl = "http://unused.invalid",
    flightWallCdnBaseUrl = "http://unused.invalid",
    maxAeroApiCallsPerDay = 10,
    aeroApiNegativeCacheSeconds = 21600,
    aeroApiMaxAttemptsPerCallsign = 1,
    centerLat = 51.5136,
    centerLon = 7.4653,
    bboxDeltaDeg = 1.0,
    maxDistanceKm = 40.0,
    openSkyCacheSeconds = 25
)

/** In-memory stand-in for Mongo with the same semantics. */
class FakeCache(private val broken: Boolean = false) : FlightCacheRepository {
    val docs = mutableMapOf<String, FlightCacheDocument>()
    var slotsUsed = 0

    private fun check() { if (broken) error("db down") }

    override suspend fun getCachedFlight(callsign: String): FlightCacheDocument? { check(); return docs[callsign] }

    override suspend fun upsertObservation(callsign: String, icao24: String, nowEpoch: Long) {
        check()
        docs[callsign] = docs[callsign]?.copy(lastSeenEpoch = nowEpoch)
            ?: FlightCacheDocument(callsign = callsign, icao24 = icao24, firstSeenEpoch = nowEpoch, cachedAtEpoch = nowEpoch)
    }

    override suspend fun updateAircraftImage(
        callsign: String, icao24: String, aircraftImageUrl: String, aircraftImageType: AircraftImageType
    ) {
        check()
        docs[callsign] = docs.getValue(callsign).copy(
            icao24 = icao24, aircraftImageUrl = aircraftImageUrl, aircraftImageType = aircraftImageType.name
        )
    }

    override suspend fun updateEnrichment(
        callsign: String, departureIcao: String?, arrivalIcao: String?,
        operatorIcao: String?, aircraftTypeIcao: String?, operatorName: String?,
        aircraftNameShort: String?, aircraftNameFull: String?,
        aeroApiCheckedAtEpoch: Long?, aeroApiNotFoundUntilEpoch: Long?, aeroApiAttemptCountDelta: Int
    ) {
        check()
        val d = docs.getValue(callsign)
        docs[callsign] = d.copy(
            departureIcao = departureIcao ?: d.departureIcao,
            arrivalIcao = arrivalIcao ?: d.arrivalIcao,
            operatorName = operatorName ?: d.operatorName,
            aeroApiNotFoundUntilEpoch = aeroApiNotFoundUntilEpoch ?: d.aeroApiNotFoundUntilEpoch,
            aeroApiAttemptCount = d.aeroApiAttemptCount + aeroApiAttemptCountDelta
        )
    }

    override suspend fun tryAcquireAeroApiSlot(utcDate: String, maxPerDay: Int): Boolean {
        check()
        if (slotsUsed >= maxPerDay) return false
        slotsUsed++
        return true
    }
}

object NoNames : NameLookup {
    override suspend fun lookupAirlineNameFull(operatorIcao: String): String? = null
    override suspend fun lookupAircraftNames(aircraftTypeIcao: String) = null to null
}

private val airports = AirportLookupService()

/** No network: every external lookup is a fake. */
fun enrichmentService(
    cache: FlightCacheRepository = FakeCache(),
    config: AppConfig = testConfig,
    route: RouteLookup = RouteLookup { Lookup.NotFound },
    photo: PhotoLookup = PhotoLookup { Lookup.NotFound }
) = FlightEnrichmentService(config, cache, airports, route, NoNames, photo)
