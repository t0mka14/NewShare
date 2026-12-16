package org.example.app.domain.participant

import org.example.app.domain.config.PatientField
import org.example.app.domain.config.PatientFieldOption
import java.math.BigDecimal
import java.text.Normalizer
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The identifier catalogue agreed with the web (config alignment row 7a): well-known
 * `PatientField.name`s whose rendering the app owns — the web sends no options. Every other name
 * gets the control of its `type` (JSON spec §5.1), or without a usable one is a free-text field
 * validated by its `regex`.
 *
 * Stored values (`participant.json`, `${field.<name>}`) are the raw option strings and ISO dates;
 * option *labels* are the localization keys from [optionLabelKey] (built in, overridable by a
 * config's `strings`).
 */
object PatientFieldCatalogue {
    const val CURRENT_DATE = "current_date"
    const val SEX = "sex"
    const val EDUCATION = "education"
    const val PATIENT_CODE = "patient_code"

    sealed interface FieldKind {
        /** Auto-filled with the examination date (`yyyy-MM-dd`), not editable. */
        data object AutoDate : FieldKind

        /** A catalogue field with the app's own fixed options (`sex`, `education`). */
        data class Choice(val options: List<PatientFieldOption>) : FieldKind

        /** `SINGLE_CHOICE`: stores the `value` of the chosen option. */
        data class SingleChoice(val options: List<PatientFieldOption>, val display: ChoiceDisplay) : FieldKind

        /** `MULTIPLE_CHOICE`: stores the ticked `value`s, see [TypedFieldValues.joinTicked]. */
        data class MultipleChoice(val options: List<PatientFieldOption>) : FieldKind

        /** `NUMBER`: limits are inclusive and either may be absent. */
        data class Number(
            val min: BigDecimal?,
            val max: BigDecimal?,
            val decimals: Boolean,
            val unit: String?,
        ) : FieldKind

        /** `DATE`: stores `yyyy-MM-dd`. */
        data object Date : FieldKind

        /** Free text validated by the field's `regex`. */
        data object Text : FieldKind
    }

    enum class ChoiceDisplay { RADIO, DROPDOWN }

    private val choices = mapOf(
        SEX to listOf("male", "female"),
        EDUCATION to listOf("less than upper secondary", "upper secondary and vocational", "tertiary education"),
    )

    /** Names whose behaviour the app owns; a `type` on them is ignored. */
    fun isCatalogueName(fieldName: String): Boolean =
        fieldName == CURRENT_DATE || fieldName == PATIENT_CODE || fieldName in choices

    /** The name decides first, then the `type`; a type that is unknown or unusable is [FieldKind.Text]. */
    fun kindOf(field: PatientField): FieldKind = when (field.name) {
        CURRENT_DATE -> FieldKind.AutoDate
        PATIENT_CODE -> FieldKind.Text
        in choices -> FieldKind.Choice(
            choices.getValue(field.name).map { PatientFieldOption(it, optionLabelKey(field.name, it)) },
        )
        else -> typedKind(field)
    }

    private fun typedKind(field: PatientField): FieldKind = when (field.type) {
        PatientField.SINGLE_CHOICE ->
            if (!hasUsableOptions(field)) FieldKind.Text
            else FieldKind.SingleChoice(
                field.options,
                if (field.display == ChoiceDisplay.DROPDOWN.name) ChoiceDisplay.DROPDOWN else ChoiceDisplay.RADIO,
            )
        PatientField.MULTIPLE_CHOICE ->
            if (!hasUsableOptions(field)) FieldKind.Text else FieldKind.MultipleChoice(field.options)
        PatientField.NUMBER ->
            // With limits no number can satisfy, a required field would block the protocol.
            if (!hasSatisfiableLimits(field)) FieldKind.Text
            // valueOf keeps the decimal digits of the config (0.1 stays 0.1).
            else FieldKind.Number(
                field.min?.let(BigDecimal::valueOf),
                field.max?.let(BigDecimal::valueOf),
                field.decimals,
                field.unit,
            )
        PatientField.DATE -> FieldKind.Date
        else -> FieldKind.Text
    }

    /** Whether any number (a whole one, without `decimals`) lies between the limits. */
    private fun hasSatisfiableLimits(field: PatientField): Boolean {
        val min = field.min ?: return true
        val max = field.max ?: return true
        return if (field.decimals) min <= max else ceil(min) <= floor(max)
    }

    /**
     * All or nothing: hiding a single bad option would leave its answer impossible to enter, while
     * the text fallback still accepts it. A value must be storable and distinguishable.
     */
    private fun hasUsableOptions(field: PatientField): Boolean =
        field.options.isNotEmpty() &&
            field.options.all {
                it.value.isNotBlank() && it.labelKey.isNotBlank() && TypedFieldValues.SEPARATOR !in it.value
            } &&
            field.options.distinctBy { it.value }.size == field.options.size

    /** `patientField.<field>.<option with spaces as _>`, e.g. `patientField.education.tertiary_education`. */
    fun optionLabelKey(fieldName: String, option: String): String =
        "patientField.$fieldName.${option.replace(' ', '_')}"

    private val unsafeCharacters = Regex("[^A-Za-z0-9_-]")
    private val combiningMarks = Regex("\\p{M}+")

    /**
     * Filename-safe (Windows/macOS): accents are stripped but the letter kept (`Novák` → `Novak`,
     * `Čížek` → `Cizek`), then everything still outside `[A-Za-z0-9_-]` is dropped.
     */
    fun sanitize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(combiningMarks, "")
            .replace(unsafeCharacters, "")

    /**
     * The session's label in its folder name, ZIP name and the session lists: the sanitized
     * `patient_code` value, empty when the protocol has no such field.
     */
    fun patientCode(values: Map<String, String>): String = sanitize(values[PATIENT_CODE].orEmpty())
}
