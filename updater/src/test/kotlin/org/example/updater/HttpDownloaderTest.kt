package org.example.updater

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [HttpDownloader] against a real loopback server: truncation, progress, and above all the
 * timeouts — a hung server must turn into a failed download in bounded time, which only a real
 * socket and the real `HttpClient` stream can prove (the watchdog's interrupt + close has to
 * actually unblock the JDK's `read()`).
 *
 * The limits are shrunk to fractions of a second; the watchdog polls every 250 ms, so a limit is
 * detected within it plus one poll. Upper bounds are deliberately loose ("clearly not hung", far
 * below the multi-second defaults would be irrelevant here): these also run on shared Windows and
 * macOS CI runners, where scheduling hiccups of a second are normal. Lower bounds stay tight where
 * they prove a limit was actually honoured. Every downloader is built *before* timing starts, so
 * class loading and `HttpClient` start-up are not measured.
 *
 * The class-level [Timeout] is the backstop for a regressed watchdog: a download that never
 * returns must fail the build in seconds, not hang a CI job until its runner-level limit.
 */
@Timeout(30)
class HttpDownloaderTest {
    private var server: HttpServer? = null

    /** Handlers that simulate a hung server park here; released before the server stops. */
    private val release = CountDownLatch(1)

    @AfterEach
    fun stop() {
        release.countDown()
        server?.stop(0)
        // Never leak an interrupt into the next test, whatever this one asserted.
        Thread.interrupted()
    }

    private fun serve(handler: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // A pool, not the dispatcher thread: a parked handler must not block stop().
        s.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        s.createContext("/a.zip") { exchange ->
            runCatching { handler(exchange) }
            runCatching { exchange.close() }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/a.zip"
    }

    private fun serve(declaredLength: Long, body: ByteArray): String = serve { exchange ->
        exchange.sendResponseHeaders(200, declaredLength)
        exchange.responseBody.write(body)
    }

    private fun downloader(
        dir: Path,
        headers: Duration = Duration.ofSeconds(5),
        stall: Duration = Duration.ofSeconds(5),
        overall: Duration = Duration.ofSeconds(10),
    ) = HttpDownloader(
        UpdaterLog(dir.resolve("log")),
        headersTimeout = headers,
        stallTimeout = stall,
        overallTimeout = overall,
    )

    /** The downloader's log; empty when nothing was logged (a successful download logs nothing). */
    private fun log(dir: Path): String = dir.resolve("log").let { if (Files.exists(it)) Files.readString(it) else "" }

    /** Runs [block], returning its result and how long it took in milliseconds. */
    private inline fun <T> timed(block: () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        val result = block()
        return result to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    @Test
    fun `a complete download succeeds`(@TempDir dir: Path) {
        val body = ByteArray(1000) { it.toByte() }
        val dest = dir.resolve("a.zip")
        assertTrue(downloader(dir).download(serve(1000, body), dest, DownloadListener.NONE))
        assertEquals(1000L, Files.size(dest))
    }

    /**
     * The JDK's fixed-length body decoder itself fails on a premature EOF, so this exercises the
     * read failing ("Download failed"), not [HttpDownloader]'s counted-bytes check — that check is
     * defence in depth for a client that would report a short body as a clean end of stream.
     */
    @Test
    fun `a connection closed before the Content-Length fails as a read error`(@TempDir dir: Path) {
        val url = serve(5000, ByteArray(10))
        assertFalse(downloader(dir).download(url, dir.resolve("a.zip"), DownloadListener.NONE))
        assertTrue("Download failed" in log(dir), log(dir))
    }

    @Test
    fun `progress is cumulative and ends at the Content-Length`(@TempDir dir: Path) {
        val size = 300_000 // several 64 KB chunks
        val body = ByteArray(size) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Long>>()
        val dest = dir.resolve("a.zip")

        assertTrue(downloader(dir).download(serve(size.toLong(), body), dest) { r, t -> calls += r to t })

        assertTrue(calls.size > 1, "expected several progress calls, got $calls")
        assertTrue(calls.all { it.second == size.toLong() }, "total must be the Content-Length: $calls")
        assertTrue(calls.zipWithNext().all { (a, b) -> b.first > a.first }, "must grow: $calls")
        assertEquals(size.toLong(), calls.last().first)
        assertTrue(body.contentEquals(Files.readAllBytes(dest)))
    }

    @Test
    fun `a chunked response reports an unknown total and succeeds`(@TempDir dir: Path) {
        val body = ByteArray(100_000) { it.toByte() }
        val url = serve { exchange ->
            exchange.sendResponseHeaders(200, 0) // 0 = chunked, no Content-Length
            exchange.responseBody.write(body)
        }
        val calls = mutableListOf<Pair<Long, Long>>()

        assertTrue(downloader(dir).download(url, dir.resolve("a.zip")) { r, t -> calls += r to t })

        assertTrue(calls.isNotEmpty())
        assertTrue(calls.all { it.second == -1L }, "total must be -1: $calls")
        assertEquals(100_000L, calls.last().first)
    }

    @Test
    fun `an HTTP error fails and is logged with its status`(@TempDir dir: Path) {
        val url = serve { exchange -> exchange.sendResponseHeaders(404, -1) }
        assertFalse(downloader(dir).download(url, dir.resolve("a.zip"), DownloadListener.NONE))
        assertTrue("HTTP 404" in log(dir), log(dir))
    }

    @Test
    fun `a body that stops mid-transfer fails within the stall timeout`(@TempDir dir: Path) {
        val url = serve { exchange ->
            exchange.sendResponseHeaders(200, 200_000)
            exchange.responseBody.write(ByteArray(100_000))
            exchange.responseBody.flush()
            release.await() // the link "dies": no more bytes, connection held open
        }
        val received = mutableListOf<Long>()
        val downloader = downloader(dir, stall = Duration.ofMillis(500))

        val (ok, ms) = timed { downloader.download(url, dir.resolve("a.zip")) { r, _ -> received += r } }

        assertFalse(ok)
        assertTrue(ms in 400..5_000, "took $ms ms")
        assertTrue(received.isNotEmpty(), "the first half must have arrived before the stall")
        assertTrue("stalled" in log(dir), log(dir))
        assertFalse(Thread.currentThread().isInterrupted, "the watchdog's interrupt must not leak")
    }

    @Test
    fun `a server that never sends headers fails after the headers timeout`(@TempDir dir: Path) {
        val url = serve { release.await() }
        val downloader = downloader(dir, headers = Duration.ofMillis(500))

        val (ok, ms) = timed { downloader.download(url, dir.resolve("a.zip"), DownloadListener.NONE) }

        assertFalse(ok)
        assertTrue(ms in 400..5_000, "took $ms ms")
        assertTrue("no response headers" in log(dir), log(dir))
        assertFalse(Thread.currentThread().isInterrupted, "no interrupt may leak")
    }

    @Test
    fun `the overall timeout also covers the wait for headers`(@TempDir dir: Path) {
        val url = serve { release.await() }
        val downloader = downloader(dir, headers = Duration.ofSeconds(5), overall = Duration.ofMillis(1_000))

        val (ok, ms) = timed { downloader.download(url, dir.resolve("a.zip"), DownloadListener.NONE) }

        assertFalse(ok)
        assertTrue(ms in 900..5_000, "took $ms ms")
        assertTrue("timed out: not finished" in log(dir), log(dir))
        assertFalse(Thread.currentThread().isInterrupted, "the watchdog's interrupt must not leak")
    }

    /**
     * Pins the JDK behaviour the headers limit relies on: with a streaming body handler,
     * `HttpRequest.timeout` stops at the response headers. A body taking three times the headers
     * timeout, with no gap anywhere near the stall limit, must succeed. Should a future JDK extend
     * the timeout to the body (cf. JDK-8208693), this fails — and the downloader would log
     * "timed out mid-body" rather than blaming the headers.
     */
    @Test
    fun `the headers timeout does not limit a body that keeps flowing`(@TempDir dir: Path) {
        val url = serve { exchange ->
            exchange.sendResponseHeaders(200, 15)
            repeat(15) {
                exchange.responseBody.write(byteArrayOf(1))
                exchange.responseBody.flush()
                Thread.sleep(100)
            }
        }
        val downloader = downloader(
            dir,
            headers = Duration.ofMillis(500),
            stall = Duration.ofSeconds(2),
            overall = Duration.ofSeconds(10),
        )

        val (ok, ms) = timed { downloader.download(url, dir.resolve("a.zip"), DownloadListener.NONE) }

        assertTrue(ok, log(dir))
        assertTrue(ms >= 1_000, "the body must have outlasted the headers timeout; took $ms ms")
        assertEquals(15L, Files.size(dir.resolve("a.zip")))
    }

    @Test
    fun `a trickle that never stalls still fails at the overall timeout`(@TempDir dir: Path) {
        val url = serve { exchange ->
            exchange.sendResponseHeaders(200, 10_000)
            repeat(10_000) {
                exchange.responseBody.write(byteArrayOf(1))
                exchange.responseBody.flush()
                if (release.await(50, TimeUnit.MILLISECONDS)) return@serve
            }
        }

        // Stall limit above the overall one: TCP coalescing (Nagle, delayed ACK) on a CI runner
        // can bunch the 1-byte writes, and must not be able to turn this into a "stalled".
        val downloader = downloader(dir, stall = Duration.ofSeconds(2), overall = Duration.ofMillis(1_000))

        val (ok, ms) = timed { downloader.download(url, dir.resolve("a.zip"), DownloadListener.NONE) }

        assertFalse(ok)
        assertTrue(ms in 900..5_000, "took $ms ms")
        assertTrue("timed out" in log(dir), log(dir))
        assertFalse(log(dir).contains("stalled"), "bytes kept arriving, so this is not a stall: ${log(dir)}")
        assertFalse(Thread.currentThread().isInterrupted, "the watchdog's interrupt must not leak")
    }

    @Test
    fun `an interrupt that was already pending is preserved`(@TempDir dir: Path) {
        val url = serve(1000, ByteArray(1000))
        Thread.currentThread().interrupt()

        val ok = downloader(dir).download(url, dir.resolve("a.zip"), DownloadListener.NONE)

        // Interrupted callers are not ours to un-interrupt: the download gives up, the flag stays.
        assertFalse(ok)
        assertTrue(Thread.interrupted())
    }

    @Test
    fun `a listener that throws fails the download`(@TempDir dir: Path) {
        val url = serve(1000, ByteArray(1000))

        val ok = downloader(dir).download(url, dir.resolve("a.zip")) { _, _ -> error("boom") }

        assertFalse(ok)
        assertTrue("listener failed" in log(dir), log(dir))
    }
}
