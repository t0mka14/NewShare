/**
 * Assembles the §9 install layout and the artifacts published to the update server.
 *
 * Lives in its own module because it consumes outputs from *both* `:app` and `:updater` and so
 * belongs to neither, and because it gets its own `build/` directory — release artifacts are
 * never mixed into a module's normal outputs.
 *
 * Two things come out of `releaseLinuxX64`, in `build/release/<version>/`:
 *
 *  - `app-<platform>.zip` — the §9 update package. What the updater downloads and `Replacer` unzips.
 *  - `install-recita-linux-x64.tar.gz` — the whole install layout, for a first-time install on a
 *    machine with no JDK.
 *
 * `releaseWindowsX64` builds the same set for Windows. `releaseMacosArm64` builds a different one
 * (see the macOS section): `app-macosx-arm64.zip`, the `@bundle` component
 * `Recita-macosx-arm64.app.zip`, `install-recita-macosx-arm64.dmg` and `manifest-macosx-arm64.json`.
 */

plugins {
    base
    // Brings in JavaToolchainService, which jlinkRuntime uses to locate a JDK's jdeps/jlink.
    // `base` alone does not provide it and this module has no Java sources of its own.
    id("jvm-toolchains")
}

val javaToolchains = extensions.getByType<JavaToolchainService>()

val appJar by configurations.creating { isCanBeConsumed = false; isCanBeResolved = true }
val appVersionJson by configurations.creating { isCanBeConsumed = false; isCanBeResolved = true }
val videoNatives by configurations.creating { isCanBeConsumed = false; isCanBeResolved = true }
val updaterBinary by configurations.creating { isCanBeConsumed = false; isCanBeResolved = true }

// --------------------------------------------------------------------------------------
// Host platform. jlink and native-image can only produce output for the machine they run on, so
// the release platform is the host's; `releaseLinuxX64` / `releaseWindowsX64` fail fast on the
// wrong host rather than packaging the wrong binaries.
// --------------------------------------------------------------------------------------

val hostIsWindows: Boolean = System.getProperty("os.name").lowercase().contains("win")
val hostIsLinux: Boolean = System.getProperty("os.name").lowercase().contains("linux")
val hostIsMac: Boolean = System.getProperty("os.name").lowercase().let { it.contains("mac") || it.contains("darwin") }
/** The only Mac release target is Apple Silicon: an Intel Mac would package x86_64 binaries. */
val hostIsArm64: Boolean = System.getProperty("os.arch").lowercase().let { it == "aarch64" || it == "arm64" }

/** The platform token the updater asks the server for, and the directory name FfmpegBinaryLocator
 * looks under at runtime. Bytedeco's classifier vocabulary (same as `updater/.../HostPlatform.kt`)
 * — not Compose's `linux-x64` target id. */
val platformToken: String = when {
    hostIsWindows -> "windows-x86_64"
    hostIsMac -> "macosx-arm64"
    else -> "linux-x86_64"
}

/** The install bundle's platform suffix: `install-<this>.tar.gz` / `.zip` / `install-recita-<this>.dmg`. */
val installBundleToken: String = when {
    hostIsWindows -> "windows-x64"
    hostIsMac -> "macosx-arm64"
    else -> "linux-x64"
}

val ffmpegFileName: String = if (hostIsWindows) "ffmpeg.exe" else "ffmpeg"

dependencies {
    appJar(project(path = ":app", configuration = "installAppJar"))
    appVersionJson(project(path = ":app", configuration = "installVersionJson"))
    videoNatives(project(path = ":app", configuration = "installVideoNatives"))
    updaterBinary(project(path = ":updater", configuration = "installUpdaterBinary"))
}

// --------------------------------------------------------------------------------------
// runtime/ — the jlink JRE the app is launched on
// --------------------------------------------------------------------------------------

/**
 * Builds `<install_dir>/runtime` (§9 pt 3).
 *
 * The module list is the union of what `jdeps` can see in the uber jar and an explicit list of
 * what it structurally cannot. That second half is the important one: modules reached through
 * `ServiceLoader` or `Class.forName` are invisible to bytecode analysis, and a missing one does
 * not fail this build — it fails at app launch on the packaged runtime, long after anyone is
 * looking. `jdk.crypto.ec` is the canonical example.
 */
abstract class JlinkRuntimeTask : DefaultTask() {
    @get:InputFile abstract val applicationJar: RegularFileProperty

    @get:Input abstract val extraModules: SetProperty<String>

    @get:Nested abstract val launcher: Property<JavaLauncher>

    @get:OutputDirectory abstract val runtimeDir: DirectoryProperty

    @get:Inject abstract val execOps: ExecOperations

    @get:Inject abstract val fsOps: FileSystemOperations

    @TaskAction
    fun build() {
        val metadata = launcher.get().metadata
        val jdkHome = metadata.installationPath.asFile
        val feature = metadata.languageVersion.asInt().toString()

        val detected = runCatching {
            val captured = java.io.ByteArrayOutputStream()
            execOps.exec {
                commandLine(
                    File(jdkHome, "bin/jdeps").absolutePath,
                    "--print-module-deps",
                    // The uber jar carries optional dependencies that are simply absent; without
                    // this, jdeps fails the whole analysis over them.
                    "--ignore-missing-deps",
                    "--multi-release", feature,
                    applicationJar.get().asFile.absolutePath,
                )
                standardOutput = captured
            }
            captured.toString().trim().split(",").map(String::trim).filter { it.isNotEmpty() }
        }.getOrElse { failure ->
            logger.warn("jdeps could not analyse the uber jar ({}); falling back to the explicit " +
                "module list alone", failure.message)
            emptyList()
        }

        val modules = (detected + extraModules.get()).toSortedSet()
        logger.lifecycle("jlink modules ({} from jdeps + {} explicit): {}",
            detected.size, extraModules.get().size, modules.joinToString(","))

        fsOps.delete { delete(runtimeDir) }   // jlink refuses to write into an existing directory
        execOps.exec {
            commandLine(
                File(jdkHome, "bin/jlink").absolutePath,
                "--add-modules", modules.joinToString(","),
                "--output", runtimeDir.get().asFile.absolutePath,
                "--strip-debug", "--no-header-files", "--no-man-pages",
                "--compress=zip-6",
            )
        }
    }
}

val jlinkRuntime = tasks.register<JlinkRuntimeTask>("jlinkRuntime") {
    group = "recita packaging"
    description = "Builds <install_dir>/runtime — a jlink JRE sized to app.jar's actual modules."
    applicationJar.set(layout.file(provider { appJar.singleFile }))
    dependsOn(appJar)
    launcher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(25))
    })
    runtimeDir.set(layout.buildDirectory.dir("jlink/runtime"))
    extraModules.set(
        listOf(
            "java.base",
            "jdk.unsupported",  // skiko -> sun.misc.Unsafe
            "java.desktop",     // AWT/Swing for the Compose window, javax.sound for audio; also the updater's progress window
            "java.logging",
            "java.naming",      // logback context selector
            "java.management",  // logback JMX configurator
            "java.sql",         // referenced by logback-core's db package
            "java.xml",         // logback.xml parsing
            "java.prefs",
            "java.net.http",
            "jdk.crypto.ec",    // SunEC / TLS ECDHE — ServiceLoader-provided, invisible to jdeps
            "jdk.charsets",
        )
    )
}

// --------------------------------------------------------------------------------------
// Windows code signing (docs/SPEC-windows-signing.md): Authenticode through Azure Artifact Signing
// (formerly Trusted Signing), opt-in with -PwinSign=true, like -PmacSignIdentity on the Mac.
//
//   -PwinSign=true             sign recita.exe and ffmpeg.exe (default false: nothing changes)
//   -PwinSignDlib=<path>       Azure.CodeSigning.Dlib.dll, x64, from the NuGet package
//                              Microsoft.ArtifactSigning.Client (required with winSign)
//   -PwinSignMetadata=<path>   the dlib's metadata JSON (default packaging/windows/artifact-signing-metadata.json)
//   -PwinSignTool=<path>       signtool.exe (default: the newest Windows 10 SDK x64 signtool;
//                              the dlib needs SDK 10.0.22621.755 or later, the 20348 SDK fails)
//   -PwinSignSubject=<text>    optional: fail unless the signer certificate subject contains this
//                              (optional for local builds; CI always passes it)
//
// The dlib authenticates through DefaultAzureCredential, so the Azure login (in CI: azure/login with
// OIDC) must already be in place; no credential passes through Gradle.
// --------------------------------------------------------------------------------------

val winSign: Boolean = providers.gradleProperty("winSign").map { it.trim().toBoolean() }.getOrElse(false)

// signtool exists only on Windows, and the binaries to sign are only built there. Fail during
// configuration, before any minutes of jlink/native-image, rather than ship a build the caller
// believed was signed.
if (winSign && !hostIsWindows) {
    throw GradleException(
        "-PwinSign=true signs Windows binaries with signtool and needs a Windows host " +
            "(this host is '${System.getProperty("os.name")}'). Leave it off for Linux and macOS builds."
    )
}

