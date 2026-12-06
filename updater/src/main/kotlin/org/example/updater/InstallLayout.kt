package org.example.updater

import java.nio.file.Path

/**
 * Paths inside the §9 install layout `<install_dir>/{updater, runtime/, app/, data/}`. The
 * updater operates relative to a single root ([installDir]); [dataDir] is included here only so
 * tests can assert nothing under it is ever touched (§9 pt 5) — no code in this module reads or
 * writes through it.
 */
data class InstallLayout(val installDir: Path) {
    val appDir: Path = installDir.resolve("app")
    val backupDir: Path = installDir.resolve("app.backup")
    val runtimeDir: Path = installDir.resolve("runtime")
    val dataDir: Path = installDir.resolve("data")
    val versionFile: Path = appDir.resolve("version.json")
    val markerFile: Path = installDir.resolve("update_pending.json")
    val logFile: Path = installDir.resolve("updater.log")

    /** The [UpdaterLock] file: one updater per install dir at a time. In macOS bundle mode
     * [installDir] is `~/Library/Application Support/Recita`, so the lock is per user, not per
     * bundle copy. Never deleted (see [UpdaterLock]).
     * WARNING: nothing else in the updater process may open or close this file — closing *any*
     * channel on it drops the process's POSIX (`fcntl`) lock. Only [UpdaterLock] touches it. */
    val lockFile: Path = installDir.resolve("updater.lock")

    /** The updater's record of what is currently installed (see [InstalledStateStore]). */
    val stateFile: Path = installDir.resolve("installed.json")

    /** Verified payloads live here between download and swap. Deleted at the start of every run,
     * so nothing half-downloaded survives a crash. */
    val stagingDir: Path = installDir.resolve("update-staging")
}
