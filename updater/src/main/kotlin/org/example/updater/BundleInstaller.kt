package org.example.updater

import kotlinx.serialization.json.Json
import org.example.updater.model.InstalledState
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.Comparator
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Outcome of [BundleInstaller.prepare]. The split decides the policy in [Updater]. */
sealed interface BundlePrepareResult {
    /** Extracted and verified; ready to be moved into place. */
    data class Staged(val app: Path) : BundlePrepareResult

    /** The *release* is bad (structure, signature, team, self-test): blacklist it. */
    data class Rejected(val reason: String) : BundlePrepareResult

    /** Something *local* went wrong (I/O, permissions): not the release's fault. */
    data class Failed(val reason: String) : BundlePrepareResult
}

/**
 * The macOS-specific steps of replacing the running `.app` (component target `@bundle`). Behind an
 * interface so [Updater]'s bundle paths are tested with a fake; the renames around the swap
 * (current bundle → [MacBundle.backup], and restore) stay with [Replacer], exactly as for every
 * other component, so marker/backup recovery is shared.
 */
interface BundleInstaller {
    /**
     * Extracts the checksum-verified [payload] zip next to the bundle and checks it. Never throws.
     * [expectedVersion] is the descriptor's `version` (null when it has none). A bundle whose
     * embedded seed ledger names a different `@bundle` version is rejected. Otherwise every start
     * would re-seed that other version, clear the release and swap the bundle again, in a loop.
     */
    fun prepare(payload: Path, bundle: MacBundle, expectedVersion: String?): BundlePrepareResult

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

interface CommandRunner {
    /** Runs [command] to completion. Throws [IOException] if it cannot be started or exceeds
     * [timeout] (the process is then killed). */
    fun run(command: List<String>, timeout: Duration = DEFAULT_TIMEOUT): CommandResult

    companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(10)
    }
}

class ProcessCommandRunner : CommandRunner {
    override fun run(command: List<String>, timeout: Duration): CommandResult {
        val process = ProcessBuilder(command).start()
        process.outputStream.close()
        val stderr = ByteArrayOutputStream()
        // Both pipes are drained on their own threads, so a chatty child can never block on a full
        // pipe and waitFor's timeout always gets the chance to fire.
        val drains = listOf(
            thread(isDaemon = true, name = "cmd-stdout") {
                runCatching { process.inputStream.use { it.transferTo(OutputStream.nullOutputStream()) } }
            },
            thread(isDaemon = true, name = "cmd-stderr") {
                runCatching { process.errorStream.use { input -> synchronized(stderr) { input.transferTo(stderr) } } }
            },
        )
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            throw IOException("${command.first()} timed out after ${timeout.seconds}s")
        }
        // A grandchild that inherited the pipes can keep them open; never wait on it for long.
        drains.forEach { it.join(2_000) }
        val text = if (drains[1].isAlive) "" else synchronized(stderr) { stderr.toString(Charsets.UTF_8) }
        return CommandResult(process.exitValue(), text)
    }
}

/**
 * The real [BundleInstaller].
 *
 * - **Extraction uses `/usr/bin/ditto -x -k`**, never `java.util.zip`: a `.app` holds symlinks
 *   (runtime `legal/`, frameworks), executable modes and extended attributes, and the code
 *   signature covers all of them — the Java unzip would break the bundle.
 * - **Verification**: exactly one `*.app` with `Contents/Info.plist` at the top of the zip;
 *   `codesign --verify --deep --strict` must pass; when the *current* bundle is signed with a
 *   Developer ID (`TeamIdentifier=` in `codesign -dv`) the new one must carry the same team (an
 *   ad-hoc or unsigned current bundle — the pilot — only gets the verify); and the new bundle's
 *   updater must pass `--self-test`, so a bundle whose updater cannot even start is never
 *   installed (nothing could recover from it). The SHA-256 from the manifest has already been
 *   checked by [Updater] before this runs.
 * - **Relaunch** uses `/usr/bin/open -n`, so the *new* bundle's updater finishes the start-up.
 */
