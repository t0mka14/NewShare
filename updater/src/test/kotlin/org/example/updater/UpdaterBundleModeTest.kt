package org.example.updater

import org.example.shared.model.ComponentDescriptor
import org.example.shared.model.VersionCheckResponse
import org.example.updater.fakes.FakeAppLauncher
import org.example.updater.fakes.FakeBundleInstaller
import org.example.updater.fakes.FakeDownloader
import org.example.updater.model.InstalledState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.readText

/**
 * Version identity (any platform) and macOS bundle mode, through fakes: [FakeBundleInstaller]
 * replaces ditto/codesign/open, everything else is the real filesystem flow under `@TempDir`.
 */
class UpdaterBundleModeTest {

    private class Fixture(root: Path, writable: Boolean = true, private val installer: FakeBundleInstaller = FakeBundleInstaller()) {
        val layout = InstallLayout(root.resolve("support"))
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        val log = UpdaterLog(root.resolve("updater.log"))
        val store = InstalledStateStore(layout.stateFile, log)
        val launcher = FakeAppLauncher()
        val mode = BundleMode(bundle, installer, isWritable = { writable })

        init {
            Files.createDirectories(layout.appDir)
            Files.writeString(layout.appDir.resolve("app.jar"), "old-jar")
            Files.createDirectories(bundle.contents)
            Files.writeString(bundle.contents.resolve("marker"), "old-bundle")
        }

        fun updater(response: VersionCheckResponse?, downloader: FakeDownloader = FakeDownloader(), bundleMode: BundleMode? = mode) = Updater(
            layout = layout,
            fetcher = VersionFetcher {
                if (response == null) VersionCheckResult.Unreachable else VersionCheckResult.Available(response)
            },
            downloader = downloader,
            launcher = launcher,
            replacer = Replacer(log),
            log = log,
            stateStore = store,
            bundleMode = bundleMode,
        )

        fun bundleMarker() = bundle.contents.resolve("marker").readText()
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { z ->
            for ((name, content) in entries) {
                z.putNextEntry(ZipEntry(name)); z.write(content.toByteArray()); z.closeEntry()
            }
        }
        return buffer.toByteArray()
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val bundleZip = "pretend-ditto-zip".toByteArray()
    private val bundleUrl = "http://x/Recita-macosx-arm64.app.zip"
    private fun bundleComponent(version: String, checksum: String = sha256(bundleZip)) =
        ComponentDescriptor("bundle", "@bundle", bundleUrl, checksum, version)

    // -- version identity ----------------------------------------------------------------------

    @Test
    fun `same version with a different checksum is not re-downloaded`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(InstalledState(release = "1.0.0").withComponent("bundle", "@bundle", "old-zip-sum", "t", "bv1"))
        val downloader = FakeDownloader()

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv1", checksum = "a-rebuilt-zip-sum"))), downloader).run()

        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a different version is planned even with the same checksum`(@TempDir root: Path) {
        val f = Fixture(root)
        val payload = zip("app.jar" to "new-jar")
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", sha256(payload), "t", "av1"))
        val url = "http://x/app.zip"

        f.updater(
            VersionCheckResponse("1.0.1", listOf(ComponentDescriptor("app", "app", url, sha256(payload), "av2"))),
            FakeDownloader(payloads = mapOf(url to payload)),
            bundleMode = null,
        ).run()

        assertEquals("new-jar", f.layout.appDir.resolve("app.jar").readText())
        assertEquals("av2", f.store.load().versionOf("app"), "the ledger records the version")
        assertEquals(sha256(payload), f.store.load().checksumOf("app"), "and the checksum")
    }

    @Test
    fun `without a version the checksum is compared as before`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", "same", "t", "ledger-version-ignored"))
        val downloader = FakeDownloader()

        f.updater(VersionCheckResponse("1.0.1", listOf(ComponentDescriptor("app", "app", "http://x/a.zip", "same"))), downloader, null).run()

        assertTrue(downloader.requestedUrls.isEmpty())
    }

    @Test
    fun `a malformed version falls back to checksum identity`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", "same", "t", "../weird"))
        val downloader = FakeDownloader()

        f.updater(VersionCheckResponse("1.0.1", listOf(ComponentDescriptor("app", "app", "http://x/a.zip", "same", "../weird"))), downloader, null).run()

        assertTrue(downloader.requestedUrls.isEmpty())
    }

    @Test
    fun `the download is still verified against the checksum`(@TempDir root: Path) {
        val installer = FakeBundleInstaller()
        val g = Fixture(root, installer = installer)
        g.store.save(InstalledState(release = "1.0.0").withComponent("bundle", "@bundle", "", "t", "bv1"))

        g.updater(
            VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2", checksum = "0".repeat(64)))),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip)),
        ).run()

        assertTrue(installer.prepared.isEmpty(), "a bad checksum never reaches extraction")
        assertEquals("old-bundle", g.bundleMarker())
        assertEquals(1, g.launcher.launchCount)
    }

    // -- bundle swap ---------------------------------------------------------------------------

    @Test
    fun `a bundle update swaps the bundle, records the version and relaunches through it`(@TempDir root: Path) {
        val installer = FakeBundleInstaller()
        val f = Fixture(root, installer = installer)
        f.store.save(InstalledState(release = "1.0.0").withComponent("bundle", "@bundle", "", "t", "bv1"))

        f.updater(
            VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip)),
        ).run()

        assertEquals("new-bundle", f.bundleMarker())
        assertEquals("old-bundle", f.bundle.backup.resolve("Contents/marker").readText(), "kept until a confirmed launch")
        assertTrue(Files.exists(f.layout.markerFile))
        val ledger = f.store.load()
        assertEquals("bv2", ledger.versionOf("bundle"))
        assertEquals(sha256(bundleZip), ledger.checksumOf("bundle"))
        assertEquals("1.0.1", ledger.release)
        assertEquals(listOf(listOf(UpdaterConfig.POST_BUNDLE_SWAP_ARG)), installer.relaunches)
        assertEquals(0, f.launcher.launchCount, "the new bundle's updater launches the app, not this one")
        assertFalse(Files.exists(f.bundle.staging))
    }

    @Test
    fun `if the relaunch fails the app is launched directly`(@TempDir root: Path) {
        val installer = FakeBundleInstaller(relaunchSucceeds = false)
        val f = Fixture(root, installer = installer)

        f.updater(
            VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip)),
        ).run()

        assertEquals(1, installer.relaunches.size)
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a bundle that fails verification applies nothing at all`(@TempDir root: Path) {
        val installer = FakeBundleInstaller(prepareSucceeds = false)
        val f = Fixture(root, installer = installer)
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", "old", "t"))
        val appPayload = zip("app.jar" to "new-jar")
        val appUrl = "http://x/app.zip"

        f.updater(
            VersionCheckResponse("1.0.1", listOf(
                ComponentDescriptor("app", "app", appUrl, sha256(appPayload)),
                bundleComponent("bv2"),
            )),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip, appUrl to appPayload)),
        ).run()

