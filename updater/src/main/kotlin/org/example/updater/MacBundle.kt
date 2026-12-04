package org.example.updater

import org.example.shared.model.AppVersion
import java.nio.file.Files
import java.nio.file.Path

/**
 * The running macOS `Recita.app`, when the updater is the bundle's main executable ("bundle mode").
 *
 * ```
 * Recita.app/Contents/
 *   MacOS/recita                       this updater (native image)
 *   runtime/bin/java                   jlink JRE
 *   native/ffmpeg/macosx-arm64/ffmpeg
 *   Resources/sami.icns, updater.properties, seed/{app/, installed.json}
 * ```
 *
 * In bundle mode nothing user-specific lives inside the bundle: the install dir (the app's
 * `user.dir`, with `app/`, `data/`, `installed.json`, ...) is `~/Library/Application Support/Recita`
 * ([supportDir]). The bundle itself is one replaceable component, target `@bundle`.
 *
 * Everything here is pure path logic over an injected root, so it is unit-testable on any OS.
 */
class MacBundle(
    val root: Path,
    /** The name of `Contents/MacOS/<exe>` — this updater. A new bundle's copy is self-tested. */
    val executableName: String = DEFAULT_EXECUTABLE,
) {
    val contents: Path = root.resolve("Contents")
    val resources: Path = contents.resolve("Resources")
    val propertiesFile: Path = resources.resolve("updater.properties")
    val javaExecutable: Path = contents.resolve("runtime").resolve("bin").resolve("java")
    /** Passed as `-Dshare.ffmpeg.path`; `FfmpegBinaryLocator` accepts the per-platform parent. */
    val ffmpegDir: Path = contents.resolve("native").resolve("ffmpeg")
    val icon: Path = resources.resolve("sami.icns")
    val seedDir: Path = resources.resolve("seed")
    val seedAppDir: Path = seedDir.resolve("app")
    val seedVersionFile: Path = seedAppDir.resolve("version.json")
    val seedLedgerFile: Path = seedDir.resolve("installed.json")

    /** Hidden sibling, so Finder/LaunchServices never show or register it as a second app. */
    val backup: Path = root.resolveSibling(".${root.fileName}.backup")

    /** Where a downloaded bundle is extracted and verified: a sibling, so the final swap is a
     * same-directory (hence same-volume, atomic) rename. */
    val staging: Path = root.resolveSibling(".${root.fileName}.staging")

    /**
     * Gatekeeper path randomization: a quarantined app started from the DMG or Downloads runs from a
     * read-only random mount under `/private/var/folders/.../AppTranslocation/<uuid>/d/`. Replacing
     * that copy is pointless (and impossible), so bundle updates are skipped there.
     */
    val isTranslocated: Boolean = root.toString().contains("/AppTranslocation/")

    /**
     * Why the bundle cannot be replaced, or null if it can. Swapping renames the bundle within its
     * parent and later deletes the backup tree, so both the parent and the bundle must be writable.
     */
    fun replaceBlocker(isWritable: (Path) -> Boolean = Files::isWritable): String? {
        val parent = root.parent ?: return "the bundle has no parent directory"
        return when {
            isTranslocated -> "the app runs translocated (move Recita to Applications)"
            !isWritable(parent) -> "the bundle's folder $parent is not writable"
            !isWritable(root) -> "the bundle $root is not writable"
            else -> null
        }
    }

    /**
     * The app's command line in bundle mode. Mirrors `compose.desktop.application.jvmArgs` in
     * `app/build.gradle.kts` (`--enable-native-access=ALL-UNNAMED`) plus the Dock name/icon and the
     * bundle's ffmpeg. [java] defaults to the bundle's runtime.
     */
    fun launchCommand(installDir: Path, java: Path = javaExecutable): List<String> = listOf(
        java.toString(),
        "-Xdock:name=$APP_NAME",
        "-Xdock:icon=$icon",
        "-Dshare.ffmpeg.path=$ffmpegDir",
        "--enable-native-access=ALL-UNNAMED",
        "-jar",
        installDir.resolve("app").resolve("app.jar").toString(),
    )

    override fun equals(other: Any?): Boolean = other is MacBundle && other.root == root
    override fun hashCode(): Int = root.hashCode()
    override fun toString(): String = "MacBundle($root)"

    companion object {
        const val APP_NAME = "Recita"
        const val DEFAULT_EXECUTABLE = "recita"

        /** `~/Library/Application Support/Recita`. */
        fun supportDir(home: Path): Path =
            home.resolve("Library").resolve("Application Support").resolve(APP_NAME)

        /**
         * Bundle mode iff [osName] is macOS and [executable] is `<X>.app/Contents/MacOS/<exe>`; the
         * nearest enclosing `.app` wins for nested bundles. Anything else (Linux, Windows, a plain
         * `recita` beside an install dir, a path with `..`) is not bundle mode.
         */
        fun detect(executable: String?, osName: String?): MacBundle? {
            val os = osName.orEmpty().lowercase()
            if (!(os.contains("mac") || os.contains("darwin"))) return null
            if (executable.isNullOrBlank()) return null
            val path = runCatching { Path.of(executable) }.getOrNull() ?: return null
            if (!path.isAbsolute || path.normalize() != path) return null
            val n = path.nameCount
            if (n < 4) return null
            val macOs = path.getName(n - 2).toString()
            val contents = path.getName(n - 3).toString()
            val app = path.getName(n - 4).toString()
            if (macOs != "MacOS" || contents != "Contents") return null
            if (!app.endsWith(".app", ignoreCase = true) || app.length <= ".app".length) return null
            return MacBundle(path.parent.parent.parent, path.fileName.toString())
        }

        /**
         * True when [executable] sits under some `*.app/Contents/MacOS/` but [detect] did not accept
         * it — on macOS that must not silently fall back to "install dir = working directory",
         * because a Finder launch has `/` as its working directory.
         */
        fun looksBundled(executable: String?): Boolean =
            executable != null && Regex("""\.app/Contents/MacOS/""", RegexOption.IGNORE_CASE).containsMatchIn(executable)

        fun isMac(osName: String?): Boolean = osName.orEmpty().lowercase().let { it.contains("mac") || it.contains("darwin") }

        /** Where bundle mode logs when it cannot even resolve its install dir. */
        fun fallbackLogFile(home: Path): Path =
            home.resolve("Library").resolve("Logs").resolve(APP_NAME).resolve("updater.log")

        /** The running process's bundle, if any. */
        fun current(): MacBundle? = detect(NativeImage.currentExecutable(), System.getProperty("os.name"))
    }
}

