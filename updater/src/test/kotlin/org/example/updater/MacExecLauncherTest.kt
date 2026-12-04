package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** execv itself only exists in a macOS native image; here only the fallback logic is tested. */
class MacExecLauncherTest {

    private fun fixture(root: Path): Pair<MacBundle, InstallLayout> {
        val bundle = MacBundle(root.resolve("Recita.app"))
        Files.createDirectories(bundle.javaExecutable.parent)
        Files.writeString(bundle.javaExecutable, "")
        return bundle to InstallLayout(root.resolve("support"))
    }

    @Test
    fun `a failed execv falls back to a child process with the same command and cwd`(@TempDir root: Path) {
        val (bundle, layout) = fixture(root)
        var execCall: Pair<Path, List<String>>? = null
        var spawnCall: Pair<List<String>, Path>? = null

        MacExecLauncher(
            bundle, UpdaterLog(root.resolve("log")),
            nativeExec = { dir, cmd -> execCall = dir to cmd; "execv returned -1" },
            spawn = { cmd, dir -> spawnCall = cmd to dir },
        ).launch(layout)

        val expected = bundle.launchCommand(layout.installDir)
        assertEquals(layout.installDir to expected, execCall)
        assertEquals(expected to layout.installDir, spawnCall)
    }

    @Test
    fun `a throwing execv still launches`(@TempDir root: Path) {
        val (bundle, layout) = fixture(root)
        var spawned = 0
        MacExecLauncher(
            bundle, UpdaterLog(root.resolve("log")),
            nativeExec = { _, _ -> throw UnsatisfiedLinkError("no execv") },
            spawn = { _, _ -> spawned++ },
        ).launch(layout)
        assertEquals(1, spawned)
    }

    @Test
    fun `outside a native image it spawns directly`(@TempDir root: Path) {
        val (bundle, layout) = fixture(root)
        var spawnCall: List<String>? = null
        MacExecLauncher(bundle, UpdaterLog(root.resolve("log")), nativeExec = null, spawn = { cmd, _ -> spawnCall = cmd }).launch(layout)
        assertEquals(bundle.javaExecutable.toString(), spawnCall?.first())
    }

    @Test
    fun `the default native exec is off on a plain JVM`() {
        assertNull(MacExecLauncher.defaultNativeExec())
    }
}
