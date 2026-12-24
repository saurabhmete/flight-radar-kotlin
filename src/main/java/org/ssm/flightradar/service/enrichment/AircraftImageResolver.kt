package org.ssm.flightradar.service.enrichment

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Finds a photo of the exact airframe on planespotters.net. */
class AircraftImageResolver(
    private val httpClient: HttpClient = HttpClient(CIO)
) : PhotoLookup {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun resolveByIcao24(icao24: String): Lookup<String> {
        return try {
            val response: HttpResponse = httpClient.get(
                "https://api.planespotters.net/pub/photos/hex/${icao24.lowercase()}"
            ) {
                header(HttpHeaders.UserAgent, "flight-radar-kotlin/1.0")
            }
            if (response.status == HttpStatusCode.NotFound) return Lookup.NotFound
            if (response.status != HttpStatusCode.OK) return Lookup.Failed

            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val first = root["photos"]?.jsonArray?.firstOrNull()?.jsonObject ?: return Lookup.NotFound

            val url = first["thumbnail_large"]?.jsonObject?.get("src")?.jsonPrimitive?.contentOrNull
                ?: first["thumbnail"]?.jsonObject?.get("src")?.jsonPrimitive?.contentOrNull
            if (url != null) Lookup.Found(url) else Lookup.NotFound
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Lookup.Failed
        }
    }
}
