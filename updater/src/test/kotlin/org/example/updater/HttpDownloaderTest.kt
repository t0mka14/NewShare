package org.example.updater

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

/** A truncated download must read as a failed download, against a real loopback server. */
class HttpDownloaderTest {
    private var server: HttpServer? = null

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    private fun serve(declaredLength: Long, body: ByteArray): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/a.zip") { exchange ->
            runCatching {
                exchange.sendResponseHeaders(200, declaredLength)
                exchange.responseBody.write(body)
            }
            runCatching { exchange.close() }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/a.zip"
    }

    @Test
    fun `a complete download succeeds`(@TempDir dir: Path) {
        val body = ByteArray(1000) { it.toByte() }
        val dest = dir.resolve("a.zip")
        assertTrue(HttpDownloader(UpdaterLog(dir.resolve("log"))).download(serve(1000, body), dest))
        assertEquals(1000L, Files.size(dest))
    }

    @Test
    fun `a body shorter than its Content-Length fails`(@TempDir dir: Path) {
        val url = serve(5000, ByteArray(10))
        assertFalse(HttpDownloader(UpdaterLog(dir.resolve("log"))).download(url, dir.resolve("a.zip")))
    }
}
