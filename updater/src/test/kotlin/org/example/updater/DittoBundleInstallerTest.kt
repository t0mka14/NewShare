package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The real installer's decisions, with ditto/codesign/open replaced by a scripted [CommandRunner].
 * Whether the real tools behave as scripted can only be checked on a Mac.
 */
class DittoBundleInstallerTest {

    /** "ditto" creates [apps] (each with Info.plist unless listed in [noPlist]); codesign answers per path. */
    private class ScriptedRunner(
        val apps: List<String> = listOf("Recita.app"),
        val noPlist: Set<String> = emptySet(),
        val dittoExit: Int = 0,
        val verifyExit: Int = 0,
        val signatures: Map<String, CommandResult> = emptyMap(),
        val openExit: Int = 0,
    ) : CommandRunner {
        val calls = mutableListOf<List<String>>()

        override fun run(command: List<String>): CommandResult {
            calls += command
            return when {
                command[0] == DittoBundleInstaller.DITTO -> {
                    val dest = Path.of(command.last())
                    if (dittoExit == 0) apps.forEach { app ->
                        Files.createDirectories(dest.resolve(app).resolve("Contents"))
                        if (app !in noPlist) Files.writeString(dest.resolve(app).resolve("Contents/Info.plist"), "<plist/>")
                    }
                    CommandResult(dittoExit, if (dittoExit == 0) "" else "ditto: boom")
                }
                command[0] == DittoBundleInstaller.CODESIGN && command[1] == "--verify" ->
                    CommandResult(verifyExit, if (verifyExit == 0) "" else "invalid signature")
                command[0] == DittoBundleInstaller.CODESIGN && command[1] == "-dv" -> {
                    val path = command.last()
                    signatures.entries.firstOrNull { path.endsWith(it.key) }?.value
                        ?: CommandResult(0, adHoc)
                }
                command[0] == DittoBundleInstaller.OPEN -> CommandResult(openExit, "")
                else -> error("unexpected command $command")
            }
        }
    }

    companion object {
        val adHoc = "Executable=/x\nIdentifier=cz.cvut.recita\nSignature=adhoc\nTeamIdentifier=not set\n"
        fun team(id: String) = CommandResult(0, "Executable=/x\nAuthority=Developer ID Application: X ($id)\nTeamIdentifier=$id\n")
        val unsigned = CommandResult(1, "/Applications/Recita.app: code object is not signed at all\n")
    }

    private fun setup(root: Path): Pair<MacBundle, Path> {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        Files.createDirectories(bundle.contents)
        val payload = root.resolve("bundle.zip")
        Files.writeString(payload, "zip")
        return bundle to payload
    }

    private fun installer(root: Path, runner: CommandRunner) = DittoBundleInstaller(UpdaterLog(root.resolve("log")), runner)

    @Test
    fun `parses the team identifier from codesign -dv`() {
        assertEquals("ABCDE12345", DittoBundleInstaller.parseTeamIdentifier(team("ABCDE12345").stderr))
        assertNull(DittoBundleInstaller.parseTeamIdentifier(adHoc))
        assertNull(DittoBundleInstaller.parseTeamIdentifier(""))
    }

    @Test
    fun `an ad-hoc current bundle only needs a valid signature`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(signatures = mapOf(".staging/Recita.app" to team("OTHER")))
        val staged = installer(root, runner).prepare(payload, bundle)

        assertEquals(bundle.staging.resolve("Recita.app"), staged)
        assertEquals(listOf(DittoBundleInstaller.DITTO, "-x", "-k", payload.toString(), bundle.staging.toString()), runner.calls[0])
        assertTrue(runner.calls.any { it == listOf(DittoBundleInstaller.CODESIGN, "--verify", "--deep", "--strict", staged.toString()) })
    }

    @Test
    fun `an unsigned current bundle only needs a valid signature`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to unsigned))
        assertNotNull(installer(root, runner).prepare(payload, bundle))
    }

    @Test
    fun `a developer-id current bundle requires the same team`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val same = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to team("TEAM1"), ".staging/Recita.app" to team("TEAM1")))
        assertNotNull(installer(root, same).prepare(payload, bundle))

        val other = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to team("TEAM1"), ".staging/Recita.app" to team("TEAM2")))
        assertNull(installer(root, other).prepare(payload, bundle))

        val adHocNew = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to team("TEAM1")))
        assertNull(installer(root, adHocNew).prepare(payload, bundle), "a signed install must not accept an ad-hoc bundle")
    }

    @Test
    fun `an unreadable current signature fails closed`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to CommandResult(1, "some other error")))
        assertNull(installer(root, runner).prepare(payload, bundle))
    }

    @Test
    fun `a failing codesign verify is rejected`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        assertNull(installer(root, ScriptedRunner(verifyExit = 1)).prepare(payload, bundle))
    }

    @Test
    fun `the zip must hold exactly one app with an Info plist`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        assertNull(installer(root, ScriptedRunner(apps = emptyList())).prepare(payload, bundle))
        assertNull(installer(root, ScriptedRunner(apps = listOf("A.app", "B.app"))).prepare(payload, bundle))
        assertNull(installer(root, ScriptedRunner(noPlist = setOf("Recita.app"))).prepare(payload, bundle))
        assertNull(installer(root, ScriptedRunner(dittoExit = 1)).prepare(payload, bundle))
    }

    @Test
    fun `a staged app with a different name is installed under the current name`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val inst = installer(root, ScriptedRunner(apps = listOf("Recita Pilot.app")))
        val staged = inst.prepare(payload, bundle)!!
        Files.move(bundle.root, bundle.backup)

        inst.install(staged, bundle)

        assertTrue(Files.isRegularFile(bundle.contents.resolve("Info.plist")))
        assertFalse(Files.exists(bundle.staging))
    }

    @Test
    fun `install refuses to overwrite an existing bundle`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val inst = installer(root, ScriptedRunner())
        val staged = inst.prepare(payload, bundle)!!
        assertThrows(IOException::class.java) { inst.install(staged, bundle) }
    }

    @Test
    fun `relaunch opens a new instance of the bundle with the arguments`(@TempDir root: Path) {
        val (bundle, _) = setup(root)
        val runner = ScriptedRunner()
        assertTrue(installer(root, runner).relaunch(bundle, listOf("--post-bundle-swap")))
        assertEquals(listOf(DittoBundleInstaller.OPEN, "-n", bundle.root.toString(), "--args", "--post-bundle-swap"), runner.calls.last())

        assertTrue(installer(root, runner).relaunch(bundle, emptyList()))
        assertEquals(listOf(DittoBundleInstaller.OPEN, "-n", bundle.root.toString()), runner.calls.last())

        assertFalse(installer(root, ScriptedRunner(openExit = 1)).relaunch(bundle, emptyList()))
    }
}
