package com.gernalix.personalhub.capsules.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.gernalix.personalhub.R
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.capsules.backup.BackupExportSettings
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

/** Export controls stay usable while another transfer holds the vault. */
@Composable internal fun BackupProtectionPanel() {
    val context = LocalContext.current
    var choice by remember { mutableStateOf(BackupExportSettings.capture(context)) }
    var recipient by remember { mutableStateOf(choice.recipient.orEmpty()) }
    var failed by remember { mutableStateOf(false) }
    val validInput = remember(recipient) { BackupFileProtection.validateRecipient(recipient) }
    val validSavedRecipient = remember(choice.recipient) {
        BackupFileProtection.validateRecipient(choice.recipient.orEmpty())
    }
    fun changed(block: () -> Unit) {
        failed = runCatching { block(); choice = BackupExportSettings.capture(context) }.isFailure
        if (!failed) runCatching { HubAutoExport.requestCoalesced(context) }
    }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(stringResource(R.string.backup_encrypt), modifier = Modifier.weight(1f))
        Switch(checked = choice.mode == BackupProtectionMode.ENCRYPTED,
            onCheckedChange = { enabled -> changed { BackupExportSettings.setEncryptionEnabled(context, enabled) } })
    }
    Text(stringResource(if (choice.mode == BackupProtectionMode.ENCRYPTED) R.string.backup_encrypted_help else R.string.backup_plaintext_help))
    OutlinedTextField(value = recipient, onValueChange = { recipient = it },
        label = { Text(stringResource(R.string.backup_recipient)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedButton(enabled = recipient.trim() != choice.recipient && validInput,
        onClick = { changed { BackupExportSettings.setRecipient(context, recipient) } }) {
        Text(stringResource(R.string.backup_save_recipient))
    }
    if (choice.mode == BackupProtectionMode.ENCRYPTED && !validSavedRecipient) {
        Text(stringResource(R.string.backup_recipient_required), color = MaterialTheme.colorScheme.error)
    }
    if (failed) Text(stringResource(R.string.database_failed), color = MaterialTheme.colorScheme.error)
}
