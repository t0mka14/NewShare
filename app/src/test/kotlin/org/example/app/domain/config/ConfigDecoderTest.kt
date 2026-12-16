package org.example.app.domain.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigDecoderTest {

    private val minimalConfigJson = """
        {
          "schemaVersion": 1,
          "configVersion": "2026-07-01.1",
          "defaultLanguage": "cs",
          "languages": ["cs"],
          "defaultMicName": "USBAudioDevice",
          "defaultMicGain": 63,
          "enableEditor": false,
          "indicatorType": "CIRCLE",
          "useCalibration": true,
          "protocols": [
            {
              "name": "Share",
              "recordingsFileName": "${'$'}{installationId}_${'$'}{field.patient_code}_${'$'}{taskIndex}_${'$'}{task.subtype}_Rep${'$'}{repetition}",
              "patientFields": [
                { "name": "patient_code", "labelKey": "patient_code_label", "helpKey": "patient_code_help", "placeholder": "HC001", "regex": "[a-zA-Z0-9_-]+", "required": true }
              ],
              "tasks": [
                { "type": "VOCAL", "subtype": "PHONATION", "titleKey": "phonation_title", "instructionKeys": ["p1"], "length": 10,
                  "showIndicator": true, "canRepeat": true, "canSkip": false, "nrepetition": 1 },
                { "type": "INFO", "titleKey": "info_title", "instructionKeys": ["info_done"] }
              ]
            }
          ],
          "strings": { "cs": { "calibration_title": "Kalibrace" } }
        }
    """.trimIndent()

    @Test
    fun `decodes minimal end-to-end example`() {
        val result = ConfigDecoder.decode(minimalConfigJson)

        assertEquals(1, result.config.schemaVersion)
        assertEquals("2026-07-01.1", result.config.configVersion)
        assertEquals(1, result.config.protocols.size)
        assertEquals(2, result.config.protocols[0].tasks.size)
        assertTrue(result.config.useCalibration)
        assertEquals("USBAudioDevice", result.config.defaultMicName)
        assertEquals(63, result.config.defaultMicGain)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `protocol project decodes, and is null when absent`() {
        assertEquals(null, ConfigDecoder.decode(minimalConfigJson).config.protocols[0].project)

        val json = minimalConfigJson.replace("\"name\": \"Share\",", "\"name\": \"Share\", \"project\": \"PD study\",")
        assertEquals("PD study", ConfigDecoder.decode(json).config.protocols[0].project)
    }

    @Test
    fun `siteName decodes, and is null when absent`() {
        assertEquals(null, ConfigDecoder.decode(minimalConfigJson).config.siteName)

        val json = minimalConfigJson.replace("\"configVersion\": \"2026-07-01.1\",", "\"configVersion\": \"2026-07-01.1\", \"siteName\": \"Paris\",")
        assertEquals("Paris", ConfigDecoder.decode(json).config.siteName)
    }

    @Test
    fun `protocol descriptionKey decodes, and is null when absent`() {
        assertEquals(null, ConfigDecoder.decode(minimalConfigJson).config.protocols[0].descriptionKey)

        val json = minimalConfigJson.replace("\"name\": \"Share\",", "\"name\": \"Share\", \"descriptionKey\": \"share_description\",")
        assertEquals("share_description", ConfigDecoder.decode(json).config.protocols[0].descriptionKey)
    }

    @Test
    fun `PICTURE_DESCRIPTION subtype decodes`() {
        val json = minimalConfigJson.replace("\"subtype\": \"PHONATION\"", "\"subtype\": \"PICTURE_DESCRIPTION\"")
        val vocal = ConfigDecoder.decode(json).config.protocols[0].tasks[0] as VocalTask
        assertEquals(VocalSubtype.PICTURE_DESCRIPTION, vocal.subtype)
    }

    @Test
    fun `findProtocol matches name and project, or name alone without a project`() {
        val config = RemoteConfig(
            schemaVersion = 1, configVersion = "v", defaultLanguage = "en",
            protocols = listOf(
                Protocol(name = "Standard", project = "A", recordingsFileName = "a"),
                Protocol(name = "Standard", project = "B", recordingsFileName = "b"),
            ),
        )

        assertEquals("b", config.findProtocol("Standard", "B")?.recordingsFileName)
        assertEquals("a", config.findProtocol("Standard", null)?.recordingsFileName)
        assertEquals(null, config.findProtocol("Standard", "C"))
    }

    @Test
    fun `patientFields decode inside the protocol`() {
        val field = ConfigDecoder.decode(minimalConfigJson).config.protocols.single().patientFields.single()
        assertEquals(
            PatientField("patient_code", "patient_code_label", "patient_code_help", "HC001", "[a-zA-Z0-9_-]+", required = true),
            field,
        )
    }

    @Test
    fun `a field name listed twice in one protocol keeps the first and warns`() {
        val json = minimalConfigJson.replace(
            "\"required\": true }",
            "\"required\": true },\n{ \"name\": \"patient_code\", \"labelKey\": \"dup\", \"required\": false }",
        )
        val result = ConfigDecoder.decode(json)

        val fields = result.config.protocols.single().patientFields
        assertEquals(listOf("patient_code_label"), fields.map { it.labelKey })
        assertTrue(result.warnings.any { it.contains("patient_code") })
    }

    @Test
    fun `useCalibration defaults to false when absent`() {
        val json = minimalConfigJson.replace("\"useCalibration\": true,", "")
        assertFalse(ConfigDecoder.decode(json).config.useCalibration)
    }

    @Test
    fun `CALIBRATION is no longer a task type`() {
        val json = minimalConfigJson.replace(
            "\"tasks\": [",
            "\"tasks\": [ { \"type\": \"CALIBRATION\", \"titleKey\": \"c\", \"optimalLoudness\": [0.2, 0.5] },",
        )
        assertThrows(Exception::class.java) { ConfigDecoder.decode(json) }
    }

    @Test
    fun `defaultMicGain is optional and decodes to null when absent`() {
        val json = minimalConfigJson.replace("\"defaultMicGain\": 63,", "")
        assertEquals(null, ConfigDecoder.decode(json).config.defaultMicGain)
    }

    @Test
    fun `decodes real JSON booleans strictly, not 0-1 ints`() {
        val result = ConfigDecoder.decode(minimalConfigJson)
        val vocal = result.config.protocols[0].tasks[0] as VocalTask
        assertEquals(true, vocal.canRepeat)
        assertEquals(false, vocal.canSkip)
        assertEquals(true, vocal.showIndicator)
    }

    @Test
    fun `VOCAL recordVideo decodes, and defaults to false when absent`() {
        val plain = ConfigDecoder.decode(minimalConfigJson).config.protocols[0].tasks[0] as VocalTask
        assertFalse(plain.recordVideo)

        val json = minimalConfigJson.replace("\"showIndicator\": true,", "\"showIndicator\": true, \"recordVideo\": true,")
        val filming = ConfigDecoder.decode(json).config.protocols[0].tasks[0] as VocalTask
        assertTrue(filming.recordVideo)
    }

    @Test
    fun `rejects 0-1 in place of real booleans`() {
        val badJson = minimalConfigJson.replace("\"canRepeat\": true", "\"canRepeat\": 1")
        org.junit.jupiter.api.assertThrows<Exception> {
            ConfigDecoder.decode(badJson)
        }
    }

    @Test
    fun `decodes each task type discriminator to the right subtype`() {
        val result = ConfigDecoder.decode(minimalConfigJson)
        val tasks = result.config.protocols[0].tasks
        assertInstanceOf(VocalTask::class.java, tasks[0])
        assertInstanceOf(InfoTask::class.java, tasks[1])
    }

    @Test
    fun `VIDEO task type decodes without crashing`() {
        val json = minimalConfigJson.replace(
            "\"tasks\": [",
            """"tasks": [
                { "type": "VIDEO", "subtype": "EMOTIONS", "titleKey": "emotions_title",
                  "instructionKeys": ["e1"], "length": 30, "canRepeat": true, "canSkip": false,
                  "nrepetition": 1, "havePTZ": false },""",
        )
        val result = ConfigDecoder.decode(json)
        val videoTask = result.config.protocols[0].tasks.first()
        assertInstanceOf(VideoTask::class.java, videoTask)
        assertEquals("EMOTIONS", (videoTask as VideoTask).subtype)
    }

    @Test
    fun `lenient QUESTIONAIRE alias decodes as QUESTIONNAIRE with a warning`() {
        val json = minimalConfigJson.replace(
            "\"tasks\": [",
            """"tasks": [
                { "type": "QUESTIONAIRE", "titleKey": "q_title", "questions": [], "nrepetition": 1 },""",
        )
        val result = ConfigDecoder.decode(json)
        val questionnaireTask = result.config.protocols[0].tasks.first()
        assertInstanceOf(QuestionnaireTask::class.java, questionnaireTask)
        assertTrue(result.warnings.any { it.contains("QUESTIONAIRE") })
    }

    @Test
    fun `canonical QUESTIONNAIRE spelling produces no warning`() {
        val json = minimalConfigJson.replace(
            "\"tasks\": [",
            """"tasks": [
                { "type": "QUESTIONNAIRE", "titleKey": "q_title", "questions": [], "nrepetition": 1 },""",
        )
        val result = ConfigDecoder.decode(json)
        assertFalse(result.warnings.any { it.contains("QUESTIONAIRE") })
    }

    @Test
    fun `ignores unknown keys for forward compatibility`() {
        val json = minimalConfigJson.replace(
            "\"schemaVersion\": 1,",
            "\"schemaVersion\": 1, \"someFutureField\": \"whatever\",",
        )
        val result = ConfigDecoder.decode(json)
        assertEquals(1, result.config.schemaVersion)
    }

    @Test
    fun `showIf decodes on a question and is null when absent`() {
        val json = minimalConfigJson.replace(
            "\"tasks\": [",
            """"tasks": [
                { "type": "QUESTIONNAIRE", "titleKey": "q_title", "nrepetition": 1, "questions": [
                  { "questionType": "SINGLE_CHOICE", "questionKey": "a", "questionTextKey": "a_t", "questionOptions": ["a1", "a2"] },
                  { "questionType": "OPEN", "questionKey": "b", "questionTextKey": "b_t", "questionRegex": ".+",
                    "showIf": { "questionKey": "a", "optionKeys": ["a1"] } }
                ] },""",
        )
        val task = ConfigDecoder.decode(json).config.protocols[0].tasks.first() as QuestionnaireTask
        assertEquals(null, task.questions[0].showIf)
        assertEquals(QuestionCondition("a", listOf("a1")), task.questions[1].showIf)
    }

    private fun decodeField(settings: String): PatientField {
        val json = minimalConfigJson.replace(
            "\"patientFields\": [",
            "\"patientFields\": [ { \"name\": \"f\", \"labelKey\": \"f_l\", \"regex\": \"x+\", \"required\": true, $settings },",
        )
        val result = ConfigDecoder.decode(json)
        assertEquals(listOf("f", "patient_code"), result.config.protocols.single().patientFields.map { it.name })
        return result.config.protocols.single().patientFields.first()
    }

    private val plainField = PatientField("f", "f_l", regex = "x+", required = true)

    @Test
    fun `patient field type settings decode`() {
        assertEquals(
            plainField.copy(
                type = "SINGLE_CHOICE", display = "DROPDOWN",
                options = listOf(PatientFieldOption("a", "a_l"), PatientFieldOption("b", "b_l")),
            ),
            decodeField(
                """"type": "SINGLE_CHOICE", "display": "DROPDOWN",
                   "options": [{"value": "a", "labelKey": "a_l", "future": 1}, {"value": "b", "labelKey": "b_l"}]""",
            ),
        )
        assertEquals(
            plainField.copy(type = "NUMBER", min = 0.5, max = 250.0, decimals = true, unit = "kg"),
            decodeField(""""type": "NUMBER", "min": 0.5, "max": 250, "decimals": true, "unit": "kg""""),
        )
    }

    @Test
    fun `an unknown patient field type or display decodes as it is`() {
        assertEquals(plainField.copy(type = "SLIDER"), decodeField(""""type": "SLIDER", "future": {"a": 1}"""))
        assertEquals(plainField.copy(type = "DATE", display = "CHIPS"), decodeField(""""type": "DATE", "display": "CHIPS""""))
    }

    @Test
    fun `a wrongly shaped patient field setting keeps the field without its type settings`() {
        val shapes = listOf(
            """"type": 5""",
            """"type": ["NUMBER"]""",
            """"type": "SINGLE_CHOICE", "display": 1, "options": [{"value": "a", "labelKey": "a_l"}]""",
            """"type": "SINGLE_CHOICE", "options": "a"""",
            """"type": "SINGLE_CHOICE", "options": {"value": "a", "labelKey": "a_l"}""",
            """"type": "SINGLE_CHOICE", "options": ["a", "b"]""",
            """"type": "SINGLE_CHOICE", "options": [null]""",
            """"type": "SINGLE_CHOICE", "options": [{"value": "a"}]""",
            """"type": "SINGLE_CHOICE", "options": [{"labelKey": "a_l"}]""",
            """"type": "SINGLE_CHOICE", "options": [{"value": 1, "labelKey": "a_l"}]""",
            """"type": "SINGLE_CHOICE", "options": [{"value": "a", "labelKey": null}]""",
            """"type": "NUMBER", "min": "low"""",
            """"type": "NUMBER", "min": "30"""",
            """"type": "NUMBER", "max": [250]""",
            """"type": "NUMBER", "max": 1e999""",
            """"type": "NUMBER", "decimals": 1""",
            """"type": "NUMBER", "decimals": "true"""",
            """"type": "NUMBER", "unit": 5""",
        )
        for (shape in shapes) {
            assertEquals(plainField.copy(type = PatientField.MALFORMED_TYPE), decodeField(shape), shape)
        }
    }

    @Test
    fun `a null patient field setting counts as absent`() {
        assertEquals(
            plainField,
            decodeField(""""type": null, "display": null, "options": null, "min": null, "max": null, "decimals": null, "unit": null"""),
        )
        assertEquals(plainField.copy(type = "NUMBER", max = 5.0), decodeField(""""type": "NUMBER", "min": null, "max": 5"""))
    }
}
