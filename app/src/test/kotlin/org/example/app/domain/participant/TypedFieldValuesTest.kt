package org.example.app.domain.participant

import org.example.app.domain.config.PatientFieldOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TypedFieldValuesTest {

    private val options = listOf("tremor", "rigidity", "bradykinesia").map { PatientFieldOption(it, "${it}_l") }

    @Test
    fun `ticked values join in options order, whatever order they were ticked in`() {
        assertEquals("tremor;bradykinesia", TypedFieldValues.joinTicked(options, linkedSetOf("bradykinesia", "tremor")))
        assertEquals("rigidity", TypedFieldValues.joinTicked(options, setOf("rigidity")))
        assertEquals("", TypedFieldValues.joinTicked(options, emptySet()))
    }

    @Test
    fun `a stored string parses back to the ticked values`() {
        assertEquals(setOf("tremor", "bradykinesia"), TypedFieldValues.parseTicked("tremor;bradykinesia"))
        assertEquals(emptySet<String>(), TypedFieldValues.parseTicked(""))
    }

    @Test
    fun `number input is trimmed and its comma becomes a point`() {
        assertEquals("72.5", TypedFieldValues.normalizeNumber("72,5"))
        assertEquals("-3", TypedFieldValues.normalizeNumber(" -3 "))
        assertEquals("72.", TypedFieldValues.normalizeNumber("72,"))
        assertEquals("", TypedFieldValues.normalizeNumber("  "))
        assertEquals("abc", TypedFieldValues.normalizeNumber("abc"))
    }
}
