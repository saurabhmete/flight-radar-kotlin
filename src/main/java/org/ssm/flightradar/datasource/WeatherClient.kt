package org.ssm.flightradar.datasource

import io.ktor.client.*
import io.ktor.client.call.body
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.ssm.flightradar.config.AppConfig

fun interface WeatherDataSource {
    /** Throws on any failure. */
    suspend fun fetch(): OpenMeteoResponse
}

@Serializable
data class OpenMeteoResponse(val current: Current, val daily: Daily? = null, val hourly: Hourly? = null) {
    @Serializable
    data class Current(
        @SerialName("temperature_2m") val temperature: Double,
        @SerialName("apparent_temperature") val feelsLike: Double,
        @SerialName("relative_humidity_2m") val humidity: Int,
        @SerialName("wind_speed_10m") val windKmh: Double,
        @SerialName("weather_code") val code: Int,
        @SerialName("is_day") val isDay: Int,
        @SerialName("cloud_cover") val cloudCover: Int
    )

    /** Parallel lists, one entry per hour, starting with the current hour. */
    @Serializable
    data class Hourly(
        val time: List<String> = emptyList(),
        @SerialName("temperature_2m") val temperature: List<Double?> = emptyList(),
        @SerialName("weather_code") val code: List<Int?> = emptyList(),
        @SerialName("precipitation_probability") val rainPct: List<Int?> = emptyList(),
        @SerialName("is_day") val isDay: List<Int?> = emptyList()
    )

    @Serializable
    data class Daily(
        val sunrise: List<String> = emptyList(),
        val sunset: List<String> = emptyList()
    )
}

/** Open-Meteo: free, no API key. */
class WeatherClient(private val config: AppConfig) : WeatherDataSource {

    private val client = HttpClient(CIO) {
        expectSuccess = true
        install(HttpTimeout) { requestTimeoutMillis = 8_000 }
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }

    override suspend fun fetch(): OpenMeteoResponse =
        client.get("https://api.open-meteo.com/v1/forecast") {
            accept(ContentType.Application.Json)
            parameter("latitude", config.centerLat)
            parameter("longitude", config.centerLon)
            parameter(
                "current",
                "temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code,is_day,cloud_cover"
            )
            parameter("daily", "sunrise,sunset")
            parameter("forecast_days", 1)
            parameter("hourly", "temperature_2m,weather_code,precipitation_probability,is_day")
            parameter("forecast_hours", 7) // the current hour plus the next six
            parameter("wind_speed_unit", "kmh")
            parameter("timezone", "auto")
        }.body()
}
