package com.gernalix.personalhub.capsules.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.gernalix.personalhub.R
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.capsules.backup.BackupMonitoring
import com.gernalix.personalhub.core.ui.HubOutlinedTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun BackupMonitoringPanel() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var configured by remember { mutableStateOf(BackupMonitoring.configured(context)) }
    var endpoint by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun update(value: String) {
        saving = true
        scope.launch {
            failed = withContext(Dispatchers.IO) {
                runCatching { BackupMonitoring.configure(context, value) }.isFailure
            }
            configured = BackupMonitoring.configured(context)
            if (!failed) {
                endpoint = ""
                if (configured) HubAutoExport.requestAfterSave(context)
            }
            saving = false
        }
    }
    Text(stringResource(R.string.backup_monitor_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(if (configured) R.string.backup_monitor_on else R.string.backup_monitor_off))
    HubOutlinedTextField(
        value = endpoint,
        onValueChange = { endpoint = it },
        enabled = !saving,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.backup_monitor_url)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
    )
    OutlinedButton(enabled = !saving && BackupMonitoring.validUrl(endpoint.trim()), onClick = { update(endpoint) }) {
        Text(stringResource(R.string.backup_monitor_save))
    }
    if (configured) OutlinedButton(enabled = !saving, onClick = { update("") }) {
        Text(stringResource(R.string.backup_monitor_remove))
    }
    if (failed) Text(stringResource(R.string.database_failed), color = MaterialTheme.colorScheme.error)
}
