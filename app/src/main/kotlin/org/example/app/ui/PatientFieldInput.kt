package org.example.app.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import org.example.app.domain.config.PatientField
import org.example.app.domain.config.PatientFieldOption
import org.example.app.domain.participant.PatientFieldCatalogue
import org.example.app.domain.participant.PatientFieldCatalogue.ChoiceDisplay
import org.example.app.domain.participant.PatientFieldCatalogue.FieldKind
import org.example.app.domain.participant.TypedFieldValues
import org.example.app.navigation.PatientInfoComponent

/**
 * The label and control of one participant field, chosen by [PatientFieldCatalogue.kindOf].
 * Options show their localized label and are tagged with their stored value. Only free text shows
 * the field's `placeholder`: for typed fields it is a hint for apps without support (JSON spec §5.1).
 */
@Composable
internal fun PatientFieldInput(
    field: PatientField,
    value: String,
    isError: Boolean,
    component: PatientInfoComponent,
    localization: UiLocalization,
) {
    val label = localization.resolve(field.labelKey)
    val inputModifier = Modifier.testTag(TestTags.PatientInfo.field(field.name))
    val optionLabel = { option: PatientFieldOption -> localization.resolvePlain(option.labelKey) }
    val optionTag = { option: PatientFieldOption -> TestTags.PatientInfo.fieldOption(field.name, option.value) }

    when (val kind = PatientFieldCatalogue.kindOf(field)) {
        FieldKind.AutoDate -> {
            FieldLabel(label)
            Text(value, modifier = inputModifier)
        }

        is FieldKind.Choice -> {
            FieldLabel(label)
            RadioSelector(
                selected = kind.options.find { it.value == value },
                items = kind.options,
                itemLabel = optionLabel,
                itemTag = optionTag,
                onSelected = { component.onFieldChanged(field.name, it.value) },
                modifier = inputModifier,
            )
        }

        is FieldKind.SingleChoice -> {
            FieldLabel(label)
            when (kind.display) {
                ChoiceDisplay.RADIO -> RadioSelector(
                    selected = kind.options.find { it.value == value },
                    items = kind.options,
                    itemLabel = optionLabel,
                    itemTag = optionTag,
                    onSelected = { component.onOptionClicked(field.name, it.value) },
                    modifier = inputModifier,
                )

                ChoiceDisplay.DROPDOWN -> {
                    val emptyLabel = localization.resolvePlain("patientInfo.chooseOption")
                    DropdownSelector(
                        triggerTag = TestTags.PatientInfo.field(field.name),
                        selectedLabel = kind.options.find { it.value == value }?.let(optionLabel) ?: emptyLabel,
                        // The empty entry (null) takes the answer back.
                        items = if (field.required) kind.options else listOf(null) + kind.options,
                        itemLabel = { it?.let(optionLabel) ?: emptyLabel },
                        itemTag = { TestTags.PatientInfo.fieldOption(field.name, it?.value.orEmpty()) },
                        onSelected = {
                            if (it == null) component.onFieldCleared(field.name)
                            else component.onFieldChanged(field.name, it.value)
                        },
                        itemPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }

        is FieldKind.MultipleChoice -> {
            FieldLabel(label)
            val ticked = TypedFieldValues.parseTicked(value)
            CheckboxSelector(
                checked = kind.options.filterTo(mutableSetOf()) { it.value in ticked },
                items = kind.options,
                itemLabel = optionLabel,
                itemTag = optionTag,
                onToggled = { component.onOptionClicked(field.name, it.value) },
                modifier = inputModifier,
            )
        }

        is FieldKind.Number -> NumberField(
            value = value,
            onValueChange = { component.onFieldChanged(field.name, it) },
            label = label,
            unit = kind.unit,
            isError = isError,
            modifier = Modifier.fillMaxWidth()
                .onFocusLost { component.onFieldFocusLost(field.name) }
                .then(inputModifier),
        )

        FieldKind.Date -> DateField(
            value = value,
            onValueChange = { component.onFieldChanged(field.name, it) },
            onClear = if (field.required) null else ({ component.onFieldCleared(field.name) }),
            clearTag = TestTags.PatientInfo.fieldClear(field.name),
            calendarTag = TestTags.PatientInfo.fieldCalendar(field.name),
            label = label,
            isError = isError,
            localization = localization,
            modifier = Modifier.fillMaxWidth().then(inputModifier),
        )

        FieldKind.Text -> OutlinedTextField(
            value = value,
            onValueChange = { component.onFieldChanged(field.name, it) },
            label = { Text(label) },
            placeholder = field.placeholder.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
            isError = isError,
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
                .onFocusLost { component.onFieldFocusLost(field.name) }
                .then(inputModifier),
        )
    }
}

@Composable
private fun FieldLabel(label: AnnotatedString) {
    Text(label, style = MaterialTheme.typography.titleMedium)
}

/**
 * A number input with its [unit] always visible at the end. [onValueChange] gets the raw input and
 * may store it changed (a comma as a point, no outer spaces), so only the cursor is kept here.
 */
@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: AnnotatedString,
    unit: String?,
    isError: Boolean,
    modifier: Modifier,
) {
    var selection by remember { mutableStateOf(TextRange(value.length)) }
    OutlinedTextField(
        value = TextFieldValue(value, selection),
        onValueChange = { typed ->
            // Leading spaces are not stored, so the cursor moves back with the text.
            val dropped = typed.text.length - typed.text.trimStart().length
            selection = TextRange(
                (typed.selection.start - dropped).coerceAtLeast(0),
                (typed.selection.end - dropped).coerceAtLeast(0),
            )
            onValueChange(typed.text)
        },
        label = { Text(label) },
        trailingIcon = unit?.takeIf { it.isNotBlank() }?.let { { Text(it, modifier = Modifier.padding(horizontal = 16.dp)) } },
        isError = isError,
        singleLine = true,
        modifier = modifier,
    )
}

/** Calls [action] when the field loses focus. `onFocusChanged` also fires unfocused on first
 * composition; only a real focused → unfocused transition counts. */
@Composable
private fun Modifier.onFocusLost(action: () -> Unit): Modifier {
    var hadFocus by remember { mutableStateOf(false) }
    return onFocusChanged { focus ->
        if (hadFocus && !focus.isFocused) action()
        hadFocus = focus.isFocused
    }
}
