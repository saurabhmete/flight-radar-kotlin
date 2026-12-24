package org.ssm.flightradar.datasource

import io.ktor.client.*
import io.ktor.client.call.body
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.forms.submitForm
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.*
import org.ssm.flightradar.config.AppConfig
import org.ssm.flightradar.domain.FlightState
import java.util.concurrent.atomic.AtomicReference

class OpenSkyClient(private val config: AppConfig) : OpenSkyDataSource {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private val client = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 8_000 }
        install(ContentNegotiation) {
            json(json)
        }
    }

    /* =========================
       Token state (cached)
       ========================= */

    private val accessToken = AtomicReference<String?>(null)
    private var tokenExpiresAtEpoch: Long = 0L

    /* =========================
       Auth (Client Credentials)
       ========================= */

    private suspend fun ensureAccessToken(): String {
        val now = System.currentTimeMillis() / 1000

        val cached = accessToken.get()
        if (cached != null && now < tokenExpiresAtEpoch - 60) {
            return cached
        }

        val tokenResponse = client.submitForm(
            url = "https://auth.opensky-network.org/auth/realms/opensky-network/protocol/openid-connect/token",
            formParameters = Parameters.build {
                append("grant_type", "client_credentials")
                append("client_id", config.openskyClientId)
                append("client_secret", config.openskyClientSecret)
            }
        )
        if (tokenResponse.status != HttpStatusCode.OK) {
            throw OpenSkyException("OpenSky auth failed: ${tokenResponse.status}")
        }
        val response = tokenResponse.body<JsonObject>()

        val token = response["access_token"]?.jsonPrimitive?.content
            ?: error("OpenSky access_token missing")

        val expiresIn = response["expires_in"]?.jsonPrimitive?.longOrNull
            ?: error("OpenSky expires_in missing")

        accessToken.set(token)
        tokenExpiresAtEpoch = now + expiresIn

        return token
    }

    /* =========================
       LIVE STATES (used by API)
       ========================= */

    override suspend fun getStatesInBoundingBox(
        lamin: Double,
        lomin: Double,
        lamax: Double,
        lomax: Double
    ): List<FlightState> {

        val token = ensureAccessToken()

        val response: HttpResponse = client.get(
            "https://opensky-network.org/api/states/all" +
                    "?lamin=$lamin&lomin=$lomin&lamax=$lamax&lomax=$lomax"
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }

        if (response.status != HttpStatusCode.OK) {
            // Force a fresh token next time in case this one was revoked early.
            if (response.status == HttpStatusCode.Unauthorized) accessToken.set(null)
            throw OpenSkyException(
                "states API returned ${response.status}",
                retryAfterSeconds = response.headers["X-Rate-Limit-Retry-After-Seconds"]?.toLongOrNull()
            )
        }

        val contentType = response.headers[HttpHeaders.ContentType] ?: ""
        if (!contentType.contains("application/json")) {
            throw OpenSkyException("states API returned non-JSON content: $contentType")
        }

        val responseText = response.bodyAsText()
        val root = json.parseToJsonElement(responseText).jsonObject
        val states = when (val statesElement = root["states"]) {
            is JsonArray -> statesElement
            else -> return emptyList()
        }
        /*
         OpenSky state array indices:
         0  -> icao24
         1  -> callsign (padded)
         3  -> time_position (epoch seconds)
         5  -> longitude
         6  -> latitude
         7  -> baro_altitude
         8  -> on_ground
         9  -> velocity
         10 -> true_track (degrees clockwise from north)
         11 -> vertical_rate (m/s)
         13 -> geo_altitude (fallback when baro is missing)
        */

        return states.mapNotNull { el ->
            val arr = el.jsonArray

            val callsignRaw = arr.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val callsign = callsignRaw.trim()
            if (callsign.isBlank()) return@mapNotNull null
            if (arr.getOrNull(8)?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null

            FlightState(
                icao24 = arr[0].jsonPrimitive.content,
                callsign = callsign,
                lon = arr.getOrNull(5)?.jsonPrimitive?.doubleOrNull,
                lat = arr.getOrNull(6)?.jsonPrimitive?.doubleOrNull,
                altitude = arr.getOrNull(7)?.jsonPrimitive?.doubleOrNull
                    ?: arr.getOrNull(13)?.jsonPrimitive?.doubleOrNull,
                velocity = arr.getOrNull(9)?.jsonPrimitive?.doubleOrNull,
                trueTrack = arr.getOrNull(10)?.jsonPrimitive?.doubleOrNull,
                verticalRate = arr.getOrNull(11)?.jsonPrimitive?.doubleOrNull,
                positionEpoch = arr.getOrNull(3)?.jsonPrimitive?.longOrNull
            )
        }
    }

    // Historical route lookup removed: we now enrich using AeroAPI + caching, with no batch jobs.
}
