package org.ssm.flightradar.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.datasource.OpenSkyDataSource
import org.ssm.flightradar.datasource.OpenSkyException
import org.ssm.flightradar.domain.FeedStatus
import org.ssm.flightradar.domain.FlightState
import org.ssm.flightradar.domain.NearbyFlight
import org.ssm.flightradar.domain.NearbyFlights
import org.ssm.flightradar.util.Geo
import kotlin.math.sqrt

class FlightService(
    private val openSky: OpenSkyDataSource,
    private val config: AppConfig,
    private val enrichment: FlightEnrichmentService,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    private val log = LoggerFactory.getLogger(FlightService::class.java)

    private class Snapshot(val states: List<FlightState>, val fetchedAt: Long)

    // One shared snapshot for all clients: OpenSky allows 4000 calls/day, which a single
    // screen polling every 15 s (5760/day) would exceed on its own.
    private val snapshotMutex = Mutex()
    private var snapshot: Snapshot? = null
    private var nextFetchEpoch = 0L
    private var lastFetchFailed = false

    /** @param maxDistanceKm optional narrower radius; can never exceed the configured cap. */
    suspend fun nearby(limit: Int, maxDistanceKm: Double? = null): NearbyFlights {
        val (snap, failed) = currentSnapshot()
        val now = clock()

        if (snap == null || now - snap.fetchedAt > MAX_STALE_SECONDS) {
            return NearbyFlights(emptyList(), FeedStatus.UNAVAILABLE, snap?.fetchedAt)
        }

        val radiusKm = minOf(maxDistanceKm ?: config.maxDistanceKm, config.maxDistanceKm)
        val base = snap.states
            .mapNotNull { toNearby(it, snap.fetchedAt, now, radiusKm) }
            .sortedBy { it.distanceKm }
            .take(limit)

        // Enrich in parallel — each flight makes independent external calls.
        val flights = coroutineScope {
            base.map { async { enrichment.enrich(it, now) } }.awaitAll()
        }
        return NearbyFlights(flights, if (failed) FeedStatus.STALE else FeedStatus.OK, snap.fetchedAt)
    }

    private suspend fun currentSnapshot(): Pair<Snapshot?, Boolean> = snapshotMutex.withLock {
        val now = clock()
        if (now >= nextFetchEpoch) {
            try {
                val states = openSky.getStatesInBoundingBox(
                    lamin = config.centerLat - config.bboxDeltaDeg,
                    lomin = config.centerLon - config.bboxDeltaDeg,
                    lamax = config.centerLat + config.bboxDeltaDeg,
                    lomax = config.centerLon + config.bboxDeltaDeg
                )
                snapshot = Snapshot(states, clock())
                lastFetchFailed = false
                nextFetchEpoch = now + config.openSkyCacheSeconds
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wait = ((e as? OpenSkyException)?.retryAfterSeconds ?: DEFAULT_BACKOFF_SECONDS)
                    .coerceIn(DEFAULT_BACKOFF_SECONDS, MAX_BACKOFF_SECONDS)
                log.warn("OpenSky fetch failed, next try in {}s: {}", wait, e.message)
                lastFetchFailed = true
                nextFetchEpoch = now + wait
            }
        }
        snapshot to lastFetchFailed
    }

    private fun toNearby(state: FlightState, fetchedAt: Long, now: Long, radiusKm: Double): NearbyFlight? {
        val rawLat = state.lat ?: return null
        val rawLon = state.lon ?: return null
        val altitude = state.altitude ?: return null
        if (!isAirlineCallsign(state.callsign)) return null

        // Project the measured position forward to "now" so cached data stays accurate:
        // at cruise speed an aircraft covers ~7 km in 30 s.
        val age = (now - (state.positionEpoch ?: fetchedAt)).coerceIn(0, MAX_STALE_SECONDS)
        val (lat, lon) = if (age > 0 && state.velocity != null && state.trueTrack != null) {
            Geo.destination(rawLat, rawLon, state.trueTrack, state.velocity * age / 1000.0)
        } else {
            rawLat to rawLon
        }

        val distance = Geo.haversineKm(config.centerLat, config.centerLon, lat, lon)
        if (!isVisible(distance, altitude, radiusKm)) return null

        return NearbyFlight(
            icao24 = state.icao24,
            callsign = state.callsign,
            altitude = altitude,
            lat = lat,
            lon = lon,
            velocity = state.velocity,
            trueTrack = state.trueTrack,
            verticalRate = state.verticalRate,
            distanceKm = distance,
            bearingDeg = Geo.bearingDeg(config.centerLat, config.centerLon, lat, lon),
            elevationDeg = Geo.elevationDeg(distance, altitude)
        )
    }

    private fun isVisible(distanceKm: Double, altitudeMeters: Double, radiusKm: Double): Boolean {
        if (altitudeMeters < MIN_ALTITUDE_METERS) return false
        if (distanceKm > radiusKm) return false

        // Distance to horizon (km), scaled down because aircraft near the horizon aren't really visible.
        val horizonKm = 3.57 * sqrt(altitudeMeters)
        return distanceKm <= horizonKm * VISIBILITY_FACTOR
    }

    companion object {
        private const val MIN_ALTITUDE_METERS = 500.0
        private const val VISIBILITY_FACTOR = 0.25
        private const val DEFAULT_BACKOFF_SECONDS = 30L
        private const val MAX_BACKOFF_SECONDS = 3600L

        /** Beyond this a projected position is guesswork, so report the feed as unavailable. */
        const val MAX_STALE_SECONDS = 90L

        // Airline callsigns: 3-letter ICAO operator code followed by a digit (e.g. DLH123, WZZ7XN).
        // GA/private registrations (e.g. DEACV, DFSRT) have a letter at position 4.
        fun isAirlineCallsign(callsign: String): Boolean =
            callsign.length >= 4 && callsign.take(3).all { it.isLetter() } && callsign[3].isDigit()
    }
}