/**
 * The newest `signtool.exe` of an installed Windows 10/11 SDK, or null. Version directories
 * (`10.0.22621.0`, ...) are compared numerically: a string sort would put `10.0.9` after `10.0.22621`.
 * The x64 build, because the Artifact Signing dlib is x64 and signtool can only load a dlib of its
 * own architecture.
 */
fun findWindowsSdkSigntool(): String? {
    val programFilesX86 = System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)"
    val bin = File(programFilesX86, "Windows Kits/10/bin")
    fun versionKey(name: String): List<Int> = name.split('.').map { it.toIntOrNull() ?: -1 }
    val comparator = Comparator<List<Int>> { a, b ->
        (0 until maxOf(a.size, b.size)).asSequence()
            .map { (a.getOrElse(it) { 0 }).compareTo(b.getOrElse(it) { 0 }) }
            .firstOrNull { it != 0 } ?: 0
    }
    return bin.listFiles().orEmpty()
        .filter { it.isDirectory && Regex("""^\d+(\.\d+)+$""").matches(it.name) }
        .sortedWith(compareBy(comparator) { versionKey(it.name) })
        .reversed()
        .map { it.resolve("x64/signtool.exe") }
        .firstOrNull { it.isFile }
        ?.absolutePath
}

/**
 * Base of the two Windows tasks below. The helper lives in the class, not at script level: a task
 * class that calls a script-level function becomes an inner class of the script, which Gradle
 * cannot instantiate.
 */
abstract class WindowsToolTask : DefaultTask() {
    @get:Inject abstract val execOps: ExecOperations

    /**
     * Runs a tool; returns its exit code and combined output. Never throws on a non-zero exit.
     * Decoded as UTF-8; signtool writes in the console's OEM code page, so a non-ASCII character
     * in its output (logged only, never parsed) may come out garbled.
     */
    protected fun runCapturing(command: List<String>, env: Map<String, String> = emptyMap()): Pair<Int, String> {
        val out = java.io.ByteArrayOutputStream()
        val result = execOps.exec {
            commandLine(command)
            environment(env)
            standardOutput = out
            errorOutput = out
            isIgnoreExitValue = true
        }
        return result.exitValue to out.toString(Charsets.UTF_8)
    }

    /**
     * Runs a PowerShell [script]; returns exit code, stdout and stderr (kept apart, so that stray
     * error or progress records cannot be mistaken for result lines). Values such as file paths go
     * in through [env], never into the script text.
     *
     * The script travels as `-EncodedCommand` (Base64 of UTF-16LE, which is what PowerShell
     * decodes), not `-Command`: Java on Windows quotes an argument containing spaces without
     * escaping the double quotes inside it, and powershell.exe would then strip them from the script.
     * The preamble makes any error terminating, makes it end the process with exit 1 rather than 0,
     * and fixes the output encoding to UTF-8 without a byte-order mark, which is how the output is
     * decoded here.
     */
    protected fun runPowerShell(script: String, env: Map<String, String>): Triple<Int, String, String> {
        val full = "\$ErrorActionPreference = 'Stop'; \$ProgressPreference = 'SilentlyContinue'; " +
            "[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding \$false; " +
            "try { $script } catch { [Console]::Error.WriteLine(\$_.ToString()); exit 1 }"
        val encoded = java.util.Base64.getEncoder().encodeToString(full.toByteArray(Charsets.UTF_16LE))
        val out = java.io.ByteArrayOutputStream()
        val err = java.io.ByteArrayOutputStream()
        val result = execOps.exec {
            commandLine("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-EncodedCommand", encoded)
            environment(env)
            standardOutput = out
            errorOutput = err
            isIgnoreExitValue = true
        }
        // Strip a byte-order mark anyway: U+FEFF is not whitespace, so trim() would leave it on the
        // first `key=value` line and the parser would not find that key.
        fun decode(bytes: java.io.ByteArrayOutputStream) = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        return Triple(result.exitValue, decode(out), decode(err))
    }
}

/**
 * Signs `recita.exe` and `ffmpeg.exe` with Azure Artifact Signing and verifies them.
 *
 * It signs **copies** in its own output directory: signing native-image's or unpackVideoNatives'
 * output in place would change another task's output, which Gradle would then see as stale and
 * rebuild (unsigned). stageInstallDir and packageFfmpegZip take the two files from here instead.
 *
 * The dlib and metadata paths are tracked as files that may be missing (`@InputFiles`), so that a
 * wrong path fails here with a message naming the property rather than in Gradle's input checks;
 * their content is still part of the up-to-date check (a new dlib or another profile re-signs).
 *
 * Never cached: a signature carries a timestamp and depends on an Azure login, so it must not be
 * restored from a build cache populated by another machine or identity.
 */
@DisableCachingByDefault(because = "Signatures are timestamped and depend on the Azure login")
abstract class SignWindowsBinariesTask : WindowsToolTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val recitaExe: RegularFileProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val ffmpegExe: RegularFileProperty

    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val dlib: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val metadata: ConfigurableFileCollection

    /** Empty when -PwinSignDlib is not set; kept separately so the error can say so. */
    @get:Input abstract val dlibPath: Property<String>

    @get:Input abstract val metadataPath: Property<String>

    /** Empty when neither -PwinSignTool is set nor an SDK signtool was found. */
    @get:Input abstract val signtool: Property<String>

    @get:Input @get:Optional abstract val expectedSubject: Property<String>

    @get:Input abstract val timestampUrl: Property<String>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @get:Inject abstract val fsOps: FileSystemOperations

    @TaskAction
    fun sign() {
        if (dlibPath.get().isBlank()) {
            throw GradleException("-PwinSign=true needs -PwinSignDlib=<absolute path to Azure.CodeSigning.Dlib.dll> " +
                "(x64, from the NuGet package Microsoft.ArtifactSigning.Client)")
        }
        val dlibFile = File(dlibPath.get())
        if (!dlibFile.isFile) throw GradleException("-PwinSignDlib does not name a file: $dlibFile")
        val metadataFile = File(metadataPath.get())
        if (!metadataFile.isFile) throw GradleException("-PwinSignMetadata does not name a file: $metadataFile")
        val parsed = runCatching { groovy.json.JsonSlurper().parse(metadataFile) as Map<*, *> }.getOrElse {
            throw GradleException("$metadataFile is not a JSON object: ${it.message}")
        }
        listOf("Endpoint", "CodeSigningAccountName", "CertificateProfileName").forEach { key ->
            if ((parsed[key] as? String).isNullOrBlank()) throw GradleException("$metadataFile has no \"$key\"")
        }
        val tool = signtool.get()
        if (tool.isBlank()) {
            throw GradleException("No signtool.exe found under Windows Kits\\10\\bin\\<version>\\x64; install the " +
                "Windows SDK or pass -PwinSignTool=<path to signtool.exe>")
        }
        if (!File(tool).isFile) throw GradleException("-PwinSignTool does not name a file: $tool")
        logger.lifecycle("Windows signing: signtool {}, profile {} / {} at {}", tool,
            parsed["CodeSigningAccountName"], parsed["CertificateProfileName"], parsed["Endpoint"])

        val dir = outputDir.get().asFile
        fsOps.delete { delete(dir) }
        dir.mkdirs()
        val targets = listOf(recitaExe.get().asFile to "recita.exe", ffmpegExe.get().asFile to "ffmpeg.exe").map { (source, name) ->
            dir.resolve(name).also { target ->
                java.nio.file.Files.copy(source.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                target.setWritable(true)
            }
        }

        // One call for both files: one Azure authentication, one round of signing requests.
        val (signExit, signOutput) = runCapturing(
            listOf(tool, "sign", "/v", "/debug", "/fd", "SHA256", "/tr", timestampUrl.get(), "/td", "SHA256",
                "/dlib", dlibFile.absolutePath, "/dmdf", metadataFile.absolutePath) + targets.map { it.absolutePath }
        )
        logger.lifecycle(signOutput.trim())
        // Exit 2 means "completed with warnings"; a warning while signing a release is still a failure.
        if (signExit == 2) throw GradleException("signtool sign exited 2 (completed with warnings); its output is above")
        if (signExit != 0) throw GradleException("signtool sign failed (exit $signExit); its output is above")

        targets.forEach { file ->
            val (verifyExit, verifyOutput) = runCapturing(listOf(tool, "verify", "/pa", "/v", file.absolutePath))
            logger.lifecycle(verifyOutput.trim())
            if (verifyExit == 2) throw GradleException("signtool verify /pa exited 2 (completed with warnings) for ${file.name}; its output is above")
            if (verifyExit != 0) throw GradleException("signtool verify /pa failed for ${file.name} (exit $verifyExit); its output is above")

            // signtool's text output is meant for people; PowerShell gives the signer and the
            // timestamper as fields. The path travels in the environment, so no quoting is involved.
            val (psExit, psOutput, psError) = runPowerShell(
                "\$s = Get-AuthenticodeSignature -LiteralPath \$env:RECITA_SIGNED_FILE; " +
                    "Write-Output ('status=' + \$s.Status); " +
                    "Write-Output ('signer=' + \$s.SignerCertificate.Subject); " +
                    "Write-Output ('timestamper=' + \$s.TimeStamperCertificate.Subject)",
                env = mapOf("RECITA_SIGNED_FILE" to file.absolutePath),
            )
            val fields = psOutput.lines().mapNotNull { line ->
                line.trim().split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].trim() }
            }.toMap()
            if (psExit != 0 || fields["status"] == null) {
                throw GradleException("Get-AuthenticodeSignature failed for ${file.name} (exit $psExit):\n$psOutput$psError")
            }
            val signer = fields["signer"].orEmpty()
            logger.lifecycle("{}: signature {}, signer \"{}\", timestamped by \"{}\"",
                file.name, fields["status"], signer, fields["timestamper"])
            check(fields["status"] == "Valid") { "${file.name}: Authenticode status is ${fields["status"]}, not Valid" }
            check(fields["timestamper"].orEmpty().isNotBlank()) { "${file.name} carries no timestamp countersignature" }
            expectedSubject.orNull?.takeIf { it.isNotBlank() }?.let { expected ->
                check(signer.contains(expected)) {
                    "${file.name} is signed by \"$signer\", which does not contain -PwinSignSubject \"$expected\""
                }
            }
        }
        logger.lifecycle("Windows signing: signed and verified {}", targets.joinToString { it.name })
    }
}

