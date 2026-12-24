package org.ssm.flightradar.datasource

import com.mongodb.client.model.ReplaceOptions
import com.mongodb.client.model.UpdateOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.litote.kmongo.*
import org.litote.kmongo.coroutine.*
import org.litote.kmongo.reactivestreams.KMongo
import org.slf4j.LoggerFactory
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.domain.AircraftImageType
import org.ssm.flightradar.persistence.DailyCounterDocument
import org.ssm.flightradar.persistence.FlightCacheDocument
import org.ssm.flightradar.persistence.FlightCacheRepository
import org.ssm.flightradar.persistence.FlightIndex
import org.ssm.flightradar.persistence.FlightStore

class MongoProvider(config: AppConfig) : FlightCacheRepository {

    private val log = LoggerFactory.getLogger(MongoProvider::class.java)

    private val client = KMongo.createClient(config.mongoUri).coroutine
    private val database = client.getDatabase(config.mongoDb)

    private val flights = database.getCollection<FlightCacheDocument>("flights")
    private val daily = database.getCollection<DailyCounterDocument>("daily_counters")

    private val index = FlightIndex(object : FlightStore {
        override suspend fun loadAll() = flights.find().toList()
        override suspend fun save(doc: FlightCacheDocument) {
            flights.replaceOne(FlightCacheDocument::id eq doc.id, doc, ReplaceOptions().upsert(true))
        }
    }, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    init {
        // Unique index on date makes the upsert in tryAcquireAeroApiSlot truly atomic —
        // without it, concurrent requests can create duplicate date documents and bypass the cap.
        runBlocking {
            runCatching {
                withTimeout(5_000) { daily.ensureUniqueIndex(DailyCounterDocument::date) }
            }.onFailure { log.warn("Could not ensure daily_counters index: {}", it.message) }
        }
    }

    override suspend fun getCachedFlight(callsign: String): FlightCacheDocument? = index.get(callsign)

    override suspend fun upsertObservation(callsign: String, icao24: String, nowEpoch: Long) =
        index.update(callsign) { old ->
            (old ?: FlightCacheDocument(
                callsign = callsign, icao24 = icao24, firstSeenEpoch = nowEpoch, cachedAtEpoch = nowEpoch
            )).copy(lastSeenEpoch = nowEpoch, cachedAtEpoch = nowEpoch)
        }

    override suspend fun updateAircraftImage(
        callsign: String,
        icao24: String,
        aircraftImageUrl: String,
        aircraftImageType: AircraftImageType
    ) = index.update(callsign) { old ->
        old?.copy(icao24 = icao24, aircraftImageUrl = aircraftImageUrl, aircraftImageType = aircraftImageType.name)
    }

    /** Null arguments leave the stored value as it is. */
    override suspend fun updateEnrichment(
        callsign: String,
        departureIcao: String?,
        arrivalIcao: String?,
        operatorIcao: String?,
        aircraftTypeIcao: String?,
        operatorName: String?,
        aircraftNameShort: String?,
        aircraftNameFull: String?,
        aeroApiCheckedAtEpoch: Long?,
        aeroApiNotFoundUntilEpoch: Long?,
        aeroApiAttemptCountDelta: Int
    ) = index.update(callsign) { old ->
        old?.copy(
            departureIcao = departureIcao ?: old.departureIcao,
            arrivalIcao = arrivalIcao ?: old.arrivalIcao,
            operatorIcao = operatorIcao ?: old.operatorIcao,
            aircraftTypeIcao = aircraftTypeIcao ?: old.aircraftTypeIcao,
            operatorName = operatorName ?: old.operatorName,
            aircraftNameShort = aircraftNameShort ?: old.aircraftNameShort,
            aircraftNameFull = aircraftNameFull ?: old.aircraftNameFull,
            aeroApiCheckedAtEpoch = aeroApiCheckedAtEpoch ?: old.aeroApiCheckedAtEpoch,
            aeroApiNotFoundUntilEpoch = aeroApiNotFoundUntilEpoch ?: old.aeroApiNotFoundUntilEpoch,
            aeroApiAttemptCount = old.aeroApiAttemptCount + aeroApiAttemptCountDelta
        )
    }

    override suspend fun tryAcquireAeroApiSlot(utcDate: String, maxPerDay: Int): Boolean {
        // 1) Ensure doc exists (important: also set count=0 on insert)
        daily.updateOne(
            filter = DailyCounterDocument::date eq utcDate,
            update = combine(
                setOnInsert(DailyCounterDocument::date, utcDate),
                setOnInsert(DailyCounterDocument::count, 0)
            ),
            options = UpdateOptions().upsert(true)
        )

        // 2) Atomically increment if below max
        val res = daily.updateOne(
            filter = and(
                DailyCounterDocument::date eq utcDate,
                DailyCounterDocument::count lt maxPerDay
            ),
            update = inc(DailyCounterDocument::count, 1)
        )

        return res.matchedCount == 1L
    }

}
