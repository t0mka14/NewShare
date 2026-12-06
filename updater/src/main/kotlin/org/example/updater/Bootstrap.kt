package org.example.updater

import kotlinx.serialization.json.Json
import org.example.shared.model.AppVersion
import org.example.shared.model.VersionCheckResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

/** The process-level collaborators [Bootstrap] wires together; replaced by fakes in tests. */
class BootstrapDeps(
    val fetcherFor: (endpoint: String, log: UpdaterLog) -> VersionFetcher = { endpoint, log -> HttpVersionFetcher(endpoint, log) },
    val downloaderFor: (UpdaterLog) -> Downloader = { HttpDownloader(it) },
    val launcherFor: (MacBundle?, UpdaterLog) -> AppLauncher = Bootstrap::defaultLauncher,
    val bundleInstallerFor: (UpdaterLog) -> BundleInstaller = { DittoBundleInstaller(it) },
    /** The progress display for an update; tests pass [UpdateProgress.NONE] or a recorder. */
    val progressFor: (InstallLayout, MacBundle?, UpdaterLog) -> UpdateProgress =
        { layout, bundle, log -> ProcessProgressWindow(layout, bundle, log) },
)

/**
 * Start-up wiring, out of `main()` so it is testable: resolves the install dir and endpoint (bundle
 * mode or not), refuses to run with a meaningless install dir, and then either just launches
 * (after a bundle swap) or takes the [UpdaterLock] and runs the full [Updater] flow.
 *
 * **One updater per install dir.** A second updater that finds the lock held exits 0 without
 * launching anything: the holder launches exactly once, and a second launch would only meet the
 * app's own "already running" window. If the lock cannot be examined at all, the run proceeds
 * unlocked — losing mutual exclusion is better than never starting the app. The lock excludes
 * other updaters only, not a running app (see [UpdaterLock], "Known limitation").
 */
object Bootstrap {
    /** `recita --self-test`: proves the binary starts and its core code runs. Exit 0, no output, no
     * files touched. The previous updater runs it on a new bundle before installing it. */
    const val SELF_TEST_ARG = "--self-test"

    fun defaultLauncher(bundle: MacBundle?, log: UpdaterLog): AppLauncher =
        if (bundle != null) MacExecLauncher(bundle, log) else ProcessAppLauncher(log)

    /** Touches no file and no network: parses JSON and versions in memory only. */
    fun selfTest(): Int = runCatching {
        val parsed = Json { ignoreUnknownKeys = true }.decodeFromString(
            VersionCheckResponse.serializer(),
            """{"release":"1.2.3","components":[{"id":"bundle","target":"@bundle","url":"u","checksum":"c","version":"v1"}]}""",
        )
        check(AppVersion.parse(parsed.release) == AppVersion(1, 2, 3))
        check(parsed.components.single().version == "v1")
        check(ComponentTarget.BUNDLE == parsed.components.single().target)
        0
    }.getOrDefault(1)

