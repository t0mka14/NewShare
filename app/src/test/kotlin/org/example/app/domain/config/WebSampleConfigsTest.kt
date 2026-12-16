package org.example.app.domain.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * Golden-shape check against real web output: `fixtures/config/web_*.json` are verbatim copies of
 * task_protocoller_web_app's `docs/ext_app_samples/` JSONs (web commit 7170959 or later, where
 * `defaultMicGain` is the agreed 0..100 integer).
 */
class WebSampleConfigsTest {

    private fun load(name: String): RemoteConfig {
        val json = requireNotNull(javaClass.getResource("/fixtures/config/$name")) { "missing fixture $name" }.readText()
        val config = ConfigDecoder.decode(json).config
        val validation = ConfigValidator.validate(config)
        assertTrue(validation.isValid, "$name: ${validation.errors}")
        return config
    }

    @Test
    fun `single protocol sample decodes and validates, with calibration on`() {
        val config = load("web_single_en.json")

        assertTrue(config.useCalibration)
        assertTrue(config.enableEditor)
        assertEquals(63, config.defaultMicGain)
        val protocol = config.protocols.single()
        assertTrue(protocol.tasks.any { it is VocalTask })
        assertEquals(listOf("patient_code"), protocol.patientFields.map { it.name })
        assertTrue(protocol.recordingsFileName.contains("\${field.patient_code}"))
    }

    @Test
    fun `multi-project sample carries a project on every protocol`() {
        val config = load("web_multi_project.json")

        assertTrue(config.protocols.size > 1)
        assertTrue(config.protocols.all { !it.project.isNullOrBlank() })
        assertTrue(config.protocols.all { it.patientFields.isNotEmpty() })
    }

    @Test
    fun `merged language variants sample has calibration off`() {
        val config = load("web_variants_en_cs.json")

        assertFalse(config.useCalibration)
        assertEquals(listOf("cs", "en"), config.languages)
    }

    @Test
    fun `full identifier sample decodes the catalogue and custom fields, with the duplicate dropped`() {
        val json = requireNotNull(javaClass.getResource("/fixtures/config/web_identifiers_full.json")).readText()
        val decoded = ConfigDecoder.decode(json)
        assertTrue(decoded.warnings.any { it.contains("patient_code") }, "${decoded.warnings}")
        val config = load("web_identifiers_full.json")

        val fields = config.protocols.single().patientFields
        assertEquals(
            listOf("current_date", "sex", "education", "patient_code", "surname", "year_of_birth", "visit_number", "medication_state"),
            fields.map { it.name },
        )
        // The first patient_code wins (the web's own, not the one mapped from a legacy id).
        assertEquals("PD001", fields.single { it.name == "patient_code" }.placeholder)
        assertTrue(fields.all { it.helpKey.isNotEmpty() })
    }

    private val samples = listOf(
        "single_en", "multi_project", "variants_en_cs", "identifiers_full", "questionnaires",
        "skipped_vision", "empty_settings", "restricted_languages", "legacy_protocol", "identifier_types",
    ).map { "web_$it.json" }

    @TestFactory
    fun `every web sample decodes and validates`(): List<DynamicTest> =
        samples.map { name -> DynamicTest.dynamicTest(name) { load(name) } }

    @Test
    fun `the samples use the web's VOCAL subtypes`() {
        val subtypes = samples.flatMap { load(it).protocols }.flatMap { it.tasks }
            .filterIsInstance<VocalTask>().mapTo(mutableSetOf()) { it.subtype }
        assertEquals(
            setOf(
                VocalSubtype.PHONATION, VocalSubtype.PATAKA, VocalSubtype.SYLLABLES,
                VocalSubtype.READING, VocalSubtype.MONOLOGUE, VocalSubtype.RETELLING,
            ),
            subtypes,
        )
    }

    @Test
    fun `questionnaire sample carries every question shape the web emits`() {
        val questions = load("web_questionnaires.json").protocols.flatMap { it.tasks }
            .filterIsInstance<QuestionnaireTask>().flatMap { it.questions }

        val openRegexes = questions.filter { it.questionType == QuestionType.OPEN }.mapTo(mutableSetOf()) { it.questionRegex }
        assertEquals(setOf(".*", ".+"), openRegexes)
        assertTrue(questions.any { it.questionType == QuestionType.MULTIPLE_CHOICE })
        assertTrue(questions.any { it.questionOptions == (1..5).map { n -> "rating_$n" } })
    }

    @Test
    fun `questionnaire sample decodes showIf on q7 and q8 and every rule is valid`() {
        val tasks = load("web_questionnaires.json").protocols.flatMap { it.tasks }.filterIsInstance<QuestionnaireTask>()
        val questions = tasks.flatMap { it.questions }.associateBy { it.questionKey }

        assertEquals(QuestionCondition("p60_t3_q3", listOf("p60_t3_q3_o2", "p60_t3_q3_o3")), questions.getValue("p60_t3_q7").showIf)
        assertEquals(QuestionCondition("p60_t3_q4", listOf("p60_t3_q4_o1")), questions.getValue("p60_t3_q8").showIf)
        assertTrue(tasks.all { questionsWithInvalidRule(it.questions).isEmpty() })

        val t3 = tasks.first { t -> t.questions.any { it.questionKey == "p60_t3_q7" } }
        val shape = displayedQuestions(t3.questions).map { it.question.questionKey.substringAfterLast('_') to it.depth }
        assertEquals(
            listOf("q3" to 0, "q7" to 1, "q4" to 0, "q8" to 1),
            shape.filter { it.first in setOf("q3", "q4", "q7", "q8") },
        )
    }

    @Test
    fun `identifier types sample carries one field of each type and no warnings`() {
        val config = load("web_identifier_types.json")
        assertTrue(ConfigValidator.validate(config).warnings.isEmpty())

        val fields = config.protocols.single().patientFields.associateBy { it.name }
        assertEquals(
            mapOf(
                "patient_code" to null, "visit_number" to null, "handedness" to "SINGLE_CHOICE", "diagnosis" to "SINGLE_CHOICE",
                "symptoms" to "MULTIPLE_CHOICE", "weight" to "NUMBER", "updrs" to "NUMBER", "diagnosis_date" to "DATE",
            ),
            fields.mapValues { it.value.type },
        )
        assertEquals("RADIO", fields.getValue("handedness").display)
        assertEquals(PatientFieldOption("left", "p120_f_handedness_o1"), fields.getValue("handedness").options.first())
        assertEquals(listOf("tremor", "rigidity", "bradykinesia"), fields.getValue("symptoms").options.map { it.value })
        val weight = fields.getValue("weight")
        assertEquals(listOf<Any?>(30.0, 250.0, true, "kg"), listOf(weight.min, weight.max, weight.decimals, weight.unit))
        assertFalse(fields.getValue("updrs").decimals)
        assertEquals(null, fields.getValue("updrs").unit)
    }
}
