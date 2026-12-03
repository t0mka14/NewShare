package org.example.updater

import kotlinx.serialization.json.Json
import org.example.shared.model.AppVersion
import org.example.shared.model.ComponentDescriptor
import org.example.updater.model.InstalledState
import org.example.updater.model.MarkedComponent
import org.example.updater.model.UpdateMarker
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Orchestrates the §9 flow: startup recovery → version check → (download, verify, swap) → launch.
 *
 * A release is a set of components; only those whose artifact checksum differs from what the
 * ledger recorded are fetched, so a release that only changes ffmpeg does not re-download the app.
 * A component whose descriptor carries a `version` is compared by that version instead (the
 * non-reproducible macOS bundle); its checksum still verifies the download.
 *
 * **macOS bundle mode** ([bundleMode] non-null): the special target `@bundle` is the running
 * `.app`. A release that needs it while the bundle cannot be written is skipped entirely. After a
 * bundle swap — or a recovery that restored the previous bundle — the updater relaunches through
 * the bundle on disk ([BundleInstaller.relaunch]) instead of launching the app itself, so the
 * matching updater finishes the start-up.
 *
 * Two rules shape everything here:
 *
 * 1. **Nothing is swapped until every payload is downloaded and verified.** Otherwise an `app.jar`
 *    could land while the runtime it needs never arrives.
 * 2. **Every exit path ends in exactly one [launcher] call** — §9 pt 4 and §11: unreachable
 *    server, failed download, bad checksum and failed swap all fall back to launching whatever is
 *    installed, never leaving the user stranded.
 */
