package com.gernalix.personalhub

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.hubcontext.HubResourceEditor
import com.gernalix.personalhub.core.hubcontext.HubResourceEditResult
import com.gernalix.personalhub.ui.theme.PersonalHubTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

class HubResourceActivity : ComponentActivity() {
    private var request by mutableStateOf<Intent?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        request = intent
        enableEdgeToEdge()
        setContent { PersonalHubTheme { Surface(Modifier.fillMaxSize()) {
            val ref = (HubDeepLinkContract.parse(request?.data).target as? HubDeepLinkContract.EntityTarget)?.ref
            com.gernalix.personalhub.core.ui.ModuleHistoryHost("hub", request?.dataString) {
                ResourceScreen(ref?.takeIf { it.moduleId == "hub" && it.entityKind == "resource" }?.canonicalId,
                    HubDeepLinkContract.isEditRequest(request), ::finish)
            }
        } } }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); request = intent }
}

@Composable
private fun ResourceScreen(id: String?, initialEdit: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val owner = remember { HubResourceEditor(context) }
    var resource by remember(id) { mutableStateOf<HubResource?>(null) }
    var loaded by remember(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    var editing by rememberSaveable(id, initialEdit) { mutableStateOf(initialEdit) }
    var reload by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, reload) {
        loaded = false
        try { resource = id?.let { withContext(Dispatchers.IO) { owner.load(it) } }; failed = false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        loaded = true
    }
    val row = resource
    if (!loaded) { com.gernalix.personalhub.core.ui.HubLoadingPane(); return }
    if (row == null) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(if (failed) R.string.resource_editor_failed else R.string.resource_editor_missing))
            TextButton(onClick = onBack) { Text(stringResource(R.string.resource_editor_back)) }
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(row.title ?: stringResource(if (row.kind == HubResourceKinds.NOTE) R.string.resource_editor_note else R.string.resource_editor_title), style = MaterialTheme.typography.titleLarge)
        Text(if (row.kind == HubResourceKinds.SAF_DOCUMENT) stringResource(R.string.resource_editor_document_fixed) else row.value)
        TextButton(onClick = { editing = true }) { Text(stringResource(R.string.resource_editor_edit)) }
        TextButton(onClick = onBack) { Text(stringResource(R.string.resource_editor_back)) }
    }
    if (editing) ResourceDialog(row, owner, onDismiss = { editing = false }, onSaved = { editing = false; reload++ })
}

@Composable
private fun ResourceDialog(row: HubResource, owner: HubResourceEditor, onDismiss: () -> Unit, onSaved: () -> Unit) {
    var title by remember(row) { mutableStateOf(row.title.orEmpty()) }
    var value by remember(row) { mutableStateOf(row.value) }
    var saving by remember(row) { mutableStateOf(false) }
    var error by remember(row) { mutableStateOf<HubResourceEditResult?>(null) }
    val scope = rememberCoroutineScope()
    val valueEditable = owner.valueEditable(row)
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        modifier = Modifier.testTag("resource-editor"), onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.resource_editor_edit)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it }, enabled = !saving, label = { Text(stringResource(R.string.resource_editor_local_title)) }, modifier = Modifier.fillMaxWidth().testTag("resource-editor-title"))
            if (valueEditable) OutlinedTextField(value, { value = it }, enabled = !saving,
                label = { Text(stringResource(if (row.kind == HubResourceKinds.NOTE) R.string.resource_editor_text else R.string.resource_editor_address)) },
                modifier = Modifier.fillMaxWidth().testTag("resource-editor-value"))
            else Text(stringResource(if (row.kind == HubResourceKinds.SAF_DOCUMENT) R.string.resource_editor_document_fixed else R.string.resource_editor_link_fixed))
            error?.let { result -> Text(stringResource(when (result) {
                HubResourceEditResult.Missing -> R.string.resource_editor_missing
                HubResourceEditResult.Changed -> R.string.resource_editor_changed
                HubResourceEditResult.Invalid -> R.string.resource_editor_invalid
                HubResourceEditResult.Locked -> R.string.resource_editor_link_fixed
                else -> R.string.resource_editor_failed
            }), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("resource-editor-error")) }
        } },
        confirmButton = { TextButton(enabled = !saving, modifier = Modifier.testTag("resource-editor-save"), onClick = {
            scope.launch {
                saving = true
                try {
                    val result = owner.save(row, title, value)
                    if (result == HubResourceEditResult.Saved) onSaved() else error = result
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = HubResourceEditResult.Failed }
                finally { saving = false }
            }
        }) { Text(stringResource(R.string.resource_editor_save)) } },
        dismissButton = { TextButton(enabled = !saving, modifier = Modifier.testTag("resource-editor-cancel"), onClick = onDismiss) { Text(stringResource(R.string.resource_editor_cancel)) } },
    )
}
