package org.example.updater

import org.example.shared.model.ComponentDescriptor
import java.nio.file.Path

/** One component the current run intends to replace. */
data class PlannedComponent(
    val descriptor: ComponentDescriptor,
    /** Absolute, already validated by [ComponentTarget]. */
    val target: Path,
    val backup: Path,
    /** What the ledger recorded before this run, so a failed launch can revert the ledger too.
     * Null when this component was not installed before. */
    val previousChecksum: String?,
    /** The ledger's version before this run, if it recorded one. */
    val previousVersion: String? = null,
) {
    val id: String get() = descriptor.id
    val isBundle: Boolean get() = descriptor.target == ComponentTarget.BUNDLE
    val payloadName: String get() = "${descriptor.id}.zip"
}

/** A release, reduced to only the components that actually differ from what is installed. */
data class UpdatePlan(val release: String, val components: List<PlannedComponent>)
