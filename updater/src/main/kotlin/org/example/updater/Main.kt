package org.example.updater

import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) {
    // macOS bundle mode: this executable is Recita.app/Contents/MacOS/recita. Null everywhere else,
    // and then everything below behaves exactly as before.
    val bundle = MacBundle.current()
    val installDir = UpdaterConfig.resolveInstallDir(args, bundle, System.getProperty("user.home")?.let { Path.of(it) })
    if (bundle != null) Files.createDirectories(installDir)
    val layout = InstallLayout(installDir)
    val log = UpdaterLog(layout.logFile)

    val launcher: AppLauncher = if (bundle != null) MacExecLauncher(bundle, log) else ProcessAppLauncher(log)

    // On Windows recita.exe is a GUI-subsystem binary with no console, so an escaping exception
    // (e.g. a missing runtime\bin\javaw.exe) would vanish without a trace. updater.log is the only
    // place a user or support can see why nothing started.
    try {
        if (bundle != null) {
            log.info("macOS bundle mode: bundle ${bundle.root}, install dir $installDir")
            if (UpdaterConfig.isPostBundleSwap(args)) {
                // Started by the previous updater right after it swapped this bundle in. The release
                // is applied and its marker is waiting for the app to confirm: just launch.
                log.info("Continuing start-up after a bundle swap")
                launcher.launch(layout)
                return
            }
        }

        val endpoint = UpdaterConfig.resolveEndpoint(installDir, args, bundle)
        val fetcher: VersionFetcher = if (endpoint != null) {
            HttpVersionFetcher(endpoint, log)
        } else {
            log.warn("No version-check endpoint configured (updater.properties or --endpoint=); skipping update check")
            VersionFetcher { VersionCheckResult.Unreachable }
        }

        val replacer = Replacer(log)
        val stateStore = InstalledStateStore(layout.stateFile, log)
        val updater = Updater(
            layout = layout,
            fetcher = fetcher,
            downloader = HttpDownloader(log),
            launcher = launcher,
            replacer = replacer,
            log = log,
            stateStore = stateStore,
            bundleMode = bundle?.let { BundleMode(it, DittoBundleInstaller(log)) },
            afterRecovery = if (bundle != null) {
                { BundleSeeder(bundle, layout, replacer, stateStore, log).seedIfNeeded() }
            } else {
                {}
            },
        )
        updater.run()
    } catch (t: Throwable) {
        log.error("Updater failed; the app was not launched", t)
        kotlin.system.exitProcess(1)
    }
}