val signWindowsBinaries = tasks.register<SignWindowsBinariesTask>("signWindowsBinaries") {
    group = "recita packaging"
    description = "Windows host, -PwinSign=true: Authenticode-signs copies of recita.exe and ffmpeg.exe in build/win-signed."
    recitaExe.set(layout.file(provider { updaterBinary.singleFile }))
    ffmpegExe.set(layout.file(provider { videoNatives.singleFile.resolve("$platformToken/$ffmpegFileName") }))
    dependsOn(updaterBinary, videoNatives)
    val dlibProperty = providers.gradleProperty("winSignDlib").map { it.trim() }.orElse("")
    // The default metadata also sets "ExcludeCredentials" to every DefaultAzureCredential source
    // except AzureCliCredential. CI authenticates with azure/login (OIDC), which leaves an Azure
    // CLI login; GitHub's runners are Azure VMs, where the managed-identity (IMDS) probe can stall
    // or find a runner identity that is not ours. JSON has no comments, so the reason lives here.
    val metadataProperty = providers.gradleProperty("winSignMetadata").map { file(it.trim()).absolutePath }
        .orElse(file("windows/artifact-signing-metadata.json").absolutePath)
    dlibPath.set(dlibProperty)
    metadataPath.set(metadataProperty)
    dlib.from(dlibProperty.map { path -> if (path.isBlank()) emptyList() else listOf(File(path)) })
    metadata.from(metadataProperty.map { File(it) })
    signtool.set(providers.gradleProperty("winSignTool").map { it.trim() }
        .orElse(provider { findWindowsSdkSigntool() ?: "" }))
    expectedSubject.set(providers.gradleProperty("winSignSubject").map { it.trim() })
    timestampUrl.set("http://timestamp.acs.microsoft.com")
    outputDir.set(layout.buildDirectory.dir("win-signed"))
}

val signedRecitaExe: Provider<RegularFile> = signWindowsBinaries.flatMap { it.outputDir.file("recita.exe") }
val signedFfmpegExe: Provider<RegularFile> = signWindowsBinaries.flatMap { it.outputDir.file("ffmpeg.exe") }

/**
 * Report only: lists every `.exe`/`.dll` in the jlink runtime without a valid Authenticode
 * signature. The spec leaves the Temurin runtime unsigned on the assumption that Eclipse already
 * signed it; this task shows whether that holds after jlink. It never fails the build.
 */
abstract class CheckWindowsRuntimeSignaturesTask : WindowsToolTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val runtimeDir: DirectoryProperty

    @TaskAction
    fun report() {
        val root = runtimeDir.get().asFile
        try {
            val (exit, output, error) = runPowerShell(
                "Get-ChildItem -LiteralPath \$env:RECITA_RUNTIME_DIR -Recurse -File | " +
                    "Where-Object { \$_.Extension -in '.exe','.dll' } | ForEach-Object { " +
                    "\$s = Get-AuthenticodeSignature -LiteralPath \$_.FullName; " +
                    "Write-Output ('' + \$s.Status + '|' + \$s.SignerCertificate.Subject + '|' + \$_.FullName) }",
                env = mapOf("RECITA_RUNTIME_DIR" to root.absolutePath),
            )
            if (exit != 0) {
                logger.warn("Runtime signature check could not run (powershell exit {}):\n{}{}", exit, output, error)
                return
            }
            val rows = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .mapNotNull { line -> line.split('|', limit = 3).takeIf { it.size == 3 } }
            val unsigned = rows.filter { it[0] != "Valid" }
            unsigned.forEach { (status, _, path) ->
                logger.warn("Runtime binary without a valid signature ({}): {}", status, File(path).relativeTo(root).path)
            }
            val signers = rows.filter { it[0] == "Valid" }.map { it[1] }.toSortedSet()
            logger.lifecycle("Runtime signatures: {} of {} .exe/.dll files have a valid signature, {} do not; signers: {}",
                rows.size - unsigned.size, rows.size, unsigned.size, signers.ifEmpty { listOf("none") }.joinToString("; "))
        } catch (failure: Exception) {
            logger.warn("Runtime signature check could not run: {}", failure.message)
        }
    }
}

val checkWindowsRuntimeSignatures = tasks.register<CheckWindowsRuntimeSignaturesTask>("checkWindowsRuntimeSignatures") {
    group = "recita packaging"
    description = "Windows host: reports .exe/.dll files in the jlink runtime without a valid Authenticode signature (never fails)."
    runtimeDir.set(jlinkRuntime.flatMap { it.runtimeDir })
}

// --------------------------------------------------------------------------------------
// The install layout
// --------------------------------------------------------------------------------------

/** The updater's version-check endpoint. -PupdateEndpoint wins; otherwise derived from the same
 * serverBaseUrl the app is built with. Also an input of the macOS bundleVersion, because the bundle
 * carries it in Contents/Resources/updater.properties. */
val updateEndpoint: Provider<String> = providers.gradleProperty("updateEndpoint").orElse(
    providers.gradleProperty("serverBaseUrl").map { base ->
        val url = base.trim().trimEnd('/')
        require(url.startsWith("http://") || url.startsWith("https://")) {
            "serverBaseUrl must start with http:// or https://, got \"$url\""
        }
        "$url/api/version/latest"
    }.orElse("https://malenia.feld.cvut.cz/koubic/api/version/latest")
)

val generateUpdaterProperties = tasks.register("generateUpdaterProperties") {
    group = "recita packaging"
    description = "Writes <install_dir>/updater.properties from the root updateEndpoint property."
    val endpoint = updateEndpoint
    val out = layout.buildDirectory.file("generated/updater.properties")
    inputs.property("endpoint", endpoint)
    outputs.file(out)
    doLast {
        out.get().asFile.writeText(
            // ASCII only: java.util.Properties reads the file as ISO-8859-1.
            "# <install_dir>/updater.properties - read by UpdaterConfig (spec section 9).\n" +
                "endpoint=${endpoint.get()}\n"
        )
    }
}

/**
 * Seeds `<install_dir>/installed.json` so a fresh install already knows what it has.
 *
 * Without it the updater's ledger is empty on first run, every component reads as stale, and a
 * brand-new install re-downloads ~140 MB it already has on disk.
 */
val generateInstalledState = tasks.register("generateInstalledState") {
    group = "recita packaging"
    description = "Writes the updater's installed.json for a fresh install."
    val out = layout.buildDirectory.file("generated/installed.json")
    val components = mapOf(
        "app" to ("app" to packageAppZip.flatMap { it.archiveFile }),
        "runtime" to ("runtime" to packageRuntimeZip.flatMap { it.archiveFile }),
        "ffmpeg" to ("native/ffmpeg/$platformToken" to packageFfmpegZip.flatMap { it.archiveFile }),
    )
    inputs.property("release", releaseVersion)
    inputs.files(components.values.map { it.second })
    outputs.file(out)
    doLast {
        // The same identity the updater compares against: the sha256 of the artifact, not a version.
        fun sha256(file: File): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        val at = java.time.Instant.now().toString()
        val entries = components.entries.joinToString(",\n") { (id, pair) ->
            val (target, artifact) = pair
            """    "$id": {"target":"$target","checksum":"${sha256(artifact.get().asFile)}","installedAt":"$at"}"""
        }
        out.get().asFile.writeText(
            """{
  "version": 1,
  "release": "$releaseVersion",
  "components": {
$entries
  },
  "failedReleases": []
}
"""
        )
    }
}

