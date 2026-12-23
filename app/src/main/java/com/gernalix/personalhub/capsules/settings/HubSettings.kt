package com.gernalix.personalhub.capsules.settings

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.BuildConfig
import com.gernalix.personalhub.bridge.BridgeSettings
import com.gernalix.personalhub.DatabaseActivity
import com.gernalix.personalhub.R
import com.gernalix.personalhub.ProfileRuntimeCoordinator
import com.gernalix.personalhub.WorkflowyShareActivity
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.openHttpsLink
import com.gernalix.personalhub.workflowydays.WorkflowyDaysSync
import com.gernalix.personalhub.capsules.shortcuts.HomeShortcutsSettings
import com.gernalix.personalhub.core.database.DatabaseProfileInitMode
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
fun HubSettings(onBack: () -> Unit) {
    var page by rememberSaveable { mutableStateOf("root") }
    fun back() { if (page == "root") onBack() else page = "root" }
    BackHandler { back() }
    when (page) {
        "shortcuts" -> HomeShortcutsSettings { page = "root" }
        "profiles" -> DatabaseProfilesSettings { page = "root" }
        "data-bridge" -> SettingsPage(R.string.data_bridge_title, ::back) { BridgeSettings() }
        "geofence-diagnostics" -> SettingsPage(R.string.geofence_diagnostics_title, ::back) { com.gernalix.luoghi.hub.GeofenceDiagnosticsScreen() }
        "data-guide" -> {
            val context = LocalContext.current
            DataSetupGuide(
                onBack = { page = "root" },
                onOpenDatabase = {
                    context.startActivity(Intent(context, DatabaseActivity::class.java))
                },
                onOpenHistory = { page = "local-history" },
            )
        }
        "local-history" -> com.gernalix.personalhub.HubHistorySearchScreen(onBack = { page = "root" })
        "workflowy" -> WorkflowyIntegrationSettingsScreen { page = "root" }
        "workflowy-days" -> WorkflowyDaysSettings { page = "root" }
        else -> {
            val context = LocalContext.current
            val privacyPolicyUrl = stringResource(R.string.privacy_policy_url)
            var workflowyEnabled by remember {
                mutableStateOf(WorkflowyIntegrationSettings.isEnabled(context))
            }
            SettingsPage(R.string.settings_title, ::back) {
                Text(stringResource(R.string.settings_data_model_summary))
                Button(onClick = { page = "data-guide" }) {
                    Text(stringResource(R.string.settings_guided_data_setup))
                }
                HorizontalDivider()
                Text(stringResource(R.string.settings_local_data_section), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { context.startActivity(Intent(context, DatabaseActivity::class.java)) }) {
                    Text(stringResource(R.string.database_title))
                }
                OutlinedButton(onClick = { page = "profiles" }) { Text(stringResource(R.string.database_profiles_title)) }
                if (BuildConfig.BUILD_TYPE != "play") {
                    OutlinedButton(onClick = { page = "data-bridge" }) { Text(stringResource(R.string.data_bridge_title)) }
                }
                HorizontalDivider()
                Text(stringResource(R.string.settings_optional_services_section), style = MaterialTheme.typography.titleMedium)
                com.gernalix.luoghi.hub.PlacesGeofenceSettings()
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.workflowy_integration_enable), Modifier.weight(1f))
                    Checkbox(
                        checked = workflowyEnabled,
                        onCheckedChange = { enabled ->
                            WorkflowyIntegrationSettings.setEnabled(context, enabled)
                            WorkflowyShareActivity.setEnabled(context, enabled)
                            WorkflowyDaysSync.ensureScheduled(context)
                            workflowyEnabled = enabled
                        },
                    )
                }
                if (workflowyEnabled) {
                    Text(
                        stringResource(R.string.workflowy_integration_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = { page = "workflowy" }) {
                        Text(stringResource(R.string.workflowy_integration_settings))
                    }
                    OutlinedButton(onClick = { page = "workflowy-days" }) {
                        Text(stringResource(R.string.workflowy_days_title))
                    }
                }
                if (BuildConfig.BUILD_TYPE != "play") {
                    HorizontalDivider()
                    Text(stringResource(R.string.settings_developer_section), style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(onClick = { page = "geofence-diagnostics" }) { Text(stringResource(R.string.geofence_diagnostics_title)) }
                }
                HorizontalDivider()
                OutlinedButton(onClick = { page = "shortcuts" }) { Text(stringResource(R.string.home_shortcuts_title)) }
                OutlinedButton(
                    onClick = { context.openHttpsLink(privacyPolicyUrl, "github.com") },
                ) { Text(stringResource(R.string.privacy_policy_title)) }
            }
        }
    }
}

