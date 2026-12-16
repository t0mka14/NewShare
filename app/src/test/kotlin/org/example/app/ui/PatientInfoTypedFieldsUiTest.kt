package org.example.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import org.example.app.domain.config.ConfigDecoder
import org.example.app.domain.config.PatientField
import org.example.app.domain.config.PatientFieldOption
import org.example.app.domain.config.RemoteConfig
import org.example.app.domain.localization.LocalizedStringProvider
import org.example.app.domain.participant.ValidateParticipantInfoUseCase
import org.example.app.navigation.DefaultPatientInfoComponent
import org.example.app.ui.TestTags.PatientInfo
import org.example.app.ui.theme.ShareTheme
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.Locale
import java.util.TimeZone

/** The controls of the typed participant fields, mostly on the web's sample config. */
@OptIn(ExperimentalTestApi::class)
class PatientInfoTypedFieldsUiTest {

    private val systemLocale = Locale.getDefault()
    private val systemTimeZone = TimeZone.getDefault()

    @AfterEach
    fun restoreSystemDefaults() {
        Locale.setDefault(systemLocale)
        TimeZone.setDefault(systemTimeZone)
    }

    private val fixture: RemoteConfig = ConfigDecoder.decode(
        requireNotNull(javaClass.getResource("/fixtures/config/web_identifier_types.json")).readText(),
    ).config

    private class Form(val fields: List<PatientField>) {
        var validated: Map<String, String>? = null
        val component = DefaultPatientInfoComponent(
            componentContext = DefaultComponentContext(LifecycleRegistry()),
            fields = fields,
            examinationDate = LocalDate.of(2026, 9, 29),
            validateParticipantInfoUseCase = ValidateParticipantInfoUseCase(),
            onValidated = { validated = it },
        )

        fun stored(name: String): String? = component.state.value.values[name]
    }

    private fun sampleField(name: String) = fixture.protocols.single().patientFields.single { it.name == name }

    private fun ComposeUiTest.showForm(
        fields: List<PatientField> = fixture.protocols.single().patientFields,
        language: String = "en",
        config: RemoteConfig = fixture,
    ): Form {
        val form = Form(fields)
        setContent {
            ShareTheme {
                PatientInfoContent(form.component, UiLocalization(LocalizedStringProvider(), language, config), onBack = {})
            }
        }
        waitForIdle()
        return form
    }

