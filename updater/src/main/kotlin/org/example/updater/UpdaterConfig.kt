package org.example.updater

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * Resolves the two pieces of updater configuration that vary per deployment: the install root
 * and the version-check endpoint. Both are documented single configuration points so the pending
 * server contract (§13 open q1) can land without touching call sites.
 *
 * Endpoint precedence: CLI arg (`--endpoint=<url>`) > `updater.properties` (`endpoint=<url>`) > none.
 * The properties file sits beside the updater executable in `<install_dir>`, or — in macOS bundle
 * mode — at `<bundle>/Contents/Resources/updater.properties` (the install dir is user data there).
 * "None" is treated exactly like "unreachable" by [Updater] (§9 pt 4: proceed to launch the
 * existing app without updating).
 */
object UpdaterConfig {
    private const val PROPERTIES_FILE_NAME = "updater.properties"
    private const val ENDPOINT_KEY = "endpoint"
    private const val ENDPOINT_ARG_PREFIX = "--endpoint="
    private const val INSTALL_DIR_ARG_PREFIX = "--install-dir="

    /** Passed by the updater to the *new* bundle it just swapped in (`open -n ... --args`): the
     * release is already applied and its marker awaits the app's confirmation, so the new updater
     * must only launch — running recovery now would read the pending marker as a failed launch. */
    const val POST_BUNDLE_SWAP_ARG = "--post-bundle-swap"

    fun resolveEndpoint(installDir: Path, args: Array<String>, bundle: MacBundle? = null): String? {
        args.firstOrNull { it.startsWith(ENDPOINT_ARG_PREFIX) }
            ?.removePrefix(ENDPOINT_ARG_PREFIX)
            ?.let { return it }

        val propertiesFile = bundle?.propertiesFile ?: installDir.resolve(PROPERTIES_FILE_NAME)
        if (!Files.isRegularFile(propertiesFile)) return null
        val properties = Properties()
        Files.newInputStream(propertiesFile).use { properties.load(it) }
        return properties.getProperty(ENDPOINT_KEY)
    }

    /** Defaults to the process's working directory, which is `<install_dir>` per the §9 layout
     * (the updater is launched from there) — or, in macOS bundle mode ([bundle] non-null),
     * `~/Library/Application Support/Recita` under [home]. `--install-dir=` overrides both, mainly
     * for tests and for a dev-mode where the updater jar isn't actually sitting in the install root. */
    fun resolveInstallDir(args: Array<String>, bundle: MacBundle? = null, home: Path? = null): Path {
        val fromArgs = args.firstOrNull { it.startsWith(INSTALL_DIR_ARG_PREFIX) }
            ?.removePrefix(INSTALL_DIR_ARG_PREFIX)
        return when {
            fromArgs != null -> Path.of(fromArgs)
            bundle != null && home != null -> MacBundle.supportDir(home)
            else -> Path.of("").toAbsolutePath()
        }
    }

    fun isPostBundleSwap(args: Array<String>): Boolean = POST_BUNDLE_SWAP_ARG in args
}
