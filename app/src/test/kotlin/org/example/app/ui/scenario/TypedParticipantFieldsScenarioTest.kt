package org.example.app.ui.scenario

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.example.app.ui.TestTags
import org.example.app.ui.TestTags.PatientInfo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.TimeZone

/**
 * Test plan part A (`03_desktop_e2e_test_plan.md`, A1 to A12): an examiner enters typed participant
 * fields in the real app and the right values reach `participant.json`. Written from the plan and
 * the contract, not from the implementation. "Stored" always means `fields` read from
 * `participant.json` on disk ([storedFields]).
 */
@OptIn(ExperimentalTestApi::class)
class TypedParticipantFieldsScenarioTest {

    private val systemLocale = Locale.getDefault()
    private val systemTimeZone = TimeZone.getDefault()

    @AfterEach
    fun restoreSystemDefaults() {
        Locale.setDefault(systemLocale)
        TimeZone.setDefault(systemTimeZone)
    }

    /** Position and size in the window, not cut off by the scrolling ancestors as `boundsInRoot` is. */
    private fun androidx.compose.ui.test.SemanticsNodeInteraction.unclippedBounds(): androidx.compose.ui.geometry.Rect {
        val node = fetchSemanticsNode()
        val position = node.positionInRoot
        return androidx.compose.ui.geometry.Rect(
            position.x, position.y, position.x + node.size.width, position.y + node.size.height,
        )
    }

    private fun <T : Any> need(value: T?, message: String): T = value ?: throw AssertionError(message)

    private val baseline = mapOf("patient_code" to "HC001", "visit_number" to "V1", "handedness" to "left")
    private val optionalFields = listOf("diagnosis", "symptoms", "weight", "updrs", "diagnosis_date")

    private fun ComposeUiTest.fillEveryType() {
        fillBaseline()
        pickDropdown("diagnosis", "PD")
        click(PatientInfo.fieldOption("symptoms", "tremor"))
        click(PatientInfo.fieldOption("symptoms", "rigidity"))
        typeInto("weight", "72.5")
        typeInto("updrs", "32")
        pickDate("diagnosis_date", "20200131")
    }

    private fun ComposeUiTest.errorShown(name: String) = onNodeWithTag(PatientInfo.fieldError(name)).assertExists()

    // ------------------------------------------------------------------------------------------

    @Test
    fun `A1 - every type, happy path stores exactly the contract values`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillEveryType()
            pressContinue(harness)

