package org.ssm.flightradar.util

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class AirportLookupService {

    private val icaoToAirport: Map<String, Airport>

    init {
        val text = javaClass.classLoader
            .getResourceAsStream("airports.json")
            ?.use { it.readBytes().decodeToString() }
            ?: error("airports.json not found in src/main/resources")

        icaoToAirport = Json { ignoreUnknownKeys = true }
            .decodeFromString<List<Airport>>(text)
            .associateBy { it.icao.uppercase() }
    }

    fun findByIcao(icao: String?): Airport? {
        if (icao.isNullOrBlank()) return null
        return icaoToAirport[icao.uppercase()]
    }

    @Serializable
    data class Airport(
        val icao: String,
        val iata: String? = null,
        val name: String
    )
}
