package org.ssm.flightradar.datasource

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.ssm.flightradar.config.AppConfig
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.zip.GZIPInputStream
import kotlin.math.roundToInt

/** Rain at the observer for the five minutes starting at [epoch]. */
data class RadarFrame(val epoch: Long, val mmPerHour: Double)

fun interface RadarDataSource {
    /** Frames in time order, from now to about two hours ahead. Throws on any failure. */
    suspend fun fetch(): List<RadarFrame>
}

/**
 * Rain radar of the German weather service (DWD) including its short-term forecast:
 * 1 km squares, every 5 minutes. Served by Bright Sky: free, no key, Germany only.
 */
class RadarClient(private val config: AppConfig) : RadarDataSource {

    private val client = HttpClient(CIO) {
        expectSuccess = true
        install(HttpTimeout) { requestTimeoutMillis = 6_000 }
    }

    override suspend fun fetch(): List<RadarFrame> {
        val bytes = client.get("https://api.brightsky.dev/radar") {
            parameter("lat", config.centerLat)
            parameter("lon", config.centerLon)
            parameter("distance", 1000)
            parameter("format", "plain")
            // Five minutes back, so that the frame covering this moment is included.
            parameter("date", Instant.now().minusSeconds(300).truncatedTo(ChronoUnit.MINUTES).toString())
            header(HttpHeaders.AcceptEncoding, "gzip") // required by the API for this format
        }.readBytes()
        val gzipped = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val text = if (gzipped) GZIPInputStream(bytes.inputStream()).use { it.readBytes() } else bytes
        return parse(text.decodeToString())
    }

    @Serializable
    private data class Response(
        val radar: List<Frame>,
        @SerialName("latlon_position") val position: Position
    )

    @Serializable
    private data class Frame(
        val timestamp: String,
        /** Rows of 0.01 mm per 5 minutes; null = no data. */
        @SerialName("precipitation_5") val grid: List<List<Int?>>
    )

    @Serializable
    private data class Position(val x: Double, val y: Double)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): List<RadarFrame> {
            val r = json.decodeFromString<Response>(text)
            val x = r.position.x.roundToInt()
            val y = r.position.y.roundToInt()
            return r.radar.mapNotNull { f ->
                val raw = f.grid.getOrNull(y)?.getOrNull(x) ?: return@mapNotNull null
                RadarFrame(OffsetDateTime.parse(f.timestamp).toEpochSecond(), raw * 0.12)
            }.sortedBy { it.epoch }
        }
    }
}
