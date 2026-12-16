package org.example.app.domain.participant

import org.example.app.domain.config.PatientField
import org.example.app.domain.config.PatientFieldOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ParticipantValidatorTest {

    private val visitNumberField = PatientField(
        name = "visitNumber",
        labelKey = "patient_visit_number_label",
        regex = "V\\d+",
        required = true,
    )

    private val optionalNotesField = PatientField(
        name = "notes",
        labelKey = "patient_notes_label",
        regex = "",
        required = false,
    )

    @Test
    fun `valid value passes with no errors`() {
        assertTrue(ParticipantValidator.validateField(visitNumberField, "V123").isEmpty())
    }

    @Test
    fun `blank required field yields a Required error`() {
        val errors = ParticipantValidator.validateField(visitNumberField, "")
        assertEquals(listOf(FieldValidationError.Required("visitNumber")), errors)
    }

    @Test
    fun `non-matching value on a required field yields a PatternMismatch error`() {
        val errors = ParticipantValidator.validateField(visitNumberField, "not-a-visit")
        assertEquals(listOf(FieldValidationError.PatternMismatch("visitNumber", "V\\d+")), errors)
    }

    @Test
    fun `blank optional field is valid - regex not free text is not enforced on empty`() {
        assertTrue(ParticipantValidator.validateField(optionalNotesField, "").isEmpty())
    }

    @Test
    fun `empty regex means free text - any non-blank value is valid`() {
        assertTrue(ParticipantValidator.validateField(optionalNotesField, "anything at all!").isEmpty())
    }

    @Test
    fun `validateAll only reports fields with errors`() {
        val fields = listOf(visitNumberField, optionalNotesField)
        val result = ParticipantValidator.validateAll(fields, mapOf("visitNumber" to "bad", "notes" to "fine"))

        assertEquals(setOf("visitNumber"), result.keys)
        assertTrue(result.getValue("visitNumber").isNotEmpty())
    }

    @Test
    fun `validateAll treats a missing field value as blank`() {
        val result = ParticipantValidator.validateAll(listOf(visitNumberField), emptyMap())
        assertEquals(listOf(FieldValidationError.Required("visitNumber")), result.getValue("visitNumber"))
    }

    @Test
    fun `validateAll returns no entries when everything is valid`() {
        val result = ParticipantValidator.validateAll(
            listOf(visitNumberField, optionalNotesField),
            mapOf("visitNumber" to "V1", "notes" to ""),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun `a choice field accepts only its options, and a blank optional one is fine`() {
        val education = PatientField(name = "education", labelKey = "edu")

        assertTrue(ParticipantValidator.validateField(education, "tertiary education").isEmpty())
        assertTrue(ParticipantValidator.validateField(education, "").isEmpty())
        assertEquals(
            listOf(FieldValidationError.NotAnOption("education")),
            ParticipantValidator.validateField(education, "PhD"),
        )
    }

    @Test
    fun `current_date is never an error, even when required`() {
        val date = PatientField(name = "current_date", labelKey = "date", required = true)
        assertTrue(ParticipantValidator.validateField(date, "").isEmpty())
    }

    private val options = listOf(PatientFieldOption("a", "a_l"), PatientFieldOption("b", "b_l"))

    /** The regex refuses every valid value the tests enter, so any use of it shows up as an error. */
    private fun typed(type: String, required: Boolean = false) =
        PatientField(name = "f", labelKey = "l", regex = "fallback", required = required, type = type, options = options)

    private val weight = typed("NUMBER").copy(min = 30.0, max = 250.0, decimals = true)
    private val updrs = typed("NUMBER").copy(min = 0.0, max = 132.0)

    private fun assertAccepted(field: PatientField, vararg values: String) =
        values.forEach { assertEquals(emptyList<FieldValidationError>(), ParticipantValidator.validateField(field, it), it) }

    private fun assertRefused(error: FieldValidationError, field: PatientField, vararg values: String) =
        values.forEach { assertEquals(listOf(error), ParticipantValidator.validateField(field, it), it) }

    @Test
    fun `typed fields are required or optional like text`() {
        for (type in listOf("SINGLE_CHOICE", "MULTIPLE_CHOICE", "NUMBER", "DATE")) {
            assertRefused(FieldValidationError.Required("f"), typed(type, required = true), "")
            assertAccepted(typed(type), "")
        }
    }

    @Test
    fun `a single choice accepts only its option values`() {
        assertAccepted(typed("SINGLE_CHOICE"), "a", "b")
        assertRefused(FieldValidationError.NotAnOption("f"), typed("SINGLE_CHOICE"), "c", "a_l", "a;b", "fallback")
    }

    @Test
    fun `a multiple choice accepts joined option values`() {
        assertAccepted(typed("MULTIPLE_CHOICE"), "a", "b", "a;b")
        assertRefused(FieldValidationError.NotAnOption("f"), typed("MULTIPLE_CHOICE"), "c", "a;c", "a;", ";", "a, b", "fallback")
    }

    @Test
    fun `a number must be canonical`() {
        val free = typed("NUMBER").copy(decimals = true)
        assertAccepted(free, "0", "-3", "72.5", "-0.25", "123456789012345678901234567890")
        assertRefused(
            FieldValidationError.NotANumber("f"), free,
            "abc", "72,5", "1e3", "+5", ".5", "5.", "-", "1.2.3", " 5", "5 kg", "NaN", "٣", "fallback",
        )
    }

    @Test
    fun `number limits are inclusive and named in the error`() {
        assertAccepted(weight, "30", "30.0", "250", "72.5")
        assertRefused(FieldValidationError.OutOfRange("f", "30", "250"), weight, "29.9", "250.1", "-40")
        assertAccepted(updrs, "0", "132")
        assertRefused(FieldValidationError.OutOfRange("f", "0", "132"), updrs, "133", "-1")
    }

    @Test
    fun `either number limit may be absent`() {
        assertAccepted(weight.copy(max = null), "9999")
        assertRefused(FieldValidationError.OutOfRange("f", "30", null), weight.copy(max = null), "29")
        assertAccepted(weight.copy(min = null), "-9999")
        assertRefused(FieldValidationError.OutOfRange("f", null, "250"), weight.copy(min = null), "251")
    }

    @Test
    fun `number limits compare as decimals, not as floating point`() {
        val field = typed("NUMBER").copy(min = 0.1, max = 0.3, decimals = true)
        assertAccepted(field, "0.1", "0.3", "0.30")
        // As Doubles, both would equal the limit.
        assertRefused(
            FieldValidationError.OutOfRange("f", "0.1", "0.3"), field,
            "0.30000000000000000001", "0.09999999999999999999999",
        )
    }

    @Test
    fun `a decimal part is refused without decimals`() {
        assertRefused(FieldValidationError.NotAWholeNumber("f"), updrs, "12.5", "12.0", "133.5")
    }

    @Test
    fun `zero is an answer to a required number`() {
        assertAccepted(updrs.copy(required = true), "0")
    }

    @Test
    fun `a date must be a real calendar date, past or future`() {
        assertAccepted(typed("DATE"), "2020-01-31", "2024-02-29", "1900-01-01", "2199-12-31")
        assertRefused(
            FieldValidationError.InvalidDate("f"), typed("DATE"),
            "2023-02-29", "2023-04-31", "2023-13-01", "2020-1-31", "31.1.2020", "2020-01-31T00:00", "+12020-01-31", "fallback",
        )
    }

    @Test
    fun `an unusable type falls back to the regex`() {
        for (field in listOf(typed("SLIDER"), typed("SINGLE_CHOICE").copy(options = emptyList()))) {
            assertAccepted(field, "fallback")
            assertRefused(FieldValidationError.PatternMismatch("f", "fallback"), field, "a")
        }
    }

    @Test
    fun `catalogue fields validate as before whatever their type`() {
        val sex = PatientField(name = "sex", labelKey = "l", type = "NUMBER")
        assertAccepted(sex, "male")
        assertRefused(FieldValidationError.NotAnOption("sex"), sex, "5")

        val code = PatientField(name = "patient_code", labelKey = "l", regex = "HC\\d+", type = "NUMBER")
        assertAccepted(code, "HC1")
        assertRefused(FieldValidationError.PatternMismatch("patient_code", "HC\\d+"), code, "5")
    }

    @Test
    fun `an invalid regex means no pattern check instead of a crash`() {
        assertAccepted(PatientField(name = "f", labelKey = "l", regex = "["), "anything")
        assertAccepted(typed("SLIDER").copy(regex = "["), "anything")
    }
}