class Updater(
    private val layout: InstallLayout,
    private val fetcher: VersionFetcher,
    private val downloader: Downloader,
    private val launcher: AppLauncher,
    private val replacer: Replacer,
    private val log: UpdaterLog,
    private val stateStore: InstalledStateStore = InstalledStateStore(layout.stateFile, log),
    private val now: () -> Instant = Instant::now,
    private val usableSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace },
    private val bundleMode: BundleMode? = null,
    /** Runs after recovery and before the version check (bundle mode: [BundleSeeder]). Failures
     * are logged and never stop the launch. */
    private val afterRecovery: () -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val bundleRoot: Path? get() = bundleMode?.bundle?.root

    /**
     * Ends in exactly one of: [launcher] launched, or the bundle relaunched (bundle mode only, and
     * only when that relaunch actually started — otherwise [launcher] still runs).
     */
    fun run() {
        val restoredBundle = recoverFromPreviousRun()
        if (restoredBundle && relaunchBundle(emptyList())) return
        runCatching { afterRecovery() }.onFailure { log.error("Start-up step after recovery failed", it) }
        val swappedBundle = planUpdate()?.let { applyUpdate(it) } ?: false
        if (swappedBundle && relaunchBundle(listOf(UpdaterConfig.POST_BUNDLE_SWAP_ARG))) return
        launcher.launch(layout)
    }

    private fun relaunchBundle(args: List<String>): Boolean {
        val mode = bundleMode ?: return false
        log.info("Relaunching through ${mode.bundle.root}")
        val started = runCatching { mode.installer.relaunch(mode.bundle, args) }
            .onFailure { log.error("Relaunch through the bundle failed", it) }
            .getOrDefault(false)
        if (!started) log.warn("Could not relaunch through the bundle; launching the app directly")
        return started
    }

    /** Where [target]'s backup lives: `.<name>.backup` beside the bundle, else `<target>.backup`. */
    private fun backupFor(targetSpec: String, target: Path): Path =
        if (targetSpec == ComponentTarget.BUNDLE) bundleMode!!.bundle.backup else replacer.backupPathFor(target)

    /** The descriptor's version, if it is a usable identity token. */
    private fun identityVersion(descriptor: ComponentDescriptor): String? {
        val version = descriptor.version ?: return null
        if (ComponentDescriptor.VERSION_PATTERN.matches(version)) return version
        log.warn("Component '${descriptor.id}' has a malformed version; comparing its checksum instead")
        return null
    }

    // -- recovery ---------------------------------------------------------------------------

    /**
     * §11 "app failed to launch post-update ⇒ restore backup on next run".
     *
     * The marker is written *before* the first swap, so its presence means "an apply was in
     * flight" — covering both a swap that finished but was never confirmed by a launch, and one
     * that died partway. Both want the same remedy.
     *
     * Returns true when the previous bundle was restored (bundle mode), i.e. the bundle on disk is
     * no longer the one this process was started from.
     */
    private fun recoverFromPreviousRun(): Boolean {
        // Nothing half-downloaded may survive a run boundary.
        runCatching { replacer.discard(layout.stagingDir) }
        bundleMode?.let { mode -> runCatching { mode.installer.cleanup(mode.bundle) } }
        var restoredBundle = false

        val marker = readMarker()
        var state = stateStore.load()
        var restoredAny = false

        for (marked in recoverableComponents(marker, state)) {
            val target = ComponentTarget.resolve(layout.installDir, marked.target, bundleRoot) ?: continue
            val isBundle = marked.target == ComponentTarget.BUNDLE
            val backup = backupFor(marked.target, target)
            val namedByMarker = marker?.components?.any { it.target == marked.target } == true
            when (BackupDecision.decide(namedByMarker, Files.exists(backup))) {
                StartupRecoveryAction.RESTORE_BACKUP -> {
                    log.warn("Unconfirmed apply of ${marked.id}: restoring ${marked.target}")
                    if (isBundle) {
                        // The running bundle may live somewhere this user cannot write any more;
                        // a failed restore must not cost the user their launch.
                        val ok = runCatching { replacer.restore(target, backup) }
                            .onFailure { log.error("Could not restore the previous bundle", it) }
                            .isSuccess
                        if (ok) {
                            restoredAny = true
                            restoredBundle = true
                            state = revertLedger(state, marked)
                        }
                    } else {
                        replacer.restore(target, backup)
                        restoredAny = true
                        state = revertLedger(state, marked)
                    }
                }
                StartupRecoveryAction.DELETE_STALE_BACKUP -> {
                    log.info("Deleting stale backup for ${marked.target} left by a confirmed update")
                    if (isBundle) {
                        runCatching { replacer.discard(backup) }
                            .onFailure { log.warn("Could not delete the stale bundle backup: ${it.describe()}") }
                    } else {
                        replacer.discard(backup)
                    }
                }
                StartupRecoveryAction.NONE -> {
                    // Named by the marker but nothing to restore: the component had no previous
                    // version, so the new one stays. Drop the ledger entry so it is re-evaluated.
                    if (namedByMarker) state = revertLedger(state, marked)
                }
            }
        }

        if (marker != null) {
            if (restoredAny) {
                log.warn("Release ${marker.release} never confirmed a launch; it will not be retried")
            }
            // Blacklisted whether or not anything was restorable: the launch was not confirmed.
            state = state.withFailedRelease(marker.release).copy(release = marker.previousRelease)
            stateStore.save(state)
            runCatching { Files.deleteIfExists(layout.markerFile) }
        }
        return restoredBundle
    }

    /** Components recovery should examine: those the marker names, plus any the ledger knows about
     * (to catch a stale backup left by an older, confirmed update). */
    private fun recoverableComponents(marker: UpdateMarker?, state: InstalledState): List<MarkedComponent> {
        val fromMarker = marker?.components.orEmpty()
        val fromLedger = state.components
            .filterKeys { id -> fromMarker.none { it.id == id } }
            .map { (id, c) -> MarkedComponent(id = id, target = c.target, previousChecksum = c.checksum, previousVersion = c.version) }
        // An install predating the ledger knows nothing; `app/` is the only target it can have.
        val legacy = if (fromMarker.isEmpty() && fromLedger.isEmpty()) {
            listOf(MarkedComponent(id = "app", target = "app"))
        } else {
            emptyList()
        }
        return fromMarker + fromLedger + legacy
    }

    private fun revertLedger(state: InstalledState, marked: MarkedComponent): InstalledState =
        if (!marked.wasInstalled) {
            state.copy(components = state.components - marked.id)
        } else {
            state.withComponent(
                marked.id, marked.target, marked.previousChecksum.orEmpty(), now().toString(), marked.previousVersion,
            )
        }

    // -- planning ---------------------------------------------------------------------------

    private fun planUpdate(): UpdatePlan? {
        val state = stateStore.load()
        val response = when (val result = fetcher.fetchLatest()) {
            is VersionCheckResult.Unreachable -> return null
            is VersionCheckResult.Available -> result.response
        }

        val remote = AppVersion.parse(response.release)
        if (remote == null) {
            log.warn("Malformed remote release '${response.release}'; treating as not newer")
            return null
        }
        val installed = state.release?.let { AppVersion.parse(it) }
        if (installed != null && remote <= installed) return null
        if (response.release in state.failedReleases) {
            log.warn("Release ${response.release} previously failed to launch; skipping it")
            return null
        }
        if (response.components.isEmpty()) {
            log.warn("Release ${response.release} lists no components; nothing to do")
            return null
        }

        val planned = mutableListOf<PlannedComponent>()
        for (descriptor in response.components) {
            val target = ComponentTarget.resolve(layout.installDir, descriptor.target, bundleRoot)
            if (target == null) {
                // Abort the whole release rather than apply part of it: a rejected component may
                // be exactly the one the others depend on.
                log.error("Release ${response.release} names an invalid target " +
                    "'${descriptor.target}' for component '${descriptor.id}'; ignoring the release")
                return null
            }
            val installedEntry = state.components[descriptor.id]
            val version = identityVersion(descriptor)
            val upToDate = if (version != null) {
                installedEntry?.version == version
            } else {
                installedEntry?.checksum == descriptor.checksum
            }
            if (upToDate && Files.isDirectory(target)) continue
            planned += PlannedComponent(
                descriptor = descriptor,
                target = target,
                backup = backupFor(descriptor.target, target),
                previousChecksum = installedEntry?.checksum,
                previousVersion = installedEntry?.version,
            )
        }

        if (planned.isEmpty()) {
            log.info("Release ${response.release} matches what is installed; nothing to download")
            return null
        }
        if (planned.any { it.isBundle }) {
            // Only reachable in bundle mode: ComponentTarget rejects @bundle otherwise.
            val mode = bundleMode!!
            val blocker = mode.bundle.replaceBlocker(mode.isWritable)
            if (blocker != null) {
                // All or nothing: an app.jar built for a newer bundle must not land without it.
                log.warn("Release ${response.release} needs a bundle update but $blocker; skipping the whole release")
                return null
            }
        }
        // The bundle first, `app` last: if a swap fails, `app` is the component most likely to be
        // needed to launch at all.
        return UpdatePlan(
            response.release,
            planned.sortedBy { when { it.isBundle -> 0; it.id == "app" -> 2; else -> 1 } },
        )
    }

    // -- applying ---------------------------------------------------------------------------

    /** Returns true when the bundle was swapped (bundle mode), i.e. the caller must relaunch. */
    private fun applyUpdate(plan: UpdatePlan): Boolean {
        val names = plan.components.joinToString(", ") { it.id }
        log.info("Release ${plan.release}: updating $names")

        val free = runCatching { usableSpace(layout.installDir) }.getOrDefault(Long.MAX_VALUE)
        if (free < REQUIRED_FREE_BYTES) {
            log.error("Only $free bytes free at ${layout.installDir}; need $REQUIRED_FREE_BYTES. Skipping the update")
            return false
        }

        val stagedBundle = mutableMapOf<String, Path>()
        try {
            if (!acquire(plan, stagedBundle)) return false
            return commit(plan, stagedBundle) && plan.components.any { it.isBundle }
        } finally {
            runCatching { replacer.discard(layout.stagingDir) }
            if (plan.components.any { it.isBundle }) {
                bundleMode?.let { mode -> runCatching { mode.installer.cleanup(mode.bundle) } }
            }
        }
    }

    /**
     * Downloads and verifies every payload — and, for the bundle, extracts and signature-checks it
     * into [stagedBundle]. Nothing is swapped until this returns true.
     */
    private fun acquire(plan: UpdatePlan, stagedBundle: MutableMap<String, Path>): Boolean {
        Files.createDirectories(layout.stagingDir)
        for (component in plan.components) {
            val payload = layout.stagingDir.resolve(component.payloadName)
            log.info("Downloading ${component.id} from ${component.descriptor.url}")
            if (!downloader.download(component.descriptor.url, payload)) {
                log.warn("Download of ${component.id} failed; applying nothing")
                return false
            }
            if (!Sha256.matches(payload, component.descriptor.checksum)) {
                log.warn("Checksum mismatch for ${component.id}; applying nothing")
                return false
            }
            if (component.isBundle) {
                val mode = bundleMode!!
                val staged = mode.installer.prepare(payload, mode.bundle)
                if (staged == null) {
                    log.warn("The new bundle failed verification; applying nothing")
                    return false
                }
                stagedBundle[component.id] = staged
            }
        }
        return true
    }

    /** Swaps every component, rolling all of them back if any one fails. True on success. */
    private fun commit(plan: UpdatePlan, stagedBundle: Map<String, Path>): Boolean {
        writeMarker(plan)
        val swapped = mutableListOf<Pair<PlannedComponent, Boolean>>() // component to hadPrevious
        // The component being swapped right now is not yet in `swapped`, but its directory has
        // already been moved aside — so a failure mid-install has to undo it too, or the target is
        // left holding a partial unzip with its backup stranded.
        var inFlight: Pair<PlannedComponent, Boolean>? = null
        try {
            for (component in plan.components) {
                val hadPrevious = replacer.moveAside(component.target, component.backup)
                inFlight = component to hadPrevious
                if (component.isBundle) {
                    val staged = stagedBundle[component.id] ?: throw IOException("bundle ${component.id} was not staged")
                    val mode = bundleMode!!
                    mode.installer.install(staged, mode.bundle)
                } else {
                    replacer.install(component.target, layout.stagingDir.resolve(component.payloadName))
                }
                swapped += component to hadPrevious
                inFlight = null
            }
        } catch (e: IOException) {
            log.error("Swap of release ${plan.release} failed; rolling back", e)
            rollback(listOfNotNull(inFlight) + swapped.asReversed())
            runCatching { Files.deleteIfExists(layout.markerFile) }
            return false
        }

        var state = stateStore.load().copy(release = plan.release)
        val at = now().toString()
        for ((component, _) in swapped) {
            state = state.withComponent(
                component.id, component.descriptor.target, component.descriptor.checksum, at,
                identityVersion(component.descriptor),
            )
        }
        stateStore.save(state)
        log.info("Release ${plan.release} applied; awaiting confirmed launch")
        return true
    }

    /** [order] is already the order to undo in: the in-flight component first, then the completed
     * ones most-recent-first. */
    private fun rollback(order: List<Pair<PlannedComponent, Boolean>>) {
        for ((component, hadPrevious) in order) {
            runCatching {
                if (hadPrevious) {
                    replacer.restore(component.target, component.backup)
                } else {
                    // Nothing was there before, so the rollback is to remove what we just put in.
                    replacer.discard(component.target)
                }
            }.onFailure { log.error("Could not roll back ${component.id}", it) }
        }
    }

    // -- marker -----------------------------------------------------------------------------

    private fun readMarker(): UpdateMarker? {
        if (!Files.isRegularFile(layout.markerFile)) return null
        return runCatching {
            json.decodeFromString(UpdateMarker.serializer(), Files.readString(layout.markerFile))
        }.getOrElse {
            log.warn("Could not parse ${layout.markerFile}: ${it.describe()}")
            // A marker we cannot read still means an apply was in flight; treat it as one with no
            // components so the release is not blindly re-applied.
            UpdateMarker(release = "", appliedAt = "")
        }
    }

    private fun writeMarker(plan: UpdatePlan) {
        val marker = UpdateMarker(
            release = plan.release,
            appliedAt = now().toString(),
            previousRelease = stateStore.load().release,
            components = plan.components.map {
                MarkedComponent(it.id, it.descriptor.target, it.previousChecksum, it.previousVersion)
            },
        )
        Files.writeString(layout.markerFile, json.encodeToString(UpdateMarker.serializer(), marker))
    }

    private companion object {
        /** A full release is roughly 200 MB of payloads plus the same again unpacked. One flat
         * figure rather than per-component arithmetic: the point is to refuse obviously doomed
         * updates before touching anything, not to predict usage exactly. */
        const val REQUIRED_FREE_BYTES = 1_000_000_000L
    }
}
