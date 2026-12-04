package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * The real installer's decisions, with ditto/codesign/open/self-test replaced by a scripted
 * [CommandRunner]. Whether the real tools behave as scripted can only be checked on a Mac.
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
        val selfTest: () -> CommandResult = { CommandResult(0, "") },
        /** Written to each extracted app's `Contents/Resources/seed/installed.json` when non-null. */
        val seedLedger: String? = null,
    ) : CommandRunner {
        val calls = mutableListOf<List<String>>()
        val timeouts = mutableListOf<Duration>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            calls += command
            timeouts += timeout
            return when {
                command[0] == DittoBundleInstaller.DITTO -> {
                    val dest = Path.of(command.last())
                    if (dittoExit == 0) apps.forEach { app ->
                        Files.createDirectories(dest.resolve(app).resolve("Contents"))
                        if (app !in noPlist) Files.writeString(dest.resolve(app).resolve("Contents/Info.plist"), "<plist/>")
                        if (seedLedger != null) {
                            val seed = Files.createDirectories(dest.resolve(app).resolve("Contents/Resources/seed"))
                            Files.writeString(seed.resolve("installed.json"), seedLedger)
                        }
                    }
                    CommandResult(dittoExit, if (dittoExit == 0) "" else "ditto: boom")
                }
                command[0] == DittoBundleInstaller.CODESIGN && command[1] == "--verify" ->
                    CommandResult(verifyExit, if (verifyExit == 0) "" else "invalid signature")
                command[0] == DittoBundleInstaller.CODESIGN && command[1] == "-dv" -> {
                    // Keys use '/'; normalise so the fake matches on Windows too.
                    val path = command.last().replace('\\', '/')
                    signatures.entries.firstOrNull { path.endsWith(it.key) }?.value ?: CommandResult(0, adHoc)
                }
                command[0] == DittoBundleInstaller.OPEN -> CommandResult(openExit, "")
                command.getOrNull(1) == Bootstrap.SELF_TEST_ARG -> selfTest()
                else -> error("unexpected command $command")
            }
        }

        fun codesignCalled() = calls.any { it[0] == DittoBundleInstaller.CODESIGN }
        fun selfTestCalled() = calls.any { it.getOrNull(1) == Bootstrap.SELF_TEST_ARG }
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

    private fun staged(result: BundlePrepareResult): Path = (result as BundlePrepareResult.Staged).app

    @Test
    fun `parses the team identifier from codesign -dv`() {
        assertEquals("ABCDE12345", DittoBundleInstaller.parseTeamIdentifier(team("ABCDE12345").stderr))
        assertNull(DittoBundleInstaller.parseTeamIdentifier(adHoc))
        assertNull(DittoBundleInstaller.parseTeamIdentifier(""))
    }

    @Test
    fun `an ad-hoc current bundle only needs a valid signature and a passing self-test`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(signatures = mapOf(".staging/Recita.app" to team("OTHER")))
        val app = staged(installer(root, runner).prepare(payload, bundle, null))

        assertEquals(bundle.staging.resolve("Recita.app"), app)
        assertEquals(listOf(DittoBundleInstaller.DITTO, "-x", "-k", payload.toString(), bundle.staging.toString()), runner.calls[0])
        assertTrue(runner.calls.any { it == listOf(DittoBundleInstaller.CODESIGN, "--verify", "--deep", "--strict", app.toString()) })
        assertEquals(listOf(app.resolve("Contents/MacOS/recita").toString(), "--self-test"), runner.calls.last())
        assertEquals(Duration.ofSeconds(60), runner.timeouts.last())
    }

    @Test
    fun `the self-test runs the bundle's own executable name`(@TempDir root: Path) {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"), executableName = "launcher")
        Files.createDirectories(bundle.contents)
        val payload = root.resolve("bundle.zip").also { Files.writeString(it, "zip") }
        val runner = ScriptedRunner()
        val app = staged(installer(root, runner).prepare(payload, bundle, null))
        assertEquals(app.resolve("Contents/MacOS/launcher").toString(), runner.calls.last()[0])
    }

    @Test
    fun `an unsigned current bundle only needs a valid signature`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to unsigned))
        assertInstanceOf(BundlePrepareResult.Staged::class.java, installer(root, runner).prepare(payload, bundle, null))
    }

    @Test
    fun `a developer-id current bundle accepts the same team`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val same = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to team("TEAM1"), ".staging/Recita.app" to team("TEAM1")))
        assertInstanceOf(BundlePrepareResult.Staged::class.java, installer(root, same).prepare(payload, bundle, null))
    }

    @Test
    fun `a developer-id current bundle rejects another team`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val other = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to team("TEAM1"), ".staging/Recita.app" to team("TEAM2")))
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, other).prepare(payload, bundle, null))
        assertFalse(other.selfTestCalled(), "a bundle from another team is never executed")
    }

    @Test
    fun `a developer-id current bundle rejects an ad-hoc one`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val adHocNew = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to team("TEAM1")))
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, adHocNew).prepare(payload, bundle, null))
    }

    @Test
    fun `an unreadable current signature is a local failure`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(signatures = mapOf("Applications/Recita.app" to CommandResult(1, "some other error")))
        assertInstanceOf(BundlePrepareResult.Failed::class.java, installer(root, runner).prepare(payload, bundle, null))
    }

    @Test
    fun `a failing codesign verify is rejected before anything is executed`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(verifyExit = 1)
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
        assertFalse(runner.selfTestCalled())
    }

    @Test
    fun `a failing self-test is rejected`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(selfTest = { CommandResult(134, "") })
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
    }

    @Test
    fun `a self-test that times out is rejected`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(selfTest = { throw IOException("timed out after 60s") })
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
    }

    @Test
    fun `a zip without any app is rejected without running codesign`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(apps = emptyList())
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
        assertFalse(runner.codesignCalled())
    }

    @Test
    fun `a zip with two apps is rejected without running codesign`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(apps = listOf("A.app", "B.app"))
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
        assertFalse(runner.codesignCalled())
    }

    @Test
    fun `an app without Info plist is rejected without running codesign`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(noPlist = setOf("Recita.app"))
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
        assertFalse(runner.codesignCalled())
    }

    @Test
    fun `a zip ditto cannot extract is rejected without running codesign`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(dittoExit = 1)
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, null))
        assertFalse(runner.codesignCalled())
    }

    // -- the seed ledger inside the new bundle must agree with the release (no re-seed loop) ------

    private fun seedWithBundle(version: String) =
        """{"release":"1.0.3","components":{"bundle":{"target":"@bundle","version":"$version"}}}"""

    @Test
    fun `a seed ledger naming the release's bundle version is accepted`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(seedLedger = seedWithBundle("bv2"))
        assertInstanceOf(BundlePrepareResult.Staged::class.java, installer(root, runner).prepare(payload, bundle, "bv2"))
    }

    @Test
    fun `a seed ledger naming another bundle version is rejected before anything runs`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(seedLedger = seedWithBundle("bv-other"))
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, "bv2"))
        assertFalse(runner.codesignCalled())
        assertFalse(runner.selfTestCalled())
    }

    @Test
    fun `a seed bundle entry without a version is rejected`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(seedLedger = """{"components":{"bundle":{"target":"@bundle"}}}""")
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, "bv2"))
    }

    @Test
    fun `an unparseable seed ledger is rejected`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(seedLedger = "{nope")
        assertInstanceOf(BundlePrepareResult.Rejected::class.java, installer(root, runner).prepare(payload, bundle, "bv2"))
    }

    @Test
    fun `no seed ledger, or no bundle entry in it, cannot loop and is accepted`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        assertInstanceOf(BundlePrepareResult.Staged::class.java, installer(root, ScriptedRunner()).prepare(payload, bundle, "bv2"))
        val appOnly = ScriptedRunner(seedLedger = """{"components":{"app":{"target":"app","checksum":"s"}}}""")
        assertInstanceOf(BundlePrepareResult.Staged::class.java, installer(root, appOnly).prepare(payload, bundle, "bv2"))
    }

    @Test
    fun `without an expected version the seed ledger is not checked`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val runner = ScriptedRunner(seedLedger = seedWithBundle("anything"))
        assertInstanceOf(BundlePrepareResult.Staged::class.java, installer(root, runner).prepare(payload, bundle, null))
    }

    @Test
    fun `prepare never throws, whatever the runner throws`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val throwing = object : CommandRunner {
            override fun run(command: List<String>, timeout: Duration): CommandResult =
                throw UncheckedIOException(IOException("listing failed"))
        }
        assertInstanceOf(BundlePrepareResult.Failed::class.java, installer(root, throwing).prepare(payload, bundle, null))
        val runtime = object : CommandRunner {
            override fun run(command: List<String>, timeout: Duration): CommandResult = throw IllegalStateException("boom")
        }
        assertInstanceOf(BundlePrepareResult.Failed::class.java, installer(root, runtime).prepare(payload, bundle, null))
    }

    @Test
    fun `a staged app with a different name is installed under the current name`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val inst = installer(root, ScriptedRunner(apps = listOf("Recita Pilot.app")))
        val app = staged(inst.prepare(payload, bundle, null))
        Files.move(bundle.root, bundle.backup)

        inst.install(app, bundle)

        assertTrue(Files.isRegularFile(bundle.contents.resolve("Info.plist")))
        assertFalse(Files.exists(bundle.staging))
    }

    @Test
    fun `install refuses to overwrite an existing bundle`(@TempDir root: Path) {
        val (bundle, payload) = setup(root)
        val inst = installer(root, ScriptedRunner())
        val app = staged(inst.prepare(payload, bundle, null))
        assertThrows(IOException::class.java) { inst.install(app, bundle) }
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

    // -- the real process runner (POSIX tools; Linux is fine) -------------------------------------

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "POSIX sleep; the runner is used only on macOS")
    fun `the process runner kills a command that exceeds its timeout`() {
        val started = System.nanoTime()
        assertThrows(IOException::class.java) {
            ProcessCommandRunner().run(listOf("sleep", "30"), Duration.ofMillis(500))
        }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(elapsed < Duration.ofSeconds(10), "took $elapsed")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "POSIX sh; the runner is used only on macOS")
    fun `the process runner returns exit code and stderr, draining stdout`() {
        val result = ProcessCommandRunner().run(
            listOf("sh", "-c", "head -c 200000 /dev/zero; echo oops >&2; exit 3"),
            Duration.ofSeconds(20),
        )
        assertEquals(3, result.exitCode)
        assertEquals("oops", result.stderr.trim())
    }
}
