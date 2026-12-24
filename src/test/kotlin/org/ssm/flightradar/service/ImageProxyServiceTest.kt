package org.ssm.flightradar.service

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.*

class ImageProxyServiceTest {
    private val dir: File = Files.createTempDirectory("img-proxy-test").toFile()
    private val proxy = ImageProxyService(dir.path, maxCacheFiles = 3)

    @AfterTest
    fun cleanup() { dir.deleteRecursively() }

    @Test
    fun `only allowlisted hosts`() {
        assertNotNull(proxy.parseAllowed("https://t.plnspttrs.net/a.jpg"))
        assertNotNull(proxy.parseAllowed("https://i.scdn.co/image/abc"))
        listOf(
            "https://evilscdn.co/a", "https://scdn.co.evil.com/a", "https://scdn.co@evil.com/a",
            "http://127.0.0.1:27017/", "https://i.scdn.co:8443/a", "file:///etc/passwd", "/static/aircraft/plane.svg", ""
        ).forEach { assertNull(proxy.parseAllowed(it), it) }
    }

    @Test
    fun `decodes and crops to the exact size`() {
        val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB), "png", it) }
        val out = proxy.resize(assertNotNull(proxy.decode(png.toByteArray())), 310, 107)
        assertEquals(310 to 107, out.width to out.height)
        assertNull(proxy.decode("not an image".toByteArray()))
    }

    @Test
    fun `disk cache is bounded`() {
        repeat(6) { proxy.store(File(dir, "$it.jpg"), byteArrayOf(1)) }
        assertEquals(3, dir.listFiles()!!.size)
    }
}