val stageInstallDir = tasks.register<Sync>("stageInstallDir") {
    group = "recita packaging"
    description = "Assembles the §9 install layout for $installBundleToken under build/install/$installBundleToken."
    into(layout.buildDirectory.dir("install/$installBundleToken"))

    // -> recita[.exe]; with -PwinSign=true the signed copy (signWindowsBinaries), never the original.
    if (winSign) from(signedRecitaExe) else from(updaterBinary) { if (!hostIsWindows) filePermissions { unix("0755") } }
    from(generateUpdaterProperties)                           // -> updater.properties
    from(generateInstalledState)                              // -> installed.json
    from(jlinkRuntime.flatMap { it.runtimeDir }) {
        into("runtime")
        // Map each file's mode from its source rather than taking a blanket setting: bin/java and
        // the .so files must stay executable, while jlink writes legal/* as read-only (0444),
        // which a second Sync into the same destination cannot overwrite in place.
        if (!hostIsWindows) eachFile { permissions { unix(if (file.canExecute()) "0755" else "0644") } }
    }
    from(appJar) { into("app"); rename { "app.jar" } }
    from(appVersionJson) { into("app") }                      // -> app/version.json
    // The directory name is bytedeco's classifier, which is also what HostOs.nativeDirName
    // resolves to at runtime. Do not "normalise" it to Compose's linux-x64 target id — these are
    // two different naming schemes and FfmpegBinaryLocator looks up this one.
    from(videoNatives) {
        into("native/ffmpeg")
        include("$platformToken/**")
        if (winSign) exclude("$platformToken/$ffmpegFileName")
        if (!hostIsWindows) eachFile { permissions { unix(if (file.canExecute()) "0755" else "0644") } }
    }
    if (winSign) from(signedFfmpegExe) { into("native/ffmpeg/$platformToken") }

    doFirst {
        // Defensive: an install staged before the permission mapping above still holds read-only
        // legal/ files, and Sync overwrites in place rather than replacing.
        destinationDir.walkTopDown().filter { it.isFile && !it.canWrite() }.forEach { it.setWritable(true) }
    }

    // data/ is deliberately NOT shipped: DefaultAppDirectories creates config/, sessions/ and
    // logs/ under <user.dir>/data on first run, and §9 pt 5 forbids the updater from touching it.
    // Shipping the directory would be the one way to accidentally ship state with a release.

    doLast {
        // Copy preserves source unix modes, but an install whose updater is not executable fails
        // in a confusing way much later, so assert it here.
        val required = if (hostIsWindows) {
            listOf("recita.exe", "runtime/bin/java.exe", "runtime/bin/javaw.exe",
                "native/ffmpeg/$platformToken/$ffmpegFileName", "app/app.jar", "app/version.json")
        } else {
            listOf("recita", "runtime/bin/java", "native/ffmpeg/linux-x86_64/ffmpeg")
        }
        required.forEach { path ->
            val file = destinationDir.resolve(path)
            check(file.isFile) { "$file is missing from the staged install" }
            // Windows has no executable bit; presence of the .exe is the whole check there.
            if (!hostIsWindows) check(file.canExecute()) { "$file is missing its executable bit" }
        }
    }
}

// --------------------------------------------------------------------------------------
// Release artifacts
// --------------------------------------------------------------------------------------

/** A release may bump without the app bumping (a natives-only release), which is exactly what
 * keeps app-<platform>.zip byte-identical so clients skip re-downloading it. */
val releaseVersion: String = providers.gradleProperty("releaseVersion")
    .orElse(provider { project.version.toString() }).get()

val releaseDir: Provider<Directory> =
    layout.buildDirectory.dir("release/$releaseVersion")

/**
 * The §9 update package: exactly `app.jar` + `version.json` **at the archive root**.
 *
 * `Replacer.unzip` resolves each entry name directly against `<install_dir>/app/`, so an `app/`
 * prefix inside the zip would land the jar at `<install_dir>/app/app/app.jar`. `Replacer.replace`
 * would still report success and the app would simply stop launching after the first update, with
 * nothing in any log to say why — hence the assertion below rather than a comment.
 */
/** Every component zip must unpack *into* its target, so its entries live at the archive root. */
fun assertRootEntries(archive: File, mustContain: String, forbiddenPrefix: String) {
    val names = java.util.zip.ZipFile(archive).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
    check(names.any { it == mustContain }) {
        "${archive.name} must contain '$mustContain' at its root, got: ${names.take(10)}"
    }
    check(names.none { it.startsWith(forbiddenPrefix) }) {
        "${archive.name} entries must be at the archive root — the updater unzips a component " +
            "straight into its target directory, so a '$forbiddenPrefix' prefix would nest it twice"
    }
}

val packageAppZip = tasks.register<Zip>("packageAppZip") {
    group = "recita packaging"
    description = "Builds the §9 update package (app.jar + version.json)."
    archiveFileName.set("app-$platformToken.zip")
    destinationDirectory.set(releaseDir)
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
    from(appJar) { rename { "app.jar" } }
    from(appVersionJson)

    doLast {
        val entries = java.util.zip.ZipFile(archiveFile.get().asFile).use { zip ->
            zip.entries().asSequence().map { it.name }.toSortedSet()
        }
        check(entries == sortedSetOf("app.jar", "version.json")) {
            "app-$platformToken.zip must contain exactly app.jar and version.json at its root " +
                "(Replacer.unzip resolves entry names straight into <install_dir>/app/), got: $entries"
        }
    }
}

/** Windows first-install bundle: the §9 layout at the ZIP root (unzip into the install dir). */
val packageInstallBundleZip = tasks.register<Zip>("packageInstallBundleZip") {
    group = "recita packaging"
    description = "Builds the self-contained first-install bundle for windows-x64."
    archiveFileName.set("install-recita-windows-x64.zip")
    destinationDirectory.set(releaseDir)
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
    from(stageInstallDir)
    doLast {
        assertRootEntries(archiveFile.get().asFile, mustContain = "recita.exe", forbiddenPrefix = "recita-")
        val names = java.util.zip.ZipFile(archiveFile.get().asFile).use { zip ->
            zip.entries().asSequence().map { it.name }.toSet()
        }
        listOf("updater.properties", "installed.json", "runtime/bin/java.exe", "runtime/bin/javaw.exe",
            "app/app.jar", "app/version.json", "native/ffmpeg/windows-x86_64/ffmpeg.exe").forEach {
            check(it in names) { "install-recita-windows-x64.zip must contain '$it'" }
        }
    }
}

val packageInstallBundle = tasks.register<Tar>("packageInstallBundle") {
    group = "recita packaging"
    description = "Builds the self-contained first-install bundle for linux-x64."
    archiveFileName.set("install-recita-linux-x64.tar.gz")
    destinationDirectory.set(releaseDir)
    compression = Compression.GZIP
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
    from(stageInstallDir) {
        into("recita-${project.version}")
        // Archive tasks normalise permissions for reproducibility, which would ship a
        // non-executable updater and runtime/bin/java — the tar is what a user actually unpacks,
        // so the modes have to be carried across explicitly.
        eachFile { permissions { unix(if (file.canExecute()) "0755" else "0644") } }
    }
}

/**
 * Writes a `.sha256` sidecar next to each artifact, in `sha256sum(1)` format so `sha256sum -c`
 * verifies it verbatim on both ends of the upload. The server serves the sidecar's value as the
 * checksum the updater verifies against.
 */
abstract class Sha256SidecarTask : DefaultTask() {
    @get:InputFiles abstract val artifacts: ConfigurableFileCollection

    @get:OutputFiles
    val sidecars: Provider<List<File>>
        get() = artifacts.elements.map { files -> files.map { File(it.asFile.path + ".sha256") } }

    @TaskAction
    fun write() {
        artifacts.forEach { file ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            File(file.path + ".sha256").writeText("$hex  ${file.name}\n")
            logger.lifecycle("$hex  ${file.name}")
        }
    }
}

/**
 * The runtime component. Entries sit at the archive ROOT because the updater unzips a component
 * straight into its target directory — an enclosing `runtime/` folder would produce
 * `<install_dir>/runtime/runtime/bin/java`.
 */
val packageRuntimeZip = tasks.register<Zip>("packageRuntimeZip") {
    group = "recita packaging"
    description = "Builds the runtime component (the jlink JRE)."
    archiveFileName.set("runtime-$platformToken.zip")
    destinationDirectory.set(releaseDir)
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
    from(jlinkRuntime.flatMap { it.runtimeDir })
    doLast { assertRootEntries(archiveFile.get().asFile, mustContain = if (hostIsWindows) "bin/java.exe" else "bin/java", forbiddenPrefix = "runtime/") }
}

/** The ffmpeg component: the contents of one platform directory, again at the archive root. */
val packageFfmpegZip = tasks.register<Zip>("packageFfmpegZip") {
    group = "recita packaging"
    description = "Builds the ffmpeg component for $platformToken."
    archiveFileName.set("ffmpeg-$platformToken.zip")
    destinationDirectory.set(releaseDir)
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
    from(provider { videoNatives.singleFile.resolve(platformToken) }) {
        // With -PwinSign=true the signed copy replaces ffmpeg.exe; the libraries stay as they are.
        if (winSign) exclude(ffmpegFileName)
    }
    if (winSign) from(signedFfmpegExe)
    dependsOn(videoNatives)
    doLast { assertRootEntries(archiveFile.get().asFile, mustContain = ffmpegFileName, forbiddenPrefix = "$platformToken/") }
}

/**
 * What this release contains, for the server to serve. Deliberately carries no URLs or checksums:
 * only the server knows the URL it is reached on, and it already reads the `.sha256` sidecars —
 * keeping one source for each fact.
 */
