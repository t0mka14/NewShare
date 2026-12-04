package org.example.updater

import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // Before anything else: the self-test must touch no file (not even updater.log).
    if (Bootstrap.SELF_TEST_ARG in args) exitProcess(Bootstrap.selfTest())

    val code = Bootstrap.run(
        args = args,
        // macOS bundle mode: this executable is Recita.app/Contents/MacOS/recita. Null everywhere
        // else, and then Bootstrap behaves exactly as before.
        bundle = MacBundle.current(),
        home = System.getProperty("user.home")?.let { Path.of(it) },
        osName = System.getProperty("os.name"),
        executable = NativeImage.currentExecutable(),
    )
    if (code != 0) exitProcess(code)
}
