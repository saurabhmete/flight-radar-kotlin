package org.ssm.flightradar.datasource

import com.mongodb.client.model.ReplaceOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.litote.kmongo.*
import org.litote.kmongo.coroutine.*
import org.litote.kmongo.reactivestreams.KMongo
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.domain.AircraftImageType
import org.ssm.flightradar.persistence.CounterStore
import org.ssm.flightradar.persistence.DailyBudget
import org.ssm.flightradar.persistence.DailyCounterDocument
import org.ssm.flightradar.persistence.FlightCacheDocument
import org.ssm.flightradar.persistence.FlightCacheRepository
import org.ssm.flightradar.persistence.FlightIndex
import org.ssm.flightradar.persistence.FlightStore
import java.time.LocalDate
import java.time.ZoneOffset

class MongoProvider(config: AppConfig) : FlightCacheRepository {

    private val client = KMongo.createClient(config.mongoUri).coroutine
    private val database = client.getDatabase(config.mongoDb)

    private val flights = database.getCollection<FlightCacheDocument>("flights")
    private val daily = database.getCollection<DailyCounterDocument>("daily_counters")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val index = FlightIndex(object : FlightStore {
        override suspend fun loadAll() = flights.find().toList()
        override suspend fun save(doc: FlightCacheDocument) {
            flights.replaceOne(FlightCacheDocument::id eq doc.id, doc, ReplaceOptions().upsert(true))
        }
    }, scope)

    private val budget = DailyBudget(object : CounterStore {
        override suspend fun find(date: String) = daily.findOne(DailyCounterDocument::date eq date)
        override suspend fun save(doc: DailyCounterDocument) {
            daily.replaceOne(DailyCounterDocument::id eq doc.id, doc, ReplaceOptions().upsert(true))
        }
    }, scope, today = LocalDate.now(ZoneOffset.UTC).toString())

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

    override suspend fun tryAcquireAeroApiSlot(utcDate: String, maxPerDay: Int): Boolean =
        budget.tryAcquire(utcDate, maxPerDay)
}
