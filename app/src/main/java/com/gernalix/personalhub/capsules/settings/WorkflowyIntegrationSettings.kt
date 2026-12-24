package com.gernalix.personalhub.capsules.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.R
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.workflowysync.WorkflowyExportRuntime
import com.gernalix.personalhub.workflowysync.WorkflowySyncOutcome
import com.gernalix.personalhub.workflowysync.formatWorkflowySyncTime
import com.gernalix.personalhub.workflowysync.openSyncedEntries
import java.time.LocalDate
import kotlinx.coroutines.delay
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun WorkflowyIntegrationSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var configuration by remember { mutableStateOf(WorkflowyIntegrationSettings.configuration(context)) }
    var apiKey by remember { mutableStateOf("") }
    var target by remember(configuration.target) { mutableStateOf(configuration.target) }
    var saved by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var exportEnabled by remember { mutableStateOf(WorkflowyExportRuntime.isEnabled(context)) }
    var exportSince by remember { mutableStateOf(WorkflowyExportRuntime.startDate(context)) }
    var exportStatus by remember { mutableStateOf(WorkflowyExportRuntime.status(context)) }
    val zone = remember(context, exportEnabled) { WorkflowyExportRuntime.zone(context) }
    BackHandler(onBack = onBack)
    LaunchedEffect(exportEnabled) {
        while (exportEnabled) {
            exportStatus = WorkflowyExportRuntime.status(context)
            delay(1000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OutlinedButton(onClick = onBack) { Text(stringResource(R.string.settings_back)) }
        Text(stringResource(R.string.workflowy_integration_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.workflowy_integration_description))

        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it; saved = false; failed = false },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.workflowy_api_key)) },
            supportingText = {
                Text(
                    stringResource(
                        if (configuration.hasApiKey) R.string.workflowy_api_key_saved
                        else R.string.workflowy_api_key_hint,
                    ),
                )
            },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
        )

        OutlinedTextField(
            value = target,
            onValueChange = { target = it; saved = false; failed = false },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.workflowy_target)) },
            supportingText = { Text(stringResource(R.string.workflowy_target_hint)) },
            singleLine = true,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = apiKey.isNotBlank() || configuration.hasApiKey,
                onClick = {
                    failed = runCatching {
                        WorkflowyIntegrationSettings.save(context, apiKey, target)
                    }.isFailure
                    if (!failed) {
                        val replacedCredential = apiKey.isNotBlank()
                        apiKey = ""
                        configuration = WorkflowyIntegrationSettings.configuration(context)
                        WorkflowyExportRuntime.credentialChanged(context, resetStatus = replacedCredential)
                        target = configuration.target
                        saved = true
                        onBack()
                    }
                },
            ) { Text(stringResource(R.string.workflowy_settings_save)) }

            if (configuration.hasApiKey) {
                OutlinedButton(onClick = {
                    WorkflowyIntegrationSettings.clearApiKey(context)
                    WorkflowyExportRuntime.credentialChanged(context, resetStatus = true)
                    exportStatus = WorkflowyExportRuntime.status(context)
                    configuration = WorkflowyIntegrationSettings.configuration(context)
                    apiKey = ""
                    saved = false
                    failed = false
                }) { Text(stringResource(R.string.workflowy_settings_clear_key)) }
            }
        }

        HorizontalDivider()
        Text(stringResource(R.string.workflowy_export_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.workflowy_export_description))
        OutlinedTextField(
            value = exportSince,
            onValueChange = { exportSince = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.workflowy_export_since)) },
            singleLine = true,
            enabled = !exportEnabled,
        )
        val validDate = runCatching { LocalDate.parse(exportSince) }.getOrNull()
            ?.takeUnless { !exportEnabled && it.isAfter(LocalDate.now(zone)) }
        Button(
            enabled = validDate != null && (exportEnabled || configuration.hasApiKey),
            onClick = {
                validDate?.let { WorkflowyExportRuntime.configure(context, it, !exportEnabled) }
                exportEnabled = WorkflowyExportRuntime.isEnabled(context)
                exportStatus = WorkflowyExportRuntime.status(context)
            },
        ) { Text(stringResource(if (exportEnabled) R.string.workflowy_export_stop else R.string.workflowy_export_start)) }
        if (exportStatus.syncing) {
            val total = exportStatus.totalEntries
            val done = exportStatus.completedEntries
            Text(if (total > 0) stringResource(R.string.workflowy_export_progress, done, total)
                else stringResource(R.string.workflowy_export_syncing), style = MaterialTheme.typography.bodySmall)
            if (total > 0) LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
        }
        if (exportEnabled && configuration.hasApiKey) {
            OutlinedButton(onClick = { openSyncedEntries(context) }) { Text(stringResource(R.string.workflowy_browse)) }
            if (!exportStatus.syncing && validDate != null) {
                TextButton(onClick = { WorkflowyExportRuntime.configure(context, validDate, true) }) {
                    Text(stringResource(R.string.workflowy_verify_export))
                }
            }
        }
        val successAt = exportStatus.lastSuccessAt
        val errorAt = exportStatus.lastErrorAt
        val attemptAt = exportStatus.lastAttemptAt
        val count = exportStatus.lastSuccessEntries
        when (exportStatus.latestOutcome) {
            WorkflowySyncOutcome.SUCCESS -> if (attemptAt != null && count != null) {
                Text(stringResource(R.string.workflowy_export_last_success, formatWorkflowySyncTime(attemptAt, zone), count))
                if (errorAt != null) {
                    Text(stringResource(R.string.workflowy_export_previous_error, formatWorkflowySyncTime(errorAt, zone)),
                        style = MaterialTheme.typography.bodySmall)
                    exportStatus.lastErrorMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            WorkflowySyncOutcome.ERROR -> if (attemptAt != null) {
                Text(stringResource(R.string.workflowy_export_last_error, formatWorkflowySyncTime(attemptAt, zone)),
                    color = MaterialTheme.colorScheme.error)
                exportStatus.lastErrorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (successAt != null && count != null) {
                    Text(stringResource(R.string.workflowy_export_previous_success, formatWorkflowySyncTime(successAt, zone), count))
                } else {
                    Text(stringResource(R.string.workflowy_export_never_successful), style = MaterialTheme.typography.bodySmall)
                }
            }
            null -> Text(stringResource(R.string.workflowy_export_no_attempt), style = MaterialTheme.typography.bodySmall)
        }
        exportStatus.retryAt?.takeIf { it > System.currentTimeMillis() }?.let {
            Text(stringResource(R.string.workflowy_resume, formatWorkflowySyncTime(it, zone)), style = MaterialTheme.typography.bodySmall)
        }
        if (!configuration.hasApiKey) {
            Text(
                stringResource(R.string.workflowy_api_key_missing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (saved) Text(stringResource(R.string.workflowy_settings_saved))
        if (failed) Text(stringResource(R.string.workflowy_settings_error), color = MaterialTheme.colorScheme.error)
    }
}
