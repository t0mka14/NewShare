package org.example.app.domain.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigValidatorTest {

    private fun baseConfig(
        schemaVersion: Int = 1,
        protocols: List<Protocol> = listOf(validProtocol()),
        strings: Map<String, Map<String, String>> = emptyMap(),
        defaultMicGain: Int? = null,
    ) = RemoteConfig(
        schemaVersion = schemaVersion,
        configVersion = "2026-07-01.1",
        defaultLanguage = "cs",
        defaultMicGain = defaultMicGain,
        protocols = protocols,
        strings = strings,
    )

    private fun validProtocol(recordingsFileName: String = "\${installationId}_\${taskIndex}_\${task.subtype}") =
        Protocol(
            name = "Share",
            recordingsFileName = recordingsFileName,
            tasks = listOf(
                VocalTask(titleKey = "vocal", subtype = VocalSubtype.PHONATION),
            ),
        )

    @Test
    fun `valid config passes with no errors`() {
        val result = ConfigValidator.validate(baseConfig())
        assertTrue(result.isValid)
        assertTrue(result.errors.isEmpty())
    }

    @Test
    fun `rejects schemaVersion outside supported range`() {
        val result = ConfigValidator.validate(baseConfig(schemaVersion = 999))
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it is ConfigValidationError.UnsupportedSchemaVersion })
    }

    @Test
    fun `supported schema range is exposed as a constant`() {
        assertEquals(1, ConfigValidator.SUPPORTED_SCHEMA_VERSIONS.first)
        assertTrue(ConfigValidator.SUPPORTED_SCHEMA_VERSIONS.contains(1))
    }

    @Test
    fun `rejects recordingsFileName template missing taskIndex placeholder`() {
        val protocol = validProtocol(recordingsFileName = "\${installationId}_\${patientCode}_\${task.subtype}")
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(protocol)))
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it is ConfigValidationError.MissingTaskIndexPlaceholder })
    }

    @Test
    fun `a questionnaire-only protocol is valid`() {
        val protocol = Protocol(
            name = "QuestionnaireOnly",
            recordingsFileName = "\${taskIndex}",
            tasks = listOf(QuestionnaireTask(titleKey = "q")),
        )
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(protocol)))
        assertTrue(result.isValid)
    }

    @Test
    fun `accumulates multiple errors across protocols`() {
        val badProtocol = Protocol(
            name = "Bad",
            recordingsFileName = "no-placeholder-here",
            tasks = listOf(VocalTask(titleKey = "vocal", subtype = VocalSubtype.PHONATION)),
        )
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(badProtocol, badProtocol.copy(name = "Bad2"))))
        assertEquals(2, result.errors.size)
    }

    @Test
    fun `defaultMicGain within 0-100 is accepted, absent is accepted`() {
        assertTrue(ConfigValidator.validate(baseConfig(defaultMicGain = 0)).isValid)
        assertTrue(ConfigValidator.validate(baseConfig(defaultMicGain = 63)).isValid)
        assertTrue(ConfigValidator.validate(baseConfig(defaultMicGain = 100)).isValid)
        assertTrue(ConfigValidator.validate(baseConfig(defaultMicGain = null)).isValid)
    }

    @Test
    fun `defaultMicGain outside 0-100 is rejected`() {
        for (bad in listOf(-1, 101, 250)) {
            val result = ConfigValidator.validate(baseConfig(defaultMicGain = bad))
            assertFalse(result.isValid, "expected $bad to be rejected")
            assertEquals(listOf(ConfigValidationError.InvalidDefaultMicGain(bad)), result.errors)
        }
    }

    @Test
    fun `a field variable must name one of the protocol's patient fields`() {
        val protocol = Protocol(
            name = "Fields",
            recordingsFileName = "\${field.patient_code}_\${field.visit}_\${field.visit}_\${taskIndex}",
            patientFields = listOf(PatientField(name = "patient_code", labelKey = "code")),
        )
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(protocol)))

        assertEquals(listOf(ConfigValidationError.UnknownTemplateField("Fields", "visit")), result.errors)
    }

    @Test
    fun `an unknown template variable is rejected`() {
        val protocol = validProtocol(recordingsFileName = "\${patientCode}_\${siteNam}_\${patientCode}_\${taskIndex}")
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(protocol)))

        assertEquals(
            listOf(
                ConfigValidationError.UnknownTemplateVariable("Share", "patientCode"),
                ConfigValidationError.UnknownTemplateVariable("Share", "siteNam"),
            ),
            result.errors,
        )
    }

    @Test
    fun `every supported template variable is accepted, including siteName`() {
        val protocol = Protocol(
            name = "All",
            recordingsFileName = "\${siteName}_\${installationId}_\${field.patient_code}_\${taskIndex}_\${task.subtype}_Rep\${repetition}",
            patientFields = listOf(PatientField(name = "patient_code", labelKey = "code")),
        )
        assertTrue(ConfigValidator.validate(baseConfig(protocols = listOf(protocol))).isValid)
    }

    private fun questionnaireProtocol(vararg questions: Question) = validProtocol().copy(
        tasks = listOf(QuestionnaireTask(titleKey = "q.title", questions = questions.toList())),
    )

    private val sourceQuestion = Question(QuestionType.SINGLE_CHOICE, "q3", "q3.t", questionOptions = listOf("o1", "o2"))

    @Test
    fun `a showIf pointing at a missing key is a warning, not an error (brief case 7)`() {
        val bad = Question(QuestionType.OPEN, "q7", "q7.t", questionRegex = ".+", showIf = QuestionCondition("missing", listOf("o1")))
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(questionnaireProtocol(sourceQuestion, bad))))

        assertTrue(result.isValid)
        assertTrue(result.errors.isEmpty())
        assertEquals(listOf(ConfigValidationWarning.InvalidShowIf("Share", "q.title", "q7")), result.warnings)
    }

    @Test
    fun `a valid showIf produces no warning`() {
        val good = Question(QuestionType.OPEN, "q7", "q7.t", showIf = QuestionCondition("q3", listOf("o2")))
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(questionnaireProtocol(sourceQuestion, good))))

        assertTrue(result.isValid)
        assertTrue(result.warnings.isEmpty())
    }

    private fun warningsFor(vararg fields: PatientField): List<ConfigValidationWarning> {
        val result = ConfigValidator.validate(baseConfig(protocols = listOf(validProtocol().copy(patientFields = fields.toList()))))
        assertTrue(result.isValid, "${result.errors}")
        return result.warnings
    }

    private val options = listOf(PatientFieldOption("a", "a_l"), PatientFieldOption("b", "b_l"))

    @Test
    fun `an unknown patient field type is a warning`() {
        assertEquals(
            listOf(ConfigValidationWarning.UnknownFieldType("Share", "f", "SLIDER")),
            warningsFor(PatientField("f", "l", type = "SLIDER")),
        )
    }

    @Test
    fun `a choice field without usable options is a warning`() {
        assertEquals(
            listOf(ConfigValidationWarning.NoUsableOptions("Share", "s"), ConfigValidationWarning.NoUsableOptions("Share", "m")),
            warningsFor(
                PatientField("s", "l", type = "SINGLE_CHOICE"),
                PatientField("m", "l", type = "MULTIPLE_CHOICE", options = listOf(PatientFieldOption("a", ""))),
            ),
        )
    }

    @Test
    fun `malformed patient field settings are a warning, as is min above max`() {
        assertEquals(
            listOf(ConfigValidationWarning.MalformedFieldSettings("Share", "f"), ConfigValidationWarning.MalformedFieldSettings("Share", "n")),
            warningsFor(
                PatientField("f", "l", type = PatientField.MALFORMED_TYPE),
                PatientField("n", "l", type = "NUMBER", min = 5.0, max = 1.0),
            ),
        )
    }

    @Test
    fun `usable types, plain text fields and catalogue names with a type give no warning`() {
        assertEquals(
            emptyList<ConfigValidationWarning>(),
            warningsFor(
                PatientField("text", "l"),
                PatientField("s", "l", type = "SINGLE_CHOICE", display = "CHIPS", options = options),
                PatientField("m", "l", type = "MULTIPLE_CHOICE", options = options),
                PatientField("n", "l", type = "NUMBER"),
                PatientField("d", "l", type = "DATE"),
                PatientField("sex", "l", type = "NUMBER"),
                PatientField("education", "l", type = "SLIDER"),
                PatientField("current_date", "l", type = PatientField.MALFORMED_TYPE),
                PatientField("patient_code", "l", type = "SINGLE_CHOICE"),
            ),
        )
    }

    @Test
    fun `an invalid regex is a warning only where the regex is used`() {
        assertEquals(
            listOf(ConfigValidationWarning.InvalidFieldRegex("Share", "text")),
            warningsFor(
                PatientField("text", "l", regex = "["),
                PatientField("d", "l", regex = "[", type = "DATE"),
                PatientField("sex", "l", regex = "["),
            ),
        )
    }
}
