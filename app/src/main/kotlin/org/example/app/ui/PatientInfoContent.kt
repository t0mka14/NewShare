package org.example.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import org.example.app.domain.participant.FieldValidationError
import org.example.app.navigation.PatientInfoComponent

/** Fraction of the content width the bordered fields column occupies. */
private const val FIELDS_WIDTH = 0.70f

/**
 * §8.10 participant-info screen — the chosen protocol's `patientFields` (config alignment row 6).
 * [PatientFieldInput] renders the control of each field.
 */
@Composable
fun PatientInfoContent(component: PatientInfoComponent, localization: UiLocalization, onBack: () -> Unit) {
    val state by component.state.subscribeAsState()
    val afterClick = remember { AfterClick() }

    Box(
        modifier = Modifier.fillMaxSize().trackClicks(afterClick).padding(32.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        // Scrolls: a protocol can define many fields, and Continue must stay reachable.
        Column(
            modifier = Modifier.contentWidth(1200.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(localization.resolve("patientInfo.title"), style = MaterialTheme.typography.headlineLarge)
            Spacer(modifier = Modifier.height(32.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth(FIELDS_WIDTH)
                    .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                state.fields.forEach { field ->
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        PatientFieldInput(
                            field = field,
                            value = state.values[field.name].orEmpty(),
                            isError = state.errors[field.name].orEmpty().isNotEmpty(),
                            component = component,
                            onFocusLost = { afterClick.run { component.onFieldFocusLost(field.name) } },
                            localization = localization,
                        )
                        if (field.helpKey.isNotEmpty() && localization.resolvePlain(field.helpKey).isNotBlank()) {
                            Text(
                                localization.resolve(field.helpKey),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        state.errors[field.name].orEmpty().forEach { error ->
                            Text(
                                error.message(localization),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.testTag(TestTags.PatientInfo.fieldError(field.name)),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            if (state.errors.isNotEmpty()) {
                Text(
                    localization.resolve("patientInfo.error.summary"),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag(TestTags.PatientInfo.ERROR_TEXT),
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = onBack, modifier = Modifier.testTag(TestTags.PatientInfo.BACK_BUTTON)) {
                    Text(localization.resolve("action.back"))
                }
                Button(
                    onClick = component::onContinue,
                    modifier = Modifier.testTag(TestTags.PatientInfo.CONTINUE_BUTTON)
                ) {
                    Text(localization.resolve("patientInfo.continueButton"))
                }
            }
        }
    }
}

/**
 * Delays actions until no mouse button is down. Pressing a control takes the focus from a text
 * field; if that field's error appeared at once, it would push the control away from under the
 * mouse and the click would be lost.
 */
private class AfterClick {
    private var pressed = false
    private val waiting = mutableListOf<() -> Unit>()

    fun run(action: () -> Unit) {
        if (pressed) waiting += action else action()
    }

    fun onPressedChanged(pressed: Boolean) {
        this.pressed = pressed
        if (pressed) return
        val actions = waiting.toList()
        waiting.clear()
        actions.forEach { it() }
    }
}

/** Reports a press before the controls inside handle it, and a release after. */
private fun Modifier.trackClicks(afterClick: AfterClick): Modifier = pointerInput(afterClick) {
    awaitPointerEventScope {
        while (true) {
            val pressed = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
            if (!pressed) awaitPointerEvent(PointerEventPass.Final)
            afterClick.onPressedChanged(pressed)
        }
    }
}

private fun FieldValidationError.message(localization: UiLocalization): AnnotatedString = when (this) {
    is FieldValidationError.Required -> localization.resolve("patientInfo.error.required")
    is FieldValidationError.PatternMismatch -> localization.resolve("patientInfo.error.pattern")
    is FieldValidationError.NotAnOption -> localization.resolve("patientInfo.error.option")
    is FieldValidationError.NotANumber -> localization.resolve("patientInfo.error.notANumber")
    is FieldValidationError.NotAWholeNumber -> localization.resolve("patientInfo.error.notAWholeNumber")
    is FieldValidationError.OutOfRange -> localization.resolve(
        when {
            max == null -> "patientInfo.error.belowMin"
            min == null -> "patientInfo.error.aboveMax"
            else -> "patientInfo.error.outOfRange"
        },
        mapOf("min" to min.orEmpty(), "max" to max.orEmpty()),
    )
    is FieldValidationError.InvalidDate -> localization.resolve("patientInfo.error.date")
}
