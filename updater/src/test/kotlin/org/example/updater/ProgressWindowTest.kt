package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText

/**
 * [ProcessProgressWindow] without a display: pure command/java-resolution logic, extraction, the
 * writer queue against scripted [Process]es (throttling, a hung child, a dead child), and one real
 * headless JVM running the jar embedded by the build.
 */
class ProgressWindowTest {

    // -- scripted processes ------------------------------------------------------------------

    /** A [Process] whose stdin is [stdin]; it "exits" when stdin is closed or it is destroyed. */
    private open class ScriptedProcess : Process() {
        val exited = CountDownLatch(1)
        @Volatile var destroyedForcibly = false
        val written = ByteArrayOutputStream()
        val lines: List<String> get() = synchronized(written) { written.toString(Charsets.US_ASCII).lines().filter { it.isNotEmpty() } }
        @Volatile var stdinClosed = false

        open val stdin: OutputStream = object : OutputStream() {
            override fun write(b: Int) = synchronized(written) { written.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) = synchronized(written) { written.write(b, off, len) }
            override fun close() {
                stdinClosed = true
                exited.countDown() // The child sees end of input and exits.
            }
        }

        override fun getOutputStream(): OutputStream = stdin
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int { exited.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)
        override fun exitValue(): Int = if (exited.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() { exited.countDown() }
        override fun destroyForcibly(): Process { destroyedForcibly = true; exited.countDown(); return this }
    }

    /** A child that never reads: every write blocks until the process is killed, then fails. */
    private class HungProcess : ScriptedProcess() {
        override val stdin: OutputStream = object : OutputStream() {
            override fun write(b: Int) = block()
            override fun write(b: ByteArray, off: Int, len: Int) = block()
            private fun block() {
                exited.await()
                throw IOException("Broken pipe")
            }
        }
    }

    /** A child that has died: every write fails at once. */
    private class DeadProcess : ScriptedProcess() {
        var writeAttempts = 0
        override val stdin: OutputStream = object : OutputStream() {
            override fun write(b: Int) { writeAttempts++; throw IOException("Broken pipe") }
            override fun write(b: ByteArray, off: Int, len: Int) { writeAttempts++; throw IOException("Broken pipe") }
        }
    }

    private class Clock(var nanos: Long = 0) {
        fun advanceMs(ms: Long) { nanos += ms * 1_000_000 }
    }

    private fun window(
        root: Path,
        process: Process = ScriptedProcess(),
        java: Path? = root.resolve("runtime/bin/java"),
        clock: Clock = Clock(),
        started: MutableList<List<String>> = mutableListOf(),
        closeTimeout: Duration = Duration.ofSeconds(3),
        killTimeout: Duration = Duration.ofSeconds(2),
        javaRoot: Path? = null,
        log: UpdaterLog = UpdaterLog(root.resolve("updater.log")),
    ) = ProcessProgressWindow(
        layout = InstallLayout(root),
        log = log,
        locateJava = { java },
        javaRoot = javaRoot,
        isMac = false,
        jarBytes = { "fake-jar".toByteArray() },
        starter = { command, _ -> started += command; process },
        nanoTime = { clock.nanos },
        closeTimeout = closeTimeout,
        killTimeout = killTimeout,
    )

    // -- command line and java resolution ----------------------------------------------------

    @Test
    fun `the command keeps the JVM small and passes the show delay`() {
        val command = ProcessProgressWindow.command(Path.of("/i/runtime/bin/java"), Path.of("/i/updater-ui.jar"), isMac = false, dockIcon = null)
        assertEquals(
            listOf(
                Path.of("/i/runtime/bin/java").toString(), "-Xmx48m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                "-jar", Path.of("/i/updater-ui.jar").toString(), "--show-delay-ms=400",
            ),
            command,
        )
    }

    @Test
    fun `on macOS the Dock shows Recita, with the bundle icon when there is one`() {
        val java = Path.of("/A/Recita.app/Contents/runtime/bin/java")
        val icon = Path.of("/A/Recita.app/Contents/Resources/sami.icns")
        val withIcon = ProcessProgressWindow.command(java, Path.of("/s/updater-ui.jar"), isMac = true, dockIcon = icon)
        assertEquals(
            listOf("-Xdock:name=Recita", "-Xdock:icon=$icon", "-Dapple.awt.application.name=Recita"),
            withIcon.subList(4, 7),
        )
        assertEquals(listOf("-jar", Path.of("/s/updater-ui.jar").toString(), "--show-delay-ms=400"), withIcon.takeLast(3))

        val noIcon = ProcessProgressWindow.command(java, Path.of("/s/updater-ui.jar"), isMac = true, dockIcon = null)
        assertTrue(noIcon.none { it.startsWith("-Xdock:icon") })
        assertTrue("-Xdock:name=Recita" in noIcon)
    }

