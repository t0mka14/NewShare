package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ComponentTargetTest {

    @Test
    fun `ordinary targets resolve inside the install dir`(@TempDir install: Path) {
        assertEquals(install.resolve("app"), ComponentTarget.resolve(install, "app"))
        assertEquals(install.resolve("native/ffmpeg/linux-x86_64"), ComponentTarget.resolve(install, "native/ffmpeg/linux-x86_64"))
    }

    @Test
    fun `escaping and forbidden targets are rejected`(@TempDir install: Path) {
        listOf("../escape", "/etc", "data", "data/x", "installed.json", "a/../b", "", " ").forEach {
            assertNull(ComponentTarget.resolve(install, it), it)
        }
    }

    @Test
    fun `the updater's own lock and progress window files are never targets`(@TempDir install: Path) {
        listOf("updater.lock", "updater-ui.jar", "updater-ui.jar.tmp", "x/updater-ui.jar").forEach {
            assertNull(ComponentTarget.resolve(install, it), it)
        }
    }

    @Test
    fun `bundle target resolves to the bundle root in bundle mode`(@TempDir tmp: Path) {
        val install = Files.createDirectories(tmp.resolve("support"))
        val bundleRoot = tmp.resolve("Applications/Recita.app")
        assertEquals(bundleRoot, ComponentTarget.resolve(install, "@bundle", bundleRoot))
    }

    @Test
    fun `bundle target is rejected outside bundle mode`(@TempDir install: Path) {
        assertNull(ComponentTarget.resolve(install, "@bundle"))
        assertNull(ComponentTarget.resolve(install, "@bundle", null))
    }

    @Test
    fun `other at-targets are reserved and rejected even in bundle mode`(@TempDir tmp: Path) {
        val bundleRoot = tmp.resolve("Recita.app")
        listOf("@bundle/Contents", "@bundle/../x", "@Bundle", "@home", "@", "@bundle ").forEach {
            assertNull(ComponentTarget.resolve(tmp, it, bundleRoot), it)
            assertNull(ComponentTarget.resolve(tmp, it), it)
        }
    }

    @Test
    fun `bundle mode does not loosen the rules for ordinary targets`(@TempDir tmp: Path) {
        val bundleRoot = tmp.resolve("Recita.app")
        assertNull(ComponentTarget.resolve(tmp.resolve("support"), "../Recita.app", bundleRoot))
        assertNull(ComponentTarget.resolve(tmp, "data", bundleRoot))
    }
}
