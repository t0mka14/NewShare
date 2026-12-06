package org.example.updater

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The production [UpdateProgress]: a small Swing window in a **separate process** on the
 * install's bundled JRE, driven over its stdin (`:updater-ui`, `ProgressUiMain`).
 *
 * Why a process: the updater is a GraalVM native image, and AWT inside the image would need
 * tracing metadata, extra shared libraries and fonts without a `java.home` — and on Windows and
 * Linux the updater binary is never replaced, so a bug there would be permanent. The jlink
 * runtime already ships `java.desktop`, and the window is a few kilobytes of Java.
 *
 * **Lifecycle.** Nothing starts until [downloading]. Then:
 * 1. *Java*: in macOS bundle mode the bundle's own `Contents/runtime/bin/java`; otherwise
 *    `runtime/bin/javaw.exe` on Windows (never `java.exe`, which would open a console window) or
 *    `runtime/bin/java`. No PATH or `java.home` fallback: an install without its runtime simply
 *    gets no window, and the update proceeds unchanged ([locateJava]).
 * 2. *Jar*: embedded in this binary as [RESOURCE] and extracted to `<install_dir>/updater-ui.jar`
 *    ([JAR_NAME]) — outside `app/`, `runtime/` and the staging dir, so no swap or clean-up touches
 *    it. Written through a temp file and a rename, and only when the bytes differ ([extractJar]).
 * 3. *Process*: [command], working directory the install dir, stdout/stderr discarded. The
 *    window appears only after `--show-delay-ms`, so a quick update never flashes it up.
 *
 * **The download thread never blocks on the window.** [downloaded] runs on the downloading thread
 * ([DownloadListener]'s contract: cheap, non-blocking). A pipe write blocks once the OS pipe
 * buffer is full, which happens as soon as the child stops reading (hung, or stopped in a
 * debugger). So no caller writes to the pipe: every command is [BlockingQueue.offer]ed — which
 * never blocks — into a small bounded queue, and one daemon writer thread does the actual writes.
 * If the child hangs, only the writer thread blocks; the queue fills and further commands are
 * dropped (logged once). `PROGRESS` is throttled to one per [progressInterval], and only sent when
 * the permille value changes, so a live window never comes near filling the queue.
 *
 * **Failures degrade to "no window", never to a failed update.** A missing runtime or resource,
 * a failed extraction or start, and the first write error (the child died: `Broken pipe`) each
 * mark the window dead with one log line; every later call is a no-op.
 *
 * **[close]**: queue `CLOSE` and the end-of-stream marker (the writer then closes stdin), wait up
 * to [closeTimeout] for the process to exit, otherwise `destroyForcibly` and wait up to
 * [killTimeout]; once the process is gone, close our end of its stdin too. Waiting for the exit is
 * what releases the child's handles on `runtime/` before a Windows runtime swap ([beforeSwap]),
 * and closing the pipe keeps its descriptor from crossing the macOS `execv` hand-off. Idempotent;
 * no window ever starts again in this run.
 *
 * **Logging never decides anything.** [UpdaterLog] can throw (disk full, permissions); every log
 * call here goes through [info]/[warn], which swallow that, so a failing log can neither skip the
 * kill in [close] nor leave a started process without its writer thread.
 *
 * **SIGPIPE.** A write to a pipe whose reader has died raises SIGPIPE on Linux and macOS, whose
 * default action kills the writer. HotSpot and the GraalVM native image both catch SIGPIPE with a
 * handler that does nothing (see the note at [writeLoop]), so a dead child surfaces as an
 * `IOException` on the writer thread instead.
 *
 * Thread-safety: [downloaded] may run on the download thread while the other calls run on the
 * updater's thread; shared state is guarded by [lock]. [close] waits outside the lock.
 */
class ProcessProgressWindow(
    private val layout: InstallLayout,
    private val log: UpdaterLog,
    /** The bundled JRE's java to run the window on, or null for no window. */
    private val locateJava: () -> Path?,
    /**
     * The directory tree the window's java belongs to: `runtime/`, or the whole `.app` in macOS
     * bundle mode. [beforeSwap] closes the window when a swap target overlaps it. Null: the java
     * home (the java's grandparent), which is what tests use.
     */
    private val javaRoot: Path? = null,
    /** macOS: `-Xdock`/`apple.awt` options. */
    private val isMac: Boolean,
    /** macOS: the Dock icon (`-Xdock:icon`), if one is available. */
    private val dockIcon: Path? = null,
    /** The embedded `:updater-ui` jar, or null if this binary lacks it. */
    private val jarBytes: () -> ByteArray? = ::embeddedJar,
    /** Starts the process: `(command, workingDir) -> Process`. Replaced in tests. */
    private val starter: (List<String>, Path) -> Process = ::startDiscardingOutput,
    private val nanoTime: () -> Long = System::nanoTime,
    private val progressInterval: Duration = Duration.ofMillis(100),
    private val closeTimeout: Duration = Duration.ofSeconds(3),
    private val killTimeout: Duration = Duration.ofSeconds(2),
    private val showDelayMs: Long = DEFAULT_SHOW_DELAY_MS,
    /** Extra JVM options before `-jar` (tests: `-Djava.awt.headless=true`). */
    private val extraJvmArgs: List<String> = emptyList(),
) : UpdateProgress {

    /** The production wiring for [layout] (and the running [bundle] in macOS bundle mode). */
    constructor(
        layout: InstallLayout,
        bundle: MacBundle?,
        log: UpdaterLog,
        osName: String? = System.getProperty("os.name"),
    ) : this(
        layout = layout,
        log = log,
        locateJava = { locateJava(layout.runtimeDir, bundle, isWindows(osName)) },
        javaRoot = bundle?.root ?: layout.runtimeDir,
        isMac = bundle != null || MacBundle.isMac(osName),
        dockIcon = bundle?.icon?.takeIf { Files.isRegularFile(it) },
    )

    private sealed interface State {
        /** Nothing started yet; [downloading] may start the window. */
        data object Idle : State

        /** The window process runs and [queue] feeds its writer thread. */
        class Running(val process: Process, val java: Path, val queue: BlockingQueue<String>) : State {
            /** Set by the writer thread on its first write error: the child is gone or broken. */
            @Volatile var dead = false
            @Volatile var droppedLogged = false
        }

        /** Closed, or never startable. Terminal for this run. */
        data object Done : State
    }

    private val lock = Any()
    private var state: State = State.Idle
    private var lastPermille = -1
    private var lastProgressAt = 0L

    override fun downloading(release: String) {
        synchronized(lock) {
            if (state == State.Idle) state = start() ?: State.Done
            val clean = sanitizeRelease(release)
            if (clean.isNotEmpty()) send("$DOWNLOADING $clean")
            lastPermille = -1
        }
    }

    override fun downloaded(fraction: Double) {
        val permille = if (fraction.isNaN()) 0 else (fraction.coerceIn(0.0, 1.0) * 1000).toInt()
        synchronized(lock) {
            if (state !is State.Running) return
            if (permille == lastPermille) return
            val now = nanoTime()
            // The final 1000 always goes through, so the bar never stops just short of full.
            if (lastPermille >= 0 && permille < 1000 && now - lastProgressAt < progressInterval.toNanos()) return
            lastPermille = permille
            lastProgressAt = now
            send("$PROGRESS $permille")
        }
    }

    override fun verifying() = synchronized(lock) {
        send(VERIFYING)
        // The next PROGRESS must go out even if its value is unchanged: it turns the bar back
        // to determinate (the window treats PROGRESS as "downloading again").
        lastPermille = -1
    }

    override fun installing() = synchronized(lock) {
        send(INSTALLING)
        lastPermille = -1
    }

    /**
     * Closes the window when any target overlaps its java's tree ([javaRoot]) in either direction:
     * a target containing the runtime (`@bundle`, or `runtime` itself) or one inside it (a
     * hypothetical `runtime/lib` component) both change files the window has open. An app-only or
     * ffmpeg-only update leaves the window up.
     */
    override fun beforeSwap(targets: List<Path>) {
        val java = synchronized(lock) { (state as? State.Running)?.java } ?: return
        val root = (javaRoot ?: java.parent?.parent ?: java).toAbsolutePath().normalize()
        val hit = targets.firstOrNull {
            val target = it.toAbsolutePath().normalize()
            target.startsWith(root) || root.startsWith(target)
        } ?: return
        info("Closing the progress window: $hit is about to be replaced and overlaps its runtime $root")
        close()
    }

    override fun close() {
        val running = synchronized(lock) {
            val current = state
            state = State.Done
            current as? State.Running
        } ?: return
        // offer, not put: with a hung child the queue may be full, and close() must not block.
        running.queue.offer(CLOSE)
        running.queue.offer(END_OF_STREAM)
        val process = running.process
        if (waitFor(process, closeTimeout)) {
            info("Progress window closed")
        } else {
            warn("Progress window did not exit within ${closeTimeout.toMillis()} ms; killing it")
            runCatching { process.destroyForcibly() }
            if (waitFor(process, killTimeout)) {
                info("Progress window killed")
            } else {
                // A runtime swap may now fail on Windows (open files) and roll back; nothing else to do.
                warn("Progress window still running ${killTimeout.toMillis()} ms after being killed")
            }
        }
        // Descriptor hygiene before a macOS execv: normally the writer (or the JDK's reaper) has
        // closed it already. Only once the child is gone — while it lives, a writer blocked in
        // write() holds the stream's lock and close() would block with it; once it is dead that
        // write fails at once and releases the lock.
        if (!runCatching { process.isAlive }.getOrDefault(true)) runCatching { process.outputStream.close() }
    }

    /** Queues [line] for the writer thread; never blocks. Caller holds [lock]. */
    private fun send(line: String) {
        val running = state as? State.Running ?: return
        if (running.dead) return
        if (!running.queue.offer(line) && !running.droppedLogged) {
            running.droppedLogged = true
            warn("Progress window is not reading its input; dropping progress updates")
        }
    }

    /** Starts the window process, or returns null (logged) when there is to be no window. */
    private fun start(): State.Running? {
        val java = runCatching { locateJava() }.getOrNull()
        if (java == null) {
            info("No bundled Java runtime for the progress window; updating without one")
            return null
        }
        val jar = try {
            extractJar()
        } catch (e: Exception) {
            warn("Cannot extract the progress window (${e.describe()}); updating without one")
            return null
        }
        val command = command(java, jar, isMac, dockIcon, extraJvmArgs, showDelayMs)
        val process = try {
            starter(command, layout.installDir)
        } catch (e: Exception) {
            warn("Cannot start the progress window with $java (${e.describe()}); updating without one")
            return null
        }
        // From here on a process exists: anything that goes wrong must not leave it running
        // without the writer thread that will eventually close its stdin.
        return try {
            val running = State.Running(process, java, ArrayBlockingQueue(QUEUE_CAPACITY))
            Thread({ writeLoop(running) }, "progress-window-writer").apply {
                isDaemon = true
                start()
            }
            info("Started the progress window on $java")
            running
        } catch (t: Throwable) {
            runCatching { process.destroyForcibly() }
            warn("Cannot drive the progress window (${t.describe()}); updating without one")
            null
        }
    }

    /**
     * The writer thread: the only place that touches the child's stdin. Ends at [END_OF_STREAM]
     * (closing stdin, which the window reads as end of input) or at the first write error.
     *
     * Usually the JDK notices a dead child first: its process reaper closes this stream, and the
     * next write fails with `IOException: Stream closed`. A write racing the child's death instead
     * gets EPIPE plus a SIGPIPE signal. HotSpot catches SIGPIPE with a no-op handler; so does the
     * GraalVM 25 native image. Verified on the Linux image: `/proc/<pid>/status` shows SIGPIPE in
     * `SigCgt` (not `SigIgn`), and `kill -PIPE` sent three times mid-download leaves the updater
     * running to a completed update, as does `kill -9` of the window. No
     * `@CFunction signal(SIGPIPE, SIG_IGN)` is therefore needed. macOS uses the same SubstrateVM
     * POSIX signal code, but that is unverified: it is on the Mac checklist.
     */
    private fun writeLoop(running: State.Running) {
        val out = running.process.outputStream
        try {
            while (true) {
                val line = running.queue.take()
                if (line === END_OF_STREAM) break
                out.write("$line\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        } catch (e: IOException) {
            running.dead = true
            info("Progress window stopped reading (${e.describe()}); continuing without it")
        } catch (e: InterruptedException) {
            running.dead = true
        } finally {
            runCatching { out.close() }
        }
    }

    /**
     * Writes the embedded jar to `<install_dir>/updater-ui.jar` unless that file already holds
     * exactly these bytes. Temp file + rename, so a crash never leaves a torn jar under the real
     * name. If the rename fails but an older jar is present (Windows: a leftover window from a
     * killed updater still has it open), that one is used — the protocol tolerates unknown lines
     * in both directions.
     */
    internal fun extractJar(): Path {
        val bytes = jarBytes() ?: throw IOException("the progress window is not embedded in this build")
        val target = layout.installDir.resolve(JAR_NAME)
        if (Files.isRegularFile(target) && Files.size(target) == bytes.size.toLong() &&
            Files.readAllBytes(target).contentEquals(bytes)
        ) {
            return target
        }
        val temp = target.resolveSibling("$JAR_NAME.tmp")
        try {
            Files.write(temp, bytes)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(temp) }
            if (Files.isRegularFile(target)) {
                warn("Cannot update $target (${e.describe()}); using the existing copy")
                return target
            }
            throw e
        }
        return target
    }

    /** [UpdaterLog.info] that never throws (see the class comment). */
    private fun info(message: String) {
        runCatching { log.info(message) }
    }

    /** [UpdaterLog.warn] that never throws (see the class comment). */
    private fun warn(message: String) {
        runCatching { log.warn(message) }
    }

    private fun waitFor(process: Process, timeout: Duration): Boolean = try {
        process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (e: Exception) {
        false
    }

    companion object {
        /** Where `:updater`'s build puts the `:updater-ui` jar (see updater/build.gradle.kts). */
        const val RESOURCE = "/org/example/updater/ui/progress-ui.jar"

        /** The extracted jar, directly in the install dir. */
        const val JAR_NAME = "updater-ui.jar"

        const val DEFAULT_SHOW_DELAY_MS = 400L

        /** Commands are tiny and PROGRESS is throttled to ten a second: 64 lines is seconds of
         * backlog, enough for any live window; only a hung one ever fills it. */
        private const val QUEUE_CAPACITY = 64

        // The protocol (ProgressCommand in :updater-ui).
        internal const val DOWNLOADING = "DOWNLOADING"
        internal const val PROGRESS = "PROGRESS"
        internal const val VERIFYING = "VERIFYING"
        internal const val INSTALLING = "INSTALLING"
        internal const val CLOSE = "CLOSE"

        /** Queue sentinel: close stdin and stop. Compared by identity, never written. */
        private val END_OF_STREAM = String(charArrayOf('\u0000'))

        /**
         * The window's command line. The JVM options keep a throwaway Swing process small and
         * quick to start: a 48 MB heap cap, the serial collector (no GC threads), C1 only. On
         * macOS the Dock shows "Recita" (and the bundle's icon when there is one) instead of
         * "java" and the coffee cup.
         */
        fun command(
            java: Path,
            jar: Path,
            isMac: Boolean,
            dockIcon: Path?,
            extraJvmArgs: List<String> = emptyList(),
            showDelayMs: Long = DEFAULT_SHOW_DELAY_MS,
        ): List<String> = buildList {
            add(java.toString())
            add("-Xmx48m")
            add("-XX:+UseSerialGC")
            add("-XX:TieredStopAtLevel=1")
            if (isMac) {
                add("-Xdock:name=${MacBundle.APP_NAME}")
                if (dockIcon != null) add("-Xdock:icon=$dockIcon")
                add("-Dapple.awt.application.name=${MacBundle.APP_NAME}")
            }
            addAll(extraJvmArgs)
            add("-jar")
            add(jar.toString())
            add("--show-delay-ms=$showDelayMs")
        }

        /**
         * The bundled JRE's launcher, or null. Bundle mode: the bundle's own runtime (the support
         * dir has none). Otherwise `runtime/bin/javaw.exe` on Windows — `java.exe` is deliberately
         * not accepted, it would open a console window next to the progress window — or
         * `runtime/bin/java`. Never PATH and never `java.home`: a window is not worth running on
         * an unknown JVM, and the update does not need it.
         */
        fun locateJava(
            runtimeDir: Path,
            bundle: MacBundle?,
            isWindows: Boolean,
            isRegularFile: (Path) -> Boolean = Files::isRegularFile,
        ): Path? {
            val candidate = when {
                bundle != null -> bundle.javaExecutable
                isWindows -> runtimeDir.resolve("bin").resolve("javaw.exe")
                else -> runtimeDir.resolve("bin").resolve("java")
            }
            return candidate.takeIf(isRegularFile)
        }

        /** The release as one safe protocol token: printable ASCII without spaces, at most 64 chars.
         * It comes from the server; a newline in it must not be able to inject a command. */
        internal fun sanitizeRelease(release: String): String =
            release.filter { it in '!'..'~' }.take(64)

        internal fun isWindows(osName: String?): Boolean = osName.orEmpty().lowercase().contains("win")

        private fun embeddedJar(): ByteArray? =
            ProcessProgressWindow::class.java.getResourceAsStream(RESOURCE)?.use { it.readAllBytes() }

        private fun startDiscardingOutput(command: List<String>, workingDir: Path): Process =
            ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
    }
}
