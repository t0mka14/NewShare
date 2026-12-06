package org.example.updater

import org.example.updater.fakes.FakeAppLauncher
import org.example.updater.fakes.FakeBundleInstaller
import org.example.updater.fakes.FakeDownloader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

class BootstrapTest {

    private class Recorder(onLaunch: (InstallLayout) -> Unit = {}) {
        val endpoints = mutableListOf<String>()
        val launcher = FakeAppLauncher(onLaunch)
        var launcherBundle: MacBundle? = null
        val deps = BootstrapDeps(
            fetcherFor = { endpoint, _ -> endpoints += endpoint; VersionFetcher { VersionCheckResult.Unreachable } },
            downloaderFor = { FakeDownloader(succeeds = false) },
            launcherFor = { bundle, _ -> launcherBundle = bundle; launcher },
            bundleInstallerFor = { FakeBundleInstaller() },
            progressFor = { _, _, _ -> UpdateProgress.NONE },
        )
    }

    private fun bundleWithSeed(root: Path): MacBundle {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        Files.createDirectories(bundle.seedAppDir)
        Files.writeString(bundle.seedAppDir.resolve("app.jar"), "seed-jar")
        Files.writeString(bundle.seedVersionFile, """{"version":1,"appVersion":"1.0.3"}""")
        Files.writeString(bundle.propertiesFile, "endpoint=http://from-bundle/api/version/latest\n")
        return bundle
    }

    private val mac = "Mac OS X"

    @Test
    fun `bundle mode installs into Application Support, seeds, and uses the bundle endpoint`(@TempDir root: Path) {
        val bundle = bundleWithSeed(root)
        val home = root.resolve("home")
        val r = Recorder()

        val code = Bootstrap.run(emptyArray(), bundle, home, mac, bundle.root.resolve("Contents/MacOS/recita").toString(), r.deps)

        assertEquals(0, code)
        val support = MacBundle.supportDir(home)
        assertEquals("seed-jar", support.resolve("app/app.jar").readText())
        assertEquals(listOf("http://from-bundle/api/version/latest"), r.endpoints)
        assertEquals(bundle, r.launcherBundle)
        assertEquals(1, r.launcher.launchCount)
        assertTrue(Files.exists(support.resolve("updater.log")))
    }

    @Test
    fun `bundle mode picks the exec launcher, non-bundle mode the process launcher`(@TempDir root: Path) {
        val log = UpdaterLog(root.resolve("log"))
        assertInstanceOf(MacExecLauncher::class.java, Bootstrap.defaultLauncher(MacBundle(root.resolve("R.app")), log))
        assertInstanceOf(ProcessAppLauncher::class.java, Bootstrap.defaultLauncher(null, log))
    }

    @Test
    fun `after a bundle swap it only launches - no recovery, no seeding, no version check`(@TempDir root: Path) {
        val bundle = bundleWithSeed(root)
        val home = root.resolve("home")
        val support = MacBundle.supportDir(home)
        Files.createDirectories(support)
        val marker = support.resolve("update_pending.json")
        Files.writeString(marker, """{"version":2,"release":"1.0.1","appliedAt":"x","components":[{"id":"bundle","target":"@bundle"}]}""")
        val backup = Files.createDirectories(bundle.backup)
        val r = Recorder()

        val code = Bootstrap.run(arrayOf(UpdaterConfig.POST_BUNDLE_SWAP_ARG), bundle, home, mac, null, r.deps)

        assertEquals(0, code)
        assertEquals(1, r.launcher.launchCount)
        assertTrue(r.endpoints.isEmpty(), "no version check")
        assertTrue(Files.exists(marker), "the marker waits for the app's confirmation")
        assertTrue(Files.exists(backup), "no recovery ran")
        assertFalse(Files.exists(support.resolve("app")), "no seeding ran")
    }

