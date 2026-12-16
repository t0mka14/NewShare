package org.example.app.domain.participant

import org.example.app.domain.config.PatientField
import org.example.app.domain.participant.PatientFieldCatalogue.FieldKind
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Per-field validation failures (§5.5 `ValidateParticipantInfoUseCase` will wrap these). */
sealed interface FieldValidationError {
    data class Required(val fieldName: String) : FieldValidationError
    data class PatternMismatch(val fieldName: String, val regex: String) : FieldValidationError

    /** A choice field holds a value that is not one of its options. */
    data class NotAnOption(val fieldName: String) : FieldValidationError

    /** A `NUMBER` field holds something other than digits with an optional `-` and `.` decimals. */
    data class NotANumber(val fieldName: String) : FieldValidationError

    /** A `NUMBER` field without `decimals` holds a decimal part. */
    data class NotAWholeNumber(val fieldName: String) : FieldValidationError

    /** A number outside the inclusive limits, given as plain text to show (`30`, `0.5`); at least one is set. */
    data class OutOfRange(val fieldName: String, val min: String?, val max: String?) : FieldValidationError

    /** A `DATE` field holds something other than a real calendar date as `yyyy-MM-dd`. */
    data class InvalidDate(val fieldName: String) : FieldValidationError
}

/**
 * Required and per-kind validation (regex for free text only) for participant-entered values
 * against server-configured [PatientField] definitions (§5, §6.2). Pure — no I/O; `ValidateParticipantInfoUseCase`
 * (Phase 2) is a thin wrapper that also persists `participant.json`.
 */
object ParticipantValidator {
    /** Empty (or invalid) `regex` means free text (no pattern check); blank values on a non-required
     * field are valid and skip the regex check entirely. */
    fun validateField(field: PatientField, value: String): List<FieldValidationError> {
        val kind = PatientFieldCatalogue.kindOf(field)
        // Filled by the app itself, never by the examiner.
        if (kind is FieldKind.AutoDate) return emptyList()

        val errors = mutableListOf<FieldValidationError>()

        if (field.required && value.isBlank()) {
            errors += FieldValidationError.Required(field.name)
        }

        if (value.isNotEmpty()) {
            val formatError = when (kind) {
                is FieldKind.Choice ->
                    FieldValidationError.NotAnOption(field.name).takeIf { kind.options.none { it.value == value } }
                is FieldKind.SingleChoice ->
                    FieldValidationError.NotAnOption(field.name).takeIf { kind.options.none { it.value == value } }
                is FieldKind.MultipleChoice -> {
                    val known = kind.options.map { it.value }
                    FieldValidationError.NotAnOption(field.name)
                        .takeIf { value.split(TypedFieldValues.SEPARATOR).any { it !in known } }
                }
                is FieldKind.Number -> numberError(field.name, kind, value)
                FieldKind.Date -> FieldValidationError.InvalidDate(field.name).takeUnless { isCalendarDate(value) }
                FieldKind.Text ->
                    FieldValidationError.PatternMismatch(field.name, field.regex)
                        .takeIf { field.patternOrNull()?.matches(value) == false }
                FieldKind.AutoDate -> null
            }
            if (formatError != null) errors += formatError
        }

        return errors
    }

    private val canonicalNumber = Regex("-?[0-9]+(\\.[0-9]+)?")
    private val isoDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    private fun numberError(fieldName: String, kind: FieldKind.Number, value: String): FieldValidationError? {
        if (!canonicalNumber.matches(value)) return FieldValidationError.NotANumber(fieldName)
        if (!kind.decimals && '.' in value) return FieldValidationError.NotAWholeNumber(fieldName)
        val number = BigDecimal(value)
        val belowMin = kind.min != null && number < kind.min
        val aboveMax = kind.max != null && number > kind.max
        if (!belowMin && !aboveMax) return null
        return FieldValidationError.OutOfRange(fieldName, kind.min?.toLimitText(), kind.max?.toLimitText())
    }

    /** `30`, not `30.0` or `3E+1`. */
    private fun BigDecimal.toLimitText(): String = stripTrailingZeros().toPlainString()

    /** The pattern also refuses the years outside 0..9999 that ISO parsing allows. */
    private fun isCalendarDate(value: String): Boolean =
        isoDate.matches(value) &&
            try {
                LocalDate.parse(value)
                true
            } catch (_: DateTimeParseException) {
                false
            }

    /** Validates every configured field against [values] (keyed by [PatientField.name]).
     * Only fields with at least one error are present in the result map. */
    fun validateAll(fields: List<PatientField>, values: Map<String, String>): Map<String, List<FieldValidationError>> =
        fields
            .associate { field -> field.name to validateField(field, values[field.name].orEmpty()) }
            .filterValues { it.isNotEmpty() }
}
