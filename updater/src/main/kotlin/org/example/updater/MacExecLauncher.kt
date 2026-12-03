package org.example.updater

import java.nio.file.Files
import java.nio.file.Path

/**
 * Bundle-mode [AppLauncher]: `chdir(installDir)` + `execv(<bundle>/Contents/runtime/bin/java, ...)`,
 * so java *replaces* this process and inherits the bundle's identity — the Dock shows Recita and
 * the TCC microphone/camera prompts name Recita, not "java". The working directory is the install
 * dir (`~/Library/Application Support/Recita`) because the app derives `data/`, logs, the update
 * marker and the ffmpeg fallback from `user.dir`.
 *
 * execv is only attempted inside a native image on macOS ([nativeExec] returns null otherwise). If
 * it is not attempted, or it returns (= failed), the same command is started as a child process
 * ([spawn]) with the same working directory: a launch must always happen.
 */
class MacExecLauncher(
    private val bundle: MacBundle,
    private val log: UpdaterLog,
    private val nativeExec: ((Path, List<String>) -> String?)? = defaultNativeExec(),
    private val spawn: (List<String>, Path) -> Unit = ProcessAppLauncher::start,
    private val javaHome: String? = System.getProperty("java.home"),
) : AppLauncher {

    override fun launch(layout: InstallLayout) {
        val java = if (Files.isRegularFile(bundle.javaExecutable)) {
            bundle.javaExecutable
        } else {
            // Not a shippable bundle (dev layout); the same fallback chain as the plain launcher.
            log.warn("Bundle runtime missing at ${bundle.javaExecutable}")
            ProcessAppLauncher.resolveJavaExecutable(layout.runtimeDir, false, javaHome, log)
        }
        val command = bundle.launchCommand(layout.installDir, java)
        val exec = nativeExec
        if (exec != null) {
            log.info("exec ${command.joinToString(" ")} (cwd ${layout.installDir})")
            val failure = runCatching { exec(layout.installDir, command) }
                .getOrElse { it.describe() }
            log.warn("execv did not replace the updater ($failure); starting the app as a child process")
        } else {
            log.info("Launching ${command.joinToString(" ")} (cwd ${layout.installDir})")
        }
        spawn(command, layout.installDir)
    }

    companion object {
        /** Non-null only inside a native image on macOS; the `org.graalvm` classes behind it are
         * never touched on a plain JVM. */
        fun defaultNativeExec(): ((Path, List<String>) -> String?)? {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            if (!NativeImage.inRuntime || !os.contains("mac")) return null
            return { dir, command ->
                org.example.updater.mac.MacExec.exec(dir.toString(), command.toTypedArray())
            }
        }
    }
}