    @Test
    fun `the production constructor passes the bundle icon only when it exists`(@TempDir root: Path) {
        val bundle = MacBundle(root.resolve("Recita.app"))
        Files.createDirectories(bundle.javaExecutable.parent)
        Files.writeString(bundle.javaExecutable, "")
        Files.createDirectories(root.resolve("support"))
        val started = mutableListOf<List<String>>()
        // Same wiring as the public constructor, observed through the command.
        ProcessProgressWindow(
            layout = InstallLayout(root.resolve("support")),
            log = UpdaterLog(root.resolve("updater.log")),
            locateJava = { ProcessProgressWindow.locateJava(root.resolve("support/runtime"), bundle, isWindows = false) },
            isMac = true,
            dockIcon = bundle.icon.takeIf { Files.isRegularFile(it) },
            jarBytes = { "jar".toByteArray() },
            starter = { command, _ -> started += command; ScriptedProcess() },
        ).apply { downloading("2.0.0"); close() }
        val command = started.single()
        assertEquals(bundle.javaExecutable.toString(), command.first())
        assertTrue(command.none { it.startsWith("-Xdock:icon") }, "no icon file, no -Xdock:icon")
    }

    @Test
    fun `java is the bundled runtime only, javaw on Windows, never PATH`(@TempDir root: Path) {
        val runtime = root.resolve("runtime")
        val bin = runtime.resolve("bin")
        Files.createDirectories(bin)

        assertNull(ProcessProgressWindow.locateJava(runtime, null, isWindows = false), "no runtime: no window, no PATH fallback")
        assertNull(ProcessProgressWindow.locateJava(runtime, null, isWindows = true))

        Files.writeString(bin.resolve("java.exe"), "")
        assertNull(ProcessProgressWindow.locateJava(runtime, null, isWindows = true), "java.exe would open a console window")
        Files.writeString(bin.resolve("javaw.exe"), "")
        assertEquals(bin.resolve("javaw.exe"), ProcessProgressWindow.locateJava(runtime, null, isWindows = true))

        Files.writeString(bin.resolve("java"), "")
        assertEquals(bin.resolve("java"), ProcessProgressWindow.locateJava(runtime, null, isWindows = false))
    }

    @Test
    fun `bundle mode uses the bundle's runtime, not the support dir's`(@TempDir root: Path) {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        val supportRuntime = root.resolve("support/runtime")
        Files.createDirectories(supportRuntime.resolve("bin"))
        Files.writeString(supportRuntime.resolve("bin/java"), "")

        assertNull(ProcessProgressWindow.locateJava(supportRuntime, bundle, isWindows = false), "the bundle has no runtime")
        Files.createDirectories(bundle.javaExecutable.parent)
        Files.writeString(bundle.javaExecutable, "")
        assertEquals(bundle.javaExecutable, ProcessProgressWindow.locateJava(supportRuntime, bundle, isWindows = false))
    }

    @Test
    fun `without a runtime nothing is started and every call is harmless`(@TempDir root: Path) {
        val progress = ProcessProgressWindow(
            layout = InstallLayout(root),
            log = UpdaterLog(root.resolve("updater.log")),
            locateJava = { null },
            isMac = false,
            starter = { _, _ -> fail("nothing may be started without a runtime") },
        )

        progress.downloading("2.0.0")
        progress.downloaded(0.5)
        progress.verifying()
        progress.installing()
        progress.beforeSwap(listOf(root.resolve("runtime")))
        progress.close()

        assertFalse(Files.exists(root.resolve(ProcessProgressWindow.JAR_NAME)), "not even extracted")
        assertTrue(root.resolve("updater.log").readText().contains("No bundled Java runtime"))
    }

