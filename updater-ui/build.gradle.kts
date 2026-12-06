import java.awt.Image
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/**
 * The updater's progress window: a tiny Swing program the native-image updater (`:updater`) starts
 * on the bundled JRE while an update downloads and installs, and drives over stdin
 * (see `ProgressUiMain`). Plain Java with no dependencies, so the jar stays a few kilobytes and
 * starts fast on the jlink runtime (which includes `java.desktop`).
 *
 * The jar is not shipped on its own: `:updater` embeds it as a resource and extracts it to
 * `<install_dir>/updater-ui.jar` at run time.
 */
plugins {
    java
}

tasks.withType<JavaCompile>().configureEach {
    // The jar runs on whatever JRE an install has bundled. Compiling for 21 keeps it runnable on
    // any runtime from 21 up, independent of the (newer) JDK Gradle builds with.
    options.release.set(21)
    options.encoding = "UTF-8"
}

dependencies {
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

/**
 * The window icon: the app's own artwork (app/src/main/resources/drawable/sami_trans.png), scaled
 * down to 64x64. The source is ~2500x2500 — about 25 MB once decoded, which would not even fit the
 * window's `-Xmx48m` heap, and 380 KB of dead weight in the updater binary that embeds this jar.
 * ImageIO's PNG writer is deterministic, so the jar stays reproducible.
 */
val scaledIcon = tasks.register("scaledIcon") {
    val source = rootProject.file("app/src/main/resources/drawable/sami_trans.png")
    val outDir = layout.buildDirectory.dir("generated/icon")
    inputs.file(source)
    outputs.dir(outDir)
    doLast {
        val size = 64
        val original = ImageIO.read(source)
        val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = scaled.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.drawImage(original.getScaledInstance(size, size, Image.SCALE_SMOOTH), 0, 0, null)
        g.dispose()
        val target = outDir.get().file("org/example/updater/ui/icon.png").asFile
        target.parentFile.mkdirs()
        ImageIO.write(scaled, "png", target)
    }
}

tasks.processResources {
    from(scaledIcon)
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "org.example.updater.ui.ProgressUiMain"
    }
    // Byte-identical jars for identical inputs: the updater rewrites <install_dir>/updater-ui.jar
    // only when the embedded bytes differ, and :packaging hashes the updater binary that embeds it.
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

/** The jar `:updater` embeds as `org/example/updater/ui/progress-ui.jar`. */
configurations.consumable("progressUiJar")

artifacts {
    add("progressUiJar", tasks.jar)
}
