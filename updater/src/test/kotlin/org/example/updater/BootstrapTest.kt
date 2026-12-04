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

    private class Recorder {
        val endpoints = mutableListOf<String>()
        val launcher = FakeAppLauncher()
        var launcherBundle: MacBundle? = null
        val deps = BootstrapDeps(
            fetcherFor = { endpoint, _ -> endpoints += endpoint; VersionFetcher { VersionCheckResult.Unreachable } },
            downloaderFor = { FakeDownloader(succeeds = false) },
            launcherFor = { bundle, _ -> launcherBundle = bundle; launcher },
            bundleInstallerFor = { FakeBundleInstaller() },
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

    @Test
    fun `the self-test passes`() {
        assertEquals(0, Bootstrap.selfTest())
    }
}
