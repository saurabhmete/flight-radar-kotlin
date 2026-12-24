package org.ssm.flightradar.service.enrichment

/** Distinguishes "the answer is no" (cache it for long) from "we couldn't ask" (retry soon). */
sealed interface Lookup<out T> {
    data class Found<T>(val value: T) : Lookup<T>
    data object NotFound : Lookup<Nothing>
    data object Failed : Lookup<Nothing>
}

data class RouteInfo(
    val operatorIcao: String?,
    val aircraftTypeIcao: String?,
    val originIcao: String?,
    val destinationIcao: String?
)

fun interface RouteLookup {
    suspend fun fetchFlightInfo(ident: String): Lookup<RouteInfo>
}

fun interface PhotoLookup {
    suspend fun resolveByIcao24(icao24: String): Lookup<String>
}

interface NameLookup {
    suspend fun lookupAirlineNameFull(operatorIcao: String): String?
    suspend fun lookupAircraftNames(aircraftTypeIcao: String): Pair<String?, String?>
}
