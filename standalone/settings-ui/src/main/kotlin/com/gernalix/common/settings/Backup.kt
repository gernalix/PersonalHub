package com.gernalix.common.settings

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.gernalix.common.backup.BackupError
import com.gernalix.common.backup.BackupMonitoring
import com.gernalix.common.backup.BackupProtectionMode
import com.gernalix.common.backup.BackupStatus
import com.gernalix.common.backup.RestoreAction

private enum class Question { DISCONNECT, CLEAR, KEY, MONITOR, EXPORT }
private enum class Import(val operation: RestoreAction, val title: Int, val description: Int, val action: Int) {
    ALL(RestoreAction.ALL_PROFILES, R.string.restore_all, R.string.restore_all_text, R.string.restore_action),
    HISTORY(RestoreAction.HISTORY, R.string.history_import, R.string.history_import_text, R.string.import_action),
    NEW(RestoreAction.INACTIVE_DATABASE, R.string.raw_import, R.string.raw_import_text, R.string.import_action),
    REPLACE(RestoreAction.ACTIVE_DATABASE, R.string.raw_replace, R.string.raw_replace_text, R.string.restore_action),
}

@Composable
internal fun Backup(product: String, data: SettingsSnapshot, model: SettingsModel, busy: Boolean) {
    val context = LocalContext.current
    val current = data.profiles.active
    val status = data.backup
    var question by remember { mutableStateOf<Question?>(null) }
    val dismiss = { question = null }
    var requested by rememberSaveable { mutableStateOf<Import?>(null) }
    var expected by rememberSaveable { mutableStateOf<String?>(null) }
    var expectedRevision by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    val chooseTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.execute(R.string.folder_linked, R.string.folder_failed) { configureFolder(uri) }
    }
    val chooseInput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selected = uri
        if (uri == null) requested = null
    }
    val createOutput = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.sqlite3")) { target ->
        val id = expected
        if (id != null && target != null) model.execute(R.string.raw_saved, R.string.manual_failed) { exportDatabase(target, id) }
        expected = null
    }
    fun openPicker(block: () -> Unit) {
        try { block() }
        catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.file_picker_error, Toast.LENGTH_SHORT).show()
        }
    }
    fun select(input: Import) {
        expected = current.id
        expectedRevision = data.revision
        requested = input
        openPicker { chooseInput.launch(arrayOf("*/*")) }
    }
    Panel(true) {
        Text(backupSummary(status), style = MaterialTheme.typography.titleLarge)
        if (status.folder != null) {
            val name = runCatching { DocumentsContract.getTreeDocumentId(status.folder).substringAfterLast('/') }.getOrNull()
            if (!name.isNullOrBlank()) Detail(name)
            if (status.lastSuccessAtMs != null && (status.pending || status.error != null))
                Detail(stringResource(R.string.backup_date, timestamp(requireNotNull(status.lastSuccessAtMs))))
            Detail(stringResource(R.string.backup_versions, status.copies, Formatter.formatFileSize(context, status.retainedBytes)))
            if (status.cleanupPending) Detail(stringResource(R.string.backup_cleanup), warning = true)
            status.error?.let { Detail(stringResource(it.message()), warning = true) }
            Action(R.string.backup_recheck, !busy, onClick = model::refresh)
        }
    }
    Heading(R.string.protection)
    val encrypted = status.choice.mode == BackupProtectionMode.ENCRYPTED
    val recipient = status.choice.recipient
    Panel {
        Toggle(stringResource(R.string.encryption_description), encrypted, true) {
            if (it) model.policy(R.string.encryption_changed) { encryption(true) } else question = Question.CLEAR
        }
        if (!encrypted) Detail(stringResource(R.string.encryption_plain), warning = true)
        else if (recipient == null) Detail(stringResource(R.string.encryption_needed))
        if (recipient != null) Detail(stringResource(R.string.key_summary, recipient.takeLast(12)))
        Action(if (recipient == null) R.string.key_add else R.string.key_replace, primary = encrypted && recipient == null) {
            question = Question.KEY
        }
    }
    Heading(R.string.backup_folder)
    Panel {
        Detail(stringResource(R.string.folder_summary))
        Action(if (status.folder == null) R.string.folder_choose else R.string.folder_change,
            enabled = !busy, primary = status.folder == null) { openPicker { chooseTree.launch(status.folder) } }
        if (status.folder != null) {
            Action(R.string.manual_backup, !busy && status.accessible && (!encrypted || recipient != null), primary = true) {
                model.execute(R.string.manual_success, R.string.manual_failed) { check(exportNow()) }
            }
            Action(R.string.folder_stop, !busy) { question = Question.DISCONNECT }
        }
        Detail(stringResource(R.string.retention_text))
    }
    Heading(R.string.recovery)
    Panel {
        Detail(stringResource(R.string.recovery_description))
        Action(R.string.restore_all, !busy) { select(Import.ALL) }
        Action(R.string.history_import, !busy) { select(Import.HISTORY) }
        if (data.profiles.canUndoReplacement) Detail(stringResource(R.string.undo_text))
    }
    Heading(R.string.sqlite_title)
    Panel {
        Detail(stringResource(R.string.sqlite_note))
        Action(R.string.raw_export, !busy) { question = Question.EXPORT }
        Action(R.string.raw_import, !busy) { select(Import.NEW) }
        Action(R.string.raw_replace, !busy) { select(Import.REPLACE) }
    }
    Heading(R.string.monitoring)
    Monitoring(status, model, busy) { question = Question.MONITOR }
    when (question) {
        Question.DISCONNECT -> Confirm(stringResource(R.string.folder_stop), stringResource(R.string.folder_stop_body),
            R.string.folder_stop, dismiss) {
            model.execute(R.string.folder_unlinked) { configureFolder(null) }
        }
        Question.CLEAR -> Confirm(stringResource(R.string.encryption_off), stringResource(R.string.encryption_warning),
            R.string.turn_off, dismiss) { model.policy(R.string.encryption_changed) { encryption(false) } }
        Question.KEY -> Prompt(
            stringResource(R.string.encryption_key), R.string.key_label, R.string.save, dismiss,
            detail = stringResource(R.string.key_prompt), valid = { it.isNotBlank() },
        ) { value -> model.policy(R.string.key_saved, R.string.key_error) { recipient(value) } }
        Question.MONITOR -> Prompt(
            stringResource(R.string.monitoring), R.string.monitor_field, R.string.save, dismiss,
            detail = stringResource(R.string.monitor_help), secret = true,
            error = R.string.monitor_invalid, valid = BackupMonitoring::validUrl,
        ) { url -> model.execute(R.string.monitor_saved, R.string.monitor_invalid) { monitoring(url) } }
        Question.EXPORT -> Confirm(stringResource(R.string.raw_export), stringResource(R.string.raw_warning, current.name),
            R.string.confirm, dismiss) {
            expected = current.id
            openPicker { createOutput.launch(product + ".sqlite") }
        }
        null -> Unit
    }
    val source = selected ?: return
    val kind = requested ?: return
    val id = expected ?: return
    val revision = expectedRevision ?: return
    fun clear() { selected = null; requested = null; expected = null; expectedRevision = null }
    fun restore(secret: String?) {
        val success = if (kind == Import.HISTORY) R.string.history_imported else R.string.restore_ok
        model.execute(success, R.string.restore_error) { restore(source, kind.operation, id, secret, revision) }
    }
    if (kind == Import.ALL || kind == Import.HISTORY) Prompt(
        stringResource(kind.title), R.string.restore_key, kind.action, ::clear,
        detail = stringResource(kind.description) + "\n\n" + stringResource(R.string.restore_key_info),
        secret = true,
    ) { restore(it) }
    else Confirm(stringResource(kind.title), stringResource(kind.description), kind.action, ::clear) { restore(null) }
}

@Composable
private fun Monitoring(status: BackupStatus, model: SettingsModel, busy: Boolean, setup: () -> Unit) {
    Panel {
        Text(stringResource(if (status.monitoring) R.string.on_label else R.string.off_label),
            style = MaterialTheme.typography.titleMedium)
        Detail(stringResource(R.string.monitoring_description))
        if (!status.accessible) Detail(stringResource(R.string.monitor_need_folder))
        Action(if (status.monitoring) R.string.monitor_change else R.string.monitor_set, !busy && status.accessible, onClick = setup)
        if (status.monitoring) Action(R.string.monitor_stop, !busy) {
            model.execute(R.string.monitor_stopped) { monitoring("") }
        }
    }
}

internal fun BackupError.message() = when (this) {
    BackupError.PERMISSION -> R.string.problem_permission
    BackupError.RECIPIENT -> R.string.problem_recipient
    BackupError.SNAPSHOT -> R.string.problem_snapshot
    BackupError.PUBLICATION -> R.string.problem_publish
    BackupError.RECEIPT -> R.string.problem_receipt
    BackupError.SCHEDULING -> R.string.problem_scheduling
}
