package org.example.updater

import org.example.shared.model.AppVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Path

/** Bundle detection and its paths are macOS (`/`-separated) semantics; bundle mode never runs on
 * Windows, so those cases are gated there and run on Linux and macOS. */
private const val MAC_PATHS = "macOS path semantics; bundle mode never runs on Windows"

class MacBundleTest {

    private val mac = "Mac OS X"

    // -- detection -----------------------------------------------------------------------------

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `the main executable of an app bundle is bundle mode`() {
        val bundle = MacBundle.detect("/Applications/Recita.app/Contents/MacOS/recita", mac)
        assertEquals(Path.of("/Applications/Recita.app"), bundle?.root)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `a renamed bundle or one in a user folder still is`() {
        assertEquals(
            Path.of("/Users/a/Apps/Recita 2.app"),
            MacBundle.detect("/Users/a/Apps/Recita 2.app/Contents/MacOS/recita", mac)?.root,
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `the nearest enclosing app wins for nested bundles`() {
        val bundle = MacBundle.detect("/Applications/Outer.app/Contents/Resources/Inner.app/Contents/MacOS/recita", mac)
        assertEquals(Path.of("/Applications/Outer.app/Contents/Resources/Inner.app"), bundle?.root)
    }

    @Test
    fun `paths that are not a bundle main executable are not bundle mode`() {
        listOf(
            "/opt/recita/recita",
            "/Applications/Recita.app/Contents/Resources/recita",
            "/Applications/Recita.app/MacOS/recita",
            "/Applications/Recita/Contents/MacOS/recita",
            "/Applications/.app/Contents/MacOS/recita",
            "/Applications/Recita.app/Contents/MacOS/sub/recita",
            "Recita.app/Contents/MacOS/recita",
            "/x/../Recita.app/Contents/MacOS/recita",
            "",
        ).forEach { assertNull(MacBundle.detect(it, mac), it) }
        assertNull(MacBundle.detect(null, mac))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `a bundle-shaped path on another OS is not bundle mode`() {
        val path = "/Applications/Recita.app/Contents/MacOS/recita"
        assertNull(MacBundle.detect(path, "Linux"))
        assertNull(MacBundle.detect(path, "Windows 11"))
        assertNull(MacBundle.detect(path, null))
        assertNotNull(MacBundle.detect(path, "Darwin"))
    }

    // -- layout --------------------------------------------------------------------------------

    @Test
    fun `support dir, backup and staging are where the plan says`() {
        val bundle = MacBundle(Path.of("/Applications/Recita.app"))
        assertEquals(Path.of("/Users/a/Library/Application Support/Recita"), MacBundle.supportDir(Path.of("/Users/a")))
        assertEquals(Path.of("/Applications/.Recita.app.backup"), bundle.backup)
        assertEquals(Path.of("/Applications/.Recita.app.staging"), bundle.staging)
        assertEquals(Path.of("/Applications/Recita.app/Contents/Resources/updater.properties"), bundle.propertiesFile)
        assertEquals(Path.of("/Applications/Recita.app/Contents/Resources/seed/app/version.json"), bundle.seedVersionFile)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `launch command mirrors the app jvm args and points into the bundle`() {
        val bundle = MacBundle(Path.of("/Applications/Recita.app"))
        val command = bundle.launchCommand(Path.of("/Users/a/Library/Application Support/Recita"))
        assertEquals(
            listOf(
                "/Applications/Recita.app/Contents/runtime/bin/java",
                "-Xdock:name=Recita",
                "-Xdock:icon=/Applications/Recita.app/Contents/Resources/sami.icns",
                "-Dshare.ffmpeg.path=/Applications/Recita.app/Contents/native/ffmpeg",
                "--enable-native-access=ALL-UNNAMED",
                "-jar",
                "/Users/a/Library/Application Support/Recita/app/app.jar",
            ),
            command,
        )
    }

    // -- translocation and writability ---------------------------------------------------------

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `a translocated bundle cannot be replaced`() {
        val bundle = MacBundle(Path.of("/private/var/folders/xy/T/AppTranslocation/1234-ABCD/d/Recita.app"))
        assertTrue(bundle.isTranslocated)
        assertNotNull(bundle.replaceBlocker { true })
    }

    @Test
    fun `a bundle in a read-only folder cannot be replaced`() {
        val bundle = MacBundle(Path.of("/Volumes/Recita/Recita.app"))
        assertFalse(bundle.isTranslocated)
        assertNotNull(bundle.replaceBlocker { it != Path.of("/Volumes/Recita") })
    }

    @Test
    fun `a read-only bundle in a writable folder cannot be replaced`() {
        val bundle = MacBundle(Path.of("/Applications/Recita.app"))
        assertNotNull(bundle.replaceBlocker { it != bundle.root })
    }

    @Test
    fun `a writable bundle in a writable folder can be replaced`() {
        assertNull(MacBundle(Path.of("/Applications/Recita.app")).replaceBlocker { true })
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = MAC_PATHS)
    fun `detection keeps the executable name for the self-test`() {
        assertEquals("recita", MacBundle.detect("/Applications/Recita.app/Contents/MacOS/recita", mac)?.executableName)
        assertEquals("other", MacBundle.detect("/Applications/Recita.app/Contents/MacOS/other", mac)?.executableName)
    }

    @Test
    fun `looks bundled catches paths detection rejected`() {
        assertTrue(MacBundle.looksBundled("/Applications/Recita.app/Contents/MacOS/sub/recita"))
        assertTrue(MacBundle.looksBundled("Recita.app/Contents/MacOS/recita"))
        assertFalse(MacBundle.looksBundled("/usr/local/bin/recita"))
        assertFalse(MacBundle.looksBundled(null))
    }

    // -- seed decision -------------------------------------------------------------------------

    private val v1 = AppVersion(1, 0, 0)
    private val v2 = AppVersion(1, 0, 1)

    @Test
    fun `seed decision table`() {
        fun d(seedPresent: Boolean, seed: AppVersion?, installedPresent: Boolean, installed: AppVersion?) =
            SeedDecision.decide(seedPresent, seed, installedPresent, installed)

        assertEquals(SeedAction.INSTALL_MISSING, d(true, v1, false, null), "missing install")
        assertEquals(SeedAction.INSTALL_MISSING, d(true, null, false, null), "missing install, unreadable seed version")
        assertEquals(SeedAction.UPGRADE, d(true, v2, true, v1), "seed newer")
        assertEquals(SeedAction.KEEP, d(true, v1, true, v1), "equal")
        assertEquals(SeedAction.KEEP, d(true, v1, true, v2), "installed newer: never downgrade")
        assertEquals(SeedAction.KEEP, d(true, v2, true, null), "installed version malformed: keep")
        assertEquals(SeedAction.KEEP, d(true, null, true, v1), "seed version malformed: keep")
        assertEquals(SeedAction.KEEP, d(false, null, false, null), "no seed at all")
    }
}