    @Test
    fun `a start failure means no window, not a failure`(@TempDir root: Path) {
        val progress = ProcessProgressWindow(
            layout = InstallLayout(root),
            log = UpdaterLog(root.resolve("updater.log")),
            locateJava = { root.resolve("runtime/bin/java") },
            isMac = false,
            jarBytes = { "jar".toByteArray() },
            starter = { _, _ -> throw IOException("error=13, Permission denied") },
        )

        progress.downloading("2.0.0")
        progress.downloaded(1.0)
        progress.close()

        assertTrue(root.resolve("updater.log").readText().contains("Cannot start the progress window"))
    }

    @Test
    fun `nothing starts before downloading`(@TempDir root: Path) {
        val started = mutableListOf<List<String>>()
        val progress = window(root, started = started)

        progress.downloaded(0.5)
        progress.verifying()
        progress.installing()
        progress.close()
        progress.downloading("2.0.0") // after close: a window never starts again in this run

        assertTrue(started.isEmpty())
    }

    // -- extraction --------------------------------------------------------------------------

    @Test
    fun `the jar is extracted once and rewritten only when its bytes change`(@TempDir root: Path) {
        var bytes = "version-1".toByteArray()
        val progress = ProcessProgressWindow(
            layout = InstallLayout(root),
            log = UpdaterLog(root.resolve("updater.log")),
            locateJava = { null },
            isMac = false,
            jarBytes = { bytes },
        )
        val jar = root.resolve(ProcessProgressWindow.JAR_NAME)

        assertEquals(jar, progress.extractJar())
        assertEquals("version-1", jar.readText())
        val old = FileTime.fromMillis(1_000_000_000_000)
        Files.setLastModifiedTime(jar, old)

        progress.extractJar()
        assertEquals(old, Files.getLastModifiedTime(jar), "identical bytes are not rewritten")

        bytes = "version-2".toByteArray()
        progress.extractJar()
        assertEquals("version-2", jar.readText())
        assertFalse(Files.exists(root.resolve("${ProcessProgressWindow.JAR_NAME}.tmp")), "no temp file left behind")
    }

    @Test
    fun `a build without the embedded jar shows no window`(@TempDir root: Path) {
        val started = mutableListOf<List<String>>()
        val progress = ProcessProgressWindow(
            layout = InstallLayout(root),
            log = UpdaterLog(root.resolve("updater.log")),
            locateJava = { root.resolve("runtime/bin/java") },
            isMac = false,
            jarBytes = { null },
            starter = { command, _ -> started += command; ScriptedProcess() },
        )

        progress.downloading("2.0.0")
        progress.close()

        assertTrue(started.isEmpty())
        assertTrue(root.resolve("updater.log").readText().contains("Cannot extract the progress window"))
    }

    @Test
    fun `the embedded jar is on the classpath where the native image expects it`() {
        val bytes = ProcessProgressWindow::class.java.getResourceAsStream(ProcessProgressWindow.RESOURCE)?.use { it.readAllBytes() }
        assertNotNull(bytes, "updater/build.gradle.kts must copy :updater-ui's jar to ${ProcessProgressWindow.RESOURCE}")
        val metadata = ProcessProgressWindow::class.java
            .getResourceAsStream("/META-INF/native-image/org.example/updater/reachability-metadata.json")
            ?.use { it.readAllBytes().toString(Charsets.UTF_8) }
        assertNotNull(metadata)
        assertTrue(metadata!!.contains(ProcessProgressWindow.RESOURCE.removePrefix("/")), "the native image must include the jar")
    }

    // -- the protocol and the writer queue ---------------------------------------------------

    @Test
    @Timeout(10)
    fun `progress is throttled to one per interval and sent only when the permille changes`(@TempDir root: Path) {
        val process = ScriptedProcess()
        val clock = Clock()
        val progress = window(root, process = process, clock = clock)

        progress.downloading("2.0.0")
        progress.downloaded(0.0101)                    // t=0: first value always goes out -> 10
        clock.advanceMs(50); progress.downloaded(0.02) // too soon: dropped
        clock.advanceMs(100); progress.downloaded(0.03) // t=150 -> 30
        clock.advanceMs(200); progress.downloaded(0.0305) // same permille: dropped
        clock.advanceMs(10); progress.downloaded(1.0)  // too soon, but the final value always goes out
        progress.downloaded(1.0)                        // unchanged: dropped
        progress.verifying()
        progress.downloaded(1.0)                        // after VERIFYING the bar must turn determinate again
        progress.installing()
        progress.close()

        assertEquals(
            listOf("DOWNLOADING 2.0.0", "PROGRESS 10", "PROGRESS 30", "PROGRESS 1000", "VERIFYING", "PROGRESS 1000", "INSTALLING", "CLOSE"),
            process.lines,
        )
        assertTrue(process.stdinClosed, "close() ends the child's input")
        assertFalse(process.destroyedForcibly, "a child that exits on CLOSE is not killed")
    }

