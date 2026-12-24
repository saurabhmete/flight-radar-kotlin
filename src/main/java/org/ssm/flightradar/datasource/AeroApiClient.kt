package org.ssm.flightradar.datasource

import io.ktor.client.*
import io.ktor.client.call.body
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.service.enrichment.Lookup
import org.ssm.flightradar.service.enrichment.RouteInfo
import org.ssm.flightradar.service.enrichment.RouteLookup

/**
 * Minimal FlightAware AeroAPI client.
 *
 * We only call GET /flights/{ident}.
 * We parse a minimal subset of fields and treat everything as best-effort.
 */
class AeroApiClient(private val config: AppConfig) : RouteLookup {

    private val log = LoggerFactory.getLogger(AeroApiClient::class.java)

    private val json = Json { ignoreUnknownKeys = true }

    private val client = HttpClient(CIO) {
        install(ContentNegotiation) {
            json(json)
        }
    }

    @Serializable
    data class AeroApiFlightsResponse(
        val flights: List<AeroApiFlight> = emptyList()
    )

    @Serializable
    data class AeroApiFlight(
        val ident: String? = null,

        @SerialName("operator_icao")
        val operatorIcao: String? = null,

        @SerialName("aircraft_type")
        val aircraftType: String? = null,

        @SerialName("actual_off")
        val actualOff: String? = null,

        @SerialName("actual_on")
        val actualOn: String? = null,

        val origin: AeroApiAirport? = null,
        val destination: AeroApiAirport? = null
    )

    @Serializable
    data class AeroApiAirport(
        @SerialName("code_icao")
        val codeIcao: String? = null
    )

    override suspend fun fetchFlightInfo(ident: String): Lookup<RouteInfo> {
        val url = config.aeroApiBaseUrl.trimEnd('/') + "/flights/${ident.trim()}"

        return try {
            val response = client.get(url) {
                header("x-apikey", config.aeroApiKey)
                accept(ContentType.Application.Json)
            }

            if (response.status != HttpStatusCode.OK) {
                log.info("AeroAPI /flights failed: status={} ident={}", response.status.value, ident)
                val unknownIdent = response.status == HttpStatusCode.NotFound ||
                        response.status == HttpStatusCode.BadRequest
                return if (unknownIdent) Lookup.NotFound else Lookup.Failed
            }

            val flight = pickCurrent(response.body<AeroApiFlightsResponse>().flights) ?: run {
                log.info("AeroAPI /flights returned empty flights list for ident={}", ident)
                return Lookup.NotFound
            }

            val info = RouteInfo(
                operatorIcao = flight.operatorIcao?.trim()?.takeIf { it.isNotBlank() },
                aircraftTypeIcao = flight.aircraftType?.trim()?.takeIf { it.isNotBlank() },
                originIcao = flight.origin?.codeIcao?.trim()?.takeIf { it.isNotBlank() },
                destinationIcao = flight.destination?.codeIcao?.trim()?.takeIf { it.isNotBlank() }
            )
            log.info("AeroAPI ident={} origin={} dest={} operator={} aircraft={}",
                ident, info.originIcao, info.destinationIcao, info.operatorIcao, info.aircraftTypeIcao)
            Lookup.Found(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("AeroAPI fetch exception ident={}: {}", ident, e.message)
            Lookup.Failed
        }
    }

    companion object {
        /**
         * The response mixes past, current and scheduled flights, so the first entry can be
         * tomorrow's. We are looking at the aircraft right now: prefer the airborne one.
         */
        fun pickCurrent(flights: List<AeroApiFlight>): AeroApiFlight? =
            flights.firstOrNull { it.actualOff != null && it.actualOn == null } ?: flights.firstOrNull()
    }
}
