package org.example.app.domain.config

import kotlinx.serialization.Serializable
import java.util.regex.PatternSyntaxException

/**
 * Participant-input field definition, one of a protocol's `patientFields` (config alignment rows
 * 6/7). `name` is the stable identifier used as the key in `participant.json` and in the
 * `${field.<name>}` filename variable; catalogue names get app-side rendering (see
 * [org.example.app.domain.participant.PatientFieldCatalogue]). `regex` validates free-text
 * values (empty means no pattern check). `helpKey` is always sent; its string may be empty.
 *
 * [type] and the settings after it describe a typed field (JSON spec §5.1); no [type] means free
 * text. [type] and [display] stay strings so that a future value cannot fail the decoding, and
 * [ConfigDecoder] turns wrongly shaped settings into [MALFORMED_TYPE]. With a supported type,
 * [regex] and [placeholder] are only a fallback for older apps and are ignored.
 */
@Serializable
data class PatientField(
    val name: String,
    val labelKey: String,
    val helpKey: String = "",
    val placeholder: String = "",
    val regex: String = "",
    val required: Boolean = false,
    val type: String? = null,
    /** `SINGLE_CHOICE` only: `RADIO` or `DROPDOWN`. */
    val display: String? = null,
    val options: List<PatientFieldOption> = emptyList(),
    /** `NUMBER` only, inclusive; either may be absent. */
    val min: Double? = null,
    val max: Double? = null,
    val decimals: Boolean = false,
    val unit: String? = null,
) {
    /** The compiled [regex]; null when it is empty or not a valid pattern, so there is no pattern check. */
    fun patternOrNull(): Regex? =
        if (regex.isEmpty()) null
        else try {
            Regex(regex)
        } catch (_: PatternSyntaxException) {
            null
        }

    companion object {
        const val SINGLE_CHOICE = "SINGLE_CHOICE"
        const val MULTIPLE_CHOICE = "MULTIPLE_CHOICE"
        const val NUMBER = "NUMBER"
        const val DATE = "DATE"

        /** The [type] of a field whose settings could not be read; never a supported type, so the field is text. */
        const val MALFORMED_TYPE = "(malformed)"
    }
}

/** One option of a choice field: [value] is stored, the text of [labelKey] is shown. */
@Serializable
data class PatientFieldOption(
    val value: String,
    val labelKey: String,
)
