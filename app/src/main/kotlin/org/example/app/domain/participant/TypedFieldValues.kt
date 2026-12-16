package org.example.app.domain.participant

import org.example.app.domain.config.PatientFieldOption

/** Conversions between what the examiner enters in a typed field and its stored string (JSON spec §5.1). */
object TypedFieldValues {
    /** Separates the values of a `MULTIPLE_CHOICE` field; never part of a value. */
    const val SEPARATOR = ";"

    /** The stored string for the [ticked] values: in [options] order, empty when nothing is ticked. */
    fun joinTicked(options: List<PatientFieldOption>, ticked: Set<String>): String =
        options.map { it.value }.filter { it in ticked }.joinToString(SEPARATOR)

    /** The ticked values of a string stored by [joinTicked]. */
    fun parseTicked(stored: String): Set<String> =
        stored.split(SEPARATOR).filterTo(mutableSetOf()) { it.isNotEmpty() }

    /** Typed number input as it is stored: no surrounding spaces, a decimal comma becomes a point. */
    fun normalizeNumber(input: String): String = input.trim().replace(',', '.')
}
