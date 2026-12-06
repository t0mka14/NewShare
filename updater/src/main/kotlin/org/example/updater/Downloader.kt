package org.example.updater

import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration

/**
 * Receives download progress. Called on the downloading thread after every chunk written to disk.
 *
 * Because it runs on the downloading thread it must be cheap and non-blocking: it would otherwise
 * slow the transfer it reports on. (Time spent in it does not count towards the stall limit, but it
 * does count towards the overall limit.) It may observe the thread in an interrupted state — the
 * download's watchdog interrupts the reader when a limit is exceeded — so it should not perform
 * interruptible blocking calls; any such call would fail, and the download fails with it.
 *
 * [received] is cumulative and never decreases within one download. [total] is the response's
 * Content-Length, or `-1` when the server did not declare one (a chunked response) — the caller
 * then has no fraction to show, only a byte count.
 *
 * A listener that throws aborts the download (it returns `false`): a progress sink that cannot
 * keep up is a bug, and silently ignoring it would hide that bug behind a "successful" update.
 */
fun interface DownloadListener {
    fun onBytes(received: Long, total: Long)

    companion object {
        /** Discards progress. Spelled out because `fun interface` methods cannot have defaults. */
        val NONE = DownloadListener { _, _ -> }
    }
}

fun interface Downloader {
    /** Downloads [url] to [destination], reporting progress to [listener]. Never throws — failure
     * is reported via the return value so [Updater] treats "download failed" and "checksum
     * mismatch" uniformly (§11: discard, log, launch existing app). */
    fun download(url: String, destination: Path, listener: DownloadListener): Boolean
}

/**
 * [Downloader] on `java.net.http.HttpClient`, with the three limits a launcher needs.
 *
 * The updater runs *before* the app: while it downloads, the user sees nothing launch. Before
 * these limits there was only the client's 10 s connect timeout, so a server that accepted the
 * connection and then went quiet — or a Wi-Fi link that dropped mid-transfer — left the updater
 * blocked in `read()` forever, and "the app won't start" was the only symptom. Each limit turns
 * one of those hangs into an ordinary failed download, after which the existing app launches:
 *
 * - [headersTimeout]: from sending the request until the response headers arrive
 *   (`HttpRequest.timeout`, which with a streaming body handler covers exactly that phase).
 * - [stallTimeout]: the longest gap between two body chunks. This is the one that catches a
 *   dead link; it is deliberately *not* a minimum rate, so a slow but alive connection is fine.
 * - [overallTimeout]: the whole download, headers included. A generous backstop against a
 *   trickle that never quite stalls; a user will not wait longer than this for an update anyway.
 *
 * ### How a blocked read is unblocked
 * The body is read on the calling thread (no extra thread to hand bytes across), so the stall
 * and overall limits are enforced by a daemon **watchdog** thread that wakes every
 * [WATCHDOG_INTERVAL_MS]. When a limit is exceeded it records the reason, closes the response
 * `InputStream` and interrupts the reader. `HttpClient`'s `ofInputStream()` stream blocks in an
 * interruptible queue `take()`, so the interrupt reliably wakes it (it then throws an
 * `IOException`); closing the stream additionally cancels the HTTP subscription so the
 * connection is released. While still waiting for headers, the interrupt makes `client.send`
 * throw `InterruptedException`, which also cancels the exchange. No reflection or internal API
 * is involved, so this behaves the same in the GraalVM native image. (The plan's fallback — one
 * client per download plus `HttpClient.shutdownNow()` — was not needed; see `HttpDownloaderTest`.)
 *
 * ### Interrupt flag
 * The watchdog's interrupt is an implementation detail and must not leak to the caller, where it
 * would make the next blocking call (the checksum read, `Process.waitFor` in the launcher) fail
 * spuriously. So after the watchdog has been stopped *and joined* — guaranteeing it can no longer
 * interrupt — the flag is cleared with `Thread.interrupted()` **only if the watchdog fired**.
 * An interrupt that did not come from the watchdog is preserved: a flag already set on entry is
 * restored after clearing, and an `InterruptedException` the watchdog did not cause re-asserts
 * the flag. The one indistinguishable case — an external interrupt arriving in the same instant
 * the watchdog fires — is folded into the watchdog's; the updater has no external interrupters.
 *
 * @param now monotonic clock in nanoseconds; injectable so the limits are not tied to wall time.
 */
