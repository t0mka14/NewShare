package org.example.updater

import java.nio.file.Path

/**
 * What the user sees of an update in progress — in production a small window
 * ([ProcessProgressWindow]), in tests a recorder, and [NONE] where nothing should show.
 *
 * [Updater] drives it, and only while an update is actually being fetched or installed:
 * [downloading] is the one call that may bring a window up, and [Updater] makes it only after it
 * has decided to download (a release is planned and the free-space check passed). Runs with no
 * update, an unreachable server, a blacklisted release, too little space or a blocked bundle
 * never call it, so they never show anything.
 *
 * Implementations should never throw, but the caller does not rely on that: [Updater] wraps every
 * call so that a broken progress display can never cost the launch or stop an update. Calls come
 * from the updater's main thread, except [downloaded], which arrives on the downloading thread
 * through a [DownloadListener] and must therefore be cheap and never block (see
 * [DownloadListener]'s contract).
 */
interface UpdateProgress {
    /** An update to [release] starts downloading. May bring up the display (once per run). */
    fun downloading(release: String)

    /** Overall download progress, 0.0..1.0, never decreasing (see [DownloadMeter]). */
    fun downloaded(fraction: Double)

    /** A downloaded payload is being verified beyond its checksum (the macOS bundle's signature
     * check and self-test), which takes a while and has no measurable progress. */
    fun verifying()

    /** Files are about to be swapped. No measurable progress either. */
    fun installing()

    /**
     * Called right after [installing], before anything is moved: [targets] are the directories
     * about to be replaced. A display that runs from one of them — the progress window runs on
     * the bundled JRE, a `runtime` component or (macOS) the `@bundle` itself — must get out of
     * the way first: on Windows an open file blocks the rename, and on macOS the bundle is moved
     * from under it.
     */
    fun beforeSwap(targets: List<Path>)

    /** Removes the display for good. Idempotent; safe to call when nothing was ever shown. */
    fun close()

    companion object {
        /** Shows nothing. */
        val NONE: UpdateProgress = object : UpdateProgress {
            override fun downloading(release: String) = Unit
            override fun downloaded(fraction: Double) = Unit
            override fun verifying() = Unit
            override fun installing() = Unit
            override fun beforeSwap(targets: List<Path>) = Unit
            override fun close() = Unit
        }
    }
}

/**
 * Turns per-download byte counts into one overall fraction for [UpdateProgress.downloaded].
 *
 * The manifest carries no sizes, so the total of a multi-component update is unknown up front.
 * Instead each of the [components] downloads gets an equal share of the bar, filled in proportion
 * to that download's Content-Length. A download without a Content-Length (`total == -1`) leaves
 * its share empty until [completed] fills it. The result never moves backwards — a retry, a
 * Content-Length smaller than what was received, or a late callback cannot make the bar jump back.
 *
 * Thread-safe: [update] runs on the downloading thread, [completed] on the updater's thread.
 */
class DownloadMeter(private val components: Int) {
    init {
        require(components > 0) { "components must be positive" }
    }

    private var best = 0.0

    /** Progress of download number [index] (0-based): [received] of [total] bytes, total -1 if unknown. */
    @Synchronized
    fun update(index: Int, received: Long, total: Long): Double {
        val part = if (total > 0) (received.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
        return record((index.coerceIn(0, components - 1) + part) / components)
    }

    /** Download number [index] finished: its whole share is filled. The last one yields 1.0. */
    @Synchronized
    fun completed(index: Int): Double = record((index.coerceIn(0, components - 1) + 1).toDouble() / components)

    private fun record(fraction: Double): Double {
        if (fraction > best) best = fraction.coerceAtMost(1.0)
        return best
    }
}
