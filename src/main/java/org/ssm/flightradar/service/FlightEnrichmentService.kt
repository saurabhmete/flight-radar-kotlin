package org.ssm.flightradar.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.datasource.AeroApiClient
import org.ssm.flightradar.datasource.FlightWallCdnClient
import org.ssm.flightradar.domain.AircraftImageType
import org.ssm.flightradar.domain.NearbyFlight
import org.ssm.flightradar.persistence.FlightCacheDocument
import org.ssm.flightradar.persistence.FlightCacheRepository
import org.ssm.flightradar.service.enrichment.AircraftImageResolver
import org.ssm.flightradar.service.enrichment.Lookup
import org.ssm.flightradar.service.enrichment.NameLookup
import org.ssm.flightradar.service.enrichment.PhotoLookup
import org.ssm.flightradar.service.enrichment.RouteLookup
import org.ssm.flightradar.service.timeout.TimeoutRunner
import org.ssm.flightradar.util.AirportLookupService
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * Best-effort enrichment executed during request handling.
 *
 * Principles (cost-aware):
 * - No batch jobs.
 * - Paid calls are capped per-day (Mongo counter).
 * - Cache both successes and failures (negative cache).
 * - Prefer public CDN for labels where possible.
 */
class FlightEnrichmentService(
    private val config: AppConfig,
    private val cache: FlightCacheRepository,
    private val airportLookup: AirportLookupService,
    private val aeroApi: RouteLookup = AeroApiClient(config),
    private val cdn: NameLookup = FlightWallCdnClient(config),
    private val photos: PhotoLookup = AircraftImageResolver()
) {

    private val log = LoggerFactory.getLogger(FlightEnrichmentService::class.java)

    // Two screens asking about the same new flight must not both pay for a lookup.
    private val locks = Array(16) { Mutex() }

    // icao24 -> epoch until which we don't ask for a photo again.
    private val noPhotoUntil = ConcurrentHashMap<String, Long>()

    private val aeroTimeoutMs = 3000L
    private val utcDateFormatter = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC)

    suspend fun enrich(base: NearbyFlight, nowEpoch: Long): NearbyFlight {
        // Always normalize callsign: OpenSky may contain padded spaces etc.
        val cleanCallsign = base.callsign.trim().uppercase()
        return locks[Math.floorMod(cleanCallsign.hashCode(), locks.size)].withLock {
            enrichLocked(base, nowEpoch, cleanCallsign)
        }
    }

    /** The database is only a cache: if it is down, show the flight without the extras. */
    private suspend fun <T> db(what: String, block: suspend () -> T): Result<T> = try {
        Result.success(withTimeout(DB_TIMEOUT_MS) { block() })
    } catch (e: TimeoutCancellationException) {
        log.warn("Cache {} timed out", what)
        Result.failure(e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("Cache {} failed: {}", what, e.message)
        Result.failure(e)
    }

    private suspend fun enrichLocked(base: NearbyFlight, nowEpoch: Long, cleanCallsign: String): NearbyFlight {
        val cacheRead = db("read") {
            cache.upsertObservation(cleanCallsign, base.icao24, nowEpoch)
            cache.getCachedFlight(cleanCallsign)
        }
        val cached = cacheRead.getOrNull()

        var enriched = base.copy(callsign = cleanCallsign)

        // 1) Apply cached route & metadata if present
        if (cached != null) {
            enriched = enriched.copy(
                departure = cached.departureIcao,
                arrival = cached.arrivalIcao,
                operatorIcao = cached.operatorIcao,
                operatorName = cached.operatorName,
                aircraftTypeIcao = cached.aircraftTypeIcao,
                aircraftNameShort = cached.aircraftNameShort,
                aircraftNameFull = cached.aircraftNameFull
            )

            val cachedImageUrl = cached.aircraftImageUrl
            val cachedImageType = cached.aircraftImageType

            // The same callsign is flown by a different aircraft each day; only reuse the photo
            // if it shows this one.
            val sameAircraft = cached.icao24.equals(base.icao24, ignoreCase = true)
            if (sameAircraft && !cachedImageUrl.isNullOrBlank() && cachedImageType != null) {
                val typeEnum = runCatching { AircraftImageType.valueOf(cachedImageType) }.getOrNull()
                enriched = enriched.copy(
                    aircraftImageUrl = cachedImageUrl,
                    aircraftImageType = typeEnum
                )
            }
        }

        // 2) If operator name missing, try CDN using callsign prefix (cheap)
        enriched = maybeEnrichOperatorNameFromCdn(enriched, cached, cleanCallsign)

        // 3) If route missing, try AeroAPI (paid) within budget and negative-cache
        //    Without the cache we can't see past attempts, so don't risk paying twice.
        if (cacheRead.isSuccess) {
            enriched = maybeEnrichFromAeroApi(enriched, cached, nowEpoch, cleanCallsign)
        }

        // 3.5) Airport IATA + name lookup (local JSON, free)
        enriched = applyAirportLookup(enriched)

        // 4) Aircraft image (cheap)
        enriched = maybeEnrichAircraftImage(enriched, cleanCallsign, nowEpoch)

        return enriched
    }

    private fun applyAirportLookup(flight: NearbyFlight): NearbyFlight {
        var out = flight

        val dep = airportLookup.findByIcao(flight.departure)
        if (dep != null) {
            out = out.copy(
                departureName = dep.name,
                departureIata = dep.iata  // can be null -> OK, frontend will fallback to ICAO
            )
        }

        val arr = airportLookup.findByIcao(flight.arrival)
        if (arr != null) {
            out = out.copy(
                arrivalName = arr.name,
                arrivalIata = arr.iata
            )
        }

        return out
    }

    private suspend fun maybeEnrichOperatorNameFromCdn(
        flight: NearbyFlight,
        cached: FlightCacheDocument?,
        cleanCallsign: String
    ): NearbyFlight {
        if (!flight.operatorName.isNullOrBlank()) return flight

        val candidate = deriveOperatorIcaoCandidate(cleanCallsign) ?: return flight
        val operatorIcao = flight.operatorIcao ?: candidate

        val name = TimeoutRunner.run(250L) {
            cdn.lookupAirlineNameFull(operatorIcao)
        }

        if (name.isNullOrBlank()) return flight.copy(operatorIcao = operatorIcao)

        db("enrichment write") {
            cache.updateEnrichment(
                callsign = cleanCallsign,
                departureIcao = null,
                arrivalIcao = null,
                operatorIcao = operatorIcao,
                aircraftTypeIcao = null,
                operatorName = name,
                aircraftNameShort = null,
                aircraftNameFull = null,
                aeroApiCheckedAtEpoch = null,
                aeroApiNotFoundUntilEpoch = null,
                aeroApiAttemptCountDelta = 0
            )
        }

        return flight.copy(operatorIcao = operatorIcao, operatorName = name)
    }

    private suspend fun maybeEnrichFromAeroApi(
        flight: NearbyFlight,
        cached: FlightCacheDocument?,
        nowEpoch: Long,
        cleanCallsign: String
    ): NearbyFlight {
        val alreadyHasRoute = !flight.departure.isNullOrBlank() && !flight.arrival.isNullOrBlank()
        if (alreadyHasRoute) return flight

        // Don't waste AeroAPI budget on GA/private registrations.
        if (!FlightService.isAirlineCallsign(cleanCallsign)) return flight

        // No key: return before an attempt is recorded, so adding a key later just works.
        if (config.aeroApiKey.isBlank()) return flight

        // Cooldown gate first: don't retry while we're still in the negative-cache window.
        val notFoundUntil = cached?.aeroApiNotFoundUntilEpoch
        val inCooldown = notFoundUntil != null && nowEpoch < notFoundUntil
        if (inCooldown) {
            log.info("AeroAPI skipped {} — in cooldown until {}", cleanCallsign, notFoundUntil)
            return flight
        }

        // Attempt cap second: once cooldown expires the count is checked, so attempts are
        // consumed across cooldown windows (maxAttempts=1 → one lifetime try, =2 → two, etc.).
        val attempts = cached?.aeroApiAttemptCount ?: 0
        if (attempts >= config.aeroApiMaxAttemptsPerCallsign) {
            log.info("AeroAPI skipped {} — attempt cap reached ({}/{})", cleanCallsign, attempts, config.aeroApiMaxAttemptsPerCallsign)
            return flight
        }

        val utcDate = utcDateFormatter.format(Instant.ofEpochSecond(nowEpoch))

        val hasBudget = db("budget check") {
            cache.tryAcquireAeroApiSlot(utcDate, config.maxAeroApiCallsPerDay)
        }.getOrDefault(false)

        if (!hasBudget) {
            log.info("AeroAPI skipped {} — daily limit reached or count unavailable", cleanCallsign)
            return flight
        }

        val result = TimeoutRunner.run(aeroTimeoutMs) {
            aeroApi.fetchFlightInfo(cleanCallsign)
        }
        if (result == null) log.warn("AeroAPI timed out after {} ms for {}", aeroTimeoutMs, cleanCallsign)

        val info = when (result) {
            is Lookup.Found -> result.value
            else -> {
                // "Unknown flight" uses up an attempt and waits for hours. A timeout or 5xx says
                // nothing about the flight, so it only waits briefly (the daily cap still applies).
                val notFound = result == Lookup.NotFound
                val wait = when {
                    notFound -> config.aeroApiNegativeCacheSeconds
                    result == null -> AERO_TIMEOUT_RETRY_SECONDS // soon, while the plane is still in range
                    else -> AERO_RETRY_SECONDS
                }
                db("negative cache write") {
                    cache.updateEnrichment(
                        callsign = cleanCallsign,
                        departureIcao = null,
                        arrivalIcao = null,
                        operatorIcao = null,
                        aircraftTypeIcao = null,
                        operatorName = null,
                        aircraftNameShort = null,
                        aircraftNameFull = null,
                        aeroApiCheckedAtEpoch = nowEpoch,
                        aeroApiNotFoundUntilEpoch = nowEpoch + wait,
                        aeroApiAttemptCountDelta = if (notFound) 1 else 0
                    )
                }
                return flight
            }
        }

        val operatorName = info.operatorIcao?.let { code ->
            TimeoutRunner.run(250L) { cdn.lookupAirlineNameFull(code) }
        }

        val (acShort, acFull) = info.aircraftTypeIcao?.let { t ->
            TimeoutRunner.run(250L) { cdn.lookupAircraftNames(t) }
        } ?: (null to null)

        db("enrichment write") {
            cache.updateEnrichment(
                callsign = cleanCallsign,
                departureIcao = info.originIcao,
                arrivalIcao = info.destinationIcao,
                operatorIcao = info.operatorIcao,
                aircraftTypeIcao = info.aircraftTypeIcao,
                operatorName = operatorName,
                aircraftNameShort = acShort,
                aircraftNameFull = acFull,
                aeroApiCheckedAtEpoch = nowEpoch,
                aeroApiNotFoundUntilEpoch = null,
                aeroApiAttemptCountDelta = 1
            )
        }

        return flight.copy(
            departure = info.originIcao ?: flight.departure,
            arrival = info.destinationIcao ?: flight.arrival,
            operatorIcao = info.operatorIcao ?: flight.operatorIcao,
            operatorName = operatorName ?: flight.operatorName,
            aircraftTypeIcao = info.aircraftTypeIcao ?: flight.aircraftTypeIcao,
            aircraftNameShort = acShort ?: flight.aircraftNameShort,
            aircraftNameFull = acFull ?: flight.aircraftNameFull
        )
    }

    private suspend fun maybeEnrichAircraftImage(
        flight: NearbyFlight,
        cleanCallsign: String,
        nowEpoch: Long
    ): NearbyFlight {
        if (flight.aircraftImageType == AircraftImageType.EXACT) return flight

        val silhouette = flight.copy(
            aircraftImageUrl = "/static/aircraft/plane.svg",
            aircraftImageType = AircraftImageType.SILHOUETTE
        )
        if (nowEpoch < (noPhotoUntil[flight.icao24] ?: 0L)) return silhouette

        val result = TimeoutRunner.run(PHOTO_TIMEOUT_MS) {
            photos.resolveByIcao24(flight.icao24)
        } ?: Lookup.Failed

        if (result !is Lookup.Found) {
            if (noPhotoUntil.size > 1000) noPhotoUntil.values.removeIf { it <= nowEpoch }
            noPhotoUntil[flight.icao24] =
                nowEpoch + if (result == Lookup.NotFound) NO_PHOTO_SECONDS else PHOTO_RETRY_SECONDS
            return silhouette
        }

        db("image write") {
            cache.updateAircraftImage(cleanCallsign, flight.icao24, result.value, AircraftImageType.EXACT)
        }
        return flight.copy(aircraftImageUrl = result.value, aircraftImageType = AircraftImageType.EXACT)
    }

    private fun deriveOperatorIcaoCandidate(callsign: String): String? {
        val cs = callsign.trim().uppercase()
        if (cs.length < 3) return null
        val prefix = cs.take(3)
        return if (prefix.all { it in 'A'..'Z' }) prefix else null
    }

    private companion object {
        const val DB_TIMEOUT_MS = 2_000L
        const val AERO_RETRY_SECONDS = 600L
        const val AERO_TIMEOUT_RETRY_SECONDS = 60L
        const val PHOTO_TIMEOUT_MS = 1_500L
        const val PHOTO_RETRY_SECONDS = 60L
        const val NO_PHOTO_SECONDS = 86_400L
    }
}
