package com.wordpulse.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wordpulse.app.R
import com.wordpulse.app.data.SessionTimeEditResult
import com.wordpulse.app.data.WordSession
import com.gernalix.personalhub.core.hubcontext.formatHubDateTimeInput
import com.gernalix.personalhub.core.hubcontext.parseHubDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun WordSessionTimeEditor(id: String, viewModel: WordPulseViewModel, onDismiss: () -> Unit) {
    var original by remember(id) { mutableStateOf<WordSession?>(null) }
    var start by remember(id) { mutableStateOf("") }
    var end by remember(id) { mutableStateOf("") }
    var saving by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<SessionTimeEditResult?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id) {
        try {
            val row = viewModel.sessionForEdit(id)
            original = row
            if (row == null) error = SessionTimeEditResult.Missing else {
                start = formatHubDateTimeInput(row.startedAtUtcMs)
                end = row.endedAtUtcMs?.let(::formatHubDateTimeInput).orEmpty()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = SessionTimeEditResult.Failed }
    }
    fun parsed(text: String, initial: Long?): Long? = if (initial != null && text == formatHubDateTimeInput(initial)) initial
        else runCatching { parseHubDateTime(text) }.getOrNull()
    val initial = original
    val from = parsed(start, initial?.startedAtUtcMs)
    val to = if (initial?.endedAtUtcMs == null) null else parsed(end, initial.endedAtUtcMs)
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        modifier = Modifier.testTag("wordpulse-session-editor"),
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.session_editor_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (initial != null) {
                    OutlinedTextField(start, { start = it }, enabled = !saving,
                        label = { Text(stringResource(R.string.session_editor_start)) },
                        modifier = Modifier.fillMaxWidth().testTag("wordpulse-session-start"))
                    if (initial.endedAtUtcMs != null) OutlinedTextField(end, { end = it }, enabled = !saving,
                        label = { Text(stringResource(R.string.session_editor_end)) },
                        modifier = Modifier.fillMaxWidth().testTag("wordpulse-session-end"))
                    else Text(stringResource(R.string.session_editor_active))
                    Text(stringResource(R.string.session_editor_samples_preserved))
                }
                error?.let { result ->
                    Text(stringResource(when (result) {
                        SessionTimeEditResult.Missing -> R.string.session_editor_missing
                        SessionTimeEditResult.Changed -> R.string.session_editor_changed
                        SessionTimeEditResult.Invalid -> R.string.session_editor_invalid
                        SessionTimeEditResult.ExcludesSamples -> R.string.session_editor_excludes_samples
                        else -> R.string.session_editor_failed
                    }), modifier = Modifier.testTag("wordpulse-session-error"), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(modifier = Modifier.testTag("wordpulse-session-save"),
            enabled = initial != null && from != null && (initial.endedAtUtcMs == null || to != null) && !saving,
            onClick = {
                if (initial != null && from != null) scope.launch {
                    saving = true
                    try {
                        val result = viewModel.editSessionTimes(initial, from, to)
                        if (result == SessionTimeEditResult.Saved) onDismiss() else error = result
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = SessionTimeEditResult.Failed }
                    finally { saving = false }
                }
            }) { Text(stringResource(R.string.session_editor_save)) } },
        dismissButton = { TextButton(enabled = !saving, modifier = Modifier.testTag("wordpulse-session-cancel"), onClick = onDismiss) {
            Text(stringResource(R.string.session_editor_cancel))
        } },
    )
}
