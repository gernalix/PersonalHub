package com.gernalix.sostanze.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import com.gernalix.personalhub.core.ui.HubOutlinedTextField
import com.gernalix.sostanze.R
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.doseNumber
import com.gernalix.sostanze.domain.SubstancePlan
import java.util.UUID

private val decimalDose = Regex("[0-9]*([.,][0-9]*)?")

internal fun String.positiveDose(): Double? =
    takeIf(decimalDose::matches)?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

@Composable
internal fun IntakeDoseField(
    text: String,
    unit: String,
    saving: Boolean,
    tag: String,
    onChange: (String) -> Unit,
) {
    HubOutlinedTextField(
        value = text,
        onValueChange = { if (decimalDose.matches(it)) onChange(it) },
        label = { Text(stringResource(R.string.dose_amount, unit)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        enabled = !saving,
        isError = text.isNotEmpty() && text.positiveDose() == null,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

@StringRes
internal fun IntakeOutcome.errorText(): Int = when (this) {
    is IntakeOutcome.Blocked, is IntakeOutcome.Warning -> R.string.intake_blocked
    is IntakeOutcome.Early -> R.string.intake_early
    IntakeOutcome.InsufficientStock -> R.string.intake_insufficient_stock
    IntakeOutcome.UnsupportedUnits -> R.string.intake_invalid_unit
    IntakeOutcome.InvalidQuantity -> R.string.intake_invalid_dose
    IntakeOutcome.Duplicate -> R.string.intake_duplicate
    IntakeOutcome.Archived, IntakeOutcome.NotFound -> R.string.substance_save_missing
    IntakeOutcome.StorageFailed -> R.string.intake_save_failed
    is IntakeOutcome.Recorded -> error("Successful intake")
}

@Composable
internal fun CustomDoseDialog(
    substance: SubstancePlan,
    onDismiss: () -> Unit,
    onRecord: (Double, String, (IntakeOutcome) -> Unit) -> Unit,
) {
    var text by rememberSaveable(substance.id) { mutableStateOf(substance.dosePerIntake.doseNumber()) }
    val requestId = rememberSaveable(substance.id) { UUID.randomUUID().toString() }
    var saving by remember(substance.id) { mutableStateOf(false) }
    var failure by remember(substance.id) { mutableStateOf<Int?>(null) }
    val dose = text.positiveDose()
    HubInputAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(substance.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IntakeDoseField(text, substance.doseUnit, saving, "intake-new-dose") {
                    text = it
                    failure = null
                }
                failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = !saving && dose != null,
                modifier = Modifier.testTag("intake-record"),
                onClick = {
                    if (saving || dose == null) return@Button
                    saving = true
                    failure = null
                    onRecord(dose, requestId) { result ->
                        saving = false
                        if (result is IntakeOutcome.Recorded) onDismiss() else failure = result.errorText()
                    }
                },
            ) { Text(stringResource(R.string.intake_record)) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
