package org.ssm.flightradar.datasource

import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.UpdateOptions
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bson.conversions.Bson
import org.litote.kmongo.*
import org.litote.kmongo.coroutine.*
import org.litote.kmongo.reactivestreams.KMongo
import org.slf4j.LoggerFactory
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.domain.AircraftImageType
import org.ssm.flightradar.persistence.DailyCounterDocument
import org.ssm.flightradar.persistence.FlightCacheDocument
import org.ssm.flightradar.persistence.FlightCacheRepository

class MongoProvider(config: AppConfig) : FlightCacheRepository {

    private val log = LoggerFactory.getLogger(MongoProvider::class.java)

    private val client = KMongo.createClient(config.mongoUri).coroutine
    private val database = client.getDatabase(config.mongoDb)

    private val flights = database.getCollection<FlightCacheDocument>("flights")
    private val daily = database.getCollection<DailyCounterDocument>("daily_counters")

    init {
        // Unique index on date makes the upsert in tryAcquireAeroApiSlot truly atomic —
        // without it, concurrent requests can create duplicate date documents and bypass the cap.
        runBlocking {
            runCatching {
                withTimeout(5_000) { daily.ensureUniqueIndex(DailyCounterDocument::date) }
            }.onFailure { log.warn("Could not ensure daily_counters index: {}", it.message) }
            // Every request looks flights up by callsign.
            runCatching {
                withTimeout(5_000) { flights.ensureIndex(FlightCacheDocument::callsign) }
            }.onFailure { log.warn("Could not ensure flights index: {}", it.message) }
        }
    }

    override suspend fun getCachedFlight(callsign: String): FlightCacheDocument? {
        return flights.findOne(FlightCacheDocument::callsign eq callsign)
    }

    override suspend fun upsertObservation(callsign: String, icao24: String, nowEpoch: Long) {
        flights.updateOne(
            filter = FlightCacheDocument::callsign eq callsign,
            update = combine(
                setOnInsert(FlightCacheDocument::callsign, callsign),
                setOnInsert(FlightCacheDocument::icao24, icao24),
                setOnInsert(FlightCacheDocument::firstSeenEpoch, nowEpoch),
                setValue(FlightCacheDocument::lastSeenEpoch, nowEpoch),
                setValue(FlightCacheDocument::cachedAtEpoch, nowEpoch)
            ),
            options = UpdateOptions().upsert(true)
        )
    }

    override suspend fun updateAircraftImage(
        callsign: String,
        icao24: String,
        aircraftImageUrl: String,
        aircraftImageType: AircraftImageType
    ) {
        flights.updateOne(
            FlightCacheDocument::callsign eq callsign,
            combine(
                setValue(FlightCacheDocument::icao24, icao24),
                setValue(FlightCacheDocument::aircraftImageUrl, aircraftImageUrl),
                setValue(FlightCacheDocument::aircraftImageType, aircraftImageType.name)
            )
        )
    }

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
    ) {
        val updates = mutableListOf<Bson>()

        if (departureIcao != null) updates += setValue(FlightCacheDocument::departureIcao, departureIcao)
        if (arrivalIcao != null) updates += setValue(FlightCacheDocument::arrivalIcao, arrivalIcao)

        if (operatorIcao != null) updates += setValue(FlightCacheDocument::operatorIcao, operatorIcao)
        if (aircraftTypeIcao != null) updates += setValue(FlightCacheDocument::aircraftTypeIcao, aircraftTypeIcao)

        if (operatorName != null) updates += setValue(FlightCacheDocument::operatorName, operatorName)
        if (aircraftNameShort != null) updates += setValue(FlightCacheDocument::aircraftNameShort, aircraftNameShort)
        if (aircraftNameFull != null) updates += setValue(FlightCacheDocument::aircraftNameFull, aircraftNameFull)

        if (aeroApiCheckedAtEpoch != null) updates += setValue(
            FlightCacheDocument::aeroApiCheckedAtEpoch,
            aeroApiCheckedAtEpoch
        )
        if (aeroApiNotFoundUntilEpoch != null) updates += setValue(
            FlightCacheDocument::aeroApiNotFoundUntilEpoch,
            aeroApiNotFoundUntilEpoch
        )

        if (aeroApiAttemptCountDelta != 0) updates += inc(
            FlightCacheDocument::aeroApiAttemptCount,
            aeroApiAttemptCountDelta
        )

        if (updates.isEmpty()) return

        flights.updateOne(
            filter = FlightCacheDocument::callsign eq callsign,
            update = combine(updates)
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
