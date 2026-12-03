package org.example.updater

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.concurrent.TimeUnit

/**
 * The macOS-specific steps of replacing the running `.app` (component target `@bundle`). Behind an
 * interface so [Updater]'s bundle paths are tested with a fake; the renames around the swap
 * (current bundle → [MacBundle.backup], and restore) stay with [Replacer], exactly as for every
 * other component, so marker/backup recovery is shared.
 */
interface BundleInstaller {
    /**
     * Extracts the verified [payload] zip next to the bundle and checks it. Returns the staged
     * `.app` ready to be moved into place, or null if it must not be installed. Never throws.
     */
    fun prepare(payload: Path, bundle: MacBundle): Path?

    /** Moves [staged] to [MacBundle.root], which the caller has already moved aside. Throws on
     * failure; the caller rolls back. */
    fun install(staged: Path, bundle: MacBundle)

    /** Removes [MacBundle.staging]. */
    fun cleanup(bundle: MacBundle)

    /** Starts [bundle] as a new app instance with [args]. True when it was started — the caller
     * then exits without launching the app itself. */
    fun relaunch(bundle: MacBundle, args: List<String>): Boolean
}

/** Bundle mode as [Updater] sees it. [isWritable] is injectable for the skip-whole-release tests. */
class BundleMode(
    val bundle: MacBundle,
    val installer: BundleInstaller,
    val isWritable: (Path) -> Boolean = Files::isWritable,
)

data class CommandResult(val exitCode: Int, val stderr: String)

fun interface CommandRunner {
    /** Runs [command] to completion. Throws [IOException] if it cannot be started or times out. */
    fun run(command: List<String>): CommandResult
}

class ProcessCommandRunner(private val timeoutMinutes: Long = 10) : CommandRunner {
    override fun run(command: List<String>): CommandResult {
        val process = ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        // stderr is small for every tool used here (ditto, codesign, open); stdout is discarded,
        // so reading stderr to EOF cannot deadlock.
        val stderr = process.errorStream.readAllBytes().toString(Charsets.UTF_8)
        if (!process.waitFor(timeoutMinutes, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw IOException("${command.first()} timed out")
        }
        return CommandResult(process.exitValue(), stderr)
    }
}

/**
 * The real [BundleInstaller].
 *
 * - **Extraction uses `/usr/bin/ditto -x -k`**, never `java.util.zip`: a `.app` holds symlinks
 *   (runtime `legal/`, frameworks), executable modes and extended attributes, and the code
 *   signature covers all of them — the Java unzip would break the bundle.
 * - **Verification**: exactly one `*.app` with `Contents/Info.plist` at the top of the zip;
 *   `codesign --verify --deep --strict` must pass; and when the *current* bundle is signed with a
 *   Developer ID (`TeamIdentifier=` in `codesign -dv`), the new one must carry the same team. An
 *   ad-hoc or unsigned current bundle (the pilot) only gets the verify. The SHA-256 from the
 *   manifest has already been checked by [Updater] before this runs.
 * - **Relaunch** uses `/usr/bin/open -n`, so the *new* bundle's updater finishes the start-up.
 */
class DittoBundleInstaller(
    private val log: UpdaterLog,
    private val runner: CommandRunner = ProcessCommandRunner(),
) : BundleInstaller {

    override fun prepare(payload: Path, bundle: MacBundle): Path? = try {
        prepareOrThrow(payload, bundle)
    } catch (e: IOException) {
        log.error("Could not prepare the new bundle", e)
        null
    }

    private fun prepareOrThrow(payload: Path, bundle: MacBundle): Path? {
        cleanup(bundle)
        Files.createDirectories(bundle.staging)

        val ditto = runner.run(listOf(DITTO, "-x", "-k", payload.toString(), bundle.staging.toString()))
        if (ditto.exitCode != 0) {
            log.error("ditto could not extract the bundle (exit ${ditto.exitCode}): ${ditto.stderr.trim()}")
            return null
        }

        val apps = Files.list(bundle.staging).use { entries ->
            entries.filter { Files.isDirectory(it) && it.fileName.toString().endsWith(".app") }.toList()
        }
        if (apps.size != 1) {
            log.error("The bundle zip must contain exactly one .app; found ${apps.size}")
            return null
        }
        val staged = apps.single()
        if (!Files.isRegularFile(staged.resolve("Contents").resolve("Info.plist"))) {
            log.error("The bundle zip's ${staged.fileName} has no Contents/Info.plist")
            return null
        }

        val verify = runner.run(listOf(CODESIGN, "--verify", "--deep", "--strict", staged.toString()))
        if (verify.exitCode != 0) {
            log.error("codesign rejected the new bundle (exit ${verify.exitCode}): ${verify.stderr.trim()}")
            return null
        }

        val currentTeam = when (val t = teamOf(bundle.root)) {
            is Team.Failed -> {
                log.error("Could not read the current bundle's signature: ${t.reason}")
                return null
            }
            is Team.Known -> t.id
            Team.None -> null
        }
        if (currentTeam != null) {
            val newTeam = (teamOf(staged) as? Team.Known)?.id
            if (newTeam != currentTeam) {
                log.error("The new bundle's TeamIdentifier ($newTeam) differs from the installed one ($currentTeam)")
                return null
            }
        }
        return staged
    }

    override fun install(staged: Path, bundle: MacBundle) {
        if (Files.exists(bundle.root)) throw IOException("${bundle.root} still exists; refusing to overwrite it")
        Files.move(staged, bundle.root, StandardCopyOption.ATOMIC_MOVE)
        runCatching { cleanup(bundle) }
    }

    override fun cleanup(bundle: MacBundle) {
        if (!Files.exists(bundle.staging)) return
        Files.walk(bundle.staging).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }

    override fun relaunch(bundle: MacBundle, args: List<String>): Boolean {
        val command = listOf(OPEN, "-n", bundle.root.toString()) + (if (args.isEmpty()) emptyList() else listOf("--args") + args)
        return try {
            val result = runner.run(command)
            if (result.exitCode != 0) log.error("open -n ${bundle.root} failed (exit ${result.exitCode}): ${result.stderr.trim()}")
            result.exitCode == 0
        } catch (e: IOException) {
            log.error("open -n ${bundle.root} failed", e)
            false
        }
    }

    private sealed interface Team {
        data class Known(val id: String) : Team
        data object None : Team
        data class Failed(val reason: String) : Team
    }

    private fun teamOf(app: Path): Team {
        val result = runner.run(listOf(CODESIGN, "-dv", app.toString()))
        if (result.exitCode != 0) {
            // Unsigned is a legitimate state of the current bundle (nothing to pin); anything else
            // is a failure to read, and failing closed is the only safe answer.
            return if (result.stderr.contains("not signed at all")) Team.None
            else Team.Failed("codesign -dv exit ${result.exitCode}: ${result.stderr.trim()}")
        }
        return parseTeamIdentifier(result.stderr)?.let { Team.Known(it) } ?: Team.None
    }

    companion object {
        const val DITTO = "/usr/bin/ditto"
        const val CODESIGN = "/usr/bin/codesign"
        const val OPEN = "/usr/bin/open"

        /** `TeamIdentifier=ABCDE12345` from `codesign -dv` (stderr); null for ad-hoc
         * (`TeamIdentifier=not set`) or when the line is absent. */
        fun parseTeamIdentifier(codesignOutput: String): String? =
            codesignOutput.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("TeamIdentifier=") }
                ?.removePrefix("TeamIdentifier=")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "not set" }
    }
}
