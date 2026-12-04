package org.example.updater

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

fun interface Downloader {
    /** Downloads [url] to [destination]. Never throws — failure is reported via the return value
     * so [Updater] treats "download failed" and "checksum mismatch" uniformly (§11: discard, log,
     * launch existing app). */
    fun download(url: String, destination: Path): Boolean
}

class HttpDownloader(
    private val log: UpdaterLog,
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        // NORMAL: follows a proxy's 301/302 (e.g. a slash or host redirect), never https -> http.
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
) : Downloader {
    override fun download(url: String, destination: Path): Boolean {
        return try {
            val request = HttpRequest.newBuilder(URI.create(url)).GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofFile(destination))
            if (response.statusCode() !in 200..299) {
                log.warn("Download returned HTTP ${response.statusCode()}")
                return false
            }
            // A truncated transfer should read as "download failed", not as a checksum mismatch.
            val expected = response.headers().firstValueAsLong("Content-Length")
            val actual = Files.size(destination)
            if (expected.isPresent && expected.asLong != actual) {
                log.warn("Download incomplete: got $actual of ${expected.asLong} bytes")
                return false
            }
            true
        } catch (e: Exception) {
            log.warn("Download failed: ${e.describe()}")
            false
        }
    }
}