    @Test
    fun `a release from the server cannot inject a command`(@TempDir root: Path) {
        val process = ScriptedProcess()
        val progress = window(root, process = process)

        progress.downloading("2.0.0\nCLOSE ")
        progress.close()

        assertEquals(listOf("DOWNLOADING 2.0.0CLOSE", "CLOSE"), process.lines)
    }

    @Test
    @Timeout(20)
    fun `a hung window never blocks the download thread and is killed on close`(@TempDir root: Path) {
        val process = HungProcess()
        val clock = Clock()
        val progress = window(root, process = process, clock = clock, closeTimeout = Duration.ofMillis(300), killTimeout = Duration.ofMillis(300))

        progress.downloading("2.0.0")
        val started = System.nanoTime()
        for (i in 1..2000) {
            clock.advanceMs(150)
            progress.downloaded(i / 2000.0)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 5_000, "2000 progress calls against a hung child took $elapsedMs ms")

        progress.close()

        assertTrue(process.destroyedForcibly, "a child that ignores CLOSE is killed")
        val log = root.resolve("updater.log").readText()
        assertTrue(log.contains("not reading its input"), "the full queue is logged once")
        assertEquals(1, Regex("not reading its input").findAll(log).count())
        assertTrue(log.contains("killing it"))
    }

    @Test
    @Timeout(10)
    fun `a dead window is written to once, then left alone`(@TempDir root: Path) {
        val process = DeadProcess()
        val clock = Clock()
        val progress = window(root, process = process, clock = clock, closeTimeout = Duration.ofMillis(200), killTimeout = Duration.ofMillis(200))

        progress.downloading("2.0.0")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!root.resolve("updater.log").readText().contains("stopped reading") && System.nanoTime() < deadline) Thread.sleep(10)
        repeat(50) { clock.advanceMs(200); progress.downloaded(it / 50.0) }
        progress.installing()
        progress.close()

        assertEquals(1, process.writeAttempts, "the first write error marks the window dead")
        assertTrue(root.resolve("updater.log").readText().contains("stopped reading"))
    }

    @Test
    @Timeout(10)
    fun `beforeSwap closes the window only when its java is being replaced`(@TempDir root: Path) {
        val process = ScriptedProcess()
        val progress = window(root, process = process, java = root.resolve("runtime/bin/java"))
        progress.downloading("2.0.0")

        progress.beforeSwap(listOf(root.resolve("app"), root.resolve("native/ffmpeg/linux-x86_64")))
        assertFalse(process.stdinClosed, "swapping app/ and ffmpeg leaves the window alone")

        progress.beforeSwap(listOf(root.resolve("app"), root.resolve("runtime")))
        assertTrue(process.stdinClosed, "a runtime swap closes it first")
        assertEquals(listOf("DOWNLOADING 2.0.0", "CLOSE"), process.lines)
    }

    @Test
    @Timeout(10)
    fun `beforeSwap also closes the window for a target inside its runtime`(@TempDir root: Path) {
        val process = ScriptedProcess()
        val progress = window(root, process = process, java = root.resolve("runtime/bin/java"), javaRoot = root.resolve("runtime"))
        progress.downloading("2.0.0")

        progress.beforeSwap(listOf(root.resolve("runtime-extras"), root.resolve("app")))
        assertFalse(process.stdinClosed, "a sibling merely sharing a name prefix does not overlap")

        progress.beforeSwap(listOf(root.resolve("runtime/lib")))
        assertTrue(process.stdinClosed, "a component inside the runtime changes files the window has open")
    }

    @Test
    @Timeout(10)
    fun `beforeSwap of the macOS bundle closes a window running on the bundle's runtime`(@TempDir root: Path) {
        val bundle = MacBundle(root.resolve("Applications/Recita.app"))
        val process = ScriptedProcess()
        val progress = window(root, process = process, java = bundle.javaExecutable, javaRoot = bundle.root)
        progress.downloading("2.0.0")

        progress.beforeSwap(listOf(root.resolve("support/app")))
        assertFalse(process.stdinClosed, "an app-only update keeps the window")

        progress.beforeSwap(listOf(bundle.root, root.resolve("support/app")))
        assertTrue(process.stdinClosed)
    }

