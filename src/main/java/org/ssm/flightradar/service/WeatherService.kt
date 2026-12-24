package org.ssm.flightradar.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.ssm.flightradar.api.dto.HourDto
import org.ssm.flightradar.api.dto.WeatherDto
import org.ssm.flightradar.datasource.OpenMeteoResponse
import org.ssm.flightradar.datasource.RadarDataSource
import org.ssm.flightradar.datasource.RadarFrame
import org.ssm.flightradar.datasource.WeatherDataSource
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Current weather and the next hours. Temperature, wind and the hourly forecast come from a weather
 * model; whether it is raining right now, and for the next two hours, comes from rain radar.
 *
 * Both are cached, so the number of clients doesn't matter.
 */
class WeatherService(
    private val source: WeatherDataSource,
    private val radar: RadarDataSource,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    private val log = LoggerFactory.getLogger(WeatherService::class.java)
    private val mutex = Mutex()
    private var cached: WeatherDto? = null
    private var nextFetchEpoch = 0L
    private var frames: List<RadarFrame> = emptyList()
    private var nextRadarEpoch = 0L

    /** Null when no reasonably recent weather is available. */
    suspend fun current(): WeatherDto? = mutex.withLock {
        val now = clock()
        if (now >= nextFetchEpoch) {
            nextFetchEpoch = now + if (attempt("Weather") { cached = toDto(source.fetch(), now) }) TTL_SECONDS else RETRY_SECONDS
        }
        if (now >= nextRadarEpoch) {
            // After a failure the old frames stay in use: they already cover the coming time.
            nextRadarEpoch = now + if (attempt("Radar") { frames = radar.fetch() }) RADAR_TTL_SECONDS else RETRY_SECONDS
        }
        cached?.takeIf { now - it.updatedAt <= MAX_AGE_SECONDS }
            ?.let { withRadar(it, frames.filter { f -> f.epoch + 300 > now }, now) }
    }

    private suspend fun attempt(what: String, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("{} fetch failed: {}", what, e.message)
        false
    }

    private fun toDto(r: OpenMeteoResponse, now: Long) = WeatherDto(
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
        updatedAt = now,
        hourly = r.hourly?.let(::toHours).orEmpty()
    )

    companion object {
        const val TTL_SECONDS = 600L
        const val RADAR_TTL_SECONDS = 300L
        const val RETRY_SECONDS = 60L
        const val MAX_AGE_SECONDS = 3 * 3600L

        /** 0 = new, 0.25 = first quarter, 0.5 = full, 0.75 = last quarter. */
        fun moonPhase(epoch: Long): Double {
            val cycles = (epoch - 947_182_440L) / 2_551_443.0 // since new moon of 2000-01-06
            return cycles - floor(cycles)
        }

        /** Skips the current hour and any hour with missing values. */
        private fun toHours(h: OpenMeteoResponse.Hourly): List<HourDto> =
            h.time.indices.drop(1).mapNotNull { i ->
                HourDto(
                    time = h.time[i].substringAfter('T'),
                    temperatureC = h.temperature.getOrNull(i) ?: return@mapNotNull null,
                    rainPct = h.rainPct.getOrNull(i),
                    code = h.code.getOrNull(i) ?: return@mapNotNull null,
                    isDay = h.isDay.getOrNull(i) != 0
                )
            }

        // The lowest radar step (0.12 mm/h) is often noise or evaporates before reaching the ground.
        private const val WET_MM_H = 0.2

        fun isWet(code: Int) = code in 51..67 || code in 71..77 || code in 80..86 || code >= 95
        private fun isSnow(code: Int) = code in 71..77 || code in 85..86

        /** [upcoming]: radar frames in time order, the first one covering [now]. */
        fun withRadar(w: WeatherDto, upcoming: List<RadarFrame>, now: Long): WeatherDto {
            val first = upcoming.firstOrNull()?.takeIf { it.epoch <= now + 300 }
                ?: return w.copy(hint = hourlyHint(w, isWet(w.code), emptyList()))

            val code = correctCode(w, first.mmPerHour)
            val corrected = w.copy(code = code, condition = condition(code), rainMmH = first.mmPerHour)
            val hint = radarHint(corrected, upcoming, now) ?: hourlyHint(
                corrected, isWet(code),
                // The radar already knows about the hours it covers.
                corrected.hourly.take(((upcoming.last().epoch - now) / 3600).toInt())
            )
            return corrected.copy(hint = hint)
        }

        private fun correctCode(w: WeatherDto, mmH: Double): Int = when {
            mmH >= WET_MM_H -> when {
                w.code >= 95 || isSnow(w.code) || w.code in listOf(56, 57, 66, 67) -> w.code
                w.temperatureC <= 0.5 -> 73
                mmH < 0.5 -> 53
                mmH < 2.5 -> 61
                mmH < 10 -> 63
                else -> 65
            }
            !isWet(w.code) -> w.code
            // Radar can miss fine drizzle, so believe the model if there is at least a trace.
            mmH > 0 && w.code in 51..57 -> w.code
            w.cloudCover >= 80 -> 3
            w.cloudCover >= 30 -> 2
            else -> 1
        }

        /** Start or end of rain according to radar, to the nearest 5 minutes; null if no change. */
        private fun radarHint(w: WeatherDto, frames: List<RadarFrame>, now: Long): String? {
            val wet = frames.map { it.mmPerHour >= WET_MM_H }
            val word = if (isSnow(w.code) || w.temperatureC <= 0.5) "Snow" else "Rain"
            fun minutes(i: Int) = (((frames[i].epoch - now) / 60.0 / 5).roundToInt() * 5).coerceAtLeast(5)

            return if (!isWet(w.code)) {
                // Two wet frames in a row, so that a single stray echo doesn't count.
                (1 until wet.size - 1).firstOrNull { wet[it] && wet[it + 1] }?.let { "$word in ${minutes(it)} min" }
            } else {
                // In drizzle even a trace counts as wet, now and later. A gap has to last 15 minutes.
                val drizzle = w.code in 51..57
                val dry = frames.mapIndexed { i, f -> !wet[i] && !(drizzle && f.mmPerHour > 0) }
                (1 until dry.size - 2).firstOrNull { dry[it] && dry[it + 1] && dry[it + 2] }
                    ?.let { "Dry in ${minutes(it)} min" }
            }
        }

        private fun hourlyHint(w: WeatherDto, wetNow: Boolean, covered: List<HourDto>): String {
            for (h in w.hourly.drop(covered.size)) {
                val pct = h.rainPct ?: 0
                if (!wetNow && isWet(h.code) && pct >= 50) {
                    return "${if (isSnow(h.code)) "Snow" else "Rain"} likely around ${h.time}"
                }
                if (wetNow && !isWet(h.code) && pct < 50) return "Dry from around ${h.time}"
            }
            return if (wetNow && w.hourly.isNotEmpty()) "Staying wet for the next hours" else ""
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
