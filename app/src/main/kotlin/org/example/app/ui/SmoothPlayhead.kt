package org.example.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos

/** How far the interpolated line may run ahead of the last reported position. */
private const val MAX_LEAD_SECONDS = 0.1

/**
 * The editor position line, moved on every display frame while playing.
 *
 * The playback service reports the frame the device has really rendered, but only in coarse,
 * irregular steps (one per written chunk, and the device clock itself advances per period). Drawn
 * as-is, the line stutters. Between reports this extrapolates on the frame clock at [sampleRate]:
 * - never more than [MAX_LEAD_SECONDS] past the last report, nor past [limit], so a stalled stream
 *   or a skipped cut cannot make the line run away;
 * - a report slightly behind the line holds it until it catches up, so the line never twitches back;
 * - a report further off in either direction (cut skipped, playback restarted) snaps the line.
 *
 * When not playing, [reported] is returned unchanged, so seeks and the stopped state are untouched.
 */
@Composable
internal fun rememberSmoothPosition(reported: Long?, isPlaying: Boolean, sampleRate: Int, limit: Long): State<Long?> {
    val active = isPlaying && sampleRate > 0
    val latestReported = rememberUpdatedState(reported)
    val latestLimit = rememberUpdatedState(limit)
    val latestActive = rememberUpdatedState(active)
    val smoothed = remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(active, sampleRate) {
        smoothed.value = null
        if (!active) return@LaunchedEffect
        val maxLead = (sampleRate * MAX_LEAD_SECONDS).toLong()
        var lastReported: Long? = null
        var anchorSample = 0L
        var anchorNanos = 0L
        // Extrapolate only after the first fresh report: until then the device is still filling its
        // buffer and the sound has not started.
        var running = false
        var shown = 0L
        while (true) {
            withFrameNanos { now ->
                val r = latestReported.value ?: return@withFrameNanos
                if (r != lastReported) {
                    if (lastReported != null) running = true
                    if (lastReported == null || shown - r > maxLead || r - shown > maxLead) shown = r
                    lastReported = r
                    anchorSample = r
                    anchorNanos = now
                }
                if (running) {
                    val extrapolated = anchorSample + ((now - anchorNanos) * sampleRate / 1_000_000_000L)
                    val capped = minOf(extrapolated, anchorSample + maxLead, latestLimit.value)
                    shown = maxOf(shown, capped)
                }
                smoothed.value = shown
            }
        }
    }

    return remember {
        derivedStateOf {
            if (latestActive.value) smoothed.value ?: latestReported.value else latestReported.value
        }
    }
}
