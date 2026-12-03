package org.example.updater

import org.example.updater.model.InstalledState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

/** Seeding against a fake bundle and support dir under `@TempDir`. */
class BundleSeederTest {

    private class Fixture(root: Path) {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        val layout = InstallLayout(root.resolve("support"))
        val log = UpdaterLog(root.resolve("updater.log"))
        val store = InstalledStateStore(layout.stateFile, log)
        val seeder = BundleSeeder(bundle, layout, Replacer(log), store, log)

        init {
            Files.createDirectories(layout.installDir)
        }

        fun seed(version: String, jar: String = "seed-jar", ledger: String? = null) {
            Files.createDirectories(bundle.seedAppDir)
            Files.writeString(bundle.seedAppDir.resolve("app.jar"), jar)
            Files.writeString(bundle.seedVersionFile, """{"version":1,"appVersion":"$version"}""")
            if (ledger != null) Files.writeString(bundle.seedLedgerFile, ledger)
        }

        fun installed(version: String?, jar: String = "installed-jar", rawVersionJson: String? = null) {
            Files.createDirectories(layout.appDir)
            Files.writeString(layout.appDir.resolve("app.jar"), jar)
            val json = rawVersionJson ?: version?.let { """{"version":1,"appVersion":"$it"}""" }
            if (json != null) Files.writeString(layout.versionFile, json)
        }

        fun jar() = layout.appDir.resolve("app.jar").readText()
    }

    private val seedLedger = """{"version":1,"release":"1.0.3","components":{
        "app":{"target":"app","checksum":"seed-app-sum","installedAt":"2026-01-01T00:00:00Z"},
        "bundle":{"target":"@bundle","version":"bv2"}}}"""

    @Test
    fun `a missing install is seeded with its ledger`(@TempDir root: Path) {
        val f = Fixture(root)
        f.seed("1.0.3", ledger = seedLedger)

        assertEquals(SeedAction.INSTALL_MISSING, f.seeder.seedIfNeeded())

        assertEquals("seed-jar", f.jar())
        val ledger = f.store.load()
        assertEquals("1.0.3", ledger.release)
        assertEquals("seed-app-sum", ledger.checksumOf("app"))
        assertEquals("bv2", ledger.versionOf("bundle"))
        assertFalse(Files.exists(f.layout.backupDir))
        assertFalse(Files.exists(f.layout.installDir.resolve("app.seeding")))
    }

    @Test
    fun `an older install is upgraded from a newer seed`(@TempDir root: Path) {
        val f = Fixture(root)
        f.installed("1.0.2")
        f.store.save(InstalledState(release = "1.0.2").withComponent("app", "app", "old-sum", "t"))
        f.seed("1.0.3", ledger = seedLedger)

        assertEquals(SeedAction.UPGRADE, f.seeder.seedIfNeeded())

        assertEquals("seed-jar", f.jar())
        assertEquals("1.0.3", f.store.load().release)
        assertEquals("seed-app-sum", f.store.load().checksumOf("app"))
        assertFalse(Files.exists(f.layout.backupDir), "the replaced app is not kept")
    }

    @Test
    fun `an equal install is left alone`(@TempDir root: Path) {
        val f = Fixture(root)
        f.installed("1.0.3")
        f.store.save(InstalledState(release = "1.0.3").withComponent("app", "app", "updated-sum", "t"))
        f.seed("1.0.3", ledger = seedLedger)

        assertEquals(SeedAction.KEEP, f.seeder.seedIfNeeded())

        assertEquals("installed-jar", f.jar())
        assertEquals("updated-sum", f.store.load().checksumOf("app"), "the app entry is only taken when the app was seeded")
    }

    @Test
    fun `a newer install is never downgraded and its release is not moved back`(@TempDir root: Path) {
        val f = Fixture(root)
        f.installed("1.0.5")
        f.store.save(InstalledState(release = "1.0.5").withComponent("app", "app", "newer-sum", "t"))
        f.seed("1.0.3", ledger = seedLedger)

        assertEquals(SeedAction.KEEP, f.seeder.seedIfNeeded())

        assertEquals("installed-jar", f.jar())
        val ledger = f.store.load()
        assertEquals("1.0.5", ledger.release)
        assertEquals("newer-sum", ledger.checksumOf("app"))
    }

    @Test
    fun `a malformed installed version json is kept`(@TempDir root: Path) {
        val f = Fixture(root)
        f.installed(null, rawVersionJson = "{not json")
        f.seed("9.9.9")

        assertEquals(SeedAction.KEEP, f.seeder.seedIfNeeded())
        assertEquals("installed-jar", f.jar())
    }

    @Test
    fun `a malformed seed version json never replaces an install`(@TempDir root: Path) {
        val f = Fixture(root)
        f.installed("1.0.0")
        f.seed("1.0.3")
        Files.writeString(f.bundle.seedVersionFile, """{"version":1,"appVersion":"v1.0.3"}""")

        assertEquals(SeedAction.KEEP, f.seeder.seedIfNeeded())
        assertEquals("installed-jar", f.jar())
    }

    @Test
    fun `an install dir without app jar counts as missing`(@TempDir root: Path) {
        val f = Fixture(root)
        Files.createDirectories(f.layout.appDir)
        Files.writeString(f.layout.versionFile, """{"version":1,"appVersion":"9.0.0"}""")
        f.seed("1.0.3")

        assertEquals(SeedAction.INSTALL_MISSING, f.seeder.seedIfNeeded())
        assertEquals("seed-jar", f.jar())
    }

    @Test
    fun `no seed in the bundle does nothing`(@TempDir root: Path) {
        val f = Fixture(root)
        assertEquals(SeedAction.KEEP, f.seeder.seedIfNeeded())
        assertFalse(Files.exists(f.layout.appDir))
    }

    @Test
    fun `the bundle entry follows the running bundle even when the app is kept`(@TempDir root: Path) {
        val f = Fixture(root)
        f.installed("1.0.3")
        f.store.save(
            InstalledState(release = "1.0.3")
                .withComponent("app", "app", "s", "t")
                .withComponent("bundle", "@bundle", "zip-sum", "t", version = "bv-other"),
        )
        f.seed("1.0.3", ledger = seedLedger)

        f.seeder.seedIfNeeded()

        assertEquals("bv2", f.store.load().versionOf("bundle"))
    }

    // -- pure merge ----------------------------------------------------------------------------

    @Test
    fun `merge keeps a matching bundle entry untouched`() {
        val current = InstalledState(release = "1.0.3").withComponent("bundle", "@bundle", "zip-sum", "t", "bv2")
        val seed = InstalledState(release = "1.0.3").withComponent("bundle", "@bundle", "", "", "bv2")
        assertEquals(current, SeedLedgerMerge.merge(current, seed, seededApp = false, at = "now"))
    }

    @Test
    fun `merge ignores seed entries for components seeding does not install`() {
        val seed = InstalledState(release = "1.0.3").withComponent("ffmpeg", "native/ffmpeg/x", "s", "t")
        val merged = SeedLedgerMerge.merge(InstalledState(), seed, seededApp = true, at = "now")
        assertNull(merged.checksumOf("ffmpeg"))
        assertEquals("1.0.3", merged.release)
    }

    @Test
    fun `merge forgets a stale app entry when the seed has none`() {
        val current = InstalledState(release = "1.0.0").withComponent("app", "app", "old", "t")
        val merged = SeedLedgerMerge.merge(current, InstalledState(release = "1.0.3"), seededApp = true, at = "now")
        assertNull(merged.checksumOf("app"))
    }
}