/** What to do with the bundle's seed `app/` at start-up (bundle mode only). */
enum class SeedAction {
    /** `<support>/app` is not usable (absent or no `app.jar`): install the seed. */
    INSTALL_MISSING,

    /** The seed is strictly newer than the installed app (a newer DMG was dragged in): replace. */
    UPGRADE,

    /** Leave the installed app alone. */
    KEEP,
}

/**
 * Pure seed decision table. The invariant is **never downgrade**: an installed app is only
 * replaced when the seed's version is provably newer. An unreadable *installed* version with an
 * `app.jar` present is kept (it may well be newer — the updater's checksum identity will still
 * repair it from the server), and an unreadable *seed* version never replaces anything.
 */
object SeedDecision {
    fun decide(
        seedPresent: Boolean,
        seedVersion: AppVersion?,
        installedAppPresent: Boolean,
        installedVersion: AppVersion?,
    ): SeedAction = when {
        !seedPresent -> SeedAction.KEEP
        !installedAppPresent -> SeedAction.INSTALL_MISSING
        seedVersion == null || installedVersion == null -> SeedAction.KEEP
        seedVersion > installedVersion -> SeedAction.UPGRADE
        else -> SeedAction.KEEP
    }
}

/**
 * GraalVM native-image runtime facts, read without touching `org.graalvm.*` classes so this stays
 * loadable on a plain JVM (tests), where the SDK is not on the classpath.
 */
internal object NativeImage {
    /** Exactly what `ImageInfo.inImageRuntimeCode()` checks. */
    val inRuntime: Boolean
        get() = System.getProperty("org.graalvm.nativeimage.imagecode") == "runtime"

    fun currentExecutable(): String? {
        if (inRuntime) {
            runCatching { org.example.updater.mac.MacExec.executableName() }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return ProcessHandle.current().info().command().orElse(null)
    }
}
