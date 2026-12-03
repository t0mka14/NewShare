package org.example.updater

import kotlinx.serialization.json.Json
import org.example.updater.model.InstalledState
import org.example.updater.model.UpdateMarker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** installed.json and update_pending.json written before component versions existed must still load. */
class LedgerJsonCompatibilityTest {

    @Test
    fun `an installed json without versions loads with null versions`(@TempDir dir: Path) {
        val file = dir.resolve("installed.json")
        Files.writeString(
            file,
            """{"version":1,"release":"1.0.2","components":{"app":{"target":"app","checksum":"abc","installedAt":"2026-01-01T00:00:00Z"}},"failedReleases":[]}""",
        )
        val state = InstalledStateStore(file, UpdaterLog(dir.resolve("log"))).load()
        assertEquals("1.0.2", state.release)
        assertEquals("abc", state.checksumOf("app"))
        assertNull(state.versionOf("app"))
    }

    @Test
    fun `a version round-trips and an absent one is not written`(@TempDir dir: Path) {
        val file = dir.resolve("installed.json")
        val store = InstalledStateStore(file, UpdaterLog(dir.resolve("log")))
        store.save(
            InstalledState(release = "1.0.3")
                .withComponent("app", "app", "c1", "t")
                .withComponent("bundle", "@bundle", "c2", "t", version = "3f9a1c2e"),
        )
        val text = Files.readString(file)
        assertEquals(1, Regex("\"version\": \"3f9a1c2e\"").findAll(text).count(), text)
        val loaded = store.load()
        assertEquals("3f9a1c2e", loaded.versionOf("bundle"))
        assertNull(loaded.versionOf("app"))
    }

    @Test
    fun `a seed ledger entry may omit checksum and installedAt`() {
        val state = Json { ignoreUnknownKeys = true }.decodeFromString(
            InstalledState.serializer(),
            """{"release":"1.0.3","components":{"bundle":{"target":"@bundle","version":"3f9a1c2e"}}}""",
        )
        assertEquals("", state.checksumOf("bundle"))
        assertEquals("3f9a1c2e", state.versionOf("bundle"))
    }

    @Test
    fun `a version-2 marker without previousVersion loads`() {
        val marker = Json { ignoreUnknownKeys = true }.decodeFromString(
            UpdateMarker.serializer(),
            """{"version":2,"release":"2.0.0","appliedAt":"x","components":[{"id":"app","target":"app","previousChecksum":"old"}]}""",
        )
        val c = marker.components.single()
        assertNull(c.previousVersion)
        assertTrue(c.wasInstalled)
    }

    @Test
    fun `a marked component with neither checksum nor version was not installed`() {
        val c = org.example.updater.model.MarkedComponent("ffmpeg", "native/ffmpeg/x")
        assertFalse(c.wasInstalled)
    }
}
