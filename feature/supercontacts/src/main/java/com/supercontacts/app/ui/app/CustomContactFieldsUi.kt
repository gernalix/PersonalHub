package com.supercontacts.app.ui.app

import com.gernalix.personalhub.core.hubcontext.HubValueText
import com.supercontacts.app.hub.linkedValue
import com.supercontacts.app.hub.definitionValue

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import com.gernalix.personalhub.core.ui.HubOutlinedTextField
import com.supercontacts.app.R
import com.supercontacts.app.data.repository.ContactCustomField
import com.supercontacts.app.data.repository.ContactCustomFieldDraft
import com.supercontacts.app.data.repository.ContactCustomFieldKind
import com.supercontacts.app.data.repository.ContactCustomFields

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CustomContactFieldsSection(
    contactId: Long,
    fields: List<ContactCustomField>,
    showTimestamp: Boolean,
    onSave: (Long, String?, ContactCustomFieldDraft, (String?) -> Unit) -> Unit,
    onDelete: (Long, String, Boolean, (String?) -> Unit) -> Unit,
    onMove: (Long, String, Int) -> Unit,
    onOpen: (String, String) -> Unit,
) {
    var showEmpty by rememberSaveable(contactId) { mutableStateOf(false) }
    var showEditor by rememberSaveable(contactId) { mutableStateOf(false) }
    var editId by rememberSaveable(contactId) { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable(contactId) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("people-custom-fields")) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.custom_fields), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(
                onClick = { editId = null; showEditor = true },
                modifier = Modifier.testTag("people-custom-field-add"),
            ) { Text(stringResource(R.string.custom_field_add)) }
        }
        if (fields.any { it.universal && it.timestamp == null }) {
            TextButton(onClick = { showEmpty = !showEmpty }, modifier = Modifier.testTag("people-custom-field-empty-toggle")) {
                Text(stringResource(if (showEmpty) R.string.custom_field_hide_empty else R.string.custom_field_show_empty))
            }
        }
        fields.filter { showEmpty || !it.universal || it.timestamp != null }.forEach { field ->
            val sameScope = fields.filter { it.universal == field.universal }
            val index = sameScope.indexOfFirst { it.id == field.id }
            Column(modifier = Modifier.fillMaxWidth().testTag("people-custom-field"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubValueText(field.title, field.definitionValue(), style = MaterialTheme.typography.labelLarge)
                    if (field.universal) Text(stringResource(R.string.custom_field_universal), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val destination = if (field.kind == ContactCustomFieldKind.LINK) ContactCustomFields.linkDestination(field.value) else null
                HubValueText(
                    value = field.linkedValue(), described = true,
                    text = field.value.ifBlank { "—" },
                    modifier = if (destination != null) Modifier.clickable { onOpen(field.id, destination) }.testTag("people-custom-field-link") else Modifier.testTag("people-custom-field-generic"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (destination != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
                if (showTimestamp) field.timestamp?.let {
                    Text(timestampText(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                FieldDescriptionText(field.description, field.id)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { editId = field.id; showEditor = true }) { Text(stringResource(R.string.edit)) }
                    TextButton(enabled = field.value.isNotBlank(), onClick = {
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText(field.title, field.value))
                    }) { Text(stringResource(R.string.custom_field_copy)) }
                    TextButton(enabled = index > 0, onClick = { onMove(contactId, field.id, -1) }) {
                        Text(stringResource(R.string.custom_field_move_up))
                    }
                    TextButton(enabled = index >= 0 && index < sameScope.lastIndex, onClick = { onMove(contactId, field.id, 1) }) {
                        Text(stringResource(R.string.custom_field_move_down))
                    }
                    TextButton(onClick = { deleteId = field.id }) { Text(stringResource(R.string.delete)) }
                }
            }
        }
    }
    if (showEditor) {
        val field = fields.firstOrNull { it.id == editId }
        if (editId == null || field != null) {
            CustomFieldEditor(
                field = field,
                onDismiss = { showEditor = false },
                onSave = { draft, result -> onSave(contactId, field?.id, draft, result) },
            )
        }
    }
    deleteId?.let { id ->
        fields.firstOrNull { it.id == id }?.let { field ->
            var saving by remember(id) { mutableStateOf(false) }
            var error by remember(id) { mutableStateOf<String?>(null) }
            HubInputAlertDialog(
                onDismissRequest = { if (!saving) deleteId = null },
                title = { Text(field.title) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(if (field.universal) R.string.custom_field_delete_universal_warning else R.string.custom_field_delete_local_warning))
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                },
                confirmButton = {
                    TextButton(enabled = !saving, onClick = {
                        saving = true
                        onDelete(contactId, id, field.universal) {
                            saving = false
                            if (it == null) deleteId = null else error = it
                        }
                    }) { Text(stringResource(if (field.universal) R.string.custom_field_delete_everywhere else R.string.delete)) }
                },
                dismissButton = {
                    TextButton(enabled = !saving, onClick = { deleteId = null }) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomFieldEditor(
    field: ContactCustomField?,
    onDismiss: () -> Unit,
    onSave: (ContactCustomFieldDraft, (String?) -> Unit) -> Unit,
) {
    var title by rememberSaveable(field?.id) { mutableStateOf(field?.title.orEmpty()) }
    var value by rememberSaveable(field?.id) { mutableStateOf(field?.value.orEmpty()) }
    var description by rememberSaveable(field?.id) { mutableStateOf(field?.description.orEmpty()) }
    var kind by rememberSaveable(field?.id) { mutableStateOf(field?.kind?.name ?: ContactCustomFieldKind.GENERIC.name) }
    var universal by rememberSaveable(field?.id) { mutableStateOf(field?.universal == true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val invalidLink = kind == ContactCustomFieldKind.LINK.name && value.isNotBlank() && ContactCustomFields.linkDestination(value) == null
    HubInputAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(if (field == null) R.string.custom_field_add else R.string.custom_field_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                HubOutlinedTextField(
                    value = title, onValueChange = { title = it }, enabled = !saving,
                    label = { Text(stringResource(R.string.custom_field_title)) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("people-custom-field-title"),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ContactCustomFieldKind.entries.forEach { choice ->
                        FilterChip(
                            selected = kind == choice.name, onClick = { kind = choice.name }, enabled = !saving,
                            label = { Text(stringResource(if (choice == ContactCustomFieldKind.LINK) R.string.link else R.string.custom_field_generic)) },
                            modifier = Modifier.testTag("people-custom-field-kind-${choice.name.lowercase()}"),
                        )
                    }
                }
                HubOutlinedTextField(
                    value = value, onValueChange = { value = it }, enabled = !saving,
                    label = { Text(stringResource(R.string.custom_field_value)) }, isError = invalidLink,
                    modifier = Modifier.fillMaxWidth().testTag("people-custom-field-value"),
                )
                if (invalidLink) Text(stringResource(R.string.custom_field_invalid_link), color = MaterialTheme.colorScheme.error)
                HubOutlinedTextField(
                    value = description, onValueChange = { description = it }, enabled = !saving,
                    label = { Text(stringResource(R.string.custom_field_description)) },
                    modifier = Modifier.fillMaxWidth().testTag("people-custom-field-description"),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = universal, onCheckedChange = { universal = it },
                        enabled = !saving && field?.universal != true,
                        modifier = Modifier.testTag("people-custom-field-universal"),
                    )
                    Text(stringResource(R.string.custom_field_universal))
                }
                Text(
                    stringResource(if (universal) R.string.custom_field_universal_help else R.string.custom_field_local_help),
                    style = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && title.isNotBlank() && !invalidLink,
                onClick = {
                    saving = true
                    error = null
                    onSave(ContactCustomFieldDraft(title, ContactCustomFieldKind.valueOf(kind), value, description, universal)) {
                        saving = false
                        if (it == null) onDismiss() else error = it
                    }
                },
                modifier = Modifier.testTag("people-custom-field-save"),
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
