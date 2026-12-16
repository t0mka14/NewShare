package org.example.app.ui.scenario

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.semantics.SemanticsProperties
import ch.qos.logback.classic.Level
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.example.app.infrastructure.logging.captureLogs
import org.example.app.ui.TestTags
import org.example.app.ui.TestTags.PatientInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Test plan part B (`03_desktop_e2e_test_plan.md`, B1 to B7): hand-edited or future configs never
 * block the app. Each test edits a copy of the sample in memory, loads it, opens the form and
 * completes a session with the baseline (`HC001`, `V1`, left-handed).
 */
@OptIn(ExperimentalTestApi::class)
class TypedParticipantFieldsBadConfigScenarioTest {

    private fun warnings(logs: List<ch.qos.logback.classic.spi.ILoggingEvent>) =
        logs.filter { it.level == Level.WARN }.map { it.formattedMessage }

    /** Baseline entered and a whole session recorded and processed; the clip is named from the stored values. */
    private fun ComposeUiTest.completeBaselineSession(harness: ScenarioHarness, handedness: () -> Unit) {
        typeInto("patient_code", "HC001")
        typeInto("visit_number", "V1")
        handedness()
        pressContinue(harness)
        assertEquals("left", harness.storedFields()?.get("handedness"))
        recordOneTakeAndProcess(harness)
        onNodeWithTag(TestTags.SessionSummary.PROCESSED_TEXT).assertIsDisplayed()
        val clips = harness.container.sessionRepository.clipsDir(harness.sessionFolderName())
        val names = Files.list(clips).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("HC001_left_0_PHONATION_Rep1.wav"), names)
    }

    /** B1 to B3: `handedness` falls back to a text field whose regex `left|right|both` still applies. */
    private fun textFallback(tempDir: Path, config: String) {
        val logs = captureLogs {
            runTypedForm(tempDir, config) { harness ->
                // a text input, not radio buttons
                onNodeWithTag(PatientInfo.field("handedness")).performScrollTo().assert(hasSetTextAction())
                onNodeWithTag(PatientInfo.fieldOption("handedness", "left")).assertDoesNotExist()

                typeInto("patient_code", "HC001")
                typeInto("visit_number", "V1")
                typeInto("handedness", "x")
                pressContinue(harness)
                assertNull(harness.storedFields(), "x must be refused by the fallback regex")
                onNodeWithTag(PatientInfo.fieldError("handedness")).assertExists()

                onNodeWithTag(PatientInfo.field("handedness")).performScrollTo()
                    .performTextReplacement("left")
                waitForIdle()
                pressContinue(harness)
                assertEquals("left", harness.storedFields()?.get("handedness"))
                recordOneTakeAndProcess(harness)
                onNodeWithTag(TestTags.SessionSummary.PROCESSED_TEXT).assertIsDisplayed()
            }
        }
        val handednessWarnings = warnings(logs).filter { "handedness" in it }
        assertTrue(handednessWarnings.isNotEmpty(), "a warning naming the field must be logged, got ${warnings(logs)}")
    }

    @Test
    fun `B1 - an unknown type is a text field with the fallback regex and a warning`(@TempDir tempDir: Path) =
        textFallback(tempDir, TypedFields.editedField("handedness") { it["type"] = TypedFields.str("SLIDER") })

    @Test
    fun `B2 - a choice field without options is a text field with a warning`(@TempDir tempDir: Path) =
        textFallback(tempDir, TypedFields.editedField("handedness") { it.remove("options") })

    @Test
    fun `B3 - a choice field with empty options is a text field with a warning`(@TempDir tempDir: Path) =
        textFallback(tempDir, TypedFields.editedField("handedness") { it["options"] = JsonArray(emptyList()) })

    @Test
    fun `B4 - an unknown display is still a single choice`(@TempDir tempDir: Path) {
        val logs = captureLogs {
            runTypedForm(tempDir, TypedFields.editedField("handedness") { it["display"] = TypedFields.str("CHIPS") }) { harness ->
                completeBaselineSession(harness) {
                    // radio buttons or a dropdown, either is fine
                    val tag = PatientInfo.fieldOption("handedness", "left")
                    if (onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) click(PatientInfo.field("handedness"))
                    click(tag)
                }
            }
        }
        assertTrue(warnings(logs).none { "handedness" in it && "text field" in it }, "must not fall back to text: ${warnings(logs)}")
    }

    @Test
    fun `B5 - an unknown key on a field is ignored`(@TempDir tempDir: Path) {
        val config = TypedFields.editedFields { fields ->
            for (i in fields.indices) {
                fields[i] = kotlinx.serialization.json.JsonObject(fields[i] + ("futureSetting" to buildJsonObject { put("a", JsonPrimitive(1)) }))
            }
        }
        val logs = captureLogs {
            runTypedForm(tempDir, config) { harness ->
                completeBaselineSession(harness) { click(PatientInfo.fieldOption("handedness", "left")) }
            }
        }
        assertTrue(warnings(logs).none { "handedness" in it || "patient field" in it }, "unexpected warnings ${warnings(logs)}")
    }

    @Test
    fun `B6 - without type, display and options every field is plain text as before`(@TempDir tempDir: Path) {
        val config = TypedFields.editedFields { fields ->
            for (i in fields.indices) {
                fields[i] = kotlinx.serialization.json.JsonObject(fields[i] - "type" - "display" - "options")
            }
        }
        val logs = captureLogs {
            runTypedForm(tempDir, config) { harness ->
                listOf("handedness", "diagnosis", "symptoms", "weight", "updrs", "diagnosis_date").forEach {
                    onNodeWithTag(PatientInfo.field(it)).performScrollTo().assert(hasSetTextAction())
                }
                completeBaselineSession(harness) { typeInto("handedness", "left") }
            }
        }
        assertTrue(warnings(logs).none { "patient field" in it }, "unexpected warnings ${warnings(logs)}")
    }

    @Test
    fun `B7 - a catalogue field keeps its control and ignores type`(@TempDir tempDir: Path) {
        val sex = buildJsonObject {
            put("name", TypedFields.str("sex"))
            put("labelKey", TypedFields.str("p120_f_sex_label"))
            put("helpKey", TypedFields.str(""))
            put("placeholder", TypedFields.str(""))
            put("regex", TypedFields.str(".*"))
            put("required", JsonPrimitive(false))
            put("type", TypedFields.str("NUMBER"))
            put("decimals", JsonPrimitive(false))
        }
        val config = TypedFields.editedFields { it.add(sex) }
        runTypedForm(tempDir, config) { harness ->
            onNodeWithTag(PatientInfo.field("sex")).performScrollTo()
                .assert(SemanticsMatcher("is no text input") { !it.config.contains(SemanticsProperties.EditableText) })
            val optionTags = onAllNodesWithTag(PatientInfo.fieldOption("sex", "male")).fetchSemanticsNodes().size +
                onAllNodesWithTag(PatientInfo.fieldOption("sex", "female")).fetchSemanticsNodes().size
            assertEquals(2, optionTags, "male and female options")
            completeBaselineSession(harness) {
                click(PatientInfo.fieldOption("sex", "male"))
                click(PatientInfo.fieldOption("handedness", "left"))
            }
            assertEquals("male", harness.storedFields()?.get("sex"))
        }
    }
}