    @Test
    fun `a progress window that cannot even be created costs nothing but the window`(@TempDir root: Path) {
        val install = Files.createDirectories(root.resolve("install"))
        val launcher = FakeAppLauncher()
        val deps = BootstrapDeps(
            fetcherFor = { _, _ -> VersionFetcher { VersionCheckResult.Unreachable } },
            downloaderFor = { FakeDownloader(succeeds = false) },
            launcherFor = { _, _ -> launcher },
            bundleInstallerFor = { FakeBundleInstaller() },
            progressFor = { _, _, _ -> throw IllegalStateException("simulated") },
        )

        val code = Bootstrap.run(arrayOf("--install-dir=$install", "--endpoint=http://x"), null, root.resolve("home"), "Linux", "/opt/recita/recita", deps)

        assertEquals(0, code)
        assertEquals(1, launcher.launchCount)
        assertTrue(install.resolve("updater.log").readText().contains("Cannot set up the progress window"))
    }

    @Test
    fun `non-bundle mode is unchanged`(@TempDir root: Path) {
        val install = Files.createDirectories(root.resolve("install"))
        Files.writeString(install.resolve("updater.properties"), "endpoint=http://from-install-dir\n")
        val r = Recorder()

        val code = Bootstrap.run(arrayOf("--install-dir=$install"), null, root.resolve("home"), "Linux", "/opt/recita/recita", r.deps)

        assertEquals(0, code)
        assertEquals(listOf("http://from-install-dir"), r.endpoints)
        assertEquals(null, r.launcherBundle)
        assertEquals(1, r.launcher.launchCount)
        assertFalse(Files.exists(root.resolve("home/Library")), "nothing macOS-specific is created")
    }

    @Test
    fun `on macOS a rejected bundle path refuses to run instead of using the working directory`(@TempDir root: Path) {
        val home = root.resolve("home")
        val r = Recorder()

        val code = Bootstrap.run(emptyArray(), null, home, mac, "/Applications/Recita.app/Contents/MacOS/sub/recita", r.deps)

        assertEquals(1, code)
        assertEquals(0, r.launcher.launchCount)
        assertTrue(MacBundle.fallbackLogFile(home).readText().contains("Refusing to start"))
    }

    @Test
    fun `on macOS the filesystem root is never an install dir`(@TempDir root: Path) {
        val home = root.resolve("home")
        val r = Recorder()

        val code = Bootstrap.run(arrayOf("--install-dir=/"), null, home, mac, "/usr/local/bin/recita", r.deps)

        assertEquals(1, code)
        assertEquals(0, r.launcher.launchCount)
        assertTrue(Files.exists(MacBundle.fallbackLogFile(home)))
    }

    @Test
    fun `an install dir that cannot be created fails without launching`(@TempDir root: Path) {
        val bundle = bundleWithSeed(root)
        val home = root.resolve("home")
        Files.createDirectories(home)
        Files.writeString(home.resolve("Library"), "a file where a folder must be")
        val r = Recorder()

        assertEquals(1, Bootstrap.run(emptyArray(), bundle, home, mac, null, r.deps))
        assertEquals(0, r.launcher.launchCount)
    }

    // -- updater lock --------------------------------------------------------------------------

    private fun holdLock(dir: Path): UpdaterLock =
        assertInstanceOf(LockResult.Held::class.java, UpdaterLock.tryAcquire(InstallLayout(dir).lockFile)).lock

    private fun canLock(dir: Path): Boolean =
        when (val r = UpdaterLock.tryAcquire(InstallLayout(dir).lockFile)) {
            is LockResult.Held -> { r.lock.release(); true }
            else -> false
        }