val generateReleaseManifest = tasks.register("generateReleaseManifest") {
    group = "recita packaging"
    description = "Writes manifest-$platformToken.json describing this release's components."
    val out = releaseDir.map { it.file("manifest-$platformToken.json") }
    val appArtifact = packageAppZip.flatMap { it.archiveFileName }
    val runtimeArtifact = packageRuntimeZip.flatMap { it.archiveFileName }
    val ffmpegArtifact = packageFfmpegZip.flatMap { it.archiveFileName }
    inputs.property("release", releaseVersion)
    inputs.property("platform", platformToken)
    inputs.property("artifacts", provider { listOf(appArtifact.get(), runtimeArtifact.get(), ffmpegArtifact.get()) })
    outputs.file(out)
    doLast {
        val components = listOf(
            Triple("app", "app", appArtifact.get()),
            Triple("runtime", "runtime", runtimeArtifact.get()),
            Triple("ffmpeg", "native/ffmpeg/$platformToken", ffmpegArtifact.get()),
        ).joinToString(",\n") { (id, target, artifact) ->
            """    {"id":"$id","target":"$target","artifact":"$artifact"}"""
        }
        out.get().asFile.writeText(
            """{
  "version": 1,
  "release": "$releaseVersion",
  "platform": "$platformToken",
  "components": [
$components
  ]
}
"""
        )
    }
}

// ======================================================================================
// macOS arm64: Recita.app (spec §9 / decision 68, docs/dev/updater.md "macOS bundle mode")
//
//   Recita.app/Contents/
//     Info.plist                          packaging/macos/Info.plist, filled in
//     MacOS/recita                        the native updater = the bundle's main executable
//     runtime/                            jlinkRuntime (bin/java is what MacExecLauncher execv's)
//     native/ffmpeg/macosx-arm64/         ffmpeg + dylibs (-Dshare.ffmpeg.path=<this>/..)
//     Resources/sami.icns, updater.properties,
//               seed/{app/app.jar, app/version.json, installed.json}
//
// stageMacApp -> checkMacBundleVersion -> signMacApp -> selfTestMacApp -> notarizeMacApp (opt-in)
//   -> packageMacBundleZip + packageMacDmg -> releaseChecksums -> releaseMacosArm64
//
// The bundle zip and the DMG are built from the signed (and, when enabled, stapled) app, so they
// always carry the final signature. Every output name carries the platform token so the CI release
// job, which merges the Windows and macOS artifacts, never sees two files with the same name.
// ======================================================================================

/** Always macosx-arm64, whatever host this script is configured on (the tasks only run on a Mac). */
val macToken = "macosx-arm64"
val macBundleZipName = "Recita-$macToken.app.zip"
val macDmgName = "install-recita-$macToken.dmg"
val macDir: Provider<Directory> = layout.buildDirectory.dir("mac")
val macAppDir: Provider<Directory> = macDir.map { it.dir("Recita.app") }
val macEntitlements: File = file("macos/recita.entitlements")
val macInfoPlistTemplate: File = file("macos/Info.plist")

/** `-PmacSignIdentity="Developer ID Application: … (TEAMID)"`; the default `-` signs ad-hoc. */
val macSignIdentity: String = providers.gradleProperty("macSignIdentity")
    .map { it.trim() }.filter { it.isNotEmpty() }.getOrElse("-")
val macAdHoc: Boolean = macSignIdentity == "-"
/** `-PmacNotarize=true`: notarize and staple the app and the DMG (needs a real identity and the
 * NOTARY_KEY_PATH / NOTARY_KEY_ID / NOTARY_ISSUER environment). */
val macNotarize: Boolean = providers.gradleProperty("macNotarize").map { it.toBoolean() }.getOrElse(false)

/** Bump to force a bundle update when something the hash below cannot see changed (for example
 * the jlink flags in [JlinkRuntimeTask]). */
val bundleVersionSalt = "1"

/** The component `version` token the updater accepts (`ComponentDescriptor.VERSION_PATTERN`). */
val bundleVersionPattern = Regex("""^[A-Za-z0-9._-]{1,64}$""")

fun sha256Hex(file: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** `project.exec` is gone in Gradle 9; this is the documented replacement for build scripts. */
interface InjectedExecOps { @get:Inject val execOps: ExecOperations }
val macExec: ExecOperations = objects.newInstance<InjectedExecOps>().execOps

class MacRunResult(val exitCode: Int, val stdout: String, val stderr: String)

/**
 * Runs a macOS tool. [label] is what errors name, never the command line: notarytool's arguments
 * carry the API key id and issuer, which must not reach the log.
 */
fun macRun(command: List<String>, label: String = command.take(2).joinToString(" "), failOnError: Boolean = true): MacRunResult {
    val out = java.io.ByteArrayOutputStream()
    val err = java.io.ByteArrayOutputStream()
    val result = macExec.exec {
        commandLine(command)
        standardOutput = out
        errorOutput = err
        isIgnoreExitValue = true
    }
    val run = MacRunResult(result.exitValue, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    if (failOnError && run.exitCode != 0) {
        throw GradleException("$label failed (exit ${run.exitCode}):\n${run.stdout}${run.stderr}")
    }
    return run
}

/** Deletes a tree without following symlinks (the DMG staging folder links to /Applications,
 * and Kotlin's File.deleteRecursively would walk into it). */
fun rmTree(dir: File) {
    if (dir.exists() || java.nio.file.Files.isSymbolicLink(dir.toPath())) macRun(listOf("rm", "-rf", dir.absolutePath))
}

val MH_EXECUTE = 2

/**
 * The Mach-O `filetype` of [file] (MH_EXECUTE = 2, MH_DYLIB = 6, MH_BUNDLE = 8, ...), or null when it
 * is not a Mach-O. Thin 64/32-bit little-endian images and fat (universal) images; for a fat image
 * the first slice decides. Java class files share the fat magic 0xcafebabe, but their next word
 * (the class-file version) is >= 45, while a fat header's is the (small) architecture count.
 */
fun machOFileType(file: File): Int? = java.io.RandomAccessFile(file, "r").use { raf ->
    if (raf.length() < 32) return@use null
    fun thinAt(offset: Long): Int? {
        if (offset < 0 || offset + 16 > raf.length()) return null
        val header = ByteArray(16)
        raf.seek(offset)
        raf.readFully(header)
        val le = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val magic = le.getInt(0)
        return if (magic == 0xfeedfacf.toInt() || magic == 0xfeedface.toInt()) le.getInt(12) else null
    }
    val head = ByteArray(32)
    raf.readFully(head)
    val be = java.nio.ByteBuffer.wrap(head)  // big-endian
    when (be.getInt(0)) {
        0xcafebabe.toInt() -> be.getInt(4).takeIf { it in 1..29 }?.let { thinAt(be.getInt(16).toLong() and 0xffffffffL) }
        0xcafebabf.toInt() -> be.getInt(4).takeIf { it in 1..29 }?.let { thinAt(be.getLong(16)) }
        else -> thinAt(0)
    }
}

/**
 * Notarizes [file] (a zip of the app, or the DMG) with an App Store Connect API key, waits for
 * the verdict and staples the ticket to [stapleTarget] (the app for a zip: a zip cannot be
 * stapled). The credentials come from the environment and appear in no log line.
 */
fun notarize(file: File, stapleTarget: File = file) {
    fun env(name: String): String = System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: throw GradleException("-PmacNotarize=true needs $name in the environment")
    val keyPath = env("NOTARY_KEY_PATH")
    val keyId = env("NOTARY_KEY_ID")
    val issuer = env("NOTARY_ISSUER")
    if (!File(keyPath).isFile) throw GradleException("NOTARY_KEY_PATH does not name a file")
    val credentials = listOf("--key", keyPath, "--key-id", keyId, "--issuer", issuer)
    logger.lifecycle("Notarizing {} (this waits for Apple)", file.name)
    val submit = macRun(
        listOf("xcrun", "notarytool", "submit", file.absolutePath) + credentials +
            listOf("--wait", "--timeout", "45m", "--output-format", "json"),
        label = "xcrun notarytool submit ${file.name}", failOnError = false,
    )
    val verdict = runCatching { groovy.json.JsonSlurper().parseText(submit.stdout) as Map<*, *> }.getOrNull()
    val id = verdict?.get("id")?.toString()
    val status = verdict?.get("status")?.toString()
    logger.lifecycle("notarytool: submission {} status {}", id, status)
    if (status != "Accepted") {
        if (id != null) {
            val log = macRun(listOf("xcrun", "notarytool", "log", id) + credentials,
                label = "xcrun notarytool log", failOnError = false)
            logger.error(log.stdout)
        }
        throw GradleException("Notarization of ${file.name} was not accepted (status $status, exit ${submit.exitCode}): ${submit.stderr}")
    }
    macRun(listOf("xcrun", "stapler", "staple", stapleTarget.absolutePath))
    macRun(listOf("xcrun", "stapler", "validate", stapleTarget.absolutePath))
}

/**
 * The bundle's version identity: a short hex hash over everything that can change the bytes of
 * Recita.app, and over nothing that cannot. In particular it does **not** depend on appVersion or
 * releaseVersion: the app itself updates through the `app` component, and a bundle update re-asks
 * for microphone/camera permission on an unsigned build, so the bundle must only "change" when it
 * really does.
 *
 * Inputs: the JDK build and the final module list (both read from the jlink runtime's `release`
 * file, which jlink writes as `JAVA_RUNTIME_VERSION=…` / `MODULES=…`), the GraalVM, Kotlin,
 * kotlinx-serialization and ffmpeg versions, the updater endpoint, the signing identity and
 * notarization switch, and the content of
 * `updater/src/main`, `shared/src/main`, `updater-ui/src/main`, `updater/build.gradle.kts`,
 * `updater-ui/build.gradle.kts`, `packaging/macos` and
 * `app/icons/sami.icns`. Test sources are left out on purpose: they never reach the bundle.
 *
 * It is computed once, here, into a file; the Info.plist, the seed installed.json and the manifest
 * all read that one file, and [checkMacBundleVersion] asserts they agree.
 */
abstract class BundleVersionTask : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input abstract val properties: MapProperty<String, String>

    @get:Internal abstract val rootDirectory: DirectoryProperty

    @get:OutputFile abstract val versionFile: RegularFileProperty

    /** The hashed lines, kept for diagnosing an unexpected bundle update (diff two builds). */
    @get:OutputFile abstract val inputsReport: RegularFileProperty

    @TaskAction
    fun compute() {
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        fun sha(bytes: ByteArray) = hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
        val root = rootDirectory.get().asFile
        val lines = mutableListOf<String>()
        properties.get().toSortedMap().forEach { (key, value) -> lines += "$key=$value" }
        sources.files.filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath to it }
            .sortedBy { it.first }
            .forEach { (path, file) -> lines += "file $path ${sha(file.readBytes())}" }
        val text = lines.joinToString("\n", postfix = "\n")
        val version = sha(text.toByteArray(Charsets.UTF_8)).take(16)
        check(Regex("""^[A-Za-z0-9._-]{1,64}$""").matches(version))
        versionFile.get().asFile.writeText("$version\n")
        inputsReport.get().asFile.writeText(text)
        logger.lifecycle("bundleVersion = {} ({} inputs)", version, lines.size)
    }
}

