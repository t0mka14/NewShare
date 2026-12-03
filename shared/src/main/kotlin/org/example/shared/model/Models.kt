package org.example.shared.model

import kotlinx.serialization.Serializable

/**
 * Semver-ish `major.minor.patch` version, comparable for the updater's "is the server version
 * newer than the locally installed one" check (§9). Deliberately narrow: no pre-release/build
 * metadata, since the update package's `version.json` and the server's `version` field are both
 * plain `x.y.z` strings per spec.
 */
@Serializable
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int
) : Comparable<AppVersion> {

    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""^(\d+)\.(\d+)\.(\d+)$""")

        /**
         * Parses a plain `x.y.z` string. Returns `null` for anything malformed (missing parts,
         * non-numeric parts, extra pre-release/build suffixes, leading `v`, etc.) — callers treat
         * a malformed *remote* version as "not newer" (§10.1, §11: invalid response ⇒ launch
         * existing app without updating) rather than throwing.
         */
        fun parse(raw: String): AppVersion? {
            val match = PATTERN.matchEntire(raw.trim()) ?: return null
            val (major, minor, patch) = match.destructured
            return runCatching {
                AppVersion(major.toInt(), minor.toInt(), patch.toInt())
            }.getOrNull()
        }
    }
}

/**
 * Response body of `GET /api/version/latest?platform=<platform>` (§9 pt 1).
 *
 * A **release** is a set of independently downloadable **components**. The updater compares each
 * component against what it recorded at install time and fetches only the ones that differ, so a
 * release that only changes the bundled ffmpeg does not re-download the 77 MB app package.
 *
 * Transient — never persisted, so no `version` schema field per §12 (that requirement applies to
 * persisted file formats; this is a stateless API response).
 */
@Serializable
data class VersionCheckResponse(
    /** Plain `x.y.z`, ordered: the updater ignores a release that is not newer than the installed
     * one (§9 pt 2, §10.1 "malformed versions treated as not-newer"). */
    val release: String,
    val components: List<ComponentDescriptor> = emptyList(),
)

/**
 * One replaceable piece of the install.
 *
 * By default [checksum] is the identity: it identifies the artifact exactly and the updater records
 * it at install time, so "is this stale?" is one string comparison with no version semantics to get
 * wrong (the JDK, ffmpeg `7.1-1.5.11` and the app share no comparable format).
 *
 * [version] is the exception, for artifacts that are **not reproducible** — the signed macOS
 * `Recita.app` bundle zip differs byte-for-byte on every build even when nothing inside changed, so
 * checksum identity would re-download it (and, unsigned, re-trigger the mic/camera prompts) on
 * every release. When present it replaces the checksum as the identity; it is an opaque token
 * compared for equality only, never ordered. The checksum still verifies the download.
 */
@Serializable
data class ComponentDescriptor(
    /** Stable identity used as the ledger key and in logs, e.g. `app`, `runtime`, `ffmpeg`. */
    val id: String,
    /** Install-dir-relative directory this component owns wholesale, e.g. `native/ffmpeg/linux-x86_64`.
     * Validated by the updater before use — it is a path from the network. */
    val target: String,
    val url: String,
    /** SHA-256 of the artifact at [url], lowercase hex. Always the integrity check; also the
     * identity unless [version] is set. */
    val checksum: String,
    /** Opaque identity token (`^[A-Za-z0-9._-]{1,64}$`, the backend drops anything else). Absent in
     * every manifest that predates it, hence the default: old JSON decodes unchanged, and with the
     * default `encodeDefaults = false` a null is not written back out either. */
    val version: String? = null,
) {
    companion object {
        /** The shape the backend passes through; anything else is ignored by the updater. */
        val VERSION_PATTERN = Regex("""^[A-Za-z0-9._-]{1,64}$""")
    }
}

/**
 * On-disk `app/version.json` written inside the update package and read by the updater to know
 * the currently installed app version (§9 pt 2). Persisted ⇒ carries a schema `version` field
 * per §12, separate from the semantic `appVersion` string.
 */
@Serializable
data class AppVersionFile(
    val version: Int = 1,
    val appVersion: String
)
