package org.example.updater

import java.nio.file.Files
import java.nio.file.Path

fun interface AppLauncher {
    /** Starts the app. Must return immediately without waiting for the app process to exit
     * (§9 pt 3: "launch ... and exit"). */
    fun launch(layout: InstallLayout)
}

/**
 * Launches `runtime/bin/java -jar app/app.jar` (`javaw.exe` on Windows) (§9 pt 3, the bundled jlink JRE). Falls back to
 * the updater's own JVM's `java` binary when `runtime/` is absent — the dev/unpackaged layout,
 * since packaging the bundled runtime is out of scope for this change (§9 packaging is a
 * separate concern).
 */
class ProcessAppLauncher(private val log: UpdaterLog) : AppLauncher {

    override fun launch(layout: InstallLayout) {
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val javaExecutable = resolveJavaExecutable(layout.runtimeDir, isWindows, System.getProperty("java.home"), log)
        val appJar = layout.appDir.resolve("app.jar")
        log.info("Launching $javaExecutable -jar $appJar")
        start(listOf(javaExecutable.toString(), "-jar", appJar.toString()), layout.installDir)
    }

    companion object {
        /** Starts [command] in [workingDir] with output discarded. Deliberately not waiting on the
         * process — the updater's job ends here (§9 pt 3). */
        fun start(command: List<String>, workingDir: Path) {
            ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }

        /** Pure path-selection logic, factored out so it's unit-testable without spawning a
         * process. [javaHome] is nullable because in a GraalVM native image — which is how this
         * updater actually ships (§9) — there is no `java.home` system property at all. */
        fun resolveJavaExecutable(runtimeDir: Path, isWindows: Boolean, javaHome: String?, log: UpdaterLog? = null): Path {
            // On Windows prefer javaw.exe (no console window); java.exe if the runtime lacks it.
            val binName = if (isWindows) "javaw.exe" else "java"
            val bundled = runtimeDir.resolve("bin").resolve(binName)
            if (Files.isRegularFile(bundled)) return bundled
            if (isWindows) {
                val console = runtimeDir.resolve("bin").resolve("java.exe")
                if (Files.isRegularFile(console)) return console
            }
            if (javaHome == null) {
                // Native image with no bundled runtime/ — a half-assembled install. Nothing better
                // to point at than PATH, which ProcessBuilder resolves; if that misses too, the
                // launch fails loudly rather than NPE-ing here.
                log?.warn("Bundled runtime not found at $bundled and no java.home (native image); trying PATH")
                return Path.of(binName)
            }
            log?.warn("Bundled runtime not found at $bundled; falling back to current JVM's java")
            return Path.of(javaHome, "bin", binName)
        }
    }
}