val computeBundleVersion = tasks.register<BundleVersionTask>("computeBundleVersion") {
    group = "recita packaging"
    description = "Computes the macOS bundle's version identity (a hash of what the bundle contains)."
    rootDirectory.set(rootProject.layout.projectDirectory)
    sources.from(
        rootProject.fileTree("updater/src/main"),
        rootProject.fileTree("shared/src/main"),
        rootProject.file("updater/build.gradle.kts"),
        // The progress window is embedded in the updater binary, so a UI change changes the bundle.
        rootProject.fileTree("updater-ui/src/main"),
        rootProject.file("updater-ui/build.gradle.kts"),
        fileTree("macos") { exclude("**/.DS_Store") },
        rootProject.file("app/icons/sami.icns"),
        // JAVA_RUNTIME_VERSION + MODULES: the JDK build and the final (jdeps + explicit) module list.
        jlinkRuntime.flatMap { it.runtimeDir.file("release") },
    )
    properties.put("salt", bundleVersionSalt)
    properties.put("platform", macToken)
    properties.put("jdk.feature", "25")
    properties.put("jlink.extraModules", jlinkRuntime.flatMap { it.extraModules }.map { it.sorted().joinToString(",") })
    properties.put("graalvm.jdk", libs.versions.graalvm.jdk.get())
    properties.put("graalvm.runtime", javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(libs.versions.graalvm.jdk.get().toInt()))
        vendor.set(JvmVendorSpec.GRAAL_VM)
    }.map { it.metadata.javaRuntimeVersion })
    properties.put("graalvm.sdk", libs.versions.graalvm.sdk.get())
    properties.put("graalvm.buildtools", libs.versions.graalvm.buildtools.get())
    properties.put("kotlin", versionCatalogs.named("libs").findVersion("kotlin").get().requiredVersion)
    properties.put("kotlinx.serialization", libs.versions.kotlinx.serialization.get())
    properties.put("ffmpeg", libs.versions.ffmpeg.get())
    properties.put("endpoint", updateEndpoint)
    // Moving from the ad-hoc pilot to Developer ID (or to another identity, or to notarized builds)
    // must reach installed bundles, so the signing setup is part of the identity.
    properties.put("signing", macSignIdentity)
    properties.put("notarized", macNotarize.toString())
    versionFile.set(layout.buildDirectory.file("generated/mac/bundle-version.txt"))
    inputsReport.set(layout.buildDirectory.file("generated/mac/bundle-version-inputs.txt"))
}

val bundleVersionFile: Provider<RegularFile> = computeBundleVersion.flatMap { it.versionFile }

fun readBundleVersion(): String {
    val version = bundleVersionFile.get().asFile.readText().trim()
    check(bundleVersionPattern.matches(version)) { "bundleVersion '$version' does not match $bundleVersionPattern" }
    return version
}

/**
 * The bundle's seed ledger, `Contents/Resources/seed/installed.json` (read by `BundleSeeder`):
 * the release, the seeded `app` (checksum identity, the same zip the manifest names) and the
 * running bundle (`@bundle`, version identity). `installedAt` is left out: the seeder stamps it.
 */
val generateMacSeedLedger = tasks.register("generateMacSeedLedger") {
    group = "recita packaging"
    description = "Writes the macOS bundle's seed installed.json."
    val out = layout.buildDirectory.file("generated/mac-seed/installed.json")
    val appZip = packageAppZip.flatMap { it.archiveFile }
    inputs.property("release", releaseVersion)
    inputs.file(appZip)
    inputs.file(bundleVersionFile)
    outputs.file(out)
    doLast {
        out.get().asFile.writeText(
            """{
  "version": 1,
  "release": "$releaseVersion",
  "components": {
    "app": {"target":"app","checksum":"${sha256Hex(appZip.get().asFile)}"},
    "bundle": {"target":"@bundle","version":"${readBundleVersion()}"}
  },
  "failedReleases": []
}
"""
        )
    }
}

/**
 * The macOS release manifest: `app` (checksum identity, as on Windows) and `bundle` (the running
 * `.app`, target `@bundle`, version identity). No runtime/ffmpeg components: on macOS both live
 * inside the bundle. The server passes `version` through to the updater.
 */
val generateMacReleaseManifest = tasks.register("generateMacReleaseManifest") {
    group = "recita packaging"
    description = "Writes manifest-$macToken.json (components app + bundle)."
    val out = releaseDir.map { it.file("manifest-$macToken.json") }
    val appArtifact = packageAppZip.flatMap { it.archiveFileName }
    inputs.property("release", releaseVersion)
    inputs.property("app", appArtifact)
    inputs.property("bundle", macBundleZipName)
    inputs.file(bundleVersionFile)
    outputs.file(out)
    doLast {
        out.get().asFile.writeText(
            """{
  "version": 1,
  "release": "$releaseVersion",
  "platform": "$macToken",
  "components": [
    {"id":"app","target":"app","artifact":"${appArtifact.get()}"},
    {"id":"bundle","target":"@bundle","artifact":"$macBundleZipName","version":"${readBundleVersion()}"}
  ]
}
"""
        )
    }
}

val stageMacApp = tasks.register<Sync>("stageMacApp") {
    group = "recita packaging"
    description = "Assembles Recita.app (unsigned) under build/mac/Recita.app."
    into(macAppDir)
    dependsOn(computeBundleVersion)
    inputs.property("release", releaseVersion)
    inputs.file(bundleVersionFile)

    from(macInfoPlistTemplate) {
        into("Contents")
        filter { line ->
            line.replace("@RELEASE_VERSION@", releaseVersion).replace("@BUNDLE_VERSION@", readBundleVersion())
        }
    }
    from(updaterBinary) { into("Contents/MacOS"); filePermissions { unix("0755") } }  // -> recita
    from(jlinkRuntime.flatMap { it.runtimeDir }) {
        into("Contents/runtime")
        eachFile { permissions { unix(if (file.canExecute()) "0755" else "0644") } }
    }
    from(videoNatives) {
        into("Contents/native/ffmpeg")
        include("$macToken/**")
        eachFile { permissions { unix(if (file.canExecute()) "0755" else "0644") } }
    }
    from(rootProject.file("app/icons/sami.icns")) { into("Contents/Resources") }
    from(generateUpdaterProperties) { into("Contents/Resources") }
    from(appJar) { into("Contents/Resources/seed/app"); rename { "app.jar" } }
    from(appVersionJson) { into("Contents/Resources/seed/app") }
    from(generateMacSeedLedger) { into("Contents/Resources/seed") }

    doFirst {
        // A previous build's signing leaves files that Sync must be able to overwrite.
        destinationDir.walkTopDown().filter { it.isFile && !it.canWrite() }.forEach { it.setWritable(true) }
    }
    doLast {
        // The paths MacBundle / MacExecLauncher / BundleSeeder resolve.
        listOf(
            "Contents/MacOS/recita", "Contents/runtime/bin/java",
            "Contents/native/ffmpeg/$macToken/ffmpeg",
        ).forEach { path ->
            val file = destinationDir.resolve(path)
            check(file.isFile) { "$file is missing from the staged app" }
            check(file.canExecute()) { "$file is missing its executable bit" }
        }
        listOf(
            "Contents/Info.plist", "Contents/Resources/sami.icns", "Contents/Resources/updater.properties",
            "Contents/Resources/seed/app/app.jar", "Contents/Resources/seed/app/version.json",
            "Contents/Resources/seed/installed.json",
        ).forEach { path -> check(destinationDir.resolve(path).isFile) { "$path is missing from the staged app" } }
    }
}