class DittoBundleInstaller(
    private val log: UpdaterLog,
    private val runner: CommandRunner = ProcessCommandRunner(),
    private val selfTestTimeout: Duration = Duration.ofSeconds(60),
) : BundleInstaller {

    override fun prepare(payload: Path, bundle: MacBundle, expectedVersion: String?): BundlePrepareResult = try {
        prepareOrThrow(payload, bundle, expectedVersion)
    } catch (e: Exception) {
        // IOException, UncheckedIOException from Files.list/walk, anything else: all local.
        log.error("Could not prepare the new bundle", e)
        BundlePrepareResult.Failed(e.describe())
    }.also { result ->
        if (result is BundlePrepareResult.Rejected) log.error("New bundle rejected: ${result.reason}")
    }

    private fun prepareOrThrow(payload: Path, bundle: MacBundle, expectedVersion: String?): BundlePrepareResult {
        cleanup(bundle)
        Files.createDirectories(bundle.staging)

        val ditto = runner.run(listOf(DITTO, "-x", "-k", payload.toString(), bundle.staging.toString()))
        if (ditto.exitCode != 0) {
            // The bytes matched the published checksum, so a zip ditto cannot read is the release's.
            return BundlePrepareResult.Rejected("ditto could not extract it (exit ${ditto.exitCode}): ${ditto.stderr.trim()}")
        }

        val apps = Files.list(bundle.staging).use { entries ->
            entries.filter { Files.isDirectory(it) && it.fileName.toString().endsWith(".app") }.toList()
        }
        if (apps.size != 1) return BundlePrepareResult.Rejected("the zip must contain exactly one .app; found ${apps.size}")
        val staged = apps.single()
        if (!Files.isRegularFile(staged.resolve("Contents").resolve("Info.plist"))) {
            return BundlePrepareResult.Rejected("${staged.fileName} has no Contents/Info.plist")
        }
        seedVersionMismatch(MacBundle(staged), expectedVersion)?.let { return BundlePrepareResult.Rejected(it) }

        val verify = runner.run(listOf(CODESIGN, "--verify", "--deep", "--strict", staged.toString()))
        if (verify.exitCode != 0) {
            return BundlePrepareResult.Rejected("codesign rejected it (exit ${verify.exitCode}): ${verify.stderr.trim()}")
        }

        val currentTeam = when (val t = teamOf(bundle.root)) {
            // Cannot read our own signature: a local problem, and failing closed is the only safe answer.
            is Team.Failed -> return BundlePrepareResult.Failed("could not read the current bundle's signature: ${t.reason}")
            is Team.Known -> t.id
            Team.None -> null
        }
        if (currentTeam != null) {
            val newTeam = (teamOf(staged) as? Team.Known)?.id
            if (newTeam != currentTeam) {
                return BundlePrepareResult.Rejected("its TeamIdentifier ($newTeam) differs from the installed one ($currentTeam)")
            }
        }

        val updater = staged.resolve("Contents").resolve("MacOS").resolve(bundle.executableName)
        val selfTest = try {
            runner.run(listOf(updater.toString(), Bootstrap.SELF_TEST_ARG), selfTestTimeout)
        } catch (e: IOException) {
            return BundlePrepareResult.Rejected("its updater self-test did not complete: ${e.describe()}")
        }
        if (selfTest.exitCode != 0) {
            return BundlePrepareResult.Rejected("its updater self-test failed (exit ${selfTest.exitCode})")
        }
        return BundlePrepareResult.Staged(staged)
    }

    /**
     * Why the staged bundle's `seed/installed.json` contradicts [expectedVersion], or null if it
     * does not. No seed ledger, or one without an `@bundle` entry, cannot cause a re-seed loop, so
     * it is accepted. An unparseable one is a packaging bug and is rejected.
     */
    private fun seedVersionMismatch(staged: MacBundle, expectedVersion: String?): String? {
        if (expectedVersion == null || !Files.isRegularFile(staged.seedLedgerFile)) return null
        val seed = runCatching {
            Json { ignoreUnknownKeys = true }.decodeFromString(InstalledState.serializer(), Files.readString(staged.seedLedgerFile))
        }.getOrElse { return "its seed installed.json does not parse: ${it.describe()}" }
        val bundleVersions = seed.components.values.filter { it.target == ComponentTarget.BUNDLE }.map { it.version }
        // Not firstOrNull: a versionless entry *is* null and would read as "no mismatch".
        val wrong = bundleVersions.filter { it != expectedVersion }
        return if (wrong.isEmpty()) null
        else "its seed installed.json names bundle version ${wrong.first()}, but the release says $expectedVersion"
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
            val result = runner.run(command, Duration.ofMinutes(1))
            if (result.exitCode != 0) log.error("open -n ${bundle.root} failed (exit ${result.exitCode}): ${result.stderr.trim()}")
            result.exitCode == 0
        } catch (e: Exception) {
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
            // is a failure to read.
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