    private fun ComposeUiTest.click(tag: String) {
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    /** Opens the date dialog of [field], switches to typed entry and types [digits] in the locale's order. */
    private fun ComposeUiTest.typeDate(field: String, digits: String, inputModeLabel: String = "Switch to text input mode") {
        click(PatientInfo.field(field))
        onNodeWithContentDescription(inputModeLabel).performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement(digits)
        waitForIdle()
    }

    /** The whole text is on its first line; `maxLines = 1` hides the rest of a longer one. */
    private fun SemanticsNodeInteraction.assertFits() {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals(layout.layoutInput.text.length, layout.getLineEnd(0))
    }

    private fun ComposeUiTest.confirmDate() {
        onNodeWithTag(PatientInfo.DATE_CONFIRM_BUTTON).assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithTag(PatientInfo.DATE_DIALOG).assertDoesNotExist()
    }

    // --- Labels and hints ---

    @Test
    fun `options show labels and typed fields show no code or format hint`() = runComposeUiTest {
        showForm()

        listOf("Left-handed", "Right-handed", "Ambidextrous", "Tremor", "Rigidity", "Bradykinesia").forEach {
            onNodeWithText(it).assertExists()
        }
        listOf("Handedness", "Diagnosis", "Symptoms", "Weight", "MDS-UPDRS III", "Date of diagnosis").forEach {
            onNodeWithText(it).assertExists()
        }
        onNodeWithText("kg", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag(PatientInfo.field("diagnosis")).assertTextEquals("Choose…")
        onNodeWithText("Main diagnosis").assertExists()
        onNodeWithText("Tick all that apply").assertExists()

        // A text field's placeholder shows once it has focus; the typed ones must have none even then.
        click(PatientInfo.field("visit_number"))
        onNodeWithText("V0", useUnmergedTree = true).assertExists()
        listOf("weight", "updrs").forEach { focused ->
            click(PatientInfo.field(focused))
            fixture.protocols.single().patientFields.filter { it.type != null }.forEach {
                onNodeWithText(it.placeholder, useUnmergedTree = true).assertDoesNotExist()
            }
        }
    }

    @Test
    fun `Czech labels are shown and the stored values stay the same`() = runComposeUiTest {
        val czech = fixture.copy(
            strings = fixture.strings + ("cs" to fixture.strings.getValue("cs") + ("p120_f_handedness_o1" to "Levák")),
        )
        val form = showForm(language = "cs", config = czech)

        onNodeWithText("Levák").assertExists()
        onNodeWithText("Left-handed").assertDoesNotExist()
        onNodeWithTag(PatientInfo.field("diagnosis")).assertTextEquals("Vyberte…")
        click(PatientInfo.fieldOption("handedness", "left"))
        assertEquals("left", form.stored("handedness"))
    }

    // --- Choices ---

    @Test
    fun `a required radio answer stays chosen when clicked again`() = runComposeUiTest {
        val form = showForm()
        repeat(2) { click(PatientInfo.fieldOption("handedness", "right")) }
        onNodeWithTag(PatientInfo.fieldOption("handedness", "right")).assertIsSelected()
        assertEquals("right", form.stored("handedness"))
    }

    @Test
    fun `clicking the chosen radio button of an optional field clears it`() = runComposeUiTest {
        val form = showForm(listOf(sampleField("handedness").copy(required = false)))
        repeat(2) { click(PatientInfo.fieldOption("handedness", "right")) }
        onNodeWithTag(PatientInfo.fieldOption("handedness", "right")).assertIsNotSelected()
        assertEquals("", form.stored("handedness"))
    }

    @Test
    fun `catalogue choices keep their answer when clicked again, also when optional`() = runComposeUiTest {
        val form = showForm(listOf(PatientField("sex", "sex"), PatientField("education", "education")))
        repeat(2) { click(PatientInfo.fieldOption("sex", "male")) }
        repeat(2) { click(PatientInfo.fieldOption("education", "tertiary education")) }
        assertEquals(mapOf("sex" to "male", "education" to "tertiary education"), form.component.state.value.values)
    }

    @Test
    fun `an optional dropdown stores the chosen value and its empty entry clears it`() = runComposeUiTest {
        val form = showForm()
        click(PatientInfo.field("diagnosis"))
        onNodeWithTag(PatientInfo.fieldOption("diagnosis", "PD")).assertTextEquals("Parkinson's disease").performClick()
        waitForIdle()
        assertEquals("PD", form.stored("diagnosis"))
        onNodeWithTag(PatientInfo.field("diagnosis")).assertTextEquals("Parkinson's disease")

        click(PatientInfo.field("diagnosis"))
        onNodeWithTag(PatientInfo.fieldOption("diagnosis", "")).performClick()
        waitForIdle()
        assertEquals("", form.stored("diagnosis"))
        onNodeWithTag(PatientInfo.field("diagnosis")).assertTextEquals("Choose…")
    }

    @Test
    fun `a required dropdown has no empty entry`() = runComposeUiTest {
        showForm(listOf(sampleField("diagnosis").copy(required = true)))
        click(PatientInfo.field("diagnosis"))
        onNodeWithTag(PatientInfo.fieldOption("diagnosis", "PD")).assertExists()
        onNodeWithTag(PatientInfo.fieldOption("diagnosis", "")).assertDoesNotExist()
    }

    @Test
    fun `checkboxes tick, untick and store in config order`() = runComposeUiTest {
        val form = showForm()
        listOf("bradykinesia", "tremor", "rigidity", "rigidity").forEach { click(PatientInfo.fieldOption("symptoms", it)) }
        onNodeWithTag(PatientInfo.fieldOption("symptoms", "tremor")).assertIsOn()
        onNodeWithTag(PatientInfo.fieldOption("symptoms", "rigidity")).assertIsOff()
        assertEquals("tremor;bradykinesia", form.stored("symptoms"))
    }

    // --- Number ---

    @Test
    fun `a comma typed in the middle of a number becomes a point and the cursor stays behind it`() = runComposeUiTest {
        val form = showForm()
        val weight = onNodeWithTag(PatientInfo.field("weight")).performScrollTo()
        weight.performClick()
        weight.performTextInput("725")
        weight.performTextInputSelection(TextRange(2))
        weight.performTextInput(",")
        waitForIdle()
        assertEquals("72.5", form.stored("weight"))
        assertEquals(TextRange(3), weight.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])

        weight.performTextInput("1")
        waitForIdle()
        assertEquals("72.15", form.stored("weight"))
        weight.assertTextContains("72.15")
    }

    @Test
    fun `a leading space is dropped without moving the cursor past the next digit`() = runComposeUiTest {
        val form = showForm()
        val weight = onNodeWithTag(PatientInfo.field("weight")).performScrollTo()
        weight.performClick()
        weight.performTextInput("72")
        weight.performTextInputSelection(TextRange(0))
        weight.performTextInput(" ")
        weight.performTextInput("1")
        waitForIdle()
        assertEquals("172", form.stored("weight"))
    }

    @Test
    fun `a number error shows on leaving the field, stays on a click into it and goes on edit`() = runComposeUiTest {
        showForm()
        val weight = onNodeWithTag(PatientInfo.field("weight")).performScrollTo()
        weight.performClick()
        weight.performTextInput("10")
        waitForIdle()
        onNodeWithTag(PatientInfo.fieldError("weight")).assertDoesNotExist()

        click(PatientInfo.field("updrs"))
        onNodeWithTag(PatientInfo.fieldError("weight")).assertTextEquals("The value must be between 30 and 250.")

        weight.performClick()
        weight.performTextInputSelection(TextRange(0))
        waitForIdle()
        onNodeWithTag(PatientInfo.fieldError("weight")).assertExists()

        weight.performTextReplacement("70")
        waitForIdle()
        onNodeWithTag(PatientInfo.fieldError("weight")).assertDoesNotExist()
    }

    /** A click at the top edge of [tag], where a control that moves down by one line is lost. */
    private fun ComposeUiTest.pressTopEdgeThenRelease(tag: String, whilePressed: () -> Unit) {
        onNodeWithTag(tag).performMouseInput {
            moveTo(Offset(width / 2f, 2f))
            press()
        }
        waitForIdle()
        whilePressed()
        onNodeWithTag(tag).performMouseInput { release() }
        waitForIdle()
    }

    @Test
    fun `an error from leaving a field waits for the click to end, so the clicked option is chosen`() = runComposeUiTest {
        val form = showForm(listOf(sampleField("weight"), sampleField("handedness")))
        val number = PatientInfo.field("weight")
        val error = PatientInfo.fieldError("weight")
        onNodeWithTag(number).performClick()
        onNodeWithTag(number).performTextInput("abc")

        pressTopEdgeThenRelease(PatientInfo.fieldOption("handedness", "left")) { onNodeWithTag(error).assertDoesNotExist() }

        assertEquals("left", form.stored("handedness"))
        onNodeWithTag(error).assertIsDisplayed()
    }

    @Test
    fun `an error from leaving a field does not move Back away from the click`() = runComposeUiTest {
        var backClicks = 0
        val form = Form(listOf(sampleField("weight")))
        setContent {
            ShareTheme {
                val localization = UiLocalization(LocalizedStringProvider(), "en", fixture)
                PatientInfoContent(form.component, localization, onBack = { backClicks++ })
            }
        }
        onNodeWithTag(PatientInfo.field("weight")).performClick()
        onNodeWithTag(PatientInfo.field("weight")).performTextInput("abc")

        pressTopEdgeThenRelease(PatientInfo.BACK_BUTTON) {}

        assertEquals(1, backClicks)
    }

    @Test
    fun `leaving a field by keyboard shows its error at once`() = runComposeUiTest {
        showForm(listOf(sampleField("weight"), sampleField("handedness")))
        onNodeWithTag(PatientInfo.field("weight")).performClick()
        onNodeWithTag(PatientInfo.field("weight")).performTextInput("abc")
        onNodeWithTag(PatientInfo.field("weight")).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNodeWithTag(PatientInfo.fieldError("weight")).assertIsDisplayed()
    }

    private fun numberErrors(language: String): List<String> {
        val number = PatientField("n", "n", type = PatientField.NUMBER, decimals = true)
        val cases = listOf(
            number to "abc",
            number.copy(decimals = false) to "12.5",
            number.copy(min = 0.5, max = 132.0) to "133",
            number.copy(min = 30.0) to "29.9",
            number.copy(max = 250.0) to "250.1",
        )
        return cases.map { (field, input) ->
            var message = ""
            runComposeUiTest {
                val form = showForm(listOf(field), language)
                onNodeWithTag(PatientInfo.field("n")).performTextReplacement(input)
                click(PatientInfo.CONTINUE_BUTTON)
                assertEquals(null, form.validated)
                message = onNodeWithTag(PatientInfo.fieldError("n")).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString()
            }
            message
        }
    }

    @Test
    fun `number errors name the problem and the limits in English`() = assertEquals(
        listOf(
            "Please enter a number.",
            "Please enter a whole number.",
            "The value must be between 0.5 and 132.",
            "The value must be at least 30.",
            "The value must be at most 250.",
        ),
        numberErrors("en"),
    )

    @Test
    fun `number errors name the problem and the limits in Czech`() = assertEquals(
        listOf(
            "Zadejte prosím číslo.",
            "Zadejte prosím celé číslo.",
            "Hodnota musí být v rozmezí od 0.5 do 132.",
            "Hodnota musí být alespoň 30.",
            "Hodnota může být nejvýše 250.",
        ),
        numberErrors("cs"),
    )

    @Test
    fun `an invalid date has its own message in both languages`() {
        mapOf("en" to "Please enter a valid date.", "cs" to "Zadejte prosím platné datum.").forEach { (language, message) ->
            runComposeUiTest {
                val form = showForm(listOf(sampleField("diagnosis_date")), language)
                form.component.onFieldChanged("diagnosis_date", "2023-02-29") // the dialog cannot produce this
                form.component.onContinue()
                waitForIdle()
                onNodeWithTag(PatientInfo.fieldError("diagnosis_date")).assertTextEquals(message)
            }
        }
    }

    // --- Date ---

    @Test
    fun `picker conversions keep the date in every time zone`() {
        val dates = listOf("2020-01-31", "2024-02-29", "1999-12-31", "2026-03-29", "2100-01-01", "1921-07-01")
        listOf("Pacific/Kiritimati", "America/Los_Angeles", "UTC").forEach { zone ->
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            dates.forEach { assertEquals(it, pickerMillisToIsoDate(isoDateToPickerMillis(it)!!), zone) }
            assertEquals(1_580_428_800_000, isoDateToPickerMillis("2020-01-31"), zone)
        }
    }

    @Test
    fun `a day picked in the calendar is the day stored, in every time zone, and reopening shows it`() {
        listOf("Pacific/Kiritimati", "America/Los_Angeles", "UTC").forEach { zone ->
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            runComposeUiTest {
                val form = showForm(listOf(sampleField("diagnosis_date")))
                typeDate("diagnosis_date", "20200131")
                confirmDate()

                // Reopen: the calendar is on January 2020 with the stored day chosen; pick another.
                click(PatientInfo.field("diagnosis_date"))
                onNodeWithText("31 Jan 2020").assertIsDisplayed()
                onNodeWithText("Friday, 31 January 2020", substring = true).assertIsSelected()
                onNodeWithText("Wednesday, 1 January 2020", substring = true).performClick()
                confirmDate()
                assertEquals("2020-01-01", form.stored("diagnosis_date"), zone)
                onNodeWithTag(PatientInfo.field("diagnosis_date")).assertTextContains("2020-01-01")
            }
        }
    }

    @Test
    fun `the year can be selected in the calendar`() = runComposeUiTest {
        val form = showForm(listOf(sampleField("diagnosis_date")))
        form.component.onFieldChanged("diagnosis_date", "2020-01-31")
        click(PatientInfo.field("diagnosis_date"))
        onNodeWithContentDescription("Switch to selecting a year").performClick()
        waitForIdle()
        onNodeWithText("Navigate to year 2022").performClick()
        waitForIdle()
        onNodeWithText("Saturday, 1 January 2022", substring = true).performClick()
        confirmDate()
        assertEquals("2022-01-01", form.stored("diagnosis_date"))
    }

    @Test
    fun `dialog texts follow the app language and the stored date does not depend on it or on the system`() {
        // A system locale with other digits and another calendar is the hardest case.
        listOf(Locale.US, Locale.of("cs", "CZ"), Locale.forLanguageTag("th-TH-u-ca-buddhist-nu-thai")).forEach { system ->
            Locale.setDefault(system)
            runComposeUiTest {
                val form = showForm(listOf(sampleField("diagnosis_date")), language = "cs")
                click(PatientInfo.field("diagnosis_date"))
                onNodeWithText("Výběr data").assertIsDisplayed()
                onNodeWithText("Vybrané datum").assertIsDisplayed().assertFits()
                onNodeWithText("Potvrdit").assertExists()
                onNodeWithText("Zrušit").assertExists()
                onNodeWithContentDescription("Přejít na další měsíc").assertExists()
                onNodeWithTag(PatientInfo.DATE_CANCEL_BUTTON).performClick()
                waitForIdle()
                assertEquals(system, Locale.getDefault())

                typeDate("diagnosis_date", "29022024", inputModeLabel = "Přepnout na režim zadávání textu")
                confirmDate()
                assertEquals("2024-02-29", form.stored("diagnosis_date"), "$system")
                assertEquals(system, Locale.getDefault())
            }
            runComposeUiTest {
                val form = showForm(listOf(sampleField("diagnosis_date")), language = "en")
                typeDate("diagnosis_date", "20991231")
                confirmDate()
                assertEquals("2099-12-31", form.stored("diagnosis_date"), "$system")
            }
        }
    }

    @Test
    fun `leaving the form with the dialog open gives the system its locale back`() {
        Locale.setDefault(Locale.GERMANY)
        runComposeUiTest {
            showForm(listOf(sampleField("diagnosis_date")))
            click(PatientInfo.field("diagnosis_date"))
            assertEquals("en", Locale.getDefault().language)
        }
        assertEquals(Locale.GERMANY, Locale.getDefault())
    }

    @Test
    fun `Enter opens the date dialog`() = runComposeUiTest {
        showForm(listOf(sampleField("diagnosis_date")))
        onNodeWithTag(PatientInfo.field("diagnosis_date")).requestFocus().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(PatientInfo.DATE_DIALOG).assertExists()
    }

    @Test
    fun `a typed date that does not exist cannot be confirmed`() = runComposeUiTest {
        val form = showForm(listOf(sampleField("diagnosis_date")))
        typeDate("diagnosis_date", "20230229")
        onNodeWithTag(PatientInfo.DATE_CONFIRM_BUTTON).assertIsNotEnabled()
        onNodeWithTag(PatientInfo.DATE_CANCEL_BUTTON).performClick()
        waitForIdle()
        assertEquals(null, form.stored("diagnosis_date"))
    }

    @Test
    fun `an optional date can be cleared without opening the dialog`() = runComposeUiTest {
        val form = showForm(listOf(sampleField("diagnosis_date")))
        onNodeWithTag(PatientInfo.fieldClear("diagnosis_date")).assertDoesNotExist()
        form.component.onFieldChanged("diagnosis_date", "2020-01-31")
        waitForIdle()

        onNodeWithTag(PatientInfo.fieldClear("diagnosis_date")).assertContentDescriptionEquals("Clear date").performClick()
        waitForIdle()
        assertEquals("", form.stored("diagnosis_date"))
        onNodeWithTag(PatientInfo.DATE_DIALOG).assertDoesNotExist()
        onNodeWithTag(PatientInfo.fieldClear("diagnosis_date")).assertDoesNotExist()
    }

    @Test
    fun `the calendar button is labelled in the app language and opens the dialog for assistive tools`() {
        for ((language, label) in listOf("en" to "Open calendar", "cs" to "Otevřít kalendář")) runComposeUiTest {
            showForm(listOf(sampleField("diagnosis_date")), language = language)
            onNodeWithTag(PatientInfo.fieldCalendar("diagnosis_date")).assertContentDescriptionEquals(label)
                .performSemanticsAction(SemanticsActions.OnClick)
            waitForIdle()
            onNodeWithTag(PatientInfo.DATE_DIALOG).assertExists()
        }
    }

    @Test
    fun `Enter and Space on the clear button clear the date instead of opening the dialog`() {
        for (key in listOf(Key.Enter, Key.Spacebar)) runComposeUiTest {
            val form = showForm(listOf(sampleField("diagnosis_date")))
            form.component.onFieldChanged("diagnosis_date", "2020-01-31")
            waitForIdle()
            onNodeWithTag(PatientInfo.fieldClear("diagnosis_date")).requestFocus().performKeyInput { pressKey(key) }
            waitForIdle()
            assertEquals("", form.stored("diagnosis_date"), "$key")
            onNodeWithTag(PatientInfo.DATE_DIALOG).assertDoesNotExist()
        }
    }

    @Test
    fun `a required date has no clear control`() = runComposeUiTest {
        val form = showForm(listOf(sampleField("diagnosis_date").copy(required = true)))
        form.component.onFieldChanged("diagnosis_date", "2020-01-31")
        waitForIdle()
        onNodeWithTag(PatientInfo.field("diagnosis_date")).assertTextContains("2020-01-31")
        onNodeWithTag(PatientInfo.fieldClear("diagnosis_date")).assertDoesNotExist()
    }

    // --- Long forms ---

    @Test
    fun `100 long options stay reachable and cover nothing at the default and the minimum window size`() {
        val options = (1..100).map { PatientFieldOption("v$it", "Option $it " + "long label text ".repeat(13).take(190)) }
        val fields = listOf(
            PatientField("radio", "Radio", type = PatientField.SINGLE_CHOICE, options = options),
            PatientField("boxes", "Boxes", type = PatientField.MULTIPLE_CHOICE, options = options),
            PatientField("menu", "Menu", type = PatientField.SINGLE_CHOICE, display = "DROPDOWN", options = options),
            PatientField("after", "After"),
        )
        // Content sizes of the default window and of the minimum one, see MinimumWindowSizeUiTest.
        listOf(984 to 781, 944 to 681).forEach { (width, height) ->
            runDesktopComposeUiTest(width, height) {
                val form = showForm(fields)
                val formRight = onNodeWithTag(PatientInfo.field("after")).getUnclippedBoundsInRoot().right

                listOf("radio", "boxes").forEach { name ->
                    click(PatientInfo.fieldOption(name, "v100"))
                    assertEquals("v100", form.stored(name))
                    val rows = (98..100).map { onNodeWithTag(PatientInfo.fieldOption(name, "v$it")).getUnclippedBoundsInRoot() }
                    rows.zipWithNext { a, b -> assertTrue(a.bottom <= b.top, "$name overlaps at $width") }
                    rows.forEach {
                        assertTrue(it.right <= formRight, "$name is cut off at $width")
                        assertTrue(it.bottom - it.top > 40.dp, "$name does not wrap at $width")
                    }
                }

                click(PatientInfo.field("menu"))
                onNodeWithTag(PatientInfo.fieldOption("menu", "v100")).performScrollTo().assertIsDisplayed().performClick()
                waitForIdle()
                assertEquals("v100", form.stored("menu"))
                val trigger = onNodeWithTag(PatientInfo.field("menu")).getUnclippedBoundsInRoot()
                val next = onNodeWithTag(PatientInfo.field("after")).getUnclippedBoundsInRoot()
                val label = onNode(hasText(options.last().labelKey) and hasAnyAncestor(hasTestTag(PatientInfo.field("menu"))), useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(label.right <= trigger.right - 48.dp, "no room for the arrow at $width") // 24 arrow + 24 padding
                assertTrue(trigger.right <= formRight && trigger.bottom <= next.top, "the chosen label covers something at $width")

                click(PatientInfo.CONTINUE_BUTTON)
                assertEquals("v100", form.validated?.get("menu"))
            }
        }
    }
}
