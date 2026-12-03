package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class UpdaterConfigTest {

    @Test
    fun `endpoint CLI arg wins over the properties file`(@TempDir tempDir: Path) {
        Files.writeString(tempDir.resolve("updater.properties"), "endpoint=http://from-file/api/version/latest\n")

        val endpoint = UpdaterConfig.resolveEndpoint(tempDir, arrayOf("--endpoint=http://from-cli/api/version/latest"))

        assertEquals("http://from-cli/api/version/latest", endpoint)
    }

    @Test
    fun `endpoint falls back to updater-properties beside the install dir`(@TempDir tempDir: Path) {
        Files.writeString(tempDir.resolve("updater.properties"), "endpoint=http://from-file/api/version/latest\n")

        val endpoint = UpdaterConfig.resolveEndpoint(tempDir, emptyArray())

        assertEquals("http://from-file/api/version/latest", endpoint)
    }

    @Test
    fun `endpoint is null when neither source is present`(@TempDir tempDir: Path) {
        val endpoint = UpdaterConfig.resolveEndpoint(tempDir, emptyArray())

        assertNull(endpoint)
    }

    @Test
    fun `install dir defaults to the working directory`() {
        val resolved = UpdaterConfig.resolveInstallDir(emptyArray())

        assertEquals(Path.of("").toAbsolutePath(), resolved)
    }

    @Test
    fun `install dir arg overrides the default`(@TempDir tempDir: Path) {
        val resolved = UpdaterConfig.resolveInstallDir(arrayOf("--install-dir=${tempDir}"))

        assertEquals(tempDir, resolved)
    }

    // -- macOS bundle mode ---------------------------------------------------------------------

    private fun bundleIn(root: Path, endpoint: String?): MacBundle {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        Files.createDirectories(bundle.resources)
        if (endpoint != null) Files.writeString(bundle.propertiesFile, "endpoint=$endpoint\n")
        return bundle
    }

    @Test
    fun `bundle mode installs into Application Support`(@TempDir tempDir: Path) {
        val bundle = bundleIn(tempDir, null)
        val home = tempDir.resolve("home")

        assertEquals(
            home.resolve("Library/Application Support/Recita"),
            UpdaterConfig.resolveInstallDir(emptyArray(), bundle, home),
        )
        assertEquals(tempDir, UpdaterConfig.resolveInstallDir(arrayOf("--install-dir=$tempDir"), bundle, home), "CLI wins")
    }

    @Test
    fun `bundle mode reads the endpoint from the bundle, not the install dir`(@TempDir tempDir: Path) {
        val bundle = bundleIn(tempDir, "http://from-bundle/api/version/latest")
        val install = Files.createDirectories(tempDir.resolve("support"))
        Files.writeString(install.resolve("updater.properties"), "endpoint=http://from-install-dir\n")

        assertEquals("http://from-bundle/api/version/latest", UpdaterConfig.resolveEndpoint(install, emptyArray(), bundle))
        assertEquals("http://cli", UpdaterConfig.resolveEndpoint(install, arrayOf("--endpoint=http://cli"), bundle), "CLI wins")
        assertNull(UpdaterConfig.resolveEndpoint(install, emptyArray(), bundleIn(tempDir.resolve("other"), null)))
    }

    @Test
    fun `post bundle swap flag is recognised`() {
        assertEquals(true, UpdaterConfig.isPostBundleSwap(arrayOf("--post-bundle-swap")))
        assertEquals(false, UpdaterConfig.isPostBundleSwap(emptyArray()))
    }
}