    @Test
    @Timeout(10)
    fun `a log that cannot be written never stops the window from starting or being killed`(@TempDir root: Path) {
        // A directory where the log file should be: every UpdaterLog write throws.
        val brokenLog = UpdaterLog(Files.createDirectories(root.resolve("log-is-a-directory")))
        val process = HungProcess()
        val progress = window(
            root, process = process, log = brokenLog,
            closeTimeout = Duration.ofMillis(200), killTimeout = Duration.ofMillis(200),
        )

        progress.downloading("2.0.0")
        repeat(100) { progress.installing() } // fills the queue: the "dropping" warning fails to log too
        progress.close()

        assertTrue(process.destroyedForcibly, "the failing 'did not exit' log line must not skip the kill")
    }

    @Test
    @Timeout(10)
    fun `close is idempotent`(@TempDir root: Path) {
        val process = ScriptedProcess()
        val progress = window(root, process = process)
        progress.downloading("2.0.0")

        progress.close()
        progress.close()
        progress.downloaded(0.7)

        assertEquals(listOf("DOWNLOADING 2.0.0", "CLOSE"), process.lines)
    }

    // -- a real headless JVM on the embedded jar ---------------------------------------------

    private fun currentJava(): Path {
        val command = ProcessHandle.current().info().command().orElse(null)
        assumeTrue(command != null, "the test JVM's executable is not known on this platform")
        return Path.of(command!!)
    }

    /** CLOSE must lead to a clean exit, not a kill; the generous timeout leaves room for slow CI
     * machines (Windows Defender scanning a fresh JVM). */
    private fun realWindow(root: Path, java: Path, onStart: (Process) -> Unit) = ProcessProgressWindow(
        layout = InstallLayout(root),
        log = UpdaterLog(root.resolve("updater.log")),
        locateJava = { java },
        isMac = MacBundle.isMac(System.getProperty("os.name")),
        starter = { command, dir ->
            ProcessBuilder(command).directory(dir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start().also(onStart)
        },
        closeTimeout = Duration.ofSeconds(20),
        // Headless: the window cannot appear, the stdin contract must hold regardless.
        extraJvmArgs = listOf("-Djava.awt.headless=true"),
    )

    @Test
    @Timeout(60)
    fun `a real window process exits promptly after CLOSE`(@TempDir root: Path) {
        val java = currentJava()
        var child: Process? = null
        val progress = realWindow(root, java) { child = it }

        progress.downloading("2.0.0")
        progress.downloaded(0.5)
        progress.verifying()
        progress.installing()
        val process = started(child)
        assertTrue(Files.isRegularFile(root.resolve(ProcessProgressWindow.JAR_NAME)), "extracted from the embedded resource")

        val started = System.nanoTime()
        progress.close()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertFalse(process.isAlive)
        assertEquals(0, process.exitValue(), "a clean exit, not e.g. 'Unable to access jarfile'")
        assertTrue(elapsedMs < 20_000, "close took $elapsedMs ms")
        val log = root.resolve("updater.log").readText()
        assertTrue(log.contains("Progress window closed"), "it exited by itself, it was not killed:\n$log")
    }

    @Test
    @Timeout(60)
    fun `a real window process exits at end of input`(@TempDir root: Path) {
        val java = currentJava()
        val jar = realWindow(root, java) {}.extractJar()
        val process = ProcessBuilder(java.toString(), "-Djava.awt.headless=true", "-jar", jar.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        process.outputStream.use { it.write("DOWNLOADING 2.0.0\nPROGRESS 500\nnonsense\n".toByteArray()) }

        // Loose bound: the JVM may still be starting when the input ends (slow CI machines).
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "no exit after end of input")
        assertEquals(0, process.exitValue())
    }

    @Test
    @Timeout(60)
    fun `beforeSwap of the runtime closes a real window process`(@TempDir root: Path) {
        val java = currentJava()
        var child: Process? = null
        val progress = realWindow(root, java) { child = it }
        progress.downloading("2.0.0")
        val process = started(child)

        // The window runs on <java.home>/bin/java: pretend <java.home> is the runtime being swapped.
        progress.beforeSwap(listOf(java.parent.parent))

        assertFalse(process.isAlive)
    }

    private fun started(child: Process?): Process = child ?: fail("the window process was not started")
}
