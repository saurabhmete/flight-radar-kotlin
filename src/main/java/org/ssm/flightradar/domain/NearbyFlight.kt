package org.ssm.flightradar.domain

data class NearbyFlight(
    val icao24: String,
    val callsign: String,
    val altitude: Double?,
    val lat: Double,
    val lon: Double,
    val velocity: Double?,
    val trueTrack: Double?,
    val distanceKm: Double,

    /** m/s, positive = climbing. */
    val verticalRate: Double? = null,
    /** Where to look from the observer: compass bearing and angle above the horizon. */
    val bearingDeg: Double,
    val elevationDeg: Double,

    val departure: String? = null,
    val departureName: String? = null,
    val departureIata: String? = null,

    val arrival: String? = null,
    val arrivalName: String? = null,
    val arrivalIata: String? = null,

    val operatorIcao: String? = null,
    val operatorName: String? = null,

    val aircraftTypeIcao: String? = null,
    val aircraftNameShort: String? = null,
    val aircraftNameFull: String? = null,

    val aircraftImageUrl: String? = null,
    val aircraftImageType: AircraftImageType? = null
)

data class NearbyFlights(
    val flights: List<NearbyFlight>,
    val status: FeedStatus,
    val updatedAtEpoch: Long?
)

enum class FeedStatus {
    OK,
    /** Last OpenSky call failed; serving a recent snapshot. */
    STALE,
    /** No usable live data. An empty list does NOT mean the sky is empty. */
    UNAVAILABLE
}

enum class AircraftImageType {
    EXACT,
    SILHOUETTE
}
