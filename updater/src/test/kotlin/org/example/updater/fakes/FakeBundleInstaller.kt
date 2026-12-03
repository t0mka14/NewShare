package org.example.updater.fakes

import org.example.updater.BundleInstaller
import org.example.updater.MacBundle
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Stands in for ditto/codesign/open. [prepare] "extracts" by creating a staged `.app` beside the
 * bundle whose `Contents/marker` holds the payload's text, so tests can tell which bundle is where.
 */
class FakeBundleInstaller(
    private val prepareSucceeds: Boolean = true,
    private val installFails: Boolean = false,
    private val relaunchSucceeds: Boolean = true,
) : BundleInstaller {
    val prepared = mutableListOf<Path>()
    val relaunches = mutableListOf<List<String>>()
    var cleanups = 0
        private set

    override fun prepare(payload: Path, bundle: MacBundle): Path? {
        prepared.add(payload)
        if (!prepareSucceeds) return null
        val staged = bundle.staging.resolve(bundle.root.fileName.toString())
        Files.createDirectories(staged.resolve("Contents"))
        Files.writeString(staged.resolve("Contents").resolve("marker"), "new-bundle")
        return staged
    }

    override fun install(staged: Path, bundle: MacBundle) {
        if (installFails) throw IOException("simulated install failure")
        Files.move(staged, bundle.root, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun cleanup(bundle: MacBundle) {
        cleanups++
        if (Files.exists(bundle.staging)) {
            Files.walk(bundle.staging).use { s -> s.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    override fun relaunch(bundle: MacBundle, args: List<String>): Boolean {
        relaunches += args
        return relaunchSucceeds
    }
}
