package org.example.updater.fakes

import org.example.updater.BundleInstaller
import org.example.updater.BundlePrepareResult
import org.example.updater.MacBundle
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Stands in for ditto/codesign/open. [prepare] "extracts" by creating a staged `.app` beside the
 * bundle whose `Contents/marker` holds `new-bundle`, so tests can tell which bundle is where.
 * [prepareResult] overrides the outcome (e.g. a rejection or a local failure).
 */
class FakeBundleInstaller(
    private val prepareResult: BundlePrepareResult? = null,
    private val installFails: Boolean = false,
    private val relaunchSucceeds: Boolean = true,
    /** Runs right after a successful install, e.g. to make the next rollback step fail. */
    private val afterInstall: (MacBundle) -> Unit = {},
) : BundleInstaller {
    val prepared = mutableListOf<Path>()
    val expectedVersions = mutableListOf<String?>()
    val relaunches = mutableListOf<List<String>>()
    var cleanups = 0
        private set

    override fun prepare(payload: Path, bundle: MacBundle, expectedVersion: String?): BundlePrepareResult {
        prepared.add(payload)
        expectedVersions += expectedVersion
        prepareResult?.let { return it }
        val staged = bundle.staging.resolve(bundle.root.fileName.toString())
        Files.createDirectories(staged.resolve("Contents"))
        Files.writeString(staged.resolve("Contents").resolve("marker"), "new-bundle")
        return BundlePrepareResult.Staged(staged)
    }

    override fun install(staged: Path, bundle: MacBundle) {
        if (installFails) throw IOException("simulated install failure (e.g. App Management)")
        Files.move(staged, bundle.root, StandardCopyOption.ATOMIC_MOVE)
        afterInstall(bundle)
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
