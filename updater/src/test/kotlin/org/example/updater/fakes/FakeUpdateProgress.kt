package org.example.updater.fakes

import org.example.updater.UpdateProgress
import java.nio.file.Path

/**
 * Records every [UpdateProgress] call as a string in [events]: `downloading:<release>`,
 * `downloaded:<fraction>`, `verifying`, `installing`, `beforeSwap:<target file names>`, `close`.
 *
 * [events] can be shared with other fakes (e.g. [FakeAppLauncher]'s `onLaunch`,
 * [FakeBundleInstaller]'s `onRelaunch`) so one list shows the order across all of them. With
 * [throwing] every call records itself and then throws, to prove the updater shrugs it off.
 */
class FakeUpdateProgress(
    val events: MutableList<String> = mutableListOf(),
    private val throwing: Boolean = false,
) : UpdateProgress {

    /** Just the `downloaded` fractions, in order. */
    val fractions: List<Double> get() = events.filter { it.startsWith("downloaded:") }.map { it.substringAfter(':').toDouble() }

    /** [events] without the `downloaded` entries, for asserting the coarse order. */
    val milestones: List<String> get() = events.filterNot { it.startsWith("downloaded:") }

    override fun downloading(release: String) = record("downloading:$release")
    override fun downloaded(fraction: Double) = record("downloaded:$fraction")
    override fun verifying() = record("verifying")
    override fun installing() = record("installing")
    override fun beforeSwap(targets: List<Path>) = record("beforeSwap:${targets.map { it.fileName.toString() }}")
    override fun close() = record("close")

    private fun record(event: String) {
        synchronized(events) { events += event }
        if (throwing) throw IllegalStateException("simulated progress failure: $event")
    }
}
