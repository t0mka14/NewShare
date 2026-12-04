package org.example.updater

import kotlinx.serialization.json.Json
import org.example.shared.model.AppVersion
import org.example.shared.model.AppVersionFile
import org.example.updater.model.InstalledState
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * Bundle-mode start-up step: makes `<support>/app` match the bundle's seed when that is needed
 * ([SeedDecision]), and merges the seed's ledger entries.
 *
 * Runs **after** [Updater]'s recovery (wired as `afterRecovery`), so a pending marker has already
 * been resolved: seeding never races a restore of `app.backup/`.
 */
class BundleSeeder(
    private val bundle: MacBundle,
    private val layout: InstallLayout,
    private val replacer: Replacer,
    private val stateStore: InstalledStateStore,
    private val log: UpdaterLog,
    private val now: () -> Instant = Instant::now,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Never throws: a failed seed is logged and the launch proceeds with whatever is installed. */
    fun seedIfNeeded(): SeedAction = try {
        seedOrThrow()
    } catch (e: Exception) {
        log.error("Seeding from the bundle failed", e)
        SeedAction.KEEP
    }

    private fun seedOrThrow(): SeedAction {
        val action = SeedDecision.decide(
            seedPresent = Files.isRegularFile(bundle.seedAppDir.resolve("app.jar")),
            seedVersion = readAppVersion(bundle.seedVersionFile),
            installedAppPresent = Files.isRegularFile(layout.appDir.resolve("app.jar")),
            installedVersion = readAppVersion(layout.versionFile),
        )
        when (action) {
            SeedAction.INSTALL_MISSING -> log.info("No installed app; installing the bundle's seed app")
            SeedAction.UPGRADE -> log.info("The bundle's seed app is newer than the installed one; installing it")
            SeedAction.KEEP -> Unit
        }
        val seeded = action != SeedAction.KEEP
        if (seeded) copySeedApp()
        mergeLedger(seeded)
        return action
    }

    /** Copy into a sibling first, then swap by rename, so a crash never leaves a half-copied `app/`. */
    private fun copySeedApp() {
        val incoming = layout.installDir.resolve("app.seeding")
        replacer.discard(incoming)
        try {
            copyTree(bundle.seedAppDir, incoming)
        } catch (e: Exception) {
            // The installed app has not been touched yet; just drop the partial copy.
            runCatching { replacer.discard(incoming) }
            throw e
        }
        val hadOld = replacer.moveAside(layout.appDir, layout.backupDir)
        try {
            Files.move(incoming, layout.appDir, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            if (hadOld) replacer.restore(layout.appDir, layout.backupDir)
            replacer.discard(incoming)
            throw e
        }
        // No marker is involved: the seed is a known-good build shipped inside this very bundle.
        if (hadOld) runCatching { replacer.discard(layout.backupDir) }
    }

    private fun mergeLedger(seededApp: Boolean) {
        val seed = readSeedLedger() ?: return
        val current = stateStore.load()
        val merged = SeedLedgerMerge.merge(current, seed, seededApp, now().toString())
        if (merged != current) {
            stateStore.save(merged)
            log.info("Ledger updated from the bundle's seed")
        }
    }

    private fun readSeedLedger(): InstalledState? {
        if (!Files.isRegularFile(bundle.seedLedgerFile)) return null
        return runCatching { json.decodeFromString(InstalledState.serializer(), Files.readString(bundle.seedLedgerFile)) }
            .onFailure { log.warn("Could not parse the bundle's seed installed.json: ${it.describe()}") }
            .getOrNull()
    }

    private fun readAppVersion(file: Path): AppVersion? {
        if (!Files.isRegularFile(file)) return null
        return runCatching {
            AppVersion.parse(json.decodeFromString(AppVersionFile.serializer(), Files.readString(file)).appVersion)
        }.getOrNull()
    }

    private fun copyTree(source: Path, destination: Path) {
        Files.walk(source).use { stream ->
            stream.forEach { path ->
                val out = destination.resolve(source.relativize(path).toString())
                if (Files.isDirectory(path)) {
                    Files.createDirectories(out)
                } else {
                    Files.copy(path, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                }
            }
        }
    }
}

/**
 * Pure ledger merge for seeding. The ledger must describe what is *on disk*, so only entries the
 * seeding actually made true are taken from the seed:
 *
 * - **`@bundle` entries** always describe the running bundle (the seed ships inside it), so they
 *   are taken whenever the ledger's version differs or is absent. Without this, a ledger left by a
 *   newer bundle would claim a bundle that is no longer there and suppress the update that fixes it.
 * - **`app` entries** only when the seed app was just installed ([seededApp]).
 * - Anything else in the seed is ignored: seeding installs nothing else.
 *
 * The release only moves when the app was seeded, and never backwards. When the `@bundle` entry
 * changes but the app was *not* seeded (e.g. an older DMG dragged over a newer install), the
 * release is cleared: otherwise "installed release ≥ server release" would stop the next check
 * from comparing components, and the older bundle would keep running a newer app until the next
 * release.
 */
object SeedLedgerMerge {
    fun merge(current: InstalledState, seed: InstalledState, seededApp: Boolean, at: String): InstalledState {
        var merged = current
        var bundleChanged = false
        if (seededApp && seed.components.values.none { it.target == "app" }) {
            // The app on disk is now the seed's, which the seed ledger does not describe: forget
            // the old entry so the next check re-syncs the app instead of trusting a stale checksum.
            merged = merged.copy(components = merged.components.filterValues { it.target != "app" })
        }
        for ((id, entry) in seed.components) {
            val existing = current.components[id]
            val take = when (entry.target) {
                ComponentTarget.BUNDLE -> entry.version != null && existing?.version != entry.version
                "app" -> seededApp
                else -> false
            }
            if (take) {
                merged = merged.withComponent(id, entry.target, entry.checksum, entry.installedAt.ifBlank { at }, entry.version)
                if (entry.target == ComponentTarget.BUNDLE) bundleChanged = true
            }
        }
        if (bundleChanged && !seededApp) return merged.copy(release = null)
        if (seededApp && seed.release != null) {
            val seedRelease = AppVersion.parse(seed.release)
            val currentRelease = current.release?.let { AppVersion.parse(it) }
            if (seedRelease != null && (currentRelease == null || seedRelease > currentRelease)) {
                merged = merged.copy(release = seed.release)
            }
        }
        return merged
    }
}