@Composable
private fun DatabaseProfilesSettings(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var profiles by remember { mutableStateOf(DatabaseProfiles.list(context)) }
    var pendingDeletion by remember { mutableStateOf(DatabaseProfiles.hasPendingDeletions(context)) }
    val activeId = remember { DatabaseProfiles.activeProfileId(context) }
    var newName by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var renamingId by remember { mutableStateOf<String?>(null) }
    var renameName by remember { mutableStateOf("") }
    val newNameTooLong = remember(newName) { DatabaseProfiles.isNameTooLong(newName) }
    val canCreate = !busy && newName.isNotBlank() && !newNameTooLong
    val nameTooLongMessage = stringResource(R.string.database_profile_name_too_long, DatabaseProfiles.MAX_NEW_NAME_LENGTH)

    fun updateProfiles(onSuccess: () -> Unit = {}, operation: () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    operation()
                    DatabaseProfiles.list(context) to DatabaseProfiles.hasPendingDeletions(context)
                }
            }
            busy = false
            result.onSuccess { (updatedProfiles, deletionPending) ->
                profiles = updatedProfiles
                pendingDeletion = deletionPending
                onSuccess()
            }.onFailure { failed = true }
        }
    }

    fun create(mode: DatabaseProfileInitMode) {
        if (!canCreate) return
        val name = newName
        updateProfiles(onSuccess = { newName = "" }) { DatabaseProfiles.create(context, name, mode) }
    }

    SettingsPage(R.string.database_profiles_title, onBack) {
        Text(stringResource(R.string.database_profiles_description))
        profiles.forEach { profile ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(profile.name, style = MaterialTheme.typography.titleMedium)
                    if (profile.id == activeId) {
                        Text(stringResource(R.string.database_profile_active))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            failed = false
                            renamingId = profile.id
                            renameName = profile.name
                        },
                    ) { Text(stringResource(R.string.database_profile_rename)) }
                    if (profile.id != activeId) {
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                busy = true
                                failed = false
                                scope.launch {
                                    try {
                                        ProfileRuntimeCoordinator.switchActiveProfile(context, profile.id)
                                    } catch (error: CancellationException) {
                                        throw error
                                    } catch (_: Exception) {
                                        failed = true
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(stringResource(R.string.database_profile_switch)) }
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                updateProfiles { DatabaseProfiles.delete(context, profile.id) }
                            },
                        ) { Text(stringResource(R.string.database_profile_delete)) }
                    }
                }
            }
            HorizontalDivider()
        }

        OutlinedTextField(
            value = newName,
            onValueChange = {
                newName = it
                failed = false
            },
            enabled = !busy,
            label = { Text(stringResource(R.string.database_profile_name)) },
            isError = newNameTooLong,
            supportingText = if (newNameTooLong) ({ Text(nameTooLongMessage) }) else null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = canCreate, onClick = { create(DatabaseProfileInitMode.EMPTY) }) {
                Text(stringResource(R.string.database_profile_create_empty))
            }
            OutlinedButton(enabled = canCreate, onClick = { create(DatabaseProfileInitMode.CLONE_CURRENT) }) {
                Text(stringResource(R.string.database_profile_clone))
            }
        }
        if (busy) CircularProgressIndicator()
        if (pendingDeletion) Text(stringResource(R.string.database_profile_delete_pending))
        if (failed && renamingId == null) Text(stringResource(R.string.database_profile_error), color = MaterialTheme.colorScheme.error)
    }

    val renameId = renamingId
    if (renameId != null) {
        val renameTooLong = remember(renameName) { DatabaseProfiles.isNameTooLong(renameName) }
        val renameError = when {
            renameTooLong -> nameTooLongMessage
            failed -> stringResource(R.string.database_profile_error)
            else -> null
        }
        fun dismissRename() {
            if (busy) return
            renamingId = null
            failed = false
        }
        AlertDialog(
            onDismissRequest = ::dismissRename,
            title = { Text(stringResource(R.string.database_profile_rename)) },
            text = {
                OutlinedTextField(
                    value = renameName,
                    onValueChange = {
                        renameName = it
                        failed = false
                    },
                    enabled = !busy,
                    label = { Text(stringResource(R.string.database_profile_name)) },
                    isError = renameError != null,
                    supportingText = if (renameError != null) ({ Text(renameError) }) else null,
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && renameName.isNotBlank() && !renameTooLong,
                    onClick = {
                        val name = renameName
                        updateProfiles(onSuccess = { renamingId = null }) {
                            DatabaseProfiles.rename(context, renameId, name)
                        }
                    },
                ) { Text(stringResource(R.string.database_profile_rename)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = ::dismissRename) {
                    Text(stringResource(R.string.settings_back))
                }
            },
        )
    }
}