            onNodeWithTag(TestTags.Calibration.CONFIRM_BUTTON).assertIsDisplayed() // session started
            assertEquals(
                mapOf(
                    "patient_code" to "HC001", "visit_number" to "V1", "handedness" to "left", "diagnosis" to "PD",
                    "symptoms" to "tremor;rigidity", "weight" to "72.5", "updrs" to "32",
                    "diagnosis_date" to "2020-01-31",
                ),
                harness.storedFields(),
            )
        }

    @Test
    fun `A2 - controls, labels and hints`(@TempDir tempDir: Path) = runTypedForm(tempDir, TypedFields.fixture) {
        val role = { r: Role -> SemanticsMatcher.expectValue(SemanticsProperties.Role, r) }
        // handedness: three radio buttons, labels not codes
        listOf("left" to "Left-handed", "right" to "Right-handed", "both" to "Ambidextrous").forEach { (code, label) ->
            onNodeWithTag(PatientInfo.fieldOption("handedness", code)).performScrollTo().assert(role(Role.RadioButton))
            onNodeWithText(label).assertExists()
            onNodeWithText(code).assertDoesNotExist()
        }
        // diagnosis: a closed dropdown showing its empty label, with its help text
        onNodeWithTag(PatientInfo.fieldOption("diagnosis", "PD")).assertDoesNotExist()
        onNodeWithTag(PatientInfo.field("diagnosis")).performScrollTo().assertTextEquals("Choose…")
        onNodeWithText("Main diagnosis").assertExists()
        // symptoms: three checkboxes
        listOf("tremor" to "Tremor", "rigidity" to "Rigidity", "bradykinesia" to "Bradykinesia").forEach { (code, label) ->
            onNodeWithTag(PatientInfo.fieldOption("symptoms", code)).performScrollTo().assert(role(Role.Checkbox))
            onNodeWithText(label).assertExists()
        }
        // weight shows its unit
        onNodeWithText("kg", useUnmergedTree = true).assertExists()
        // visit_number (plain text) still shows its placeholder once focused
        click(PatientInfo.field("visit_number"))
        onNodeWithText("V0", useUnmergedTree = true).assertExists()
        // a placeholder shows only while its field has focus, so look for the fallback hints after focusing each typed input
        listOf("weight", "updrs", "diagnosis_date").forEach { name ->
            click(PatientInfo.field(name))
            if (name == "diagnosis_date") { // it opens its calendar; close it again
                onNodeWithTag(PatientInfo.DATE_CANCEL_BUTTON).performClick()
                waitForIdle()
            }
            listOf("left / right / both", "PD / MSA / HC", "tremor;rigidity;bradykinesia", "30 – 250 kg", "0 – 132", "yyyy-MM-dd")
                .forEach { onNodeWithText(it, useUnmergedTree = true, substring = true).assertDoesNotExist() }
        }
    }

    @Test
    fun `A3 - a required choice blocks until chosen`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline(handedness = null)
            pressContinue(harness)

            onNodeWithTag(PatientInfo.fieldError("handedness")).assertTextEquals("This field is required.")
            assertEquals(emptyList<String>(), harness.sessionFolderNames(), "no session folder")

            click(PatientInfo.fieldOption("handedness", "right"))
            pressContinue(harness)
            assertEquals("right", harness.storedFields()?.get("handedness"))
        }

    @Test
    fun `A4 - optional fields left empty store no default`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            pressContinue(harness)

            val stored = need(harness.storedFields(), "session started")
            baseline.forEach { (k, v) -> assertEquals(v, stored[k]) }
            optionalFields.forEach { assertEquals("", stored[it].orEmpty(), "$it must be absent or blank, was ${stored[it]}") }
        }

    @Test
    fun `A5 - optional answers can be taken back`(@TempDir tempDir: Path) {
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            pickDropdown("diagnosis", "MSA")
            click(PatientInfo.fieldOption("symptoms", "tremor"))
            typeInto("weight", "72.5")
            pickDate("diagnosis_date", "20200131")

            pickDropdown("diagnosis", "") // the empty entry
            click(PatientInfo.fieldOption("symptoms", "tremor"))
            onNodeWithTag(PatientInfo.field("weight")).performScrollTo().performTextReplacement("")
            click(PatientInfo.fieldClear("diagnosis_date"))
            onNodeWithTag(PatientInfo.fieldClear("diagnosis_date")).assertDoesNotExist()

            pressContinue(harness)
            val stored = need(harness.storedFields(), "session started")
            baseline.forEach { (k, v) -> assertEquals(v, stored[k]) }
            optionalFields.forEach { assertEquals("", stored[it].orEmpty(), "$it must be blank, was ${stored[it]}") }
        }
        // the same for an optional RADIO: clicking the chosen radio again clears it
        val optionalRadio = TypedFields.editedField("handedness") { it["required"] = JsonPrimitive(false) }
        runTypedForm(tempDir, optionalRadio) { harness ->
            typeInto("patient_code", "HC001")
            typeInto("visit_number", "V1")
            click(PatientInfo.fieldOption("handedness", "right"))
            onNodeWithTag(PatientInfo.fieldOption("handedness", "right")).assertIsSelected()
            click(PatientInfo.fieldOption("handedness", "right"))
            onNodeWithTag(PatientInfo.fieldOption("handedness", "right")).assertIsNotSelected()
            pressContinue(harness)
            assertEquals("", need(harness.storedFields(), "session started")["handedness"].orEmpty())
        }
    }

    @Test
    fun `A6 - multiple choice is stored in config order`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            listOf("bradykinesia", "tremor", "rigidity", "rigidity").forEach { click(PatientInfo.fieldOption("symptoms", it)) }
            onNodeWithTag(PatientInfo.fieldOption("symptoms", "rigidity")).assertIsOff()
            onNodeWithTag(PatientInfo.fieldOption("symptoms", "tremor")).assertIsOn()
            pressContinue(harness)
            assertEquals("tremor;bradykinesia", harness.storedFields()?.get("symptoms"))
        }

    /** One row of the A7 table: [input] typed into [field]; [stored] is the expected stored value, null when refused. */
    private data class NumberCase(val field: String, val input: String, val stored: String?, val limits: List<String> = emptyList())

    private fun numberCases() = listOf(
        NumberCase("weight", "30", "30"),
        NumberCase("weight", "250", "250"),
        NumberCase("weight", "29.9", null, listOf("30", "250")),
        NumberCase("weight", "250.1", null, listOf("30", "250")),
        NumberCase("weight", "72,5", "72.5"),
        NumberCase("updrs", "0", "0"),
        NumberCase("updrs", "132", "132"),
        NumberCase("updrs", "133", null),
        NumberCase("updrs", "-1", null),
        NumberCase("updrs", "12.5", null),
    )

    @Test
    fun `A7 - number limits are inclusive and decimals follow the config`(@TempDir tempDir: Path) {
        for (case in numberCases()) {
            runTypedForm(tempDir, TypedFields.fixture) { harness ->
                fillBaseline()
                typeInto(case.field, case.input)
                pressContinue(harness)
                val label = "${case.field}=${case.input}"
                if (case.stored != null) {
                    assertEquals(case.stored, harness.storedFields()?.get(case.field), "$label accepted")
                } else {
                    assertNull(harness.storedFields(), "$label must not create a session")
                    onNodeWithTag(PatientInfo.fieldError(case.field)).assertExists()
                    case.limits.forEach { onNodeWithTag(PatientInfo.fieldError(case.field)).assertTextContains(it, substring = true) }
                }
            }
        }
    }

    @Test
    fun `A7 - text that is not a number is refused or cannot be typed`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            typeInto("weight", "abc")
            val shown = onNodeWithTag(PatientInfo.field("weight")).fetchSemanticsNode()
                .config[SemanticsProperties.EditableText].text
            pressContinue(harness)
            if ("abc" in shown) {
                assertNull(harness.storedFields(), "abc was typed, so it must be refused")
                errorShown("weight")
            } else {
                // The letters never made it into the field, so the stored value must not hold them either.
                val stored = harness.storedFields()?.get("weight").orEmpty()
                assertFalse(stored.any { it.isLetter() }, "stored weight '$stored'")
            }
        }

    @Test
    fun `A8 - an error shows once focus leaves the field and goes when it is edited`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) {
            typeInto("weight", "10")
            onNodeWithTag(PatientInfo.fieldError("weight")).assertDoesNotExist()
            click(PatientInfo.field("visit_number")) // moves focus away
            onNodeWithTag(PatientInfo.fieldError("weight")).assertExists()

            onNodeWithTag(PatientInfo.field("weight")).performScrollTo().performTextReplacement("70")
            waitForIdle()
            onNodeWithTag(PatientInfo.fieldError("weight")).assertDoesNotExist()
        }

    @Test
    fun `A9 - any real calendar date, leap day and future included`(@TempDir tempDir: Path) {
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            pickDate("diagnosis_date", "20240229")
            pressContinue(harness)
            assertEquals("2024-02-29", harness.storedFields()?.get("diagnosis_date"))
        }
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            pickDate("diagnosis_date", "20991231")
            pressContinue(harness)
            assertEquals("2099-12-31", harness.storedFields()?.get("diagnosis_date"))
        }
    }

    @Test
    fun `A9 - a typed date that does not exist cannot be confirmed`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillBaseline()
            typeDate("diagnosis_date", "20230229")
            onNodeWithTag(PatientInfo.DATE_CONFIRM_BUTTON).assertIsNotEnabled()
            onNodeWithTag(PatientInfo.DATE_CANCEL_BUTTON).performClick()
            waitForIdle()
            pressContinue(harness)
            assertEquals("", harness.storedFields()?.get("diagnosis_date").orEmpty())
        }

    @Test
    fun `A9 - the stored date does not depend on language, system locale or time zone`(@TempDir tempDir: Path) {
        val zones = listOf("UTC", "Pacific/Kiritimati", "Pacific/Pago_Pago", "Europe/Prague")
        val locales = listOf(Locale.US, Locale.GERMANY)
        for (zone in zones) for (locale in locales) {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            Locale.setDefault(locale)
            val cases = listOf(
                Triple("en", "20200131" to "2020-01-31", "Switch to text input mode"),
                Triple("cs", "31012020" to "2020-01-31", "Přepnout na režim zadávání textu"),
                Triple("en", "20240229" to "2024-02-29", "Switch to text input mode"),
                Triple("cs", "29022024" to "2024-02-29", "Přepnout na režim zadávání textu"),
            )
            for ((language, typedAndStored, modeLabel) in cases) {
                runTypedForm(tempDir, TypedFields.fixture, language = language) { harness ->
                    fillBaseline()
                    pickDate("diagnosis_date", typedAndStored.first, modeLabel)
                    pressContinue(harness)
                    assertEquals(
                        typedAndStored.second, harness.storedFields()?.get("diagnosis_date"),
                        "language=$language zone=$zone locale=$locale",
                    )
                }
            }
        }
    }

    @Test
    fun `A10 - the clip is named from the stored values`(@TempDir tempDir: Path) =
        runTypedForm(tempDir, TypedFields.fixture) { harness ->
            fillEveryType()
            pressContinue(harness)
            recordOneTakeAndProcess(harness)

            onNodeWithTag(TestTags.SessionSummary.PROCESSED_TEXT).assertIsDisplayed()
            val folder = harness.sessionFolderName()
            val clips = harness.container.sessionRepository.clipsDir(folder)
            val names = Files.list(clips).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
            assertEquals(listOf("HC001_left_0_PHONATION_Rep1.wav"), names, "clips in $clips")
        }

    @Test
    fun `A11 - option labels follow the app language, the stored code does not`(@TempDir tempDir: Path) {
        val config = TypedFields.editedStrings("cs") { it["p120_f_handedness_o1"] = TypedFields.str("Levák") }
        runTypedForm(tempDir, config, language = "en") { harness ->
            onNodeWithText("Left-handed").assertExists()
            onNodeWithText("Levák").assertDoesNotExist()
            fillBaseline()
            pressContinue(harness)
            assertEquals("left", harness.storedFields()?.get("handedness"))
        }
        runTypedForm(tempDir, config, language = "cs") { harness ->
            onNodeWithText("Levák").assertExists()
            onNodeWithText("Left-handed").assertDoesNotExist()
            fillBaseline()
            pressContinue(harness)
            assertEquals("left", harness.storedFields()?.get("handedness"))
        }
    }

    // --- A12 ---

    /** Every tenth label has the web's limit of 200 characters, in words so that it can wrap. */
    private fun longLabel(i: Int) =
        if (i % 10 == 0) "Option $i ".plus(List(40) { "word$it" }.joinToString(" ")).take(200) else "Option $i"

    private fun longFormConfig(): String {
        fun options(prefix: String) = JsonArray((1..100).map { TypedFields.option("o$it", "${prefix}_o$it") })
        val withOptions = TypedFields.edited { root ->
            val protocols = root.getValue("protocols").jsonArray.map { it.jsonObject.toMutableMap() }.toMutableList()
            val fields = protocols.single().getValue("patientFields").jsonArray.map { it.jsonObject.toMutableMap() }
            fields.single { it.getValue("name").toString().trim('"') == "diagnosis" }["options"] = options("diag")
            fields.single { it.getValue("name").toString().trim('"') == "symptoms" }["options"] = options("symp")
            protocols.single()["patientFields"] = JsonArray(fields.map { JsonObject(it) })
            root["protocols"] = JsonArray(protocols.map { JsonObject(it) })
            val strings = root.getValue("strings").jsonObject.toMutableMap()
            for (lang in strings.keys.toList()) {
                val map = strings.getValue(lang).jsonObject.toMutableMap()
                for (i in 1..100) {
                    map["diag_o$i"] = JsonPrimitive(longLabel(i))
                    map["symp_o$i"] = JsonPrimitive(longLabel(i))
                }
                strings[lang] = JsonObject(map)
            }
            root["strings"] = JsonObject(strings)
        }
        return withOptions
    }

    private fun a12(tempDir: Path, width: Int, height: Int) {
        runTypedForm(tempDir, longFormConfig(), width = width, height = height) { harness ->
            fillBaseline()
            val group = onNodeWithTag(PatientInfo.field("symptoms")).performScrollTo()
            val groupBounds = group.unclippedBounds()
            for (i in 1..100) {
                val tag = PatientInfo.fieldOption("symptoms", "o$i")
                val b = onNodeWithTag(tag).unclippedBounds()
                assertTrue(
                    b.left >= groupBounds.left - 1 && b.right <= groupBounds.right + 1,
                    "checkbox o$i ($b) leaves its group ($groupBounds) at ${width}x$height",
                )
            }
            // Whatever follows the group starts below it: nothing is covered.
            val weight = onNodeWithTag(PatientInfo.field("weight")).performScrollTo().unclippedBounds()
            val groupAfter = onNodeWithTag(PatientInfo.field("symptoms")).unclippedBounds()
            assertTrue(groupAfter.bottom <= weight.top + 1, "symptoms ($groupAfter) overlaps weight ($weight)")
            // long labels are shown whole
            onNodeWithText(longLabel(100), useUnmergedTree = true).performScrollTo().also { text ->
                val layouts = mutableListOf<TextLayoutResult>()
                text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertFalse(layouts.single().didOverflowHeight, "label of option 100 is cut off")
            }
            // the last checkbox can be reached and ticked
            click(PatientInfo.fieldOption("symptoms", "o100"))
            onNodeWithTag(PatientInfo.fieldOption("symptoms", "o100")).assertIsOn()
            click(PatientInfo.fieldOption("symptoms", "o1"))

            // the last dropdown entry can be reached and chosen
            click(PatientInfo.field("diagnosis"))
            onNodeWithTag(PatientInfo.fieldOption("diagnosis", "o100")).performScrollTo().assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithTag(PatientInfo.field("diagnosis")).assertTextContains(longLabel(100).take(20), substring = true)

            // and Continue is reachable
            onNodeWithTag(PatientInfo.CONTINUE_BUTTON).performScrollTo().assertIsDisplayed()
            pressContinue(harness)
            val stored = need(harness.storedFields(), "session started at ${width}x$height")
            assertEquals("o100", stored["diagnosis"])
            assertEquals("o1;o100", stored["symptoms"])
        }
    }

    @Test
    fun `A12 - long form is usable at the default window size`(@TempDir tempDir: Path) =
        a12(tempDir, TypedFields.DEFAULT_WIDTH, TypedFields.DEFAULT_HEIGHT)

    @Test
    fun `A12 - long form is usable at the minimum window size`(@TempDir tempDir: Path) =
        a12(tempDir, TypedFields.MIN_WIDTH, TypedFields.MIN_HEIGHT)
}
