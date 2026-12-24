package org.ssm.flightradar.datasource

import org.ssm.flightradar.domain.FlightState

interface OpenSkyDataSource {
    /**
     * @throws OpenSkyException when the upstream call fails. An empty list always means
     * "no aircraft in the box", never "the request failed".
     */
    suspend fun getStatesInBoundingBox(
        lamin: Double,
        lomin: Double,
        lamax: Double,
        lomax: Double
    ): List<FlightState>
}

class OpenSkyException(
    message: String,
    /** Set when OpenSky told us how long to back off (HTTP 429). */
    val retryAfterSeconds: Long? = null
) : Exception(message)