@Composable
private fun SettingsPage(title: Int, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OutlinedButton(onClick = onBack) { Text(stringResource(R.string.settings_back)) }
        Text(stringResource(title), style = MaterialTheme.typography.headlineMedium)
        content()
    }
}

@Composable
private fun DataSetupGuide(
    onBack: () -> Unit,
    onOpenDatabase: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val context = LocalContext.current
    val activeProfile = remember { DatabaseProfiles.active(context) }
    val safConfigured = remember { DatabaseVault.folder(context) != null }


    SettingsPage(R.string.settings_guided_data_setup, onBack) {
        Text(stringResource(R.string.data_setup_intro))
        DataRoleCard(
            number = 1,
            title = stringResource(R.string.data_setup_local_title),
            role = stringResource(R.string.data_setup_authoritative),
            body = stringResource(R.string.data_setup_local_body),
            status = stringResource(R.string.data_setup_active_profile, activeProfile.name),
            action = stringResource(R.string.data_setup_open_database),
            onAction = onOpenDatabase,
        )
        DataRoleCard(
            number = 2,
            title = stringResource(R.string.data_setup_saf_title),
            role = stringResource(R.string.data_setup_backup_role),
            body = stringResource(R.string.data_setup_saf_body),
            status = stringResource(
                if (safConfigured) R.string.data_setup_configured else R.string.data_setup_not_configured,
            ),
            action = stringResource(R.string.data_setup_open_database),
            onAction = onOpenDatabase,
        )
        DataRoleCard(
            number = 3,
            title = stringResource(R.string.data_setup_local_history_title),
            role = stringResource(R.string.data_setup_history_role),
            body = stringResource(R.string.data_setup_local_history_body),
            status = stringResource(R.string.data_setup_enabled),
            action = stringResource(R.string.activity_title),
            onAction = onOpenHistory,
        )
        HorizontalDivider()
        Text(
            stringResource(R.string.data_setup_security),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DataRoleCard(
    number: Int,
    title: String,
    role: String,
    body: String,
    status: String,
    action: String,
    onAction: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("$number. $title", style = MaterialTheme.typography.titleMedium)
            Text(role, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(body)
            Text(status, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onAction) { Text(action) }
        }
    }
}
