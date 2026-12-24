package org.ssm.flightradar.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.ssm.flightradar.api.dto.WeatherDto
import org.ssm.flightradar.datasource.WeatherDataSource
import kotlin.math.floor

/** Current weather, cached so any number of clients costs one upstream call per [TTL_SECONDS]. */
class WeatherService(
    private val source: WeatherDataSource,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    private val log = LoggerFactory.getLogger(WeatherService::class.java)
    private val mutex = Mutex()
    private var cached: WeatherDto? = null
    private var nextFetchEpoch = 0L

    /** Null when no reasonably recent weather is available. */
    suspend fun current(): WeatherDto? = mutex.withLock {
        val now = clock()
        if (now >= nextFetchEpoch) {
            try {
                val r = source.fetch()
                cached = WeatherDto(
                    temperatureC = r.current.temperature,
                    feelsLikeC = r.current.feelsLike,
                    humidity = r.current.humidity,
                    windKmh = r.current.windKmh,
                    cloudCover = r.current.cloudCover,
                    code = r.current.code,
                    condition = condition(r.current.code),
                    isDay = r.current.isDay == 1,
                    // Open-Meteo returns local ISO times such as 2026-12-24T08:34
                    sunrise = r.daily?.sunrise?.firstOrNull()?.substringAfter('T'),
                    sunset = r.daily?.sunset?.firstOrNull()?.substringAfter('T'),
                    moonPhase = moonPhase(now),
                    updatedAt = now
                )
                nextFetchEpoch = now + TTL_SECONDS
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Weather fetch failed: {}", e.message)
                nextFetchEpoch = now + RETRY_SECONDS
            }
        }
        cached?.takeIf { now - it.updatedAt <= MAX_AGE_SECONDS }
    }

    companion object {
        const val TTL_SECONDS = 600L
        const val RETRY_SECONDS = 60L
        const val MAX_AGE_SECONDS = 3 * 3600L

        /** 0 = new, 0.25 = first quarter, 0.5 = full, 0.75 = last quarter. */
        fun moonPhase(epoch: Long): Double {
            val cycles = (epoch - 947_182_440L) / 2_551_443.0 // since new moon of 2000-01-06
            return cycles - floor(cycles)
        }

        /** WMO weather interpretation codes. */
        fun condition(code: Int): String = when (code) {
            0 -> "Clear sky"
            1 -> "Mainly clear"
            2 -> "Partly cloudy"
            3 -> "Overcast"
            45, 48 -> "Fog"
            in 51..55 -> "Drizzle"
            56, 57 -> "Freezing drizzle"
            in 61..65 -> "Rain"
            66, 67 -> "Freezing rain"
            in 71..77 -> "Snow"
            in 80..82 -> "Rain showers"
            85, 86 -> "Snow showers"
            in 95..99 -> "Thunderstorm"
            else -> "Unknown"
        }
    }
}
