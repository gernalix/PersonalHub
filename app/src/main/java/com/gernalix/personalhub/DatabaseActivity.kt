package com.gernalix.personalhub

import com.gernalix.personalhub.core.database.DatabaseStartupGate
import android.os.Bundle
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.capsules.backup.BackupExportSettings
import com.gernalix.personalhub.core.database.capsules.backup.CompleteBackupExport
import com.gernalix.personalhub.core.database.capsules.backup.CompleteBackupImport
import com.gernalix.personalhub.core.database.capsules.backup.CompleteBackupStatus
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryImport
import com.gernalix.personalhub.capsules.settings.BackupProtectionPanel
import com.gernalix.personalhub.capsules.settings.BackupMonitoringPanel
import com.gernalix.personalhub.capsules.settings.databaseRestoreAndRestart
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import com.gernalix.personalhub.contracts.database.HubTimestamp
import com.gernalix.personalhub.ui.theme.PersonalHubTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DatabaseActivity : ComponentActivity() {
    internal var recoveryKeyAutofillActive = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.deferRecoveryUntilStartupCompletes(this)) return
        setContent { PersonalHubTheme { TransferScreen(intent?.data) } }
    }

    private suspend fun restorePreviousRuntime() {
        if (DatabaseStartupGate.requiresDatabaseRecovery()) return
        ProfileRuntimeCoordinator.restoreActiveProfile(applicationContext)
    }

    private suspend fun importMainDatabase(uri: android.net.Uri) {
        val app = applicationContext
        databaseRestoreAndRestart(
            // The recovery screen must still import when the old database cannot be opened.
            retire = {
                DatabaseVault.requireReplacementAvailable(app)
                if (!DatabaseStartupGate.requiresDatabaseRecovery()) {
                    runCatching { ProfileRuntimeCoordinator.retireActiveProfile(app) }
                }
            },
            replace = { DatabaseVault.importDatabase(app, uri) },
            resumePrevious = { restorePreviousRuntime() },
            restart = { restartDatabaseGraph(app, it.messageRes) },
        )
    }

    private fun cancelRecoveryKeyAutofill() {
        if (recoveryKeyAutofillActive) getSystemService(AutofillManager::class.java)?.cancel()
        recoveryKeyAutofillActive = false
    }

    @Composable
    private fun RecoveryKeyField(value: String, onValueChange: (String) -> Unit) {
        DisposableEffect(Unit) {
            recoveryKeyAutofillActive = true
            onDispose { cancelRecoveryKeyAutofill() }
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.semantics { contentType = ContentType.Password },
            label = { Text(stringResource(R.string.backup_recovery_key)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation(),
        )
    }

    @Composable private fun TransferScreen(initialImport: android.net.Uri?) {
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }
        var folder by remember { mutableStateOf(DatabaseVault.folder(this)) }
        var backupStatus by remember { mutableStateOf(CompleteBackupStatus(0, null, null, null, null, false)) }
        var notificationImport by remember { mutableStateOf<android.net.Uri?>(null) }
        var historyImport by remember { mutableStateOf<Pair<android.net.Uri, Boolean>?>(null) }
        var historyRecoveryIdentity by remember { mutableStateOf("") }
        var completeImport by remember { mutableStateOf<Pair<android.net.Uri, Boolean>?>(null) }
        var recoveryIdentity by remember { mutableStateOf("") }
        val notificationsRestored = stringResource(R.string.database_notifications_restored)
        val profileRestored = stringResource(R.string.database_profile_restored)
        val failed = stringResource(R.string.database_failed)
        val exported = stringResource(R.string.database_exported)
        val historyImported = stringResource(R.string.database_history_imported)
        fun operation(block: suspend () -> Unit) {
            scope.launch {
                busy = true
                try { block() } catch (error: Exception) {
                    // Provider/parser failures can contain personal data or recovery input.
                    android.util.Log.e("PersonalHubTransfer", "Database transfer failed")
                    message = failed
                }
                finally { busy = false }
            }
        }
        LaunchedEffect(initialImport) {
            if (initialImport != null) operation {
                importMainDatabase(initialImport)
            }
        }
        val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) operation {
                importMainDatabase(uri)
            }
        }
        val selectHistory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) operation {
                val encrypted = withContext(Dispatchers.IO) {
                    ArchivedHistoryImport.requiresRecoveryKey(applicationContext, uri)
                }
                historyRecoveryIdentity = ""
                historyImport = uri to encrypted
            }
        }
        historyImport?.let { (uri, encrypted) ->
            val dismiss = {
                cancelRecoveryKeyAutofill()
                historyImport = null
                historyRecoveryIdentity = ""
            }
            AlertDialog(
                onDismissRequest = dismiss,
                allowAutofill = encrypted,
                title = { Text(stringResource(R.string.database_import_history)) },
                text = { Column {
                    Text(stringResource(R.string.database_import_history_confirm))
                    if (encrypted) RecoveryKeyField(historyRecoveryIdentity) { historyRecoveryIdentity = it }
                } },
                confirmButton = {
                    TextButton(enabled = !encrypted || historyRecoveryIdentity.isNotBlank(), onClick = {
                        val identity = historyRecoveryIdentity.takeIf { encrypted }
                        dismiss()
                        operation {
                            withContext(Dispatchers.IO) { ArchivedHistoryImport.merge(applicationContext, uri, identity) }
                            message = historyImported
                        }
                    }) { Text(stringResource(R.string.database_import_history)) }
                },
                dismissButton = {
                    TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        val importComplete = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) operation {
                val encrypted = withContext(Dispatchers.IO) { CompleteBackupImport.requiresRecoveryKey(this@DatabaseActivity, uri) }
                recoveryIdentity = ""
                completeImport = uri to encrypted
            }
        }
        completeImport?.let { (uri, encrypted) ->
            val dismiss = {
                cancelRecoveryKeyAutofill()
                completeImport = null
                recoveryIdentity = ""
            }
            AlertDialog(
                onDismissRequest = dismiss,
                allowAutofill = encrypted,
                title = { Text(stringResource(R.string.backup_restore_complete)) },
                text = { Column {
                    Text(stringResource(R.string.backup_restore_confirm))
                    if (encrypted) RecoveryKeyField(recoveryIdentity) { recoveryIdentity = it }
                } },
                confirmButton = { TextButton(enabled = !encrypted || recoveryIdentity.isNotBlank(), onClick = {
                    val identity = recoveryIdentity.takeIf { encrypted }
                    dismiss()
                    operation {
                        databaseRestoreAndRestart(
                            retire = {
                                DatabaseVault.requireReplacementAvailable(applicationContext)
                                if (!DatabaseStartupGate.requiresDatabaseRecovery()) {
                                    ProfileRuntimeCoordinator.retireActiveProfile(applicationContext)
                                }
                            },
                            replace = { CompleteBackupImport.restore(applicationContext, uri, identity, NotificationsArchiveBackup) },
                            resumePrevious = { restorePreviousRuntime() },
                            restart = { restartDatabaseGraph(applicationContext, it.messageRes) },
                        )
                    }
                }) { Text(stringResource(R.string.backup_restore_action)) } },
                dismissButton = { TextButton(onClick = dismiss) {
                    Text(stringResource(android.R.string.cancel))
                } },
            )
        }
        val restoreProfile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) operation {
                withContext(Dispatchers.IO) { DatabaseVault.restoreInactiveProfile(this@DatabaseActivity, uri) }
                message = profileRestored
            }
        }
        val importNotifications = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            notificationImport = it
        }
        notificationImport?.let { uri ->
            AlertDialog(
                onDismissRequest = { notificationImport = null },
                text = { Text(stringResource(R.string.database_notifications_replace)) },
                confirmButton = {
                    TextButton(onClick = {
                        notificationImport = null
                        operation {
                            withContext(Dispatchers.IO) {
                                NotificationsArchiveBackup.restore(this@DatabaseActivity, uri)
                            }
                            message = notificationsRestored
                        }
                    }) { Text(stringResource(R.string.database_import_notifications)) }
                },
                dismissButton = {
                    TextButton(onClick = { notificationImport = null }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        val exportFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) operation {
                withContext(Dispatchers.IO) { DatabaseVault.configureFolder(this@DatabaseActivity, uri) }
                folder = uri.toString()
            }
        }
        LaunchedEffect(Unit) {
            while (true) {
                backupStatus = withContext(Dispatchers.IO) { CompleteBackupExport.status(this@DatabaseActivity) }
                delay(1000)
            }
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.database_title), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(R.string.database_description))
                BackupProtectionPanel()
                Button(enabled = !busy, onClick = { importComplete.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.backup_restore_complete)) }
                Button(enabled = !busy, onClick = { importFile.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.database_import)) }
                Button(enabled = !busy, onClick = { selectHistory.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.database_import_history)) }
                Button(enabled = !busy, onClick = { restoreProfile.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.database_restore_profile)) }
                Button(enabled = !busy, onClick = { importNotifications.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.database_import_notifications)) }
                Button(enabled = !busy, onClick = { exportFolder.launch(null) }) { Text(stringResource(R.string.database_folder)) }
                Text(stringResource(if (folder == null) R.string.database_folder_missing else R.string.database_folder_ready))
                OutlinedButton(enabled = !busy && folder != null, onClick = {
                    val choice = BackupExportSettings.capture(this@DatabaseActivity)
                    operation {
                    val success = withContext(Dispatchers.IO) {
                        CompleteBackupExport.export(this@DatabaseActivity, choice)
                    }
                    message = if (success) exported else failed
                } }) { Text(stringResource(R.string.database_export)) }
                if (backupStatus.lastSuccessfulAt > 0) Text(stringResource(R.string.database_last_export, HubTimestamp.format(backupStatus.lastSuccessfulAt)))
                backupStatus.savedCopies?.takeIf { it > 0 }?.let { count ->
                    Text(pluralStringResource(R.plurals.backup_retained_summary, count, count,
                        android.text.format.Formatter.formatShortFileSize(this@DatabaseActivity, backupStatus.savedBytes ?: 0)))
                }
                Text(stringResource(R.string.backup_retention_help))
                if (backupStatus.retentionWarning) Text(stringResource(R.string.backup_retention_warning))
                backupStatus.error?.let { Text(stringResource(backupFailureMessage(it)), color = MaterialTheme.colorScheme.error) }
                BackupMonitoringPanel()
                message?.let { Text(it) }
                if (busy) CircularProgressIndicator()
                TextButton(onClick = { finish() }, enabled = !busy) { Text(stringResource(R.string.database_back)) }
            }
        }
    }
}
