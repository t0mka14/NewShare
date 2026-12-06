import java.nio.file.Files

val hostIsWindows = System.getProperty("os.name").lowercase().contains("win")
val hostIsLinux = System.getProperty("os.name").lowercase().contains("linux")

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.graalvm.native)
}

/**
 * The `:updater-ui` progress-window jar. Not a code dependency: the updater never loads it, it
 * embeds the jar's bytes as a resource and runs it on the install's bundled JRE
 * (ProcessProgressWindow). Non-transitive: the jar has no dependencies and must stay alone.
 */
val progressUi by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    progressUi(project(path = ":updater-ui", configuration = "progressUiJar"))
    implementation(project(":shared"))
    // Deliberately dependency-light (§9): the updater is a candidate for native-image packaging
    // later, so it uses java.net.http.HttpClient instead of Ktor. kotlinx.serialization.json is
    // the one extra runtime dep, needed to decode VersionCheckResponse/AppVersionFile/UpdateMarker.
    implementation(libs.kotlinx.serialization.json)
    // macOS bundle mode: @CFunction chdir/execv (src/main/java/.../mac/MacExec.java). compileOnly —
    // native-image provides the SDK when building the image; on a plain JVM it is never loaded.
    compileOnly(libs.graalvm.nativeimage)

    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.kotlin.test)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

tasks.processResources {
    // -> org/example/updater/ui/progress-ui.jar, ProcessProgressWindow.RESOURCE. The native image
    // includes it through META-INF/native-image/org.example/updater/reachability-metadata.json.
    from(progressUi) {
        into("org/example/updater/ui")
        rename { "progress-ui.jar" }
    }
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "org.example.updater.MainKt"
    }
}

/**
 * GraalVM Community, downloaded on demand by the foojay toolchain resolver in
 * settings.gradle.kts. Nothing is installed system-wide and GRAALVM_HOME is not consulted, so a
 * fresh clone can build the native binary with no manual setup.
 *
 * Only `nativeCompile` uses this launcher — compilation still runs on the Gradle JVM, so :shared
 * and :app are entirely unaffected.
 */
val graalLauncher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(libs.versions.graalvm.jdk.get().toInt()))
    vendor.set(JvmVendorSpec.GRAAL_VM)
}

/**
 * Repairs the GraalVM launchers that Gradle's toolchain provisioning breaks.
 *
 * In the GraalVM tarball `bin/native-image` (and its two siblings) are symlinks into
 * `lib/svm/bin/`. Gradle's JDK auto-provisioning does not preserve symlinks, so they extract as
 * **zero-byte files** — `nativeCompile` then fails with a bare "A problem occurred starting
 * process", naming a binary that very much appears to exist. The real 25 MB launcher is present
 * the whole time, one directory away.
 *
 * Idempotent, and a no-op on a correctly-installed GraalVM (a manually installed one, or if
 * Gradle ever learns to keep symlinks).
 */
val repairGraalvmLaunchers = tasks.register("repairGraalvmLaunchers") {
    group = "native"
    description = "Restores bin/native-image symlinks that Gradle's JDK provisioning flattens."
    val home = graalLauncher.map { it.metadata.installationPath.asFile }
    // The toolchain is an external, mutable directory: no declared outputs, so never up-to-date.
    outputs.upToDateWhen { false }
    // Linux and macOS: the zero-byte symlink problem is a tarball/symlink artefact, and the macOS
    // tarball (Contents/Home/bin/native-image) has it too. The Windows GraalVM ships real
    // native-image.cmd / lib/svm/bin/native-image.exe files, nothing to repair.
    onlyIf { !hostIsWindows }
    doLast {
        val jdkHome = home.get().toPath()
        listOf("native-image", "native-image-configure", "native-image-utils").forEach { name ->
            val launcher = jdkHome.resolve("bin").resolve(name)
            val real = jdkHome.resolve("lib/svm/bin").resolve(name)
            val broken = Files.exists(launcher) &&
                !Files.isSymbolicLink(launcher) &&
                Files.size(launcher) == 0L
            if (broken && Files.isRegularFile(real) && Files.size(real) > 0L) {
                Files.delete(launcher)
                Files.createSymbolicLink(launcher, launcher.parent.relativize(real))
                logger.lifecycle("repaired empty GraalVM launcher: $launcher -> $real")
            }
        }
    }
}

tasks.named("nativeCompile") { dependsOn(repairGraalvmLaunchers) }

graalvmNative {
    // The reachability-metadata repository exists for third-party libraries that need reflection
    // config (Netty, Hibernate, ...). :updater has exactly one non-JDK dependency,
    // kotlinx-serialization-json, and every call site uses an explicit `X.serializer()` — there is
    // nothing to look up, so the download is skipped.
    metadataRepository { enabled.set(false) }

    binaries.named("main") {
        imageName.set("recita")
        // :updater does not apply the `application` plugin, so this cannot be inferred.
        mainClass.set("org.example.updater.MainKt")
        javaLauncher.set(graalLauncher)
        buildArgs.addAll(
            // Emit a real native binary or fail the build — never a fallback image that silently
            // still needs a JVM, which would defeat the whole point of shipping this standalone.
            "--no-fallback",
            "-O2",
            // Ctrl-C / SIGTERM terminate the process the way a normal executable does.
            "--install-exit-handlers",
            "-H:+ReportExceptionStackTraces",
        )
        if (hostIsWindows) {
            // The updater is a launcher that runs before the app window exists: a console window
            // flashing up on every start would be wrong. Link it as a GUI-subsystem executable
            // (PE Subsystem = 2). With /SUBSYSTEM:WINDOWS the linker wants WinMain, but the image's
            // entry point is the C runtime's `main`, so name mainCRTStartup as the entry explicitly.
            // Everything is logged to <install_dir>/updater.log (UpdaterLog), never to stdout/stderr.
            buildArgs.addAll(
                "-H:NativeLinkerOption=/SUBSYSTEM:WINDOWS",
                "-H:NativeLinkerOption=/ENTRY:mainCRTStartup",
            )
        }
    }
}

/** The native binary `:packaging` places at `<install_dir>/recita[.exe]` (§9). */
configurations.consumable("installUpdaterBinary")

artifacts {
    // nativeCompile writes <buildDir>/native/nativeCompile/<imageName>; imageName is pinned to
    // "recita" above, so this path is deterministic.
    add("installUpdaterBinary", layout.buildDirectory.file(if (hostIsWindows) "native/nativeCompile/recita.exe" else "native/nativeCompile/recita")) {
        builtBy(tasks.named("nativeCompile"))
    }
}