/**
 * The updater rejects a bundle whose seed `@bundle` version differs from the release's
 * descriptor `version`, and blacklists that release. Catch the mismatch here instead.
 */
val checkMacBundleVersion = tasks.register("checkMacBundleVersion") {
    group = "recita packaging"
    description = "Fails unless Info.plist, the seed installed.json and the manifest carry the same bundleVersion."
    dependsOn(stageMacApp, generateMacReleaseManifest)
    doLast {
        val expected = readBundleVersion()
        val slurper = groovy.json.JsonSlurper()
        val app = macAppDir.get().asFile

        val manifest = slurper.parse(releaseDir.get().file("manifest-$macToken.json").asFile) as Map<*, *>
        val manifestBundles = (manifest["components"] as List<*>).map { it as Map<*, *> }.filter { it["target"] == "@bundle" }
        check(manifestBundles.size == 1) { "the manifest must have exactly one @bundle component, got $manifestBundles" }
        check(manifestBundles.single()["version"] == expected) {
            "manifest bundle version ${manifestBundles.single()["version"]} != bundleVersion $expected"
        }

        val seed = slurper.parse(app.resolve("Contents/Resources/seed/installed.json")) as Map<*, *>
        val seedComponents = (seed["components"] as Map<*, *>).values.map { it as Map<*, *> }
        val seedBundles = seedComponents.filter { it["target"] == "@bundle" }
        check(seedBundles.size == 1) { "the seed installed.json must have exactly one @bundle entry, got $seedBundles" }
        check(seedBundles.single()["version"] == expected) {
            "seed installed.json bundle version ${seedBundles.single()["version"]} != manifest bundleVersion $expected " +
                "(the updater would reject this bundle and blacklist the release)"
        }
        check(seed["release"] == manifest["release"]) { "seed release ${seed["release"]} != manifest release ${manifest["release"]}" }
        val appZip = packageAppZip.get().archiveFile.get().asFile
        check(seedComponents.single { it["target"] == "app" }["checksum"] == sha256Hex(appZip)) {
            "the seed app checksum is not the sha256 of ${appZip.name}"
        }

        val plist = app.resolve("Contents/Info.plist").readText()
        check(Regex("""<key>RecitaBundleVersion</key>\s*<string>${Regex.escape(expected)}</string>""").containsMatchIn(plist)) {
            "Info.plist RecitaBundleVersion is not $expected"
        }
        check("@RELEASE_VERSION@" !in plist && "@BUNDLE_VERSION@" !in plist) { "Info.plist has unreplaced tokens" }
        if (hostIsMac) {
            macRun(listOf("plutil", "-lint", app.resolve("Contents/Info.plist").absolutePath, macEntitlements.absolutePath))
        }
        logger.lifecycle("bundleVersion {} agrees across Info.plist, seed installed.json and the manifest", expected)
    }
}

/** One `codesign` call. Executables get the entitlements; libraries never need them. */
fun codesign(target: File, entitled: Boolean) {
    val command = mutableListOf("codesign", "--force", "--sign", macSignIdentity)
    if (!macAdHoc) {
        command += listOf("--options", "runtime", "--timestamp")
        if (entitled) command += listOf("--entitlements", macEntitlements.absolutePath)
    }
    command += target.absolutePath
    macRun(command, label = "codesign ${target.name}")
}

/**
 * Signs Recita.app inside-out: every Mach-O under `Contents/runtime` and `Contents/native` (found by
 * their magic bytes, deepest first), then `runtime/bin/java`, then `MacOS/recita`, then the bundle.
 *
 * Ad-hoc (`-`, the default) still signs the **whole** bundle: the updater accepts a new bundle only
 * if `codesign --verify --deep --strict` passes, and an unsigned or partly signed bundle fails it.
 * With a real identity every signature gets the hardened runtime and a secure timestamp
 * (notarization requires both), and the executables get packaging/macos/recita.entitlements.
 */
val signMacApp = tasks.register("signMacApp") {
    group = "recita packaging"
    description = "Code-signs Recita.app inside-out (-PmacSignIdentity, default ad-hoc)."
    dependsOn(checkMacBundleVersion)
    doFirst {
        if (macNotarize && macAdHoc) {
            throw GradleException("-PmacNotarize=true needs a Developer ID identity: pass -PmacSignIdentity=...")
        }
    }
    doLast {
        val app = macAppDir.get().asFile
        val contents = app.resolve("Contents")
        logger.lifecycle("Signing {} with {}", app.name, if (macAdHoc) "an ad-hoc signature" else "a Developer ID identity")
        // Finder info, resource forks and quarantine attributes make `codesign --strict` fail.
        macRun(listOf("xattr", "-cr", app.absolutePath))

        val javaExe = contents.resolve("runtime/bin/java")
        val main = contents.resolve("MacOS/recita")
        val nested = listOf("runtime", "native")
            .flatMap { dir -> contents.resolve(dir).walkTopDown().filter { it.isFile }.toList() }
            .filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it != javaExe }
            .mapNotNull { file -> machOFileType(file)?.let { file to it } }
            .sortedWith(compareByDescending<Pair<File, Int>> { it.first.toPath().nameCount }.thenBy { it.first.path })
        check(nested.any { it.first.name == "ffmpeg" }) { "no Mach-O ffmpeg found under Contents/native" }
        check(nested.any { it.first.name == "libjvm.dylib" }) { "no libjvm.dylib found under Contents/runtime" }
        nested.forEach { (file, type) -> codesign(file, entitled = type == MH_EXECUTE) }
        logger.lifecycle("Signed {} nested Mach-O files", nested.size)

        check(machOFileType(javaExe) == MH_EXECUTE) { "$javaExe is not a Mach-O executable" }
        codesign(javaExe, entitled = true)
        check(machOFileType(main) == MH_EXECUTE) { "$main is not a Mach-O executable" }
        codesign(main, entitled = true)
        codesign(app, entitled = true)

        val verify = macRun(listOf("codesign", "--verify", "--deep", "--strict", "--verbose=2", app.absolutePath))
        logger.lifecycle((verify.stdout + verify.stderr).trim())
        logger.lifecycle(macRun(listOf("codesign", "-dv", app.absolutePath)).stderr.trim())
    }
}

/** The check the previous updater runs on every new bundle before installing it. */
val selfTestMacApp = tasks.register("selfTestMacApp") {
    group = "recita packaging"
    description = "Runs Recita.app/Contents/MacOS/recita --self-test; fails on a non-zero exit."
    dependsOn(signMacApp)
    doLast {
        val exe = macAppDir.get().asFile.resolve("Contents/MacOS/recita")
        val run = macRun(listOf(exe.absolutePath, "--self-test"), failOnError = false)
        if (run.exitCode != 0) {
            throw GradleException("recita --self-test exited ${run.exitCode}:\n${run.stdout}${run.stderr}")
        }
        logger.lifecycle("recita --self-test passed")
    }
}

/** Opt-in (`-PmacNotarize=true`): notarize the signed app and staple the ticket to it. */
val notarizeMacApp = tasks.register("notarizeMacApp") {
    group = "recita packaging"
    description = "Notarizes and staples Recita.app (only with -PmacNotarize=true)."
    dependsOn(selfTestMacApp)
    onlyIf { macNotarize }
    doLast {
        val app = macAppDir.get().asFile
        val zip = macDir.get().file("notarize/Recita.app.zip").asFile
        zip.parentFile.mkdirs()
        zip.delete()
        macRun(listOf("ditto", "-c", "-k", "--keepParent", app.absolutePath, zip.absolutePath))
        notarize(zip, stapleTarget = app)
        zip.delete()
    }
}

/**
 * The `@bundle` component: `Recita-macosx-arm64.app.zip`, built with ditto from the signed (and
 * stapled) app, `Recita.app/` at the top. Extended attributes, resource forks and ACLs are left
 * out: a signed bundle needs none of them, and stray ones break `codesign --strict`.
 *
 * Then it does what `DittoBundleInstaller` will do on a client: extract with ditto, verify, and run
 * the self-test on the extracted copy.
 */