        assertEquals("old-jar", f.layout.appDir.resolve("app.jar").readText())
        assertEquals("old-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.layout.markerFile))
        assertEquals("1.0.0", f.store.load().release)
        assertEquals(1, f.launcher.launchCount)
        assertTrue(installer.relaunches.isEmpty())
    }

    @Test
    fun `a failed bundle install rolls back every component`(@TempDir root: Path) {
        val installer = FakeBundleInstaller(installFails = true)
        val f = Fixture(root, installer = installer)
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", "old", "t"))
        val appPayload = zip("app.jar" to "new-jar")
        val appUrl = "http://x/app.zip"

        f.updater(
            VersionCheckResponse("1.0.1", listOf(
                ComponentDescriptor("app", "app", appUrl, sha256(appPayload)),
                bundleComponent("bv2"),
            )),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip, appUrl to appPayload)),
        ).run()

        assertEquals("old-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.bundle.backup))
        assertEquals("old-jar", f.layout.appDir.resolve("app.jar").readText())
        assertFalse(Files.exists(f.layout.markerFile))
        assertEquals(1, f.launcher.launchCount)
    }

    // -- skip the whole release ----------------------------------------------------------------

    @Test
    fun `a release needing the bundle is skipped entirely when the bundle is not writable`(@TempDir root: Path) {
        val installer = FakeBundleInstaller()
        val f = Fixture(root, writable = false, installer = installer)
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", "old", "t"))
        val appPayload = zip("app.jar" to "new-jar")
        val appUrl = "http://x/app.zip"
        val downloader = FakeDownloader(payloads = mapOf(bundleUrl to bundleZip, appUrl to appPayload))

        f.updater(
            VersionCheckResponse("1.0.1", listOf(
                ComponentDescriptor("app", "app", appUrl, sha256(appPayload)),
                bundleComponent("bv2"),
            )),
            downloader,
        ).run()

        assertTrue(downloader.requestedUrls.isEmpty(), "not even the app is downloaded")
        assertEquals("old-jar", f.layout.appDir.resolve("app.jar").readText())
        assertEquals("1.0.0", f.store.load().release)
        assertTrue(f.store.load().failedReleases.isEmpty(), "skipped, not failed: retried once the app is moved")
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a translocated bundle skips a release that needs it`(@TempDir root: Path) {
        val layout = InstallLayout(root.resolve("support"))
        Files.createDirectories(layout.appDir)
        Files.writeString(layout.appDir.resolve("app.jar"), "old-jar")
        val bundle = MacBundle(root.resolve("AppTranslocation/ABC/d/Recita.app"))
        Files.createDirectories(bundle.contents)
        val log = UpdaterLog(root.resolve("updater.log"))
        val downloader = FakeDownloader(payloads = mapOf(bundleUrl to bundleZip))
        val launcher = FakeAppLauncher()

        Updater(
            layout, { VersionCheckResult.Available(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2")))) },
            downloader, launcher, Replacer(log), log,
            bundleMode = BundleMode(bundle, FakeBundleInstaller(), isWritable = { true }),
        ).run()

        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals(1, launcher.launchCount)
    }

    @Test
    fun `an unwritable bundle does not block a release whose bundle is current`(@TempDir root: Path) {
        val f = Fixture(root, writable = false)
        f.store.save(
            InstalledState(release = "1.0.0")
                .withComponent("app", "app", "old", "t")
                .withComponent("bundle", "@bundle", "", "t", "bv1"),
        )
        val appPayload = zip("app.jar" to "new-jar")
        val appUrl = "http://x/app.zip"

        f.updater(
            VersionCheckResponse("1.0.1", listOf(
                ComponentDescriptor("app", "app", appUrl, sha256(appPayload)),
                bundleComponent("bv1", checksum = "rebuilt"),
            )),
            FakeDownloader(payloads = mapOf(appUrl to appPayload)),
        ).run()

        assertEquals("new-jar", f.layout.appDir.resolve("app.jar").readText())
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `outside bundle mode a release naming the bundle is rejected`(@TempDir root: Path) {
        val f = Fixture(root)
        val downloader = FakeDownloader(payloads = mapOf(bundleUrl to bundleZip))

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), downloader, bundleMode = null).run()

        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals("old-bundle", f.bundleMarker())
        assertEquals(1, f.launcher.launchCount)
    }

    // -- recovery ------------------------------------------------------------------------------

    private fun writeBundleMarker(f: Fixture, previousVersion: String?) {
        val prev = previousVersion?.let { ""","previousChecksum":"","previousVersion":"$it"""" } ?: ""
        Files.writeString(
            f.layout.markerFile,
            """{"version":2,"release":"1.0.1","appliedAt":"x","previousRelease":"1.0.0",
               "components":[{"id":"bundle","target":"@bundle"$prev}]}""",
        )
    }

    @Test
    fun `an unconfirmed bundle swap restores the previous bundle and relaunches through it`(@TempDir root: Path) {
        val installer = FakeBundleInstaller()
        val f = Fixture(root, installer = installer)
        // State after: swap to bv2 done, relaunch, app never confirmed.
        Files.writeString(f.bundle.contents.resolve("marker"), "unconfirmed-new-bundle")
        Files.createDirectories(f.bundle.backup.resolve("Contents"))
        Files.writeString(f.bundle.backup.resolve("Contents/marker"), "known-good-bundle")
        f.store.save(InstalledState(release = "1.0.1").withComponent("bundle", "@bundle", "new-sum", "t", "bv2"))
        writeBundleMarker(f, previousVersion = "bv1")

        f.updater(null).run()

        assertEquals("known-good-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.bundle.backup))
        assertFalse(Files.exists(f.layout.markerFile))
        val ledger = f.store.load()
        assertEquals("bv1", ledger.versionOf("bundle"), "the ledger's version is reverted with the bundle")
        assertEquals("1.0.0", ledger.release)
        assertTrue("1.0.1" in ledger.failedReleases)
        assertEquals(listOf(emptyList<String>()), installer.relaunches, "the restored bundle's updater takes over")
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `a stale bundle backup with no marker is deleted`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(InstalledState(release = "1.0.1").withComponent("bundle", "@bundle", "", "t", "bv2"))
        Files.createDirectories(f.bundle.backup.resolve("Contents"))

        f.updater(null).run()

        assertFalse(Files.exists(f.bundle.backup))
        assertEquals("old-bundle", f.bundleMarker())
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a bundle marker outside bundle mode is ignored, not misapplied`(@TempDir root: Path) {
        val f = Fixture(root)
        Files.createDirectories(f.bundle.backup.resolve("Contents"))
        writeBundleMarker(f, previousVersion = "bv1")

        f.updater(null, bundleMode = null).run()

        assertEquals("old-bundle", f.bundleMarker())
        assertTrue(Files.exists(f.bundle.backup), "nothing outside the install dir is touched")
        assertFalse(Files.exists(f.layout.markerFile))
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `the post-recovery step runs after recovery and before the version check`(@TempDir root: Path) {
        val f = Fixture(root)
        val events = mutableListOf<String>()
        Files.writeString(f.layout.markerFile, """{"version":2,"release":"9.9.9","appliedAt":"x"}""")
        Updater(
            f.layout,
            { events += "fetch"; VersionCheckResult.Unreachable },
            FakeDownloader(), f.launcher, Replacer(f.log), f.log, f.store,
            bundleMode = f.mode,
            afterRecovery = {
                events += "afterRecovery:marker=${Files.exists(f.layout.markerFile)}"
                throw IllegalStateException("a failing seed must not stop the launch")
            },
        ).run()

        assertEquals(listOf("afterRecovery:marker=false", "fetch"), events)
        assertEquals(1, f.launcher.launchCount)
        assertNull(f.store.load().components["bundle"])
    }
}
