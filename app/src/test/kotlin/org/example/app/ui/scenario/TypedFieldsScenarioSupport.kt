package org.example.app.ui.scenario

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.app.domain.settings.AppSettings
import org.example.app.ui.TestTags
import java.nio.file.Files
import java.nio.file.Path

/**
 * Shared plumbing for the typed-participant-field scenarios (test plan parts A and B, from
 * `03_desktop_e2e_test_plan.md`). Everything is driven through [ScenarioApp] with the web sample
 * fixture `web_identifier_types.json`, which is never modified: tests edit copies in memory with
 * [TypedFields.edited].
 */
object TypedFields {
    /** The web sample, byte for byte. */
    val fixture: String =
        requireNotNull(TypedFields::class.java.getResource("/fixtures/config/web_identifier_types.json")).readText()

    private val json = Json { prettyPrint = true }

    /** The fixture after [edit] changed its parsed tree. */
    fun edited(edit: (MutableMap<String, JsonElement>) -> Unit): String {
        val root = Json.parseToJsonElement(fixture).jsonObject.toMutableMap()
        edit(root)
        return json.encodeToString(JsonElement.serializer(), JsonObject(root))
    }

    /** The fixture's patient fields of its one protocol, changed by [edit]. */
    fun editedFields(edit: (MutableList<JsonObject>) -> Unit): String = edited { root ->
        val protocols = root.getValue("protocols").jsonArray.map { it.jsonObject.toMutableMap() }.toMutableList()
        val protocol = protocols.single()
        val fields = protocol.getValue("patientFields").jsonArray.map { it.jsonObject }.toMutableList()
        edit(fields)
        protocol["patientFields"] = JsonArray(fields)
        root["protocols"] = JsonArray(protocols.map { JsonObject(it) })
    }

    /** The fixture with the field called [name] changed by [edit]. */
    fun editedField(name: String, edit: (MutableMap<String, JsonElement>) -> Unit): String = editedFields { fields ->
        val i = fields.indexOfFirst { it.getValue("name").jsonPrimitive.content == name }
        require(i >= 0) { "no field $name" }
        fields[i] = JsonObject(fields[i].toMutableMap().also(edit))
    }

    /** The fixture with [edit] applied to the strings of [language]. */
    fun editedStrings(language: String, edit: (MutableMap<String, JsonElement>) -> Unit): String = edited { root ->
        val strings = root.getValue("strings").jsonObject.toMutableMap()
        strings[language] = JsonObject(strings.getValue(language).jsonObject.toMutableMap().also(edit))
        root["strings"] = JsonObject(strings)
    }

    fun str(value: String): JsonElement = JsonPrimitive(value)

    fun option(value: String, labelKey: String): JsonObject =
        buildJsonObject { put("value", str(value)); put("labelKey", str(labelKey)) }

    const val DEFAULT_WIDTH = 1000
    const val DEFAULT_HEIGHT = 820

    /** The smallest size `Main.kt` lets the window shrink to. */
    const val MIN_WIDTH = 960
    const val MIN_HEIGHT = 720
}

/** Participant fields as stored in the session's `participant.json` on disk, null while no session exists. */
fun ScenarioHarness.storedFields(): Map<String, String>? {
    val folders = sessionFolderNames()
    if (folders.isEmpty()) return null
    val file = container.directories.sessionDir(folders.single()).resolve("participant.json")
    val root = Json.parseToJsonElement(Files.readString(file)).jsonObject
    return root.getValue("fields").jsonObject.mapValues { it.value.jsonPrimitive.content }
}

/**
 * Runs [block] on a freshly built harness holding [configJson], inside a Compose test window of the
 * given size, with the app showing the participant form of the config's only protocol.
 */
@OptIn(ExperimentalTestApi::class)
fun runTypedForm(
    tempDir: Path,
    configJson: String,
    language: String = "en",
    width: Int = TypedFields.DEFAULT_WIDTH,
    height: Int = TypedFields.DEFAULT_HEIGHT,
    block: ComposeUiTest.(ScenarioHarness) -> Unit,
) {
    // Every call of a test gets its own folder, so one test can run several forms.
    val dir = Files.createTempDirectory(tempDir, "form")
    runDesktopComposeUiTest(width, height) {
        val harness = ScenarioHarness(dir)
        harness.container.appSettingsRepository.write(AppSettings(language = language))
        harness.loadConfig(configJson)
        setContent { ScenarioApp(harness) }
        onNodeWithTag(TestTags.MainMenu.START_PROTOCOL_BUTTON).performClick()
        waitForIdle()
        block(harness)
    }
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.settle(harness: ScenarioHarness) {
    harness.dispatchers.scheduler.advanceUntilIdle()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.click(tag: String) {
    onNodeWithTag(tag).performScrollTo().performClick()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeInto(fieldName: String, text: String) {
    onNodeWithTag(TestTags.PatientInfo.field(fieldName)).performScrollTo().performClick()
    onNodeWithTag(TestTags.PatientInfo.field(fieldName)).performTextInput(text)
    waitForIdle()
}

/** The plan's baseline (§2.2): `HC001`, `V1`, `Left-handed`. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.fillBaseline(handedness: String? = "left") {
    typeInto("patient_code", "HC001")
    typeInto("visit_number", "V1")
    if (handedness != null) click(TestTags.PatientInfo.fieldOption("handedness", handedness))
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.pickDropdown(fieldName: String, value: String) {
    click(TestTags.PatientInfo.field(fieldName))
    onNodeWithTag(TestTags.PatientInfo.fieldOption(fieldName, value)).performClick()
    waitForIdle()
}

/** Opens the calendar of [fieldName], switches to typed entry and types [digits] (language order). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeDate(
    fieldName: String,
    digits: String,
    inputModeLabel: String = "Switch to text input mode",
) {
    click(TestTags.PatientInfo.field(fieldName))
    onNodeWithContentDescription(inputModeLabel).performClick()
    waitForIdle()
    onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement(digits)
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.confirmDate() {
    onNodeWithTag(TestTags.PatientInfo.DATE_CONFIRM_BUTTON).performClick()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.pickDate(fieldName: String, digits: String, inputModeLabel: String = "Switch to text input mode") {
    typeDate(fieldName, digits, inputModeLabel)
    confirmDate()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.pressContinue(harness: ScenarioHarness) {
    onNodeWithTag(TestTags.PatientInfo.CONTINUE_BUTTON).performScrollTo().performClick()
    settle(harness)
}

/**
 * Drives the one VOCAL task of the sample from the calibration screen on, accepts it, and lets
 * processing finish (the sample has `enableEditor: false`), leaving the summary on screen.
 */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.recordOneTakeAndProcess(harness: ScenarioHarness) {
    onNodeWithTag(TestTags.Calibration.CONFIRM_BUTTON).performClick()
    settle(harness)
    onNodeWithTag(TestTags.Task.START_BUTTON).performClick()
    advanceBoth(harness.clock, 500)
    onNodeWithTag(TestTags.Task.STOP_BUTTON).performClick()
    onNodeWithTag(TestTags.Task.NEXT_BUTTON).performClick()
    settle(harness)
}