val packageMacBundleZip = tasks.register("packageMacBundleZip") {
    group = "recita packaging"
    description = "Builds $macBundleZipName (the @bundle update component)."
    dependsOn(selfTestMacApp, notarizeMacApp)
    val out = releaseDir.map { it.file(macBundleZipName) }
    outputs.file(out)
    outputs.upToDateWhen { false }  // its input, the signed app, is not a tracked output
    doLast {
        val app = macAppDir.get().asFile
        val zip = out.get().asFile
        zip.parentFile.mkdirs()
        zip.delete()
        macRun(listOf("ditto", "-c", "-k", "--norsrc", "--noextattr", "--noacl", "--keepParent",
            app.absolutePath, zip.absolutePath))

        val names = java.util.zip.ZipFile(zip).use { z -> z.entries().asSequence().map { it.name }.toList() }
        val tops = names.map { it.substringBefore('/') }.toSet()
        check(tops == setOf("Recita.app") && names.any { it.startsWith("Recita.app/") }) {
            "$macBundleZipName must have Recita.app/ as its only top-level entry, got $tops"
        }
        listOf("Contents/Info.plist", "Contents/MacOS/recita", "Contents/_CodeSignature/CodeResources",
            "Contents/runtime/bin/java", "Contents/native/ffmpeg/$macToken/ffmpeg",
            "Contents/Resources/updater.properties", "Contents/Resources/seed/installed.json",
            "Contents/Resources/seed/app/app.jar", "Contents/Resources/seed/app/version.json",
        ).forEach { check("Recita.app/$it" in names) { "$macBundleZipName is missing Recita.app/$it" } }

        val probe = macDir.get().dir("zip-probe").asFile
        rmTree(probe)
        probe.mkdirs()
        macRun(listOf("ditto", "-x", "-k", zip.absolutePath, probe.absolutePath))
        val extracted = probe.resolve("Recita.app")
        macRun(listOf("codesign", "--verify", "--deep", "--strict", "--verbose=2", extracted.absolutePath),
            label = "codesign --verify of the extracted $macBundleZipName")
        val selfTest = macRun(listOf(extracted.resolve("Contents/MacOS/recita").absolutePath, "--self-test"), failOnError = false)
        check(selfTest.exitCode == 0) { "the extracted bundle's recita --self-test exited ${selfTest.exitCode}" }
        rmTree(probe)
        logger.lifecycle("{}: Recita.app/ at the top, signature and self-test pass after ditto -x", zip.name)
    }
}

/**
 * First install: `install-recita-macosx-arm64.dmg`, a compressed HFS+ image holding the signed (and
 * stapled) Recita.app and an Applications symlink to drag it onto. Signed with a real identity, and
 * notarized and stapled when enabled.
 */
val packageMacDmg = tasks.register("packageMacDmg") {
    group = "recita packaging"
    description = "Builds $macDmgName (first install)."
    dependsOn(selfTestMacApp, notarizeMacApp)
    mustRunAfter(packageMacBundleZip)
    val out = releaseDir.map { it.file(macDmgName) }
    outputs.file(out)
    outputs.upToDateWhen { false }
    doLast {
        val app = macAppDir.get().asFile
        val dmg = out.get().asFile
        val root = macDir.get().dir("dmg-root").asFile
        rmTree(root)
        root.mkdirs()
        macRun(listOf("ditto", app.absolutePath, root.resolve("Recita.app").absolutePath))
        java.nio.file.Files.createSymbolicLink(root.resolve("Applications").toPath(), java.nio.file.Path.of("/Applications"))
        dmg.parentFile.mkdirs()
        dmg.delete()
        // hdiutil intermittently fails with "Resource busy" on CI runners; a retry clears it.
        val create = listOf("hdiutil", "create", "-volname", "Recita", "-fs", "HFS+", "-format", "UDZO",
            "-srcfolder", root.absolutePath, "-ov", dmg.absolutePath)
        var attempt = 1
        while (true) {
            val run = macRun(create, failOnError = false)
            if (run.exitCode == 0) break
            if (attempt == 3) throw GradleException("hdiutil create failed 3 times:\n${run.stdout}${run.stderr}")
            logger.warn("hdiutil create failed (attempt {}), retrying: {}", attempt, run.stderr.trim())
            Thread.sleep(5_000L * attempt)
            attempt++
        }
        rmTree(root)
        if (!macAdHoc) macRun(listOf("codesign", "--force", "--sign", macSignIdentity, "--timestamp", dmg.absolutePath))
        if (macNotarize) notarize(dmg)
        macRun(listOf("hdiutil", "verify", dmg.absolutePath))
        logger.lifecycle("{}: {} bytes", dmg.name, dmg.length())
    }
}

val releaseChecksums = tasks.register<Sha256SidecarTask>("releaseChecksums") {
    group = "recita packaging"
    description = "Writes .sha256 sidecars for the release artifacts."
    if (hostIsMac) {
        artifacts.from(packageAppZip, packageMacBundleZip, packageMacDmg, generateMacReleaseManifest)
    } else {
        artifacts.from(
            packageAppZip, packageRuntimeZip, packageFfmpegZip,
            if (hostIsWindows) packageInstallBundleZip else packageInstallBundle,
            generateReleaseManifest,
        )
    }
}

/** Fails before jlink / native-image run for minutes when the host cannot build [platform]. */
fun requireHost(taskName: String, platform: String, ok: Boolean) {
    if (ok) return
    val message = "$taskName must run on $platform: jlink and native-image only build for the host " +
        "(this host is '${System.getProperty("os.name")}')."
    gradle.taskGraph.whenReady {
        if (hasTask(":packaging:$taskName")) throw GradleException(message)
    }
}
requireHost("releaseLinuxX64", "Linux", hostIsLinux)
requireHost("releaseWindowsX64", "Windows", hostIsWindows)
// Every Mac task, not only the aggregate: staging on another host would put that host's
// binaries into a "macosx-arm64" bundle.
// signtool and PowerShell exist only on Windows (-PwinSign=true on another host already failed above).
requireHost("signWindowsBinaries", "Windows", hostIsWindows)
requireHost("checkWindowsRuntimeSignatures", "Windows", hostIsWindows)
listOf("releaseMacosArm64", "stageMacApp", "signMacApp", "packageMacBundleZip", "packageMacDmg").forEach {
    requireHost(it, "macOS on Apple Silicon", hostIsMac && hostIsArm64)
}

tasks.register("releaseMacosArm64") {
    group = "recita packaging"
    description = "macOS arm64 host only: builds build/release/<version>/{app-$macToken.zip,$macBundleZipName,$macDmgName,manifest-$macToken.json} + sidecars."
    dependsOn(releaseChecksums)
}

tasks.register("releaseLinuxX64") {
    group = "recita packaging"
    description = "Linux host only: builds build/release/<version>/{app-linux-x86_64.zip,install-recita-linux-x64.tar.gz} + sidecars."
    dependsOn(releaseChecksums)
}

val releaseWindowsX64 = tasks.register("releaseWindowsX64") {
    group = "recita packaging"
    description = "Windows host only: builds build/release/<version>/{app-windows-x86_64.zip,install-recita-windows-x64.zip} + sidecars (needs MSVC for recita.exe)."
    dependsOn(releaseChecksums)
    // Signed builds also report whether the jlink'd Temurin runtime already carries signatures.
    if (winSign) dependsOn(checkWindowsRuntimeSignatures)
}

// --------------------------------------------------------------------------------------
// Publishing (docs/dev/releasing.md): only GitHub releases tagged on master and built by CI reach
// share_web, through `tools/release/release.sh <x.y.z> --from-github`. Gradle builds and checks; it
// never uploads. publishWindowsRelease is kept only to say so.
// --------------------------------------------------------------------------------------

val releaseScript: File = rootProject.file("tools/release/release.sh")

/** The serverBaseUrl the app and updater are built with (same normalisation as :app). */
val publishServerBaseUrl: String = providers.gradleProperty("serverBaseUrl")
    .map { it.trim().trimEnd('/') }.orElse("https://malenia.feld.cvut.cz/koubic").get()

/** Git Bash on Windows (not WSL's System32\bash.exe, which cannot see the Windows ssh config). */
fun bashExecutable(): String {
    if (!hostIsWindows) return "bash"
    val candidates = listOfNotNull(
        providers.gradleProperty("bashPath").orNull,
        "C:/Program Files/Git/bin/bash.exe",
        "C:/Program Files (x86)/Git/bin/bash.exe",
    )
    return candidates.firstOrNull { File(it).isFile }
        ?: throw GradleException("Git Bash not found (tried $candidates); pass -PbashPath=<path to bash.exe>.")
}

fun Exec.runReleaseScript(vararg mode: String) {
    executable = bashExecutable()
    val verifyApi = providers.gradleProperty("releaseVerifyApi").orNull
    args(listOf(releaseScript.absolutePath, releaseVersion, *mode, "--server", publishServerBaseUrl) +
        (if (verifyApi != null) listOf("--verify-api", verifyApi) else emptyList()))
}

val checkReleasePublishable = tasks.register<Exec>("checkReleasePublishable") {
    group = "recita packaging"
    description = "Fails fast (before the build) when the version is already published or not newer than the live release."
    runReleaseScript("--check-only")
}

// The server checks take seconds; a build takes minutes. Never build first and fail after.
releaseWindowsX64.configure { mustRunAfter(checkReleasePublishable) }
tasks.named("releaseChecksums") { mustRunAfter(checkReleasePublishable) }

// share_web is the production container every clinic updates from, and only GitHub master releases
// may reach it (tools/release/release.sh header). Fails before building anything.
tasks.register("publishWindowsRelease") {
    val version = releaseVersion   // read at configuration time (configuration-cache friendly)
    group = "recita packaging"
    description = "Removed: production releases come only from GitHub master (see docs/dev/releasing.md)."
    doFirst {
        throw GradleException(
            "Local builds are no longer published. Merge old_ui into master, tag v$version on master " +
                "and push the tag; CI builds a draft release. Then run: tools/release/release.sh " +
                "$version --from-github. To check a local build instead: " +
                "tools/release/release.sh $version --dry-run"
        )
    }
}
