package com.gernalix.personalhub.core.ui

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HubDatePicker(state: DatePickerState) {
    val pattern = remember(state.locale) { dateInputPattern(state.locale) }
    val formatter = remember(pattern) {
        DateTimeFormatter.ofPattern(pattern.filter(Char::isLetter).replace('y', 'u'), Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
    }
    var input by rememberSaveable(pattern) { mutableStateOf("") }
    val typing = state.displayMode == DisplayMode.Input
    if (typing) {
        Column(Modifier.fillMaxWidth()) {
            TextButton(
                onClick = { state.displayMode = DisplayMode.Picker },
                modifier = Modifier.align(Alignment.End).padding(horizontal = 16.dp),
            ) { Text(stringResource(R.string.date_input_calendar)) }
            val focusRequester = remember { FocusRequester() }
            val invalid = input.length == 8 && state.selectedDateMillis == null
            HubOutlinedTextField(
                value = input,
                onValueChange = { value ->
                    input = value.mapNotNull(Char::digitToIntOrNull).take(8).joinToString("")
                    state.selectedDateMillis = parseTypedDate(input, formatter, state)
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp)
                    .focusRequester(focusRequester),
                label = { Text(stringResource(R.string.date_input_date)) },
                placeholder = { Text(pattern) },
                supportingText = if (invalid) {
                    { Text(stringResource(R.string.date_input_invalid)) }
                } else null,
                isError = invalid,
                visualTransformation = remember(pattern) { DateInputTransformation(pattern) },
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                singleLine = true,
            )
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
        }
    } else {
        DatePicker(
            state = state,
            showModeToggle = false,
            title = {
                Row(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DatePickerDefaults.DatePickerTitle(state.displayMode, Modifier.weight(1f))
                    TextButton(onClick = {
                        input = state.selectedDateMillis?.let {
                            formatter.format(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC))
                        }.orEmpty()
                        state.displayMode = DisplayMode.Input
                    }) { Text(stringResource(R.string.date_input_type)) }
                }
            },
        )
    }
}

private fun dateInputPattern(locale: Locale): String {
    val best = DateFormat.getBestDateTimePattern(locale, "yyyyMMdd")
    val separator = best.firstOrNull { it in "/-." } ?: '/'
    return Regex("d+|M+|y+").findAll(best).map {
        val letter = it.value.first()
        letter.toString().repeat(if (letter == 'y') 4 else 2)
    }.distinct().toList().takeIf { it.size == 3 }?.joinToString(separator.toString()) ?: "yyyy/MM/dd"
}

@OptIn(ExperimentalMaterial3Api::class)
private fun parseTypedDate(input: String, formatter: DateTimeFormatter, state: DatePickerState): Long? {
    if (input.length != 8) return null
    val date = runCatching { LocalDate.parse(input, formatter) }.getOrNull() ?: return null
    val millis = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
    return millis.takeIf {
        date.year in state.yearRange && state.selectableDates.isSelectableYear(date.year) &&
            state.selectableDates.isSelectableDate(millis)
    }
}

private class DateInputTransformation(private val pattern: String) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val transformed = StringBuilder()
        val displayOffsets = mutableListOf(0)
        val textOffsets = mutableListOf(0)
        var digits = 0
        for (part in pattern) {
            if (digits == text.length) break
            if (part.isLetter()) {
                transformed.append(text[digits++])
                displayOffsets.add(transformed.length)
            } else {
                transformed.append(part)
            }
            textOffsets.add(digits)
        }
        return TransformedText(AnnotatedString(transformed.toString()), object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int = displayOffsets[offset]
            override fun transformedToOriginal(offset: Int): Int = textOffsets[offset]
        })
    }
}
