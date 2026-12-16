package org.example.app.navigation

import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import org.example.app.domain.config.PatientField
import org.example.app.domain.config.PatientFieldOption
import org.example.app.domain.participant.FieldValidationError
import org.example.app.domain.participant.ValidateParticipantInfoUseCase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class PatientInfoComponentTest {

    private val fields = listOf(
        PatientField(name = "code", labelKey = "field.code", regex = "[A-Z]{2}\\d{3}", required = true),
        PatientField(name = "notes", labelKey = "field.notes"),
    )

    private class Harness(fields: List<PatientField>, examinationDate: LocalDate = LocalDate.of(2026, 9, 28)) {
        var validatedValues: Map<String, String>? = null

        val component: PatientInfoComponent = DefaultPatientInfoComponent(
            componentContext = DefaultComponentContext(LifecycleRegistry()),
            fields = fields,
            examinationDate = examinationDate,
            validateParticipantInfoUseCase = ValidateParticipantInfoUseCase(),
            onValidated = { values -> validatedValues = values },
        )
    }

    @Test
    fun `initial state carries the configured fields with no errors shown yet`() {
        val h = Harness(fields)
        assertEquals(fields, h.component.state.value.fields)
        // No validation pass has run yet (§8.6: gated on Continue) — no stale errors are shown.
        assertTrue(h.component.state.value.errors.isEmpty())
        assertEquals(null, h.validatedValues)
    }

    @Test
    fun `continue with a missing required field reports an error and does not proceed`() {
        val h = Harness(fields)
        h.component.onFieldChanged("notes", "free text")

        h.component.onContinue()

        assertFalse(h.component.state.value.isValid)
        val codeErrors = h.component.state.value.errors["code"]!!
        assertTrue(codeErrors.any { it is FieldValidationError.Required })
        assertEquals(null, h.validatedValues)
    }

    @Test
    fun `continue with a value that fails the regex reports a pattern mismatch`() {
        val h = Harness(fields)
        h.component.onFieldChanged("code", "not-valid")

        h.component.onContinue()

        val codeErrors = h.component.state.value.errors["code"]!!
        assertTrue(codeErrors.any { it is FieldValidationError.PatternMismatch })
        assertEquals(null, h.validatedValues)
    }

    @Test
    fun `continue with valid values clears errors and forwards to onValidated`() {
        val h = Harness(fields)
        h.component.onFieldChanged("code", "HC001")
        h.component.onFieldChanged("notes", "")

        h.component.onContinue()

        assertTrue(h.component.state.value.isValid)
        assertEquals(mapOf("code" to "HC001", "notes" to ""), h.validatedValues)
    }

    @Test
    fun `editing a field after a failed continue clears just that field's error`() {
        val h = Harness(fields)
        h.component.onContinue()
        assertTrue(h.component.state.value.errors.containsKey("code"))

        h.component.onFieldChanged("code", "still-typing")
        assertFalse(h.component.state.value.errors.containsKey("code"))
    }

    @Test
    fun `leaving a field with a bad format shows the error, a fix clears it on the next focus loss`() {
        val h = Harness(fields)
        h.component.onFieldChanged("code", "HC")
        assertFalse(h.component.state.value.errors.containsKey("code")) // nothing while typing

        h.component.onFieldFocusLost("code")
        assertTrue(h.component.state.value.errors["code"]!!.any { it is FieldValidationError.PatternMismatch })

        h.component.onFieldChanged("code", "HC001")
        assertFalse(h.component.state.value.errors.containsKey("code")) // editing clears it
        h.component.onFieldFocusLost("code")
        assertFalse(h.component.state.value.errors.containsKey("code"))
    }

    @Test
    fun `leaving an empty required field shows nothing until Continue has been tried`() {
        val h = Harness(fields)
        h.component.onFieldFocusLost("code")
        assertTrue(h.component.state.value.errors.isEmpty())

        h.component.onContinue()
        h.component.onFieldChanged("code", "")
        h.component.onFieldFocusLost("code")
        assertTrue(h.component.state.value.errors["code"]!!.any { it is FieldValidationError.Required })
    }

    @Test
    fun `current_date is pre-filled with the examination date and cannot be edited`() {
        val h = Harness(listOf(PatientField(name = "current_date", labelKey = "field.date", required = true)))

        assertEquals("2026-09-28", h.component.state.value.values["current_date"])
        h.component.onFieldChanged("current_date", "1999-01-01")
        assertEquals("2026-09-28", h.component.state.value.values["current_date"])

        h.component.onContinue()
        assertEquals(mapOf("current_date" to "2026-09-28"), h.validatedValues)
    }

    @Test
    fun `a choice field only accepts one of its options`() {
        val h = Harness(listOf(PatientField(name = "sex", labelKey = "field.sex", required = true)))

        h.component.onFieldChanged("sex", "F")
        h.component.onContinue()
        assertEquals(
            listOf(FieldValidationError.NotAnOption("sex")),
            h.component.state.value.errors["sex"],
        )

        h.component.onFieldChanged("sex", "female")
        h.component.onContinue()
        assertEquals(mapOf("sex" to "female"), h.validatedValues)
    }

    private val hands = listOf(PatientFieldOption("left", "o.left"), PatientFieldOption("right", "o.right"))
    private val symptoms = listOf("tremor", "rigidity", "bradykinesia").map { PatientFieldOption(it, "o.$it") }

    private fun Harness.stored(field: String) = component.state.value.values[field]
    private fun Harness.errors(field: String) = component.state.value.errors[field]

    private fun singleChoice(required: Boolean) =
        PatientField("hand", "f.hand", required = required, type = PatientField.SINGLE_CHOICE, options = hands)

    private fun number(required: Boolean = false, decimals: Boolean = true) = PatientField(
        "weight", "f.weight", required = required, type = PatientField.NUMBER, min = 30.0, max = 250.0, decimals = decimals,
    )

    @Test
    fun `clicking the chosen radio button of an optional field again takes the answer back`() {
        val h = Harness(listOf(singleChoice(required = false)))
        h.component.onOptionClicked("hand", "left")
        h.component.onOptionClicked("hand", "right")
        assertEquals("right", h.stored("hand"))

        h.component.onOptionClicked("hand", "right")
        assertEquals("", h.stored("hand"))

        h.component.onContinue()
        assertEquals(mapOf("hand" to ""), h.validatedValues)
    }

    @Test
    fun `a required answer cannot be taken back`() {
        val h = Harness(listOf(singleChoice(required = true), PatientField("day", "f.day", required = true, type = PatientField.DATE)))
        h.component.onOptionClicked("hand", "left")
        h.component.onOptionClicked("hand", "left")
        h.component.onFieldCleared("hand")
        h.component.onFieldChanged("day", "2020-01-31")
        h.component.onFieldCleared("day")

        assertEquals(mapOf("hand" to "left", "day" to "2020-01-31"), h.component.state.value.values)
    }

    @Test
    fun `clearing an optional field stores a blank and removes its error`() {
        val h = Harness(listOf(PatientField("day", "f.day", type = PatientField.DATE)))
        h.component.onFieldChanged("day", "2023-02-29")
        h.component.onContinue()
        assertEquals(listOf(FieldValidationError.InvalidDate("day")), h.errors("day"))

        h.component.onFieldCleared("day")
        assertEquals("", h.stored("day"))
        assertEquals(null, h.errors("day"))
    }

    @Test
    fun `ticked options are stored in config order, whatever the click order`() {
        val h = Harness(listOf(PatientField("symptoms", "f", type = PatientField.MULTIPLE_CHOICE, options = symptoms)))
        listOf("bradykinesia", "tremor", "rigidity").forEach { h.component.onOptionClicked("symptoms", it) }
        assertEquals("tremor;rigidity;bradykinesia", h.stored("symptoms"))

        h.component.onOptionClicked("symptoms", "rigidity")
        assertEquals("tremor;bradykinesia", h.stored("symptoms"))

        listOf("tremor", "bradykinesia").forEach { h.component.onOptionClicked("symptoms", it) }
        assertEquals("", h.stored("symptoms"))
    }

    @Test
    fun `a required multiple choice needs one ticked option`() {
        val h = Harness(
            listOf(PatientField("symptoms", "f", required = true, type = PatientField.MULTIPLE_CHOICE, options = symptoms)),
        )
        h.component.onOptionClicked("symptoms", "tremor")
        h.component.onOptionClicked("symptoms", "tremor")
        h.component.onContinue()
        assertEquals(listOf(FieldValidationError.Required("symptoms")), h.errors("symptoms"))
        assertEquals(null, h.validatedValues)
    }

    @Test
    fun `a typed decimal comma is stored as a point at once`() {
        val h = Harness(listOf(number()))
        h.component.onFieldChanged("weight", "72,")
        assertEquals("72.", h.stored("weight"))
        h.component.onFieldChanged("weight", "72,5 ")
        assertEquals("72.5", h.stored("weight"))

        h.component.onContinue()
        assertEquals(mapOf("weight" to "72.5"), h.validatedValues)
    }

    @Test
    fun `a comma in a text field stays a comma`() {
        val h = Harness(listOf(PatientField("notes", "f")))
        h.component.onFieldChanged("notes", "a, b")
        assertEquals("a, b", h.stored("notes"))
    }

    @Test
    fun `a number error shows on focus loss, survives a cursor move and disappears on edit`() {
        val h = Harness(listOf(number()))
        h.component.onFieldChanged("weight", "10")
        assertEquals(null, h.errors("weight")) // nothing while typing

        h.component.onFieldFocusLost("weight")
        assertEquals(listOf(FieldValidationError.OutOfRange("weight", "30", "250")), h.errors("weight"))

        h.component.onFieldChanged("weight", "10") // same text: the cursor moved
        assertEquals(listOf(FieldValidationError.OutOfRange("weight", "30", "250")), h.errors("weight"))

        h.component.onFieldChanged("weight", "1")
        assertEquals(null, h.errors("weight"))
    }

    @Test
    fun `an empty required number shows Required only after Continue`() {
        val h = Harness(listOf(number(required = true)))
        h.component.onFieldFocusLost("weight")
        assertEquals(null, h.errors("weight"))

        h.component.onContinue()
        assertEquals(listOf(FieldValidationError.Required("weight")), h.errors("weight"))
    }
}