class HttpDownloader(
    private val log: UpdaterLog,
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        // NORMAL: follows a proxy's 301/302 (e.g. a slash or host redirect), never https -> http.
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
    private val headersTimeout: Duration = Duration.ofSeconds(30),
    private val stallTimeout: Duration = Duration.ofSeconds(30),
    private val overallTimeout: Duration = Duration.ofMinutes(45),
    private val now: () -> Long = System::nanoTime,
) : Downloader {

    init {
        // A zero or negative limit would abort every download at the first watchdog tick — a
        // configuration bug, not a network condition, so it fails loudly at construction.
        require(!headersTimeout.isNegative && !headersTimeout.isZero) { "headersTimeout must be positive" }
        require(!stallTimeout.isNegative && !stallTimeout.isZero) { "stallTimeout must be positive" }
        require(!overallTimeout.isNegative && !overallTimeout.isZero) { "overallTimeout must be positive" }
    }

    override fun download(url: String, destination: Path, listener: DownloadListener): Boolean {
        val reader = Thread.currentThread()
        val interruptedOnEntry = reader.isInterrupted
        val transfer = Transfer(startedAt = now())
        val watchdog = Thread({ watch(transfer, reader) }, "download-watchdog").apply {
            isDaemon = true
            start()
        }
        return try {
            transfer(url, destination, listener, transfer)
        } catch (e: Exception) {
            val aborted = transfer.abortReason
            when {
                aborted != null -> log.warn("Download $aborted")
                e is ListenerFailed -> log.warn("Download aborted: progress listener failed: ${e.cause?.describe()}")
                // HttpRequest.timeout is documented (and pinned by HttpDownloaderTest) to cover only
                // the wait for headers with a streaming body handler. Should a future JDK extend it
                // to the body (cf. JDK-8208693), the log says so instead of misreporting headers.
                e is HttpTimeoutException && transfer.inBody ->
                    log.warn("Download timed out mid-body: the ${headersTimeout.toSeconds()} s request timeout applied to the body")
                e is HttpTimeoutException ->
                    log.warn("Download timed out: no response headers within ${headersTimeout.toSeconds()} s")
                else -> log.warn("Download failed: ${e.describe()}")
            }
            // Not ours: keep the caller's interrupt visible (catching InterruptedException cleared it).
            if (e is InterruptedException && aborted == null) reader.interrupt()
            false
        } finally {
            transfer.stopped = true
            watchdog.interrupt()
            joinUninterruptibly(watchdog)
            if (transfer.abortReason != null) {
                Thread.interrupted() // the watchdog's interrupt, possibly re-set by the JDK stream
                if (interruptedOnEntry) reader.interrupt()
            }
            transfer.body?.let { runCatching { it.close() } }
        }
    }

    /** The happy path; any failure is an exception, turned into `false` (and logged) by [download]. */
    private fun transfer(url: String, destination: Path, listener: DownloadListener, transfer: Transfer): Boolean {
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(headersTimeout).GET().build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val body = response.body()
        transfer.body = body
        // The watchdog may have fired between send() returning and `body` being published (it
        // then had no stream to close). Its interrupt would fail the first read anyway; checking
        // here makes that explicit instead of relying on it.
        transfer.abortReason?.let { throw AbortedException() }
        if (response.statusCode() !in 200..299) {
            log.warn("Download returned HTTP ${response.statusCode()}")
            return false // `finally` closes the body
        }
        val total = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
        var received = 0L
        transfer.lastActivity = now()
        transfer.inBody = true
        Files.newOutputStream(
            destination,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
        ).use { out ->
            val buffer = ByteArray(CHUNK_BYTES)
            while (true) {
                val n = body.read(buffer)
                if (n < 0) break
                transfer.lastActivity = now()
                // A read the watchdog interrupted can still return bytes it already had buffered.
                transfer.abortReason?.let { throw AbortedException() }
                out.write(buffer, 0, n)
                received += n
                try {
                    listener.onBytes(received, total)
                } catch (e: Exception) {
                    throw ListenerFailed(e)
                }
                // Stamped both when bytes arrive and once our own work (disk write, listener) is
                // done: only time spent waiting on the network may count as a stall.
                transfer.lastActivity = now()
            }
        }
        transfer.abortReason?.let { throw AbortedException() }
        // A truncated transfer should read as "download failed", not as a checksum mismatch.
        // Compared with the bytes actually counted, not the file size: the file is ours to trust
        // only as far as we wrote it.
        if (total >= 0 && total != received) {
            log.warn("Download incomplete: got $received of $total bytes")
            return false
        }
        return true
    }

    /**
     * The watchdog's body. A crash here must not silently turn the limits off — that would bring
     * back exactly the hang this class exists to prevent — so any unexpected Throwable is logged and
     * treated as an abort: the download fails and the existing app launches, retrying next time.
     */
    private fun watch(transfer: Transfer, reader: Thread) {
        try {
            watchLoop(transfer, reader)
        } catch (t: Throwable) {
            runCatching { log.error("Download watchdog failed; aborting the download", t) }
            if (!transfer.stopped) abort(transfer, reader, "aborted: watchdog failed (${t.describe()})")
        }
    }

    private fun watchLoop(transfer: Transfer, reader: Thread) {
        // Saturating: Duration.toNanos() throws past ~292 years; such a limit simply never fires.
        val stallNanos = runCatching { stallTimeout.toNanos() }.getOrDefault(Long.MAX_VALUE)
        val overallNanos = runCatching { overallTimeout.toNanos() }.getOrDefault(Long.MAX_VALUE)
        while (!transfer.stopped) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return // download() is done and stopping us
            }
            if (transfer.stopped) return
            val t = now()
            val reason = when {
                t - transfer.startedAt >= overallNanos ->
                    "timed out: not finished within ${overallTimeout.toSeconds()} s"
                // Only in the body phase: before the headers, headersTimeout is the limit, and a
                // stall check would race it with an equal default and a less precise message.
                transfer.inBody && t - transfer.lastActivity >= stallNanos ->
                    "stalled: no data for ${stallTimeout.toSeconds()} s"
                else -> null
            } ?: continue
            abort(transfer, reader, reason)
            return
        }
    }

    /** Records [reason] first — the reader reads it to tell our abort from a genuine failure. */
    private fun abort(transfer: Transfer, reader: Thread, reason: String) {
        transfer.abortReason = reason
        transfer.body?.let { runCatching { it.close() } }
        reader.interrupt()
    }

    /** State shared between the reader and the watchdog; every field crosses threads. */
    private class Transfer(val startedAt: Long) {
        @Volatile var lastActivity: Long = startedAt
        @Volatile var inBody = false
        @Volatile var body: InputStream? = null
        @Volatile var stopped = false
        /** Set once, by the watchdog, before it closes the stream and interrupts the reader. */
        @Volatile var abortReason: String? = null
    }

    private class ListenerFailed(cause: Exception) : Exception(cause)
    private class AbortedException : Exception()

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
        const val WATCHDOG_INTERVAL_MS = 250L

        /** `join` throws if *we* are interrupted (we may be, by that very watchdog); keep waiting —
         * the watchdog exits promptly once [Transfer.stopped] is set and it is interrupted. */
        fun joinUninterruptibly(thread: Thread) {
            var interrupted = false
            while (thread.isAlive) {
                try {
                    thread.join()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
