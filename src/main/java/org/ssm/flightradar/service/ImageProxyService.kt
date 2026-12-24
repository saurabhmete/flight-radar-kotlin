package org.ssm.flightradar.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Fetches a remote image, resizes it to fill (w,h), re-encodes as a small JPEG,
 * and disk-caches the result. Used by the ESP32 display so it can decode JPEGs at
 * scale=1 (JPEGDEC's scaled modes produce coloured-line artifacts at MCU boundaries).
 *
 * The endpoint is publicly reachable, so hosts, download size, image dimensions and
 * disk usage are all bounded.
 */
class ImageProxyService(
    cacheDirPath: String = System.getProperty("java.io.tmpdir") + "/flight-radar-img",
    private val maxCacheFiles: Int = 500
) {

    private val log = LoggerFactory.getLogger(ImageProxyService::class.java)
    private val cacheDir = File(cacheDirPath).apply { mkdirs() }

    // planespotters serves photos from t.plnspttrs.net; Spotify album art lives on i.scdn.co.
    private val allowedHostSuffixes = listOf(
        "plnspttrs.net",
        "planespotters.net",
        "wikimedia.org",
        "scdn.co"
    )

    /** @param url already percent-decoded. Returns JPEG bytes, or null if unavailable or not allowed. */
    suspend fun fetch(url: String, w: Int, h: Int): ByteArray? = withContext(Dispatchers.IO) {
        val parsed = parseAllowed(url) ?: run {
            log.warn("[img-proxy] rejected url")
            return@withContext null
        }
        val tw = w.coerceIn(16, 1024)
        val th = h.coerceIn(16, 1024)

        val cached = File(cacheDir, sha256("$url|${tw}x$th") + ".jpg")
        if (cached.length() > 0) {
            cached.setLastModified(System.currentTimeMillis()) // keep recently used files on prune
            runCatching { return@withContext cached.readBytes() }
        }

        try {
            val src = download(parsed)?.let(::decode) ?: return@withContext null
            encodeJpeg(resize(src, tw, th), 0.85f).also { store(cached, it) }
        } catch (e: Exception) {
            log.warn("[img-proxy] failed for host {}: {}", parsed.host, e.message)
            null
        }
    }

    internal fun parseAllowed(url: String): URL? {
        val parsed = runCatching { URI(url).toURL() }.getOrNull() ?: return null
        if (parsed.protocol !in setOf("http", "https")) return null
        if (parsed.port != -1 && parsed.port != parsed.defaultPort) return null
        val host = parsed.host.lowercase()
        return parsed.takeIf { allowedHostSuffixes.any { host == it || host.endsWith(".$it") } }
    }

    // Redirects are followed by hand so that every hop is checked against the allowlist.
    private fun download(start: URL): ByteArray? {
        var url = start
        repeat(MAX_HOPS) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 8_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "flight-radar-kotlin/1.0")
            }
            try {
                val status = conn.responseCode
                if (status in 300..399) {
                    val next = conn.getHeaderField("Location") ?: return null
                    url = parseAllowed(url.toURI().resolve(next).toString()) ?: return null
                    return@repeat
                }
                if (status != 200) {
                    log.warn("[img-proxy] upstream {} returned {}", url.host, status)
                    return null
                }
                val bytes = conn.inputStream.use { it.readNBytes(MAX_DOWNLOAD_BYTES + 1) }
                return bytes.takeIf { it.size <= MAX_DOWNLOAD_BYTES }
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    // Checks the dimensions in the header first: a tiny file can declare an enormous image.
    internal fun decode(bytes: ByteArray): BufferedImage? =
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                val pixels = reader.getWidth(0).toLong() * reader.getHeight(0)
                if (pixels > MAX_PIXELS) null else reader.read(0)
            } finally {
                reader.dispose()
            }
        }

    // Cover-resize: scale so the source fully covers the target box, then center-crop
    // the overflow. Fills the box completely (no letterboxing) at the cost of trimming
    // top/bottom or sides. Planespotters photos are typically centred, so cropping looks fine.
    internal fun resize(src: BufferedImage, targetW: Int, targetH: Int): BufferedImage {
        val scale = maxOf(targetW.toDouble() / src.width, targetH.toDouble() / src.height)
        val scaledW = (src.width * scale).toInt().coerceAtLeast(targetW)
        val scaledH = (src.height * scale).toInt().coerceAtLeast(targetH)
        val offX = (scaledW - targetW) / 2
        val offY = (scaledH - targetH) / 2
        val dst = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g = dst.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(src, -offX, -offY, scaledW, scaledH, null)
        g.dispose()
        return dst
    }

    private fun encodeJpeg(img: BufferedImage, quality: Float): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = quality
        }
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { ios ->
            writer.output = ios
            writer.write(null, IIOImage(img, null, null), params)
        }
        writer.dispose()
        return out.toByteArray()
    }

    // Write-then-rename so a concurrent reader never sees a half-written file.
    internal fun store(target: File, bytes: ByteArray) {
        runCatching {
            val tmp = File.createTempFile("img", ".tmp", cacheDir)
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)

            val files = cacheDir.listFiles { f -> f.name.endsWith(".jpg") }.orEmpty()
            if (files.size > maxCacheFiles) {
                files.sortedBy { it.lastModified() }.take(files.size - maxCacheFiles).forEach { it.delete() }
            }
        }.onFailure { log.warn("[img-proxy] cache write failed: {}", it.message) }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val MAX_HOPS = 4
        const val MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024
        const val MAX_PIXELS = 25_000_000L
    }
}
