package org.example.app.domain.participant

import org.example.app.domain.config.PatientField
import org.example.app.domain.config.PatientFieldOption
import org.example.app.domain.participant.PatientFieldCatalogue.ChoiceDisplay
import org.example.app.domain.participant.PatientFieldCatalogue.FieldKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class PatientFieldCatalogueTest {

    @Test
    fun `catalogue names map to their agreed kinds, everything else is free text`() {
        assertEquals(FieldKind.AutoDate, PatientFieldCatalogue.kindOf(PatientField("current_date", "l")))
        assertEquals(
            FieldKind.Choice(listOf(PatientFieldOption("male", "patientField.sex.male"), PatientFieldOption("female", "patientField.sex.female"))),
            PatientFieldCatalogue.kindOf(PatientField("sex", "l")),
        )
        assertEquals(
            FieldKind.Choice(
                listOf(
                    PatientFieldOption("less than upper secondary", "patientField.education.less_than_upper_secondary"),
                    PatientFieldOption("upper secondary and vocational", "patientField.education.upper_secondary_and_vocational"),
                    PatientFieldOption("tertiary education", "patientField.education.tertiary_education"),
                ),
            ),
            PatientFieldCatalogue.kindOf(PatientField("education", "l")),
        )
        listOf("patient_code", "surname", "year_of_birth", "visit_number").forEach {
            assertEquals(FieldKind.Text, PatientFieldCatalogue.kindOf(PatientField(it, "l")), it)
        }
    }

    @Test
    fun `option label keys replace spaces`() {
        assertEquals(
            "patientField.education.upper_secondary_and_vocational",
            PatientFieldCatalogue.optionLabelKey("education", "upper secondary and vocational"),
        )
    }

    @Test
    fun `sanitize keeps only filename-safe characters`() {
        assertEquals("HC-001_a", PatientFieldCatalogue.sanitize("HC-001_a"))
        assertEquals("HC001", PatientFieldCatalogue.sanitize("HC 0/0.1"))
        assertEquals("Novak", PatientFieldCatalogue.sanitize("Novák"))
        assertEquals("CizekRehor", PatientFieldCatalogue.sanitize("Čížek Řehoř"))
    }

    @Test
    fun `patientCode is the sanitized patient_code value, empty without one`() {
        assertEquals("HC001", PatientFieldCatalogue.patientCode(mapOf("patient_code" to "HC/001", "sex" to "female")))
        assertEquals("", PatientFieldCatalogue.patientCode(mapOf("sex" to "female")))
    }

    private val options = listOf(PatientFieldOption("a", "a_l"), PatientFieldOption("b", "b_l"))

    private fun kindOf(type: String?, options: List<PatientFieldOption> = emptyList(), display: String? = null) =
        PatientFieldCatalogue.kindOf(PatientField("f", "l", type = type, options = options, display = display))

    @Test
    fun `catalogue names ignore any type`() {
        for (name in listOf("current_date", "sex", "education", "patient_code")) {
            val plain = PatientFieldCatalogue.kindOf(PatientField(name, "l"))
            for (type in listOf("NUMBER", "DATE", "SINGLE_CHOICE", "MULTIPLE_CHOICE", "SLIDER")) {
                assertEquals(plain, PatientFieldCatalogue.kindOf(PatientField(name, "l", type = type, options = options)), "$name $type")
            }
        }
    }

    @Test
    fun `each type has its kind`() {
        assertEquals(FieldKind.SingleChoice(options, ChoiceDisplay.RADIO), kindOf("SINGLE_CHOICE", options, "RADIO"))
        assertEquals(FieldKind.SingleChoice(options, ChoiceDisplay.DROPDOWN), kindOf("SINGLE_CHOICE", options, "DROPDOWN"))
        assertEquals(FieldKind.MultipleChoice(options), kindOf("MULTIPLE_CHOICE", options))
        assertEquals(FieldKind.Date, kindOf("DATE"))
        assertEquals(FieldKind.Number(null, null, decimals = false, unit = null), kindOf("NUMBER"))
        assertEquals(
            FieldKind.Number(BigDecimal("0.1"), BigDecimal("250.5"), decimals = true, unit = "kg"),
            PatientFieldCatalogue.kindOf(PatientField("f", "l", type = "NUMBER", min = 0.1, max = 250.5, decimals = true, unit = "kg")),
        )
    }

    @Test
    fun `an unknown or missing display is still a single choice`() {
        for (display in listOf("CHIPS", null)) {
            assertEquals(FieldKind.SingleChoice(options, ChoiceDisplay.RADIO), kindOf("SINGLE_CHOICE", options, display))
        }
    }

    @Test
    fun `an unknown type is text`() {
        for (type in listOf("SLIDER", "number", "", PatientField.MALFORMED_TYPE, null)) assertEquals(FieldKind.Text, kindOf(type), type)
    }

    @Test
    fun `a choice without usable options is text`() {
        val unusable = listOf(
            emptyList(),
            options + PatientFieldOption("c", " "),
            options + PatientFieldOption("", "c_l"),
            options + PatientFieldOption("a;b", "c_l"),
            options + PatientFieldOption("a", "c_l"),
        )
        for (bad in unusable) {
            assertEquals(FieldKind.Text, kindOf("SINGLE_CHOICE", bad), "$bad")
            assertEquals(FieldKind.Text, kindOf("MULTIPLE_CHOICE", bad), "$bad")
        }
    }

    @Test
    fun `a number with min above max is text, equal limits are fine`() {
        fun number(min: Double, max: Double) = PatientFieldCatalogue.kindOf(PatientField("f", "l", type = "NUMBER", min = min, max = max))
        assertEquals(FieldKind.Text, number(2.0, 1.0))
        assertInstanceOf(FieldKind.Number::class.java, number(1.0, 1.0))
    }

    @Test
    fun `whole-number limits with no whole number between them are text`() {
        fun number(min: Double, max: Double, decimals: Boolean) =
            PatientFieldCatalogue.kindOf(PatientField("f", "l", type = "NUMBER", min = min, max = max, decimals = decimals))
        assertEquals(FieldKind.Text, number(0.2, 0.8, decimals = false))
        assertInstanceOf(FieldKind.Number::class.java, number(0.2, 0.8, decimals = true))
        assertInstanceOf(FieldKind.Number::class.java, number(0.2, 1.0, decimals = false))
    }
}
