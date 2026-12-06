package org.example.updater

import org.example.shared.model.ComponentDescriptor
import org.example.shared.model.VersionCheckResponse
import org.example.updater.fakes.FakeAppLauncher
import org.example.updater.fakes.FakeBundleInstaller
import org.example.updater.fakes.FakeDownloader
import org.example.updater.fakes.FakeUpdateProgress
import org.example.updater.model.InstalledState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.readText

/**
 * Version identity (any platform) and macOS bundle mode, through fakes: [FakeBundleInstaller]
 * replaces ditto/codesign/open, everything else is the real filesystem flow under `@TempDir`.
 */
class UpdaterBundleModeTest {

    private class Fixture(
        root: Path,
        writable: Boolean = true,
        val installer: FakeBundleInstaller = FakeBundleInstaller(),
    ) {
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

        fun updater(
            response: VersionCheckResponse?,
            downloader: FakeDownloader = FakeDownloader(),
            bundleMode: BundleMode? = mode,
            now: Instant = Instant.parse("2026-12-03T12:00:00Z"),
            replacer: Replacer = Replacer(log),
            beforeHandOff: () -> Unit = {},
            progress: UpdateProgress = UpdateProgress.NONE,
        ) = Updater(
            layout = layout,
            fetcher = VersionFetcher {
                if (response == null) VersionCheckResult.Unreachable else VersionCheckResult.Available(response)
            },
            downloader = downloader,
            launcher = launcher,
            replacer = replacer,
            log = log,
            stateStore = store,
            now = { now },
            bundleMode = bundleMode,
            beforeHandOff = beforeHandOff,
            progress = progress,
        )

        /** A [Replacer] whose renames of [failFrom] into the trash fail — i.e. a restore of that
         * target fails while the forward swap still works. The OS-neutral way to make one restore
         * fail (no POSIX permissions, which Windows does not have). */
        fun replacerFailingRestoreOf(failFrom: Path) = Replacer(log, move = { from, to ->
            if (from == failFrom && to.fileName.toString().contains(Replacer.TRASH_INFIX)) {
                throw java.io.IOException("simulated: rename of $from refused")
            }
            Files.move(from, to, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        })

        fun bundleMarker() = bundle.contents.resolve("marker").readText()
        fun jar() = layout.appDir.resolve("app.jar").readText()
        fun ledger() = store.load()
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

    private val appPayload = zip("app.jar" to "new-jar")
    private val appUrl = "http://x/app.zip"
    private val appComponent = ComponentDescriptor("app", "app", appUrl, sha256(appPayload))
    private fun bothPayloads() = FakeDownloader(payloads = mapOf(bundleUrl to bundleZip, appUrl to appPayload))

    private fun oldLedger() = InstalledState(release = "1.0.0")
        .withComponent("app", "app", "old-app-sum", "t")
        .withComponent("bundle", "@bundle", "", "t", "bv1")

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
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", sha256(appPayload), "t", "av1"))

        f.updater(
            VersionCheckResponse("1.0.1", listOf(appComponent.copy(version = "av2"))),
            FakeDownloader(payloads = mapOf(appUrl to appPayload)),
            bundleMode = null,
        ).run()

        assertEquals("new-jar", f.jar())
        assertEquals("av2", f.ledger().versionOf("app"), "the ledger records the version")
        assertEquals(sha256(appPayload), f.ledger().checksumOf("app"), "and the checksum")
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

    // -- M3: duplicates --------------------------------------------------------------------------

    @Test
    fun `a release repeating a component id is rejected`(@TempDir root: Path) {
        val f = Fixture(root)
        val downloader = bothPayloads()
        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, appComponent.copy(target = "app2"))), downloader, null).run()
        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals("old-jar", f.jar())
    }

    @Test
    fun `a release repeating or nesting a target is rejected`(@TempDir root: Path) {
        val f = Fixture(root)
        val downloader = bothPayloads()
        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, appComponent.copy(id = "app2"))), downloader, null).run()
        f.updater(VersionCheckResponse("1.0.2", listOf(appComponent, appComponent.copy(id = "lib", target = "app/lib"))), downloader, null).run()
        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals("old-jar", f.jar())
        assertEquals(2, f.launcher.launchCount)
    }

    // -- bundle swap ---------------------------------------------------------------------------

    @Test
    fun `a bundle update swaps the bundle, records the version and relaunches through it`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger().copy(bundleSwapFailedAt = "2026-01-01T00:00:00Z"))

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals("new-bundle", f.bundleMarker())
        assertEquals("old-bundle", f.bundle.backup.resolve("Contents/marker").readText(), "kept until a confirmed launch")
        val marker = kotlinx.serialization.json.Json.decodeFromString(
            org.example.updater.model.UpdateMarker.serializer(), f.layout.markerFile.readText(),
        )
        assertEquals(f.bundle.root.toAbsolutePath().toString(), marker.components.single().bundleRoot)
        assertFalse(Files.exists(f.layout.markerFile.resolveSibling("update_pending.json.tmp")))
        val ledger = f.ledger()
        assertEquals("bv2", ledger.versionOf("bundle"))
        assertEquals(sha256(bundleZip), ledger.checksumOf("bundle"))
        assertEquals("1.0.1", ledger.release)
        assertNull(ledger.bundleSwapFailedAt, "a successful swap clears the cool-down")
        assertEquals(listOf(listOf(UpdaterConfig.POST_BUNDLE_SWAP_ARG)), f.installer.relaunches)
        assertEquals(0, f.launcher.launchCount, "the new bundle's updater launches the app, not this one")
        assertFalse(Files.exists(f.bundle.staging))
    }

    @Test
    fun `if the relaunch fails the app is launched directly and the apply stays pending`(@TempDir root: Path) {
        val f = Fixture(root, installer = FakeBundleInstaller(relaunchSucceeds = false))
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals(1, f.installer.relaunches.size)
        assertEquals(1, f.launcher.launchCount)
        assertTrue(Files.exists(f.layout.markerFile), "the app still has to confirm the launch")
        assertTrue(Files.exists(f.bundle.backup), "and the previous bundle stays restorable")
    }

    @Test
    fun `a stale bundle backup is removed before the marker is written`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger())
        Files.createDirectories(f.bundle.backup.resolve("Contents"))
        Files.writeString(f.bundle.backup.resolve("Contents/marker"), "ancient-bundle")

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals("old-bundle", f.bundle.backup.resolve("Contents/marker").readText())
    }

    // -- P1: verification failure blacklists, local failure cools down ---------------------------

    @Test
    fun `a bundle checksum mismatch is retried, not blacklisted`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger())

        // A captive portal or a truncated transfer looks exactly like this.
        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2", checksum = "0".repeat(64)))), bothPayloads()).run()

        assertTrue(f.installer.prepared.isEmpty(), "a bad checksum never reaches extraction")
        assertEquals("old-bundle", f.bundleMarker())
        assertTrue(f.ledger().failedReleases.isEmpty())
        assertNull(f.ledger().bundleSwapFailedAt)
        assertEquals(1, f.launcher.launchCount)

        // The next launch, with good bytes, installs it.
        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads()).run()
        assertEquals("new-bundle", f.bundleMarker())
    }

    @Test
    fun `the expected bundle version is passed to prepare`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals(listOf<String?>("bv2"), f.installer.expectedVersions)
    }

    @Test
    fun `a rollback that cannot finish keeps the marker for the next start`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger())
        val notAZip = "not-a-zip".toByteArray()

        // The bundle swaps in; the app install then fails; rolling the bundle back is refused
        // (on a Mac: e.g. App Management).
        f.updater(
            VersionCheckResponse("1.0.1", listOf(appComponent.copy(checksum = sha256(notAZip)), bundleComponent("bv2"))),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip, appUrl to notAZip)),
            replacer = f.replacerFailingRestoreOf(f.bundle.root),
        ).run()

        assertEquals("old-jar", f.jar(), "the app was rolled back")
        assertEquals("new-bundle", f.bundleMarker(), "the bundle could not be")
        assertTrue(Files.exists(f.layout.markerFile), "so the marker stays for the next start's recovery")
        assertEquals(1, f.launcher.launchCount)

        // The next start finishes the rollback.
        f.updater(null).run()
        assertEquals("old-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.layout.markerFile))
    }

    @Test
    fun `without bundle mode too, a rollback that cannot finish keeps the marker`(@TempDir root: Path) {
        // The Windows/Linux shape of the same rule: ffmpeg swaps, the app fails, ffmpeg's restore is refused.
        val f = Fixture(root)
        val ffmpegTarget = "native/ffmpeg/windows-x86_64"
        val ffmpegDir = f.layout.installDir.resolve(ffmpegTarget)
        Files.createDirectories(ffmpegDir)
        Files.writeString(ffmpegDir.resolve("ffmpeg.exe"), "old-ffmpeg")
        f.store.save(InstalledState(release = "1.0.0").withComponent("app", "app", "old", "t").withComponent("ffmpeg", ffmpegTarget, "old-f", "t"))
        val ffmpegPayload = zip("ffmpeg.exe" to "new-ffmpeg")
        val ffmpegUrl = "http://x/ffmpeg.zip"
        val notAZip = "not-a-zip".toByteArray()

        f.updater(
            VersionCheckResponse("1.0.1", listOf(
                appComponent.copy(checksum = sha256(notAZip)),
                ComponentDescriptor("ffmpeg", ffmpegTarget, ffmpegUrl, sha256(ffmpegPayload)),
            )),
            FakeDownloader(payloads = mapOf(appUrl to notAZip, ffmpegUrl to ffmpegPayload)),
            bundleMode = null,
            replacer = f.replacerFailingRestoreOf(ffmpegDir),
        ).run()

        assertEquals("old-jar", f.jar())
        assertEquals("new-ffmpeg", ffmpegDir.resolve("ffmpeg.exe").readText())
        assertTrue(Files.exists(f.layout.markerFile))
        assertEquals(1, f.launcher.launchCount)

        f.updater(null, bundleMode = null).run()
        assertEquals("old-ffmpeg", ffmpegDir.resolve("ffmpeg.exe").readText(), "the next start finishes the rollback")
        assertFalse(Files.exists(f.layout.markerFile))
    }

    @Test
    fun `a bundle that fails verification applies nothing and blacklists the release`(@TempDir root: Path) {
        val f = Fixture(root, installer = FakeBundleInstaller(prepareResult = BundlePrepareResult.Rejected("codesign")))
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals("old-jar", f.jar())
        assertEquals("old-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.layout.markerFile))
        val ledger = f.ledger()
        assertEquals("1.0.0", ledger.release)
        assertTrue("1.0.1" in ledger.failedReleases)
        assertNull(ledger.bundleSwapFailedAt)
        assertEquals(1, f.launcher.launchCount)
        assertTrue(f.installer.relaunches.isEmpty())
    }

    @Test
    fun `a local preparation failure is not blacklisted but starts the cool-down`(@TempDir root: Path) {
        val f = Fixture(root, installer = FakeBundleInstaller(prepareResult = BundlePrepareResult.Failed("EACCES")))
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals("old-jar", f.jar())
        val ledger = f.ledger()
        assertTrue(ledger.failedReleases.isEmpty())
        assertEquals("2026-12-03T12:00:00Z", ledger.bundleSwapFailedAt)
    }

    @Test
    fun `a failed bundle install rolls back every component and starts the cool-down`(@TempDir root: Path) {
        val f = Fixture(root, installer = FakeBundleInstaller(installFails = true))
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv2"))), bothPayloads()).run()

        assertEquals("old-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.bundle.backup))
        assertEquals("old-jar", f.jar())
        assertFalse(Files.exists(f.layout.markerFile))
        val ledger = f.ledger()
        assertTrue(ledger.failedReleases.isEmpty(), "a local failure is not the release's fault")
        assertEquals("2026-12-03T12:00:00Z", ledger.bundleSwapFailedAt)
        assertEquals("1.0.0", ledger.release)
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `during the cool-down a release needing the bundle is not even downloaded`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger().copy(bundleSwapFailedAt = "2026-12-03T00:00:00Z"))
        val downloader = bothPayloads()

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv2"))), downloader,
            now = Instant.parse("2026-12-03T23:00:00Z")).run()

        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals("old-jar", f.jar())
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `after the cool-down the release is tried again`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger().copy(bundleSwapFailedAt = "2026-12-03T00:00:00Z"))

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads(),
            now = Instant.parse("2026-12-03T00:00:00Z").plus(Duration.ofHours(25))).run()

        assertEquals("new-bundle", f.bundleMarker())
    }

    @Test
    fun `an app-only release proceeds during the cool-down`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger().copy(bundleSwapFailedAt = "2026-12-03T11:00:00Z"))

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv1", checksum = "rebuilt"))), bothPayloads()).run()

        assertEquals("new-jar", f.jar())
    }

    @Test
    fun `an app install failure after the bundle swap restores the bundle`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger())
        val notAZip = "not-a-zip".toByteArray()

        f.updater(
            VersionCheckResponse("1.0.1", listOf(appComponent.copy(checksum = sha256(notAZip)), bundleComponent("bv2"))),
            FakeDownloader(payloads = mapOf(bundleUrl to bundleZip, appUrl to notAZip)),
        ).run()

        assertEquals("old-bundle", f.bundleMarker(), "the already-swapped bundle is rolled back")
        assertFalse(Files.exists(f.bundle.backup))
        assertEquals("old-jar", f.jar())
        assertFalse(Files.exists(f.layout.markerFile))
        assertNull(f.ledger().bundleSwapFailedAt, "the failure was the app's, not the bundle swap's")
        assertTrue(f.installer.relaunches.isEmpty())
        assertEquals(1, f.launcher.launchCount)
    }

    // -- skip the whole release ----------------------------------------------------------------

    @Test
    fun `a release needing the bundle is skipped entirely when the bundle is not writable`(@TempDir root: Path) {
        val f = Fixture(root, writable = false)
        f.store.save(oldLedger())
        val downloader = bothPayloads()

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv2"))), downloader).run()

        assertTrue(downloader.requestedUrls.isEmpty(), "not even the app is downloaded")
        assertEquals("old-jar", f.jar())
        assertEquals("1.0.0", f.ledger().release)
        assertTrue(f.ledger().failedReleases.isEmpty(), "skipped, not failed: retried once the app is moved")
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "translocation is a macOS path (/AppTranslocation/); bundle mode never runs on Windows")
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
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(appComponent, bundleComponent("bv1", checksum = "rebuilt"))), bothPayloads()).run()

        assertEquals("new-jar", f.jar())
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `outside bundle mode a release naming the bundle is rejected`(@TempDir root: Path) {
        val f = Fixture(root)
        val downloader = bothPayloads()

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), downloader, bundleMode = null).run()

        assertTrue(downloader.requestedUrls.isEmpty())
        assertEquals("old-bundle", f.bundleMarker())
        assertEquals(1, f.launcher.launchCount)
    }

    // -- recovery ------------------------------------------------------------------------------

    private fun marker(f: Fixture, vararg components: String, release: String = "1.0.1") =
        Files.writeString(
            f.layout.markerFile,
            """{"version":2,"release":"$release","appliedAt":"x","previousRelease":"1.0.0","components":[${components.joinToString(",")}]}""",
        )

    /** A path as a JSON string literal: Windows paths contain backslashes, which must be escaped. */
    private fun jsonString(path: Path) = kotlinx.serialization.json.JsonPrimitive(path.toString()).toString()

    private fun bundleEntry(f: Fixture, root: Path = f.bundle.root) =
        """{"id":"bundle","target":"@bundle","previousChecksum":"","previousVersion":"bv1","bundleRoot":${jsonString(root)}}"""

    private val appEntry = """{"id":"app","target":"app","previousChecksum":"old-app-sum"}"""

    private fun makeBundleBackup(f: Fixture, bundle: MacBundle = f.bundle, text: String = "known-good-bundle") {
        Files.createDirectories(bundle.backup.resolve("Contents"))
        Files.writeString(bundle.backup.resolve("Contents/marker"), text)
    }

    @Test
    fun `an unconfirmed bundle swap restores the previous bundle and relaunches through it`(@TempDir root: Path) {
        val f = Fixture(root)
        Files.writeString(f.bundle.contents.resolve("marker"), "unconfirmed-new-bundle")
        makeBundleBackup(f)
        f.store.save(InstalledState(release = "1.0.1").withComponent("bundle", "@bundle", "new-sum", "t", "bv2"))
        marker(f, bundleEntry(f))

        f.updater(null).run()

        assertEquals("known-good-bundle", f.bundleMarker())
        assertFalse(Files.exists(f.bundle.backup))
        assertFalse(Files.exists(f.layout.markerFile))
        val ledger = f.ledger()
        assertEquals("bv1", ledger.versionOf("bundle"), "the ledger's version is reverted with the bundle")
        assertEquals("1.0.0", ledger.release)
        assertTrue("1.0.1" in ledger.failedReleases)
        assertEquals(listOf(emptyList<String>()), f.installer.relaunches, "the restored bundle's updater takes over")
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `a crash after the bundle swap but before the app swap restores the bundle and keeps both ledger entries`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger()) // the ledger is only committed after every swap
        Files.writeString(f.bundle.contents.resolve("marker"), "new-bundle")
        makeBundleBackup(f)
        marker(f, bundleEntry(f), appEntry)

        f.updater(null).run()

        assertEquals("known-good-bundle", f.bundleMarker())
        assertEquals("old-jar", f.jar())
        val ledger = f.ledger()
        assertEquals("bv1", ledger.versionOf("bundle"))
        assertEquals("old-app-sum", ledger.checksumOf("app"))
        assertEquals("1.0.0", ledger.release)
        assertTrue("1.0.1" in ledger.failedReleases)
        assertEquals(1, f.installer.relaunches.size)
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `a crash after both swaps restores both, reverts both ledger entries and relaunches once`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(
            InstalledState(release = "1.0.1")
                .withComponent("app", "app", "new-app-sum", "t")
                .withComponent("bundle", "@bundle", "new-zip", "t", "bv2"),
        )
        Files.writeString(f.bundle.contents.resolve("marker"), "new-bundle")
        makeBundleBackup(f)
        Files.writeString(f.layout.appDir.resolve("app.jar"), "new-jar")
        Files.createDirectories(f.layout.backupDir)
        Files.writeString(f.layout.backupDir.resolve("app.jar"), "old-jar")
        marker(f, bundleEntry(f), appEntry)

        f.updater(null).run()

        assertEquals("known-good-bundle", f.bundleMarker())
        assertEquals("old-jar", f.jar())
        assertFalse(Files.exists(f.layout.backupDir))
        val ledger = f.ledger()
        assertEquals("bv1", ledger.versionOf("bundle"))
        assertEquals("", ledger.checksumOf("bundle"))
        assertEquals("old-app-sum", ledger.checksumOf("app"))
        assertEquals("1.0.0", ledger.release)
        assertEquals(1, f.installer.relaunches.size)
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `a failed bundle restore still launches`(@TempDir root: Path) {
        val f = Fixture(root)
        Files.writeString(f.bundle.contents.resolve("marker"), "new-bundle")
        makeBundleBackup(f)
        marker(f, bundleEntry(f))

        f.updater(null, replacer = f.replacerFailingRestoreOf(f.bundle.root)).run()

        assertEquals("new-bundle", f.bundleMarker(), "the bundle could not be restored")
        assertTrue(Files.exists(f.bundle.backup), "and the backup is kept")
        assertTrue(f.installer.relaunches.isEmpty())
        assertEquals(1, f.launcher.launchCount, "the user still gets an app")
    }

    @Test
    fun `a moved bundle is restored at the path the marker recorded`(@TempDir root: Path) {
        val f = Fixture(root)
        val swapped = MacBundle(root.resolve("Old/Recita.app"))
        Files.createDirectories(swapped.contents)
        Files.writeString(swapped.contents.resolve("marker"), "unconfirmed-new-bundle")
        makeBundleBackup(f, swapped)
        marker(f, bundleEntry(f, swapped.root))

        f.updater(null).run()

        assertEquals("known-good-bundle", swapped.contents.resolve("marker").readText())
        assertEquals("old-bundle", f.bundleMarker(), "the running bundle is not touched")
        assertTrue(f.installer.relaunches.isEmpty(), "the running bundle was not restored, so no relaunch")
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a recorded bundle that cannot be examined is left alone and the marker kept`(@TempDir root: Path) {
        val f = Fixture(root)
        makeBundleBackup(f) // a backup beside the *running* bundle must not be restored for it
        marker(f, bundleEntry(f, root.resolve("Elsewhere/Recita.app")))

        f.updater(null).run()

        assertEquals("old-bundle", f.bundleMarker())
        assertTrue(Files.exists(f.layout.markerFile))
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `an unreadable marker restores every backup that exists`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(InstalledState(release = "1.0.1").withComponent("app", "app", "new-sum", "t").withComponent("bundle", "@bundle", "", "t", "bv2"))
        Files.writeString(f.layout.appDir.resolve("app.jar"), "new-jar")
        Files.createDirectories(f.layout.backupDir)
        Files.writeString(f.layout.backupDir.resolve("app.jar"), "old-jar")
        Files.writeString(f.bundle.contents.resolve("marker"), "new-bundle")
        makeBundleBackup(f)
        Files.writeString(f.layout.markerFile, "{\"version\":2,\"rel")

        f.updater(null).run()

        assertEquals("old-jar", f.jar())
        assertEquals("known-good-bundle", f.bundleMarker())
        val ledger = f.ledger()
        assertNull(ledger.checksumOf("app"), "the entry is dropped so the next check re-syncs it")
        assertNull(ledger.versionOf("bundle"))
        assertNull(ledger.release)
        assertFalse(Files.exists(f.layout.markerFile))
    }

    @Test
    fun `an empty marker restores the app backup too`(@TempDir root: Path) {
        val f = Fixture(root)
        Files.writeString(f.layout.appDir.resolve("app.jar"), "new-jar")
        Files.createDirectories(f.layout.backupDir)
        Files.writeString(f.layout.backupDir.resolve("app.jar"), "old-jar")
        Files.writeString(f.layout.markerFile, "")

        f.updater(null, bundleMode = null).run()

        assertEquals("old-jar", f.jar())
        assertFalse(Files.exists(f.layout.backupDir))
    }

    @Test
    fun `a marker written before anything was swapped does not blacklist the release`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(oldLedger())
        marker(f, bundleEntry(f), appEntry)

        f.updater(null).run()

        val ledger = f.ledger()
        assertTrue(ledger.failedReleases.isEmpty())
        assertEquals("1.0.0", ledger.release)
        assertFalse(Files.exists(f.layout.markerFile))
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a stale bundle backup with no marker is deleted`(@TempDir root: Path) {
        val f = Fixture(root)
        f.store.save(InstalledState(release = "1.0.1").withComponent("bundle", "@bundle", "", "t", "bv2"))
        makeBundleBackup(f)

        f.updater(null).run()

        assertFalse(Files.exists(f.bundle.backup))
        assertEquals("old-bundle", f.bundleMarker())
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a bundle marker outside bundle mode is ignored, not misapplied`(@TempDir root: Path) {
        val f = Fixture(root)
        makeBundleBackup(f)
        marker(f, bundleEntry(f))

        f.updater(null, bundleMode = null).run()

        assertEquals("old-bundle", f.bundleMarker())
        assertTrue(Files.exists(f.bundle.backup), "nothing outside the install dir is touched")
        assertFalse(Files.exists(f.layout.markerFile))
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `leftover trash is removed at startup, other apps' files are not`(@TempDir root: Path) {
        val f = Fixture(root)
        val ffmpeg = f.layout.installDir.resolve("native/ffmpeg/linux-x86_64")
        Files.createDirectories(ffmpeg)
        f.store.save(oldLedger().withComponent("ffmpeg", "native/ffmpeg/linux-x86_64", "s", "t"))
        val trash = listOf(
            f.layout.installDir.resolve(".app.trash-1234"),
            ffmpeg.resolveSibling(".linux-x86_64.trash-abcd"),
            f.bundle.root.resolveSibling(".Recita.app.trash-99"),
        )
        trash.forEach { Files.createDirectories(it.resolve("inner")); Files.writeString(it.resolve("inner/f"), "x") }
        val foreign = f.bundle.root.resolveSibling(".Other.app.trash-99")
        Files.createDirectories(foreign)

        f.updater(null).run()

        trash.forEach { assertFalse(Files.exists(it), it.toString()) }
        assertTrue(Files.exists(foreign))
        assertEquals("old-jar", f.jar())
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
        assertNotNull(f.ledger())
        assertTrue(f.ledger().failedReleases.isEmpty(), "a marker naming nothing swapped blacklists nothing")
    }

    // -- hand-off ------------------------------------------------------------------------------

    @Test
    fun `after a bundle swap the pre-hand-off step runs once, before the relaunch`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val f = Fixture(root, installer = FakeBundleInstaller(onRelaunch = { events += "relaunch:$it" }))
        f.store.save(oldLedger())

        f.updater(
            VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads(),
            beforeHandOff = { events += "handOff:${f.bundleMarker()}" },
        ).run()

        assertEquals(listOf("handOff:new-bundle", "relaunch:[${UpdaterConfig.POST_BUNDLE_SWAP_ARG}]"), events)
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `after a recovery restored the bundle the pre-hand-off step runs once, before the relaunch`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val f = Fixture(root, installer = FakeBundleInstaller(onRelaunch = { events += "relaunch:$it" }))
        Files.writeString(f.bundle.contents.resolve("marker"), "unconfirmed-new-bundle")
        makeBundleBackup(f)
        f.store.save(InstalledState(release = "1.0.1").withComponent("bundle", "@bundle", "new-sum", "t", "bv2"))
        marker(f, bundleEntry(f))

        f.updater(null, beforeHandOff = { events += "handOff:${f.bundleMarker()}" }).run()

        assertEquals(listOf("handOff:known-good-bundle", "relaunch:[]"), events)
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `a failed relaunch falls back to the launcher without a second pre-hand-off step`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val f = Fixture(
            root,
            installer = FakeBundleInstaller(relaunchSucceeds = false, onRelaunch = { events += "relaunch" }),
        )
        f.store.save(oldLedger())
        val launcher = FakeAppLauncher { events += "launch" }

        Updater(
            f.layout,
            VersionFetcher { VersionCheckResult.Available(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2")))) },
            bothPayloads(), launcher, Replacer(f.log), f.log, f.store,
            bundleMode = f.mode,
            beforeHandOff = { events += "handOff" },
        ).run()

        assertEquals(listOf("handOff", "relaunch", "launch"), events)
    }

    @Test
    fun `a failed relaunch after a recovery restore skips seeding and updates and launches once`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val f = Fixture(
            root,
            installer = FakeBundleInstaller(relaunchSucceeds = false, onRelaunch = { events += "relaunch:$it" }),
        )
        Files.writeString(f.bundle.contents.resolve("marker"), "unconfirmed-new-bundle")
        makeBundleBackup(f)
        f.store.save(InstalledState(release = "1.0.1").withComponent("bundle", "@bundle", "new-sum", "t", "bv2"))
        marker(f, bundleEntry(f))
        val launcher = FakeAppLauncher { events += "launch" }

        Updater(
            f.layout,
            {
                events += "fetch"
                VersionCheckResult.Available(VersionCheckResponse("1.0.2", listOf(bundleComponent("bv3"), appComponent)))
            },
            bothPayloads(), launcher, Replacer(f.log), f.log, f.store,
            bundleMode = f.mode,
            afterRecovery = { events += "afterRecovery" },
            beforeHandOff = { events += "handOff" },
        ).run()

        assertEquals(listOf("handOff", "relaunch:[]", "launch"), events, "no seeding, no version check, one launch")
        assertEquals("known-good-bundle", f.bundleMarker(), "the restore itself stands")
        assertEquals("old-jar", f.jar(), "nothing was updated")
        assertTrue(f.installer.prepared.isEmpty())
        assertEquals(1, launcher.launchCount)
    }

    // -- progress ------------------------------------------------------------------------------

    @Test
    fun `a bundle update verifies before preparing and closes the window before the hand-off and relaunch`(@TempDir root: Path) {
        val progress = FakeUpdateProgress()
        val f = Fixture(
            root,
            installer = FakeBundleInstaller(
                onPrepare = { progress.events += "prepare" },
                onRelaunch = { progress.events += "relaunch:$it" },
            ),
        )
        f.store.save(oldLedger())

        f.updater(
            VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"), appComponent)), bothPayloads(),
            beforeHandOff = { progress.events += "handOff" },
            progress = progress,
        ).run()

        assertEquals(
            listOf(
                "downloading:1.0.1", "verifying", "prepare", "installing", "beforeSwap:[Recita.app, app]",
                "close", "handOff", "relaunch:[${UpdaterConfig.POST_BUNDLE_SWAP_ARG}]", "close",
            ),
            progress.milestones,
        )
        val fractions = progress.fractions
        assertEquals(fractions.sorted(), fractions, "never backwards, across the verifying step too")
        assertEquals(1.0, fractions.last())
        assertEquals(0, f.launcher.launchCount)
    }

    @Test
    fun `a bundle update blocked by an unwritable bundle shows nothing`(@TempDir root: Path) {
        val progress = FakeUpdateProgress()
        val f = Fixture(root, writable = false)
        f.store.save(oldLedger())

        f.updater(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2"))), bothPayloads(), progress = progress).run()

        assertTrue(progress.events.all { it == "close" }, "no window for a skipped release: ${progress.events}")
        assertEquals(1, f.launcher.launchCount)
    }

    @Test
    fun `a failed relaunch after a bundle swap still launches exactly once, after the window closed`(@TempDir root: Path) {
        val progress = FakeUpdateProgress()
        val f = Fixture(root, installer = FakeBundleInstaller(relaunchSucceeds = false, onRelaunch = { progress.events += "relaunch" }))
        f.store.save(oldLedger())
        val launcher = FakeAppLauncher { progress.events += "launch" }

        Updater(
            f.layout,
            VersionFetcher { VersionCheckResult.Available(VersionCheckResponse("1.0.1", listOf(bundleComponent("bv2")))) },
            bothPayloads(), launcher, Replacer(f.log), f.log, f.store,
            bundleMode = f.mode,
            progress = progress,
        ).run()

        val tail = progress.milestones.dropWhile { it != "close" }
        assertEquals(listOf("close", "relaunch", "launch", "close"), tail)
        assertEquals(1, launcher.launchCount)
    }
}
