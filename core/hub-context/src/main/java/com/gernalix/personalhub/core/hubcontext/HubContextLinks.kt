package com.gernalix.personalhub.core.hubcontext

import androidx.core.net.toUri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.core.ui.HubFeedback
import kotlinx.coroutines.launch

@Composable
fun HubContextLinks(anchor: HubEntityRef, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var linked by remember(anchor) { mutableStateOf<List<HubEntitySummary>>(emptyList()) }
    var contexts by remember(anchor) { mutableStateOf<List<HubContextView>>(emptyList()) }
    var composerContextId by rememberSaveable(anchor) { mutableStateOf<String?>(null) }
    var composerOpen by rememberSaveable(anchor) { mutableStateOf(false) }
    var explorerOpen by rememberSaveable(anchor) { mutableStateOf(false) }
    var workflowyEnabled by remember(context) { mutableStateOf(WorkflowyIntegrationSettings.isEnabled(context)) }
    var workflowyOpen by rememberSaveable(anchor) { mutableStateOf(false) }
    var workflowyUrl by rememberSaveable(anchor) { mutableStateOf("") }
    var workflowyError by rememberSaveable(anchor) { mutableStateOf<String?>(null) }
    var workflowyMenuOpen by remember { mutableStateOf(false) }
    var syncedUrl by remember(anchor) { mutableStateOf<String?>(null) }
    var workflowyDeleteRef by remember { mutableStateOf<HubEntityRef?>(null) }
    var workflowyBusy by remember(anchor) { mutableStateOf(false) }
    val invalidWorkflowyMessage = stringResource(R.string.hub_workflowy_invalid)
    val workflowyNoteFailedMessage = stringResource(R.string.hub_workflowy_note_failed)
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        contexts = HubContextRuntime.contexts(anchor)
        linked = contexts.flatMap { it.members }.filter { it.ref != anchor }.distinctBy { it.ref }
    }

    DisposableEffect(context) {
        val dispose = WorkflowyIntegrationSettings.observeEnabled(context) { workflowyEnabled = it }
        onDispose(dispose)
    }
    LaunchedEffect(workflowyEnabled) {
        if (!workflowyEnabled) {
            workflowyOpen = false
            workflowyDeleteRef = null
            workflowyMenuOpen = false
            composerOpen = false
            explorerOpen = false
        }
    }
    LaunchedEffect(anchor, workflowyEnabled) { refresh() }
    LaunchedEffect(anchor, workflowyEnabled, workflowyMenuOpen) {
        syncedUrl = if (workflowyEnabled && workflowyMenuOpen) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            WorkflowyNavigation.links(context, listOf(anchor))[anchor]
        } else null
    }

    if (composerOpen) {
        HubContextComposerDialog(
            anchor,
            composerContextId,
            { composerOpen = false },
            { composerOpen = false; scope.launch { refresh() } },
        )
    }
    if (explorerOpen) HubContextExplorerDialog(anchor) { explorerOpen = false }

    if (workflowyEnabled && workflowyOpen) {
        ExistingWorkflowyLinkDialog(
            value = workflowyUrl,
            error = workflowyError,
            busy = workflowyBusy,
            onValueChange = { workflowyUrl = it; workflowyError = null },
            onDismiss = {
                if (!workflowyBusy) {
                    workflowyOpen = false
                    workflowyError = null
                }
            },
            onSave = {
                scope.launch {
                    val normalized = WorkflowyLinkPolicy.normalize(workflowyUrl)
                    if (normalized == null) {
                        workflowyError = invalidWorkflowyMessage
                        return@launch
                    }
                    workflowyBusy = true
                    runCatching { WorkflowyHubBridge.attachUrl(context, anchor, normalized) }
                        .onSuccess {
                            workflowyOpen = false
                            workflowyUrl = ""
                            workflowyError = null
                            refresh()
                        }
                        .onFailure {
                            workflowyError = it.message ?: invalidWorkflowyMessage
                        }
                    workflowyBusy = false
                }
            },
        )
    }

    if (workflowyEnabled && workflowyDeleteRef != null) {
        val target = requireNotNull(workflowyDeleteRef)
        AlertDialog(
            onDismissRequest = { if (!workflowyBusy) workflowyDeleteRef = null },
            title = { Text(stringResource(R.string.hub_workflowy_delete_title)) },
            text = { Text(stringResource(R.string.hub_workflowy_delete_confirm)) },
            confirmButton = {
                Button(enabled = !workflowyBusy, onClick = {
                    scope.launch {
                        workflowyBusy = true
                        runCatching { WorkflowyHubBridge.deleteLinkedNode(context, anchor, target) }
                            .onSuccess { workflowyDeleteRef = null; refresh() }
                            .onFailure { HubFeedback.makeText(context, it.message ?: workflowyNoteFailedMessage, Toast.LENGTH_LONG).show() }
                        workflowyBusy = false
                    }
                }) { Text(stringResource(R.string.hub_workflowy_delete_node)) }
            },
            dismissButton = { TextButton(onClick = { workflowyDeleteRef = null }) { Text(stringResource(R.string.hub_cancel)) } },
        )
    }

    val visibleLinked = linked.filterNot(WorkflowyLinkPolicy::isWorkflowyResource)
    Surface(
        modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val values = LocalHubValues.current
            val related = HubValue("related", stringResource(R.string.hub_value_related), values.index.canonical(anchor))
            HubLinkedText(stringResource(R.string.hub_context_links_title), values.action(related.takeUnless { anchor.moduleId in setOf("since_when", "people", "places") }),
                style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = {
                copyHubLink(context, HubDeepLinkContract.entityUri(anchor).toString())
            }) { Text(stringResource(R.string.hub_copy_personalhub_link)) }

            if (workflowyEnabled) {
                val workflowyLinks = linked.filter(WorkflowyLinkPolicy::isWorkflowyResource)
                    .sortedBy { it.ref.canonicalId }
                Box {
                    TextButton(
                        enabled = !workflowyBusy,
                        onClick = { workflowyMenuOpen = true },
                        modifier = Modifier.testTag("workflowy-actions"),
                    ) { Text(stringResource(R.string.hub_workflowy_title)) }
                    DropdownMenu(expanded = workflowyMenuOpen, onDismissRequest = { workflowyMenuOpen = false }) {
                        syncedUrl?.let { url ->
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.hub_workflowy_synced_entry)) },
                                onClick = {
                                    workflowyMenuOpen = false
                                    scope.launch { WorkflowyNavigation.open(context, anchor, url) }
                                },
                            )
                        }
                        if (workflowyLinks.isEmpty()) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.hub_workflowy_link_auto)) },
                                enabled = WorkflowyIntegrationSettings.configuration(context).hasApiKey,
                                onClick = {
                                    workflowyMenuOpen = false
                                    scope.launch {
                                        workflowyBusy = true
                                        runCatching { WorkflowyHubBridge.createEmptyAndOpen(context, anchor) }
                                            .onSuccess { refresh() }
                                            .onFailure { HubFeedback.makeText(context, it.message ?: workflowyNoteFailedMessage, Toast.LENGTH_LONG).show() }
                                        workflowyBusy = false
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.hub_workflowy_link_manual)) },
                                onClick = { workflowyMenuOpen = false; workflowyUrl = ""; workflowyOpen = true },
                            )
                        } else {
                            workflowyLinks.forEachIndexed { index, node ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.hub_workflowy_open_node) +
                                        if (workflowyLinks.size > 1) " · ${index + 1}" else "") },
                                    onClick = { workflowyMenuOpen = false; WorkflowyHubBridge.open(context, node.attributes["value"].orEmpty()) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.hub_workflowy_delink_node) +
                                        if (workflowyLinks.size > 1) " · ${index + 1}" else "") },
                                    onClick = {
                                        workflowyMenuOpen = false
                                        scope.launch {
                                            workflowyBusy = true
                                            runCatching { WorkflowyHubBridge.delink(context, anchor, node.ref) }
                                                .onSuccess { refresh() }
                                                .onFailure { HubFeedback.makeText(context, it.message ?: workflowyNoteFailedMessage, Toast.LENGTH_LONG).show() }
                                            workflowyBusy = false
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.hub_workflowy_delete_node) +
                                        if (workflowyLinks.size > 1) " · ${index + 1}" else "") },
                                    onClick = { workflowyMenuOpen = false; workflowyDeleteRef = node.ref },
                                )
                            }
                        }
                    }
                }
            }

            TextButton(
                onClick = { composerContextId = null; composerOpen = true },
                modifier = Modifier.testTag("hub-link-action"),
            ) { Text(stringResource(R.string.hub_link_action)) }
            TextButton(onClick = { explorerOpen = true }) {
                Text(stringResource(R.string.hub_explore_action))
            }

            contexts.forEach { view ->
                val members = view.members.filter { summary ->
                    summary.ref != anchor && !WorkflowyLinkPolicy.isWorkflowyResource(summary)
                }
                if (members.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth()) {
                        TextButton(
                            onClick = { composerContextId = view.context.id; composerOpen = true },
                            modifier = Modifier.weight(1f).testTag("hub-context-" + view.context.id),
                        ) {
                            Text(members.joinToString(" · ") { it.label })
                        }
                        TextButton(onClick = {
                            copyHubLink(context, HubDeepLinkContract.contextUri(view.context.id).toString())
                        }) { Text(stringResource(R.string.hub_copy_context_link)) }
                    }
                }
            }

            visibleLinked.forEach { summary ->
                val linkedValue = values.index.fields(anchor).firstOrNull { it.ref == summary.ref }
                val isShared = linkedValue != null && values.index.repeated(linkedValue) &&
                    (anchor.moduleId != "since_when" || values.index.matches(linkedValue.key).count { it.ref.moduleId == "since_when" } >= 2)
                val open: () -> Unit = {
                    scope.launch {
                        if (WorkflowyLinkPolicy.isWorkflowyResource(summary)) {
                            WorkflowyHubBridge.open(context, summary.attributes["value"].orEmpty())
                            return@launch
                        }
                        if (summary.ref.moduleId == "hub" && summary.ref.entityKind == "resource" &&
                            summary.attributes["resource_kind"] == com.gernalix.personalhub.contracts.database.HubResourceKinds.NOTE) {
                            // Notes have no external URI. Resolve the saved resource inside PH.
                            val intent = Intent(Intent.ACTION_VIEW, HubDeepLinkContract.entityUri(summary.ref))
                                .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(intent) }
                            return@launch
                        }
                        val target = HubContextRuntime
                            .adapter(summary.ref.moduleId, summary.ref.entityKind)
                            .openTarget(summary.ref.canonicalId) ?: return@launch
                        val intent = Intent(Intent.ACTION_VIEW, (target.uri).toUri())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        target.activityClassName?.let { intent.setClassName(context.packageName, it) }
                        runCatching { context.startActivity(com.gernalix.personalhub.core.database.capsules.backup.RestoredBackupFiles.configureOpenIntent(context, intent)) }
                    }
                }
                if (isShared) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            HubValueText(summary.label, linkedValue, style = MaterialTheme.typography.bodyMedium, described = true)
                        }
                        TextButton(onClick = open) { Text(stringResource(R.string.hub_open_detail)) }
                    }
                } else Text(
                    summary.label,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = summary.lifecycle != HubEntityLifecycle.DELETED, onClick = open),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun ExistingWorkflowyLinkDialog(
    value: String,
    error: String?,
    busy: Boolean,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.hub_workflowy_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.hub_workflowy_url)) },
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (busy) CircularProgressIndicator()
            }
        },
        confirmButton = {
            Button(enabled = !busy && value.isNotBlank(), onClick = onSave) {
                Text(stringResource(R.string.hub_workflowy_save))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(R.string.hub_cancel))
            }
        },
    )
}

private fun copyHubLink(context: android.content.Context, value: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.hub_copy_personalhub_link), value))
    HubFeedback.makeText(context, R.string.hub_permalink_copied, Toast.LENGTH_SHORT).show()
}
