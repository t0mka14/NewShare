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
import java.time.Duration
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
 * Rules that shape everything here:
 *
 * 1. **Nothing is swapped until every payload is downloaded and verified.** Otherwise an `app.jar`
 *    could land while the runtime it needs never arrives.
 * 2. **Every run that holds the updater lock ends in exactly one launch**: one [launcher] call or,
 *    in bundle mode, one successful relaunch, preceded by exactly one hand-off step (closing the
 *    [progress] display, then [beforeHandOff]) — §9 pt 4 and §11: unreachable server, failed
 *    download, bad checksum and failed swap all fall back to launching whatever is installed, never
 *    leaving the user stranded. A misbehaving [progress] display cannot break this: every call to
 *    it is wrapped ([ui]).
 * 3. **The marker is durable and written before the first rename**, and nothing is deleted under a
 *    meaningful name ([Replacer]), so a crash at any instant leaves a state recovery can undo.
 *
 * **Progress** ([progress]) is shown only while an update is really under way:
 * `downloading(release)` once the update is planned and the free-space check passed (the only
 * call that can bring a window up) → `downloaded(fraction)` as bytes arrive ([DownloadMeter]) →
 * `verifying()` before the macOS bundle is prepared → `installing()` and `beforeSwap(targets)`
 * before the first file is touched → `close()` in the hand-off step, and in any case when [run]
 * ends.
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
    /** After a bundle swap failed for a local reason, releases needing the bundle wait this long. */
    private val bundleSwapCooldown: Duration = Duration.ofHours(24),
    /**
     * Runs once, immediately before the first hand-off attempt: [AppLauncher.launch], or
     * [BundleInstaller.relaunch] in bundle mode. Whatever must not outlive this process's turn
     * goes here — Bootstrap releases the [UpdaterLock] in bundle mode, because `execv` keeps
     * `fcntl` locks and a relaunched updater must be able to take the lock itself. A relaunch
     * that fails falls back straight to [launcher] without running this again — after a
     * recovery restore too, where seeding and the update check are then skipped, because
     * nothing may touch the install dir once this has run. Failures are logged and never stop
     * the hand-off.
     */
    private val beforeHandOff: () -> Unit = {},
    /** What the user sees of an update in progress (see the class comment). Never allowed to
     * affect the outcome: every call goes through [ui]. */
    private val progress: UpdateProgress = UpdateProgress.NONE,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val bundleRoot: Path? get() = bundleMode?.bundle?.root
    private var handedOff = false
    @Volatile private var progressFailureLogged = false

    /**
     * Ends in exactly one of: [launcher] launched, or the bundle relaunched (bundle mode only, and
     * only when that relaunch actually started — otherwise [launcher] still runs). [beforeHandOff]
     * runs exactly once, right before whichever of the two is attempted first; nothing touches
     * the install dir after it (a failed restore relaunch skips seeding and the update check).
     *
     * The caller is expected to hold the [UpdaterLock] for the install dir: recovery, seeding and
     * swaps assume no other updater touches it meanwhile. A caller that lost the lock to another
     * updater does not run this at all (that updater does the one launch).
     */
    fun run() {
        try {
            val restoredBundle = recoverFromPreviousRun()
            if (restoredBundle) {
                if (relaunchBundle(emptyList())) return
                // The hand-off step has already run (in bundle mode it released the lock), so nothing
                // may touch the install dir any more: no seeding, no update — just launch what is there.
                log.warn("Skipping seeding and the update check after the failed relaunch")
                launcher.launch(layout)
                return
            }
            runCatching { afterRecovery() }.onFailure { log.error("Start-up step after recovery failed", it) }
            val swappedBundle = planUpdate()?.let { applyUpdate(it) } ?: false
            if (swappedBundle && relaunchBundle(listOf(UpdaterConfig.POST_BUNDLE_SWAP_ARG))) return
            handOff()
            launcher.launch(layout)
        } finally {
            // Normally already closed by handOff(); this catches an exception escaping the flow, so
            // a window never outlives the run that showed it.
            ui { close() }
        }
    }

    /**
     * The hand-off step, the first time only: closes the [progress] display — before
     * [beforeHandOff], so neither the window's pipe nor (macOS) the lock that step releases
     * survives into the launched app or across `execv` — then runs [beforeHandOff].
     */
    private fun handOff() {
        if (handedOff) return
        handedOff = true
        ui { close() }
        runCatching { beforeHandOff() }.onFailure { log.error("Pre-hand-off step failed", it) }
    }

    /**
     * Calls [progress], swallowing anything it throws (logged once per run): the display must
     * never cost the launch or stop an update. Also used on the downloading thread (through a
     * [DownloadListener]), where an escaping exception would fail the download.
     */
    private inline fun ui(action: UpdateProgress.() -> Unit) {
        try {
            progress.action()
        } catch (t: Throwable) {
            if (!progressFailureLogged) {
                progressFailureLogged = true
                runCatching { log.warn("Progress display failed (${t.describe()}); continuing without it") }
            }
        }
    }

    private fun relaunchBundle(args: List<String>): Boolean {
        val mode = bundleMode ?: return false
        log.info("Relaunching through ${mode.bundle.root}")
        handOff()
        val started = runCatching { mode.installer.relaunch(mode.bundle, args) }
            .onFailure { log.error("Relaunch through the bundle failed", it) }
            .getOrDefault(false)
        if (!started) log.warn("Could not relaunch through the bundle; launching the app directly")
        return started
    }

    /** Where [target]'s backup lives: `.<name>.backup` beside the bundle, else `<target>.backup`. */
    private fun backupFor(targetSpec: String, target: Path): Path =
        if (targetSpec == ComponentTarget.BUNDLE) MacBundle(target).backup else replacer.backupPathFor(target)

    /** The descriptor's version, if it is a usable identity token. */
    private fun identityVersion(descriptor: ComponentDescriptor): String? {
        val version = descriptor.version ?: return null
        if (ComponentDescriptor.VERSION_PATTERN.matches(version)) return version
        log.warn("Component '${descriptor.id}' has a malformed version; comparing its checksum instead")
        return null
    }

    // -- recovery ---------------------------------------------------------------------------

    private sealed interface MarkerRead {
        data object Absent : MarkerRead
        data class Valid(val marker: UpdateMarker) : MarkerRead
        /** Present but empty or unparseable: an apply was in flight, but what it touched is unknown. */
        data object Corrupt : MarkerRead
    }

    /**
     * §11 "app failed to launch post-update ⇒ restore backup on next run".
     *
     * The marker is written *before* the first rename, so its presence means "an apply was in
     * flight" — covering both a swap that finished but was never confirmed by a launch, and one
     * that died partway. Both want the same remedy. A corrupt marker restores **every** backup that
     * exists: since stale backups are discarded before a marker is ever written, a backup next to a
     * marker can only have been made by that apply.
     *
     * Returns true when the running bundle was restored (bundle mode), i.e. the bundle on disk is
     * no longer the one this process was started from.
     */
    private fun recoverFromPreviousRun(): Boolean {
        // Nothing half-downloaded or half-deleted may survive a run boundary.
        runCatching { replacer.discard(layout.stagingDir) }
        bundleMode?.let { mode -> runCatching { mode.installer.cleanup(mode.bundle) } }

        val markerRead = readMarker()
        val marker = (markerRead as? MarkerRead.Valid)?.marker
        val corrupt = markerRead is MarkerRead.Corrupt
        var state = stateStore.load()
        val candidates = recoverableComponents(marker, state)
        cleanTrash(candidates)

        var restoredBundle = false
        /** Something from the in-flight apply is on disk — the case that deserves a blacklist. */
        var swappedAny = false
        var keepMarker = false

        for (marked in candidates) {
            val isBundle = marked.target == ComponentTarget.BUNDLE
            val namedByMarker = corrupt || marker?.components?.any { it.target == marked.target } == true

            val target: Path
            if (isBundle) {
                val running = bundleMode?.bundle ?: continue
                val recorded = marked.bundleRoot?.let { runCatching { Path.of(it).normalize() }.getOrNull() }
                target = if (recorded == null || recorded == running.root.normalize()) {
                    running.root
                } else if (recorded.fileName?.toString()?.endsWith(".app") == true && Files.exists(MacBundle(recorded).backup)) {
                    log.warn("The swapped bundle was $recorded, not the running ${running.root}; restoring that one")
                    recorded
                } else {
                    log.warn("Marker names bundle $recorded, which is not the running bundle and has no backup; leaving it alone")
                    keepMarker = true
                    continue
                }
            } else {
                target = ComponentTarget.resolve(layout.installDir, marked.target) ?: continue
            }
            val backup = backupFor(marked.target, target)

            when (BackupDecision.decide(namedByMarker, Files.exists(backup))) {
                StartupRecoveryAction.RESTORE_BACKUP -> {
                    swappedAny = true
                    log.warn("Unconfirmed apply of ${marked.id}: restoring ${marked.target}")
                    val ok = if (isBundle) {
                        // The bundle's folder may no longer be writable; that must not cost the launch.
                        runCatching { replacer.restore(target, backup) }
                            .onFailure { log.error("Could not restore the previous bundle", it) }
                            .isSuccess
                    } else {
                        replacer.restore(target, backup)
                        true
                    }
                    if (ok) {
                        if (isBundle && target == bundleRoot) restoredBundle = true
                        // A corrupt marker lost the previous ledger values: forget the entry so the
                        // next check re-syncs it instead of trusting a checksum that is now wrong.
                        state = if (corrupt) state.copy(components = state.components - marked.id) else revertLedger(state, marked)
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
                StartupRecoveryAction.NONE -> if (namedByMarker && !corrupt) {
                    // A component with no previous version has no backup; if it is on disk, the
                    // apply did put it there.
                    if (!marked.wasInstalled && Files.exists(target)) swappedAny = true
                    // Nothing to restore: revert the ledger entry (drops it for a new component, so
                    // it is re-evaluated).
                    state = revertLedger(state, marked)
                }
            }
        }

        if (markerRead != MarkerRead.Absent) {
            when {
                corrupt -> if (swappedAny) {
                    log.warn("Unreadable update marker: restored every backup; the next check re-syncs")
                    state = state.copy(release = null)
                }
                swappedAny -> {
                    log.warn("Release ${marker!!.release} never confirmed a launch; it will not be retried")
                    state = state.withFailedRelease(marker.release).copy(release = marker.previousRelease)
                }
                // The crash came between writing the marker and the first rename: nothing changed.
                else -> log.info("Update marker found, but nothing had been swapped yet; nothing to undo")
            }
            stateStore.save(state)
            if (keepMarker) {
                log.warn("Keeping update_pending.json: a bundle it names could not be examined")
            } else {
                runCatching { Files.deleteIfExists(layout.markerFile) }
            }
        }
        return restoredBundle
    }

    /** Leftover `.<name>.trash-*` from a crash mid-delete: in the install dir, beside every known
     * component, and beside the bundle (only the bundle's own trash there). */
    private fun cleanTrash(candidates: List<MarkedComponent>) {
        replacer.cleanTrash(layout.installDir)
        for (c in candidates) {
            if (c.target == ComponentTarget.BUNDLE) continue
            val target = ComponentTarget.resolve(layout.installDir, c.target) ?: continue
            target.parent?.let { replacer.cleanTrash(it, target.fileName.toString()) }
        }
        bundleRoot?.let { root -> root.parent?.let { replacer.cleanTrash(it, root.fileName.toString()) } }
    }

    /** Components recovery should examine: those the marker names, plus any the ledger knows about
     * (to catch a stale backup left by an older, confirmed update). */
    private fun recoverableComponents(marker: UpdateMarker?, state: InstalledState): List<MarkedComponent> {
        val fromMarker = marker?.components.orEmpty()
        val fromLedger = state.components
            .filterKeys { id -> fromMarker.none { it.id == id } }
            .map { (id, c) -> MarkedComponent(id = id, target = c.target, previousChecksum = c.checksum, previousVersion = c.version) }
        // An install predating the ledger knows nothing; `app/` is the only target it can have.
        val legacy = if (fromMarker.none { it.target == "app" } && fromLedger.none { it.target == "app" }) {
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
            log.warn("Release ${response.release} previously failed; skipping it")
            return null
        }
        if (response.components.isEmpty()) {
            log.warn("Release ${response.release} lists no components; nothing to do")
            return null
        }

        val ids = mutableSetOf<String>()
        val targets = mutableListOf<Path>()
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
            // Two components owning the same (or nested) directories would swap over each other,
            // and their backups and ledger entries would collide.
            if (!ids.add(descriptor.id) || targets.any { it == target || it.startsWith(target) || target.startsWith(it) }) {
                log.error("Release ${response.release} repeats component '${descriptor.id}' or target " +
                    "'${descriptor.target}'; ignoring the release")
                return null
            }
            targets.add(target)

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
            val failedAt = state.bundleSwapFailedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            if (failedAt != null && now().isBefore(failedAt.plus(bundleSwapCooldown))) {
                log.warn("Release ${response.release} needs a bundle update, but a bundle swap failed locally at " +
                    "$failedAt; skipping it until ${failedAt.plus(bundleSwapCooldown)}")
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

    private enum class Acquired { OK, FAILED, BAD_RELEASE, BUNDLE_LOCAL_FAILURE }

    /** Returns true when the bundle was swapped (bundle mode), i.e. the caller must relaunch. */
    private fun applyUpdate(plan: UpdatePlan): Boolean {
        val names = plan.components.joinToString(", ") { it.id }
        log.info("Release ${plan.release}: updating $names")

        val free = runCatching { usableSpace(layout.installDir) }.getOrDefault(Long.MAX_VALUE)
        if (free < REQUIRED_FREE_BYTES) {
            log.error("Only $free bytes free at ${layout.installDir}; need $REQUIRED_FREE_BYTES. Skipping the update")
            return false
        }
        // The only trigger for a visible window: an update is definitely about to download.
        ui { downloading(plan.release) }

        val stagedBundle = mutableMapOf<String, Path>()
        try {
            when (acquire(plan, stagedBundle)) {
                Acquired.OK -> Unit
                Acquired.FAILED -> return false
                Acquired.BAD_RELEASE -> {
                    log.warn("Release ${plan.release} is bad; it will not be retried")
                    stateStore.save(stateStore.load().withFailedRelease(plan.release))
                    return false
                }
                Acquired.BUNDLE_LOCAL_FAILURE -> {
                    recordBundleSwapFailure()
                    return false
                }
            }
            ui { installing() }
            // Before anything moves: a window running on a runtime (or bundle) about to be
            // replaced closes now, releasing its files (Windows) and leaving the bundle (macOS).
            ui { beforeSwap(plan.components.map { it.target }) }
            if (!discardStaleBackups(plan)) return false
            return commit(plan, stagedBundle) && plan.components.any { it.isBundle }
        } finally {
            runCatching { replacer.discard(layout.stagingDir) }
            if (plan.components.any { it.isBundle }) {
                bundleMode?.let { mode -> runCatching { mode.installer.cleanup(mode.bundle) } }
            }
        }
    }

    /**
     * Downloads and verifies every payload — and, for the bundle, extracts, signature-checks and
     * self-tests it into [stagedBundle]. Nothing is swapped until this returns [Acquired.OK].
     */
    private fun acquire(plan: UpdatePlan, stagedBundle: MutableMap<String, Path>): Acquired {
        Files.createDirectories(layout.stagingDir)
        val meter = DownloadMeter(plan.components.size)
        for ((index, component) in plan.components.withIndex()) {
            val payload = layout.stagingDir.resolve(component.payloadName)
            log.info("Downloading ${component.id} from ${component.descriptor.url}")
            // Runs on the downloading thread; ui {} makes sure it can never throw into the download.
            val listener = DownloadListener { received, total -> ui { downloaded(meter.update(index, received, total)) } }
            if (!downloader.download(component.descriptor.url, payload, listener)) {
                log.warn("Download of ${component.id} failed; applying nothing")
                return Acquired.FAILED
            }
            // Fills this download's share even when its size was unknown.
            ui { downloaded(meter.completed(index)) }
            if (!Sha256.matches(payload, component.descriptor.checksum)) {
                // Not evidence of a bad release: a captive portal or a truncated transfer looks
                // exactly like this. Retry at the next launch, as for every component.
                log.warn("Checksum mismatch for ${component.id}; applying nothing")
                return Acquired.FAILED
            }
            if (component.isBundle) {
                // From here on the bytes are exactly what was published: a failure is the release's.
                val mode = bundleMode!!
                ui { verifying() }
                when (val result = mode.installer.prepare(payload, mode.bundle, identityVersion(component.descriptor))) {
                    is BundlePrepareResult.Staged -> stagedBundle[component.id] = result.app
                    is BundlePrepareResult.Rejected -> {
                        log.warn("The new bundle failed verification (${result.reason}); applying nothing")
                        return Acquired.BAD_RELEASE
                    }
                    is BundlePrepareResult.Failed -> {
                        log.warn("The new bundle could not be prepared (${result.reason}); applying nothing")
                        return Acquired.BUNDLE_LOCAL_FAILURE
                    }
                }
            }
        }
        return Acquired.OK
    }

    /**
     * Removes backups left by an older, confirmed update *before* the marker is written. That is
     * what makes "marker + backup" unambiguous: any backup recovery sees next to a marker was made
     * by that apply.
     */
    private fun discardStaleBackups(plan: UpdatePlan): Boolean = try {
        for (component in plan.components) replacer.discard(component.backup)
        true
    } catch (e: IOException) {
        log.error("Could not remove a stale backup; applying nothing", e)
        if (plan.components.any { it.isBundle && Files.exists(it.backup) }) recordBundleSwapFailure()
        false
    }

    private fun recordBundleSwapFailure() {
        val at = now().toString()
        log.warn("Bundle swap failed for a local reason; releases needing the bundle wait until $at + $bundleSwapCooldown")
        stateStore.save(stateStore.load().copy(bundleSwapFailedAt = at))
    }

    /** Swaps every component, rolling all of them back if any one fails. True on success. */
    private fun commit(plan: UpdatePlan, stagedBundle: Map<String, Path>): Boolean {
        try {
            writeMarker(plan)
        } catch (e: IOException) {
            log.error("Could not write update_pending.json; applying nothing", e)
            return false
        }
        // The marker's rename is already durable; make the directories the swaps rename in durable
        // as far as possible before the first one.
        AtomicFiles.fsyncDirectory(layout.installDir)
        plan.components.filter { it.isBundle }.forEach { c -> c.target.parent?.let { AtomicFiles.fsyncDirectory(it) } }

        val swapped = mutableListOf<Pair<PlannedComponent, Boolean>>() // component to hadPrevious
        // The component being swapped right now is not yet in `swapped`, but its directory has
        // already been moved aside — so a failure mid-install has to undo it too, or the target is
        // left holding a partial unzip with its backup stranded.
        var inFlight: Pair<PlannedComponent, Boolean>? = null
        var current: PlannedComponent? = null
        try {
            for (component in plan.components) {
                current = component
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
            log.error("Swap of release ${plan.release} failed at ${current?.id}; rolling back", e)
            if (rollback(listOfNotNull(inFlight) + swapped.asReversed())) {
                runCatching { Files.deleteIfExists(layout.markerFile) }
            } else {
                // Something is still swapped: the marker is the only thing that lets the next
                // start's recovery finish the rollback.
                log.error("Rollback incomplete; keeping update_pending.json so the next start restores the rest")
            }
            // A bundle that verified but could not be moved is a local problem (permissions, App
            // Management): not the release's fault, so no blacklist — but a cool-down.
            if (current?.isBundle == true) recordBundleSwapFailure()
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
        if (plan.components.any { it.isBundle }) state = state.copy(bundleSwapFailedAt = null)
        stateStore.save(state)
        log.info("Release ${plan.release} applied; awaiting confirmed launch")
        return true
    }

    /** [order] is already the order to undo in: the in-flight component first, then the completed
     * ones most-recent-first. Every step is attempted; returns true only if all succeeded. */
    private fun rollback(order: List<Pair<PlannedComponent, Boolean>>): Boolean {
        var complete = true
        for ((component, hadPrevious) in order) {
            runCatching {
                if (hadPrevious) {
                    replacer.restore(component.target, component.backup)
                } else {
                    // Nothing was there before, so the rollback is to remove what we just put in.
                    replacer.discard(component.target)
                }
            }.onFailure {
                complete = false
                log.error("Could not roll back ${component.id}", it)
            }
        }
        return complete
    }

    // -- marker -----------------------------------------------------------------------------

    private fun readMarker(): MarkerRead {
        if (!Files.exists(layout.markerFile)) return MarkerRead.Absent
        return runCatching {
            val text = Files.readString(layout.markerFile)
            if (text.isBlank()) throw IOException("empty marker")
            MarkerRead.Valid(json.decodeFromString(UpdateMarker.serializer(), text))
        }.getOrElse {
            log.warn("Could not parse ${layout.markerFile}: ${it.describe()}")
            MarkerRead.Corrupt
        }
    }

    /** Durable (temp → force → atomic rename → fsync dir): a marker that a crash could lose or tear
     * would make recovery delete the only good copy. */
    private fun writeMarker(plan: UpdatePlan) {
        val marker = UpdateMarker(
            release = plan.release,
            appliedAt = now().toString(),
            previousRelease = stateStore.load().release,
            components = plan.components.map {
                MarkedComponent(
                    it.id, it.descriptor.target, it.previousChecksum, it.previousVersion,
                    bundleRoot = if (it.isBundle) it.target.toAbsolutePath().toString() else null,
                )
            },
        )
        AtomicFiles.write(layout.markerFile, json.encodeToString(UpdateMarker.serializer(), marker))
    }

    private companion object {
        /** A full release is roughly 200 MB of payloads plus the same again unpacked. One flat
         * figure rather than per-component arithmetic: the point is to refuse obviously doomed
         * updates before touching anything, not to predict usage exactly. */
        const val REQUIRED_FREE_BYTES = 1_000_000_000L
    }
}