    /** Returns the process exit code. */
    fun run(
        args: Array<String>,
        bundle: MacBundle?,
        home: Path?,
        osName: String?,
        executable: String?,
        deps: BootstrapDeps = BootstrapDeps(),
    ): Int {
        if (bundle == null && MacBundle.isMac(osName)) {
            // A Finder launch has "/" as its working directory. Never treat that as an install dir,
            // and never fall back to it for something that looks like a bundle we failed to accept.
            val explicit = args.any { it.startsWith("--install-dir=") }
            val dir = UpdaterConfig.resolveInstallDir(args).toAbsolutePath().normalize()
            val reason = when {
                dir.parent == null -> "the install dir would be $dir"
                !explicit && MacBundle.looksBundled(executable) -> "$executable looks like an app bundle but was not accepted as one"
                else -> null
            }
            if (reason != null) {
                fallbackLog(home, "Refusing to start: $reason. Nothing was launched.")
                return 1
            }
        }

        val installDir = UpdaterConfig.resolveInstallDir(args, bundle, home)
        val layout = InstallLayout(installDir)
        val log = try {
            if (bundle != null) Files.createDirectories(installDir)
            UpdaterLog(layout.logFile).also {
                if (bundle != null) it.info("macOS bundle mode: bundle ${bundle.root}, install dir $installDir")
            }
        } catch (e: Exception) {
            fallbackLog(home, "Cannot use install dir $installDir: ${e.describe()}. Nothing was launched.")
            return 1
        }

        // On Windows recita.exe is a GUI-subsystem binary with no console, so an escaping exception
        // (e.g. a missing runtime\bin\javaw.exe) would vanish without a trace. updater.log is the
        // only place a user or support can see why nothing started.
        return try {
            val launcher = deps.launcherFor(bundle, log)
            if (bundle != null && UpdaterConfig.isPostBundleSwap(args)) {
                // Started by the previous updater right after it swapped this bundle in. The release
                // is applied and its marker is waiting for the app to confirm: just launch.
                log.info("Continuing start-up after a bundle swap")
                launcher.launch(layout)
                return 0
            }

            // Taken before anything that touches the install dir (recovery, seeding, swaps — all
            // inside Updater.run); the post-bundle-swap branch above needs no lock: it is started
            // by the lock holder (which released it first) and only launches. The install dir
            // exists by now — created above in bundle mode, the updater's own folder otherwise.
            val lock: UpdaterLock? = when (val result = UpdaterLock.tryAcquire(layout.lockFile)) {
                is LockResult.Held -> result.lock
                LockResult.Busy -> {
                    log.info("Another Recita updater is running for $installDir; exiting without launching")
                    return 0
                }
                is LockResult.Unavailable -> {
                    log.warn("Cannot take the updater lock (${result.reason}); continuing without it")
                    null
                }
            }
            try {
                runLocked(args, bundle, installDir, layout, launcher, log, lock, deps)
            } finally {
                lock?.release()
            }
            0
        } catch (t: Throwable) {
            runCatching { log.error("Updater failed; the app was not launched", t) }
            1
        }
    }

    /** The full [Updater] flow, run while holding [lock] (null: the lock was unavailable). */
    private fun runLocked(
        args: Array<String>,
        bundle: MacBundle?,
        installDir: Path,
        layout: InstallLayout,
        launcher: AppLauncher,
        log: UpdaterLog,
        lock: UpdaterLock?,
        deps: BootstrapDeps,
    ) {
        val endpoint = UpdaterConfig.resolveEndpoint(installDir, args, bundle)
        val fetcher: VersionFetcher = if (endpoint != null) {
            deps.fetcherFor(endpoint, log)
        } else {
            log.warn("No version-check endpoint configured (updater.properties or --endpoint=); skipping update check")
            VersionFetcher { VersionCheckResult.Unreachable }
        }

        val replacer = Replacer(log)
        val stateStore = InstalledStateStore(layout.stateFile, log)
        Updater(
            layout = layout,
            fetcher = fetcher,
            downloader = deps.downloaderFor(log),
            launcher = launcher,
            replacer = replacer,
            log = log,
            stateStore = stateStore,
            bundleMode = bundle?.let { BundleMode(it, deps.bundleInstallerFor(log)) },
            afterRecovery = if (bundle != null) {
                { BundleSeeder(bundle, layout, replacer, stateStore, log).seedIfNeeded() }
            } else {
                {}
            },
            // Bundle mode hands off by execv (which keeps fcntl locks) or by relaunching a full
            // updater run that must take the lock itself: release first. Elsewhere the app is a
            // child process that does not inherit the lock; `finally` releases it on exit.
            beforeHandOff = if (bundle != null && lock != null) {
                { lock.release() }
            } else {
                {}
            },
            // Created here, but it starts nothing unless an update actually downloads. A failure to
            // even create it costs the window, never the update or the launch.
            progress = runCatching { deps.progressFor(layout, bundle, log) }.getOrElse {
                runCatching { log.warn("Cannot set up the progress window (${it.describe()}); updating without one") }
                UpdateProgress.NONE
            },
        ).run()
    }

    /** macOS: `~/Library/Logs/Recita/updater.log`. Elsewhere there is no safe place; best effort only. */
    private fun fallbackLog(home: Path?, message: String) {
        val file = home?.let { MacBundle.fallbackLogFile(it) } ?: return
        runCatching {
            Files.createDirectories(file.parent)
            Files.writeString(file, "${Instant.now()} [ERROR] $message\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }
}
