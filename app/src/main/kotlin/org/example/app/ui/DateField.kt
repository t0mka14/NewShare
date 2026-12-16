package org.example.app.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * A read-only field showing the stored `yyyy-MM-dd` date, which opens a calendar dialog on click,
 * Enter or Space. [onClear] is null when the answer cannot be taken back.
 */
@Composable
internal fun DateField(
    value: String,
    onValueChange: (String) -> Unit,
    onClear: (() -> Unit)?,
    clearTag: String,
    calendarTag: String,
    label: AnnotatedString,
    isError: Boolean,
    localization: UiLocalization,
    modifier: Modifier = Modifier,
) {
    var dialogOpen by remember { mutableStateOf(false) }
    var fieldFocused by remember { mutableStateOf(false) }
    // A text field swallows clicks, also when read-only; its press interactions still report them.
    val interactionSource = remember { MutableInteractionSource() }
    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { if (it is PressInteraction.Release) dialogOpen = true }
    }

    OutlinedTextField(
        value = value,
        onValueChange = {},
        readOnly = true,
        label = { Text(label) },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onClear != null && value.isNotEmpty()) {
                    IconButton(onClick = onClear, modifier = Modifier.testTag(clearTag)) {
                        Icon(Icons.Filled.Clear, contentDescription = localization.resolvePlain("patientInfo.clearDate"))
                    }
                }
                // Assistive tools can open the dialog only here: their click on the field merely focuses it.
                IconButton(onClick = { dialogOpen = true }, modifier = Modifier.testTag(calendarTag)) {
                    Icon(Icons.Filled.DateRange, contentDescription = localization.resolvePlain("patientInfo.openCalendar"))
                }
            }
        },
        isError = isError,
        singleLine = true,
        interactionSource = interactionSource,
        modifier = modifier.onFocusChanged { fieldFocused = it.isFocused }.onPreviewKeyEvent { event ->
            // The buttons inside the field have these keys for themselves.
            val opens = fieldFocused &&
                (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar)
            if (opens && event.type == KeyEventType.KeyUp) dialogOpen = true
            opens
        },
    )

    if (dialogOpen) {
        DateDialog(
            initialDate = value,
            onConfirm = {
                dialogOpen = false
                onValueChange(it)
            },
            onDismiss = { dialogOpen = false },
            localization = localization,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateDialog(
    initialDate: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    localization: UiLocalization,
) {
    val locale = calendarLocale(localization.language)
    remember { DefaultLocaleOverride(locale) }
    val state = remember {
        DatePickerState(
            locale = locale,
            initialSelectedDateMillis = isoDateToPickerMillis(initialDate),
            yearRange = PICKER_YEARS,
        )
    }

    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            // No date is selected while the typed one is incomplete or not a real date.
            val selected = state.selectedDateMillis
            TextButton(
                onClick = { selected?.let { onConfirm(pickerMillisToIsoDate(it)) } },
                enabled = selected != null,
                modifier = Modifier.testTag(TestTags.PatientInfo.DATE_CONFIRM_BUTTON),
            ) {
                Text(localization.resolve("action.confirm"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(TestTags.PatientInfo.DATE_CANCEL_BUTTON)) {
                Text(localization.resolve("action.cancel"))
            }
        },
        modifier = Modifier.testTag(TestTags.PatientInfo.DATE_DIALOG),
    ) {
        val dateFormatter = remember { DatePickerDefaults.dateFormatter() }
        DatePicker(
            state = state,
            dateFormatter = dateFormatter,
            // As the default headline, but small enough for the longer Czech text to fit.
            headline = {
                ProvideTextStyle(MaterialTheme.typography.headlineMedium) {
                    DatePickerDefaults.DatePickerHeadline(
                        selectedDateMillis = state.selectedDateMillis,
                        displayMode = state.displayMode,
                        dateFormatter = dateFormatter,
                        modifier = Modifier.padding(start = 24.dp, end = 12.dp, bottom = 12.dp),
                    )
                }
            },
        )
    }
}

/** Every year a date may plausibly have; the calendar is Gregorian only from 1582. */
private val PICKER_YEARS = 1600..2999

/**
 * Region matters besides the language: without one the JVM starts the week on Sunday. English uses
 * Sweden's conventions, so that a typed date is `yyyy-MM-dd` like the stored one; the US and British
 * orders would be easy to mistake for each other.
 */
private fun calendarLocale(language: String): Locale = when (language) {
    "en" -> Locale.of("en", "SE")
    "cs" -> Locale.of("cs", "CZ")
    else -> Locale.forLanguageTag(language)
}

/**
 * Makes [locale] the JVM default while remembered. The Material date picker takes its texts from
 * the JVM default locale, which is the system's, and offers no parameter for them.
 */
private class DefaultLocaleOverride(locale: Locale) : RememberObserver {
    private val default = Locale.getDefault()
    private val display = Locale.getDefault(Locale.Category.DISPLAY)
    private val format = Locale.getDefault(Locale.Category.FORMAT)

    init {
        Locale.setDefault(locale)
    }

    override fun onRemembered() = Unit
    override fun onForgotten() = restore()
    override fun onAbandoned() = restore()

    private fun restore() {
        Locale.setDefault(default)
        Locale.setDefault(Locale.Category.DISPLAY, display)
        Locale.setDefault(Locale.Category.FORMAT, format)
    }
}

/** The picker counts days as midnights in UTC; any other time zone would shift the date by a day. */
internal fun isoDateToPickerMillis(date: String): Long? =
    if (date.isEmpty()) null else LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

internal fun pickerMillisToIsoDate(millis: Long): String =
    Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate().toString()