    @Test
    fun `when another updater holds the lock it exits 0 and launches nothing`(@TempDir root: Path) {
        val install = Files.createDirectories(root.resolve("install"))
        Files.writeString(install.resolve("updater.properties"), "endpoint=http://from-install-dir\n")
        Files.createDirectories(install.resolve("app.backup")) // would be deleted as stale by recovery
        val held = holdLock(install)
        val r = Recorder()
        try {
            val code = Bootstrap.run(arrayOf("--install-dir=$install"), null, root.resolve("home"), "Linux", null, r.deps)

            assertEquals(0, code)
            assertEquals(0, r.launcher.launchCount, "the lock holder does the one launch")
            assertTrue(r.endpoints.isEmpty(), "no version check")
            assertTrue(Files.exists(install.resolve("app.backup")), "no recovery ran")
            assertTrue(
                install.resolve("updater.log").readText()
                    .contains("Another Recita updater is running for $install; exiting without launching"),
            )
        } finally {
            held.release()
        }
        assertTrue(canLock(install), "the losing run left no lock behind")
    }

    @Test
    fun `in bundle mode a held lock means no seeding and no launch`(@TempDir root: Path) {
        val bundle = bundleWithSeed(root)
        val home = root.resolve("home")
        val support = Files.createDirectories(MacBundle.supportDir(home))
        val held = holdLock(support)
        val r = Recorder()
        try {
            assertEquals(0, Bootstrap.run(emptyArray(), bundle, home, mac, null, r.deps))
        } finally {
            held.release()
        }
        assertEquals(0, r.launcher.launchCount)
        assertFalse(Files.exists(support.resolve("app")), "no seeding ran")
    }

    @Test
    fun `after a bundle swap the lock is not consulted`(@TempDir root: Path) {
        val bundle = bundleWithSeed(root)
        val home = root.resolve("home")
        val support = Files.createDirectories(MacBundle.supportDir(home))
        val held = holdLock(support)
        val r = Recorder()
        try {
            assertEquals(0, Bootstrap.run(arrayOf(UpdaterConfig.POST_BUNDLE_SWAP_ARG), bundle, home, mac, null, r.deps))
            assertEquals(1, r.launcher.launchCount)
        } finally {
            held.release()
        }
    }

    @Test
    fun `outside bundle mode the lock is held through the launch and released after the run`(@TempDir root: Path) {
        val install = Files.createDirectories(root.resolve("install"))
        var lockedAtLaunch: Boolean? = null
        val r = Recorder(onLaunch = { lockedAtLaunch = !canLock(install) })

        assertEquals(0, Bootstrap.run(arrayOf("--install-dir=$install"), null, root.resolve("home"), "Linux", null, r.deps))

        assertEquals(1, r.launcher.launchCount)
        assertEquals(true, lockedAtLaunch, "a second updater started meanwhile must not run")
        assertTrue(canLock(install), "released when the run returns")
        assertTrue(Files.isRegularFile(InstallLayout(install).lockFile), "the lock file is kept")
    }

    @Test
    fun `in bundle mode the lock is released before the hand-off`(@TempDir root: Path) {
        val bundle = bundleWithSeed(root)
        val home = root.resolve("home")
        val support = MacBundle.supportDir(home)
        var lockedAtLaunch: Boolean? = null
        val r = Recorder(onLaunch = { lockedAtLaunch = !canLock(support) })

        assertEquals(0, Bootstrap.run(emptyArray(), bundle, home, mac, null, r.deps))

        assertEquals(1, r.launcher.launchCount)
        assertEquals(false, lockedAtLaunch, "execv keeps fcntl locks: the app must not inherit it")
        assertTrue(canLock(support))
    }

    @Test
    fun `a lock that cannot be examined is warned about and the run proceeds`(@TempDir root: Path) {
        val install = Files.createDirectories(root.resolve("install"))
        Files.createDirectories(InstallLayout(install).lockFile) // a directory where the file belongs
        val r = Recorder()

        assertEquals(0, Bootstrap.run(arrayOf("--install-dir=$install"), null, root.resolve("home"), "Linux", null, r.deps))

        assertEquals(1, r.launcher.launchCount)
        assertTrue(install.resolve("updater.log").readText().contains("Cannot take the updater lock"))
    }

    @Test
    fun `the self-test passes`() {
        assertEquals(0, Bootstrap.selfTest())
    }
}
