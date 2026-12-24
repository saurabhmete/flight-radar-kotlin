package org.ssm.flightradar.api.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class WeatherDto(
    @SerialName("temperature_c") val temperatureC: Double,
    @SerialName("feels_like_c") val feelsLikeC: Double,
    val humidity: Int,
    @SerialName("wind_kmh") val windKmh: Double,
    @SerialName("cloud_cover") val cloudCover: Int,
    val code: Int,
    val condition: String,
    @SerialName("is_day") val isDay: Boolean,
    val sunrise: String?,
    val sunset: String?,
    @SerialName("moon_phase") val moonPhase: Double,
    @SerialName("updated_at") val updatedAt: Long,
    /** The next hours, not including the current one. */
    val hourly: List<HourDto> = emptyList(),
    /** Measured by rain radar; null when the radar is unavailable. */
    @SerialName("rain_mm_h") val rainMmH: Double? = null,
    /** The next change worth knowing, e.g. "Rain in 20 min". Empty if there is none. ASCII only. */
    val hint: String = ""
)

@Serializable
data class HourDto(
    /** Local time, HH:mm */
    val time: String,
    @SerialName("temperature_c") val temperatureC: Double,
    @SerialName("rain_pct") val rainPct: Int?,
    val code: Int,
    @SerialName("is_day") val isDay: Boolean
)
