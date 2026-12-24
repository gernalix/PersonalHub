package com.gernalix.personalhub.sesso

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubTimestamp
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.SexEncounter
import com.gernalix.personalhub.core.ui.HubTheme
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.sesso.api.EncounterValueSource
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.res.stringResource
import dev.formhaus.compose.form.FormhausForm
import dev.formhaus.compose.model.FormRendererOptions
import dev.formhaus.core.engine.FormEngineOptions
import dev.formhaus.core.engine.FormSnapshot
import dev.formhaus.core.engine.HiddenValues
import dev.formhaus.core.engine.SubmitResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SessoActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        setContent {
            HubTheme { Surface(Modifier.fillMaxSize()) { SessoScreen(intent, ::finish) } }
        }
    }
}

private data class Editor(val original: SexEncounter?, val restoring: FormSnapshot? = null, val consumeDraft: Boolean = false)

@Composable
private fun SessoScreen(request: Intent, finish: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { SessoStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<SessoState?>(null) }
    var editor by remember { mutableStateOf<Editor?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<SexEncounter?>(null) }
    var confirmDiscardDraft by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    var latestSnapshot by remember { mutableStateOf<FormSnapshot?>(null) }
    val raw = remember(context) { context.assets.open("sesso_form.json").bufferedReader().use { it.readText() } }

    suspend fun refresh() {
        state = withContext(Dispatchers.IO) { store.read() }
    }
    fun report(e: Exception) {
        if (e is CancellationException) throw e
        error = "Operation failed. Open the form and try again."
    }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { block() } catch (e: Exception) { report(e) }
            finally { busy = false }
        }
    }
    fun openEditor(value: SexEncounter?, draft: SessoDraft? = null) {
        latestSnapshot = draft?.form
        error = null
        editor = Editor(value, draft?.form, draft != null)
    }
    fun closeEditor() { editor = null; latestSnapshot = null; confirmExit = false }
    fun requestBack() { if (!busy) { if (editor != null) confirmExit = true else finish() } }
    LaunchedEffect(Unit) { try { refresh() } catch (e: Exception) { report(e) } }
    BackHandler(enabled = editor != null || busy) { requestBack() }

    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = ::requestBack, enabled = !busy) { Text("Back") }
            if (editor != null) TextButton(
                enabled = !busy && latestSnapshot != null,
                onClick = {
                    val current = editor ?: return@TextButton
                    val snapshot = latestSnapshot ?: return@TextButton
                    val data = state ?: return@TextButton
                    action {
                        withContext(Dispatchers.IO) { store.saveDraft(data.profile, current.original, snapshot) }
                        state = data.copy(draft = SessoDraft(current.original?.id, current.original?.updated_at, snapshot))
                        closeEditor()
                    }
                },
            ) { Text("Save Draft") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val data = state
        val current = editor
        when {
            data == null -> {
                Text(if (error == null) stringResource(R.string.sex_loading) else "Archive not available")
                if (error != null) TextButton(enabled = !busy, onClick = { action { refresh() } }) { Text("Try again") }
            }
            current != null -> key(current) {
                val definition = remember(current, data.catalog) { SessoForm.definition(raw, data.catalog, current.original, current.restoring?.values) }
                val initial = remember(current) { SessoForm.initial(current.original, HubTimestamp.nowEpochMs()) }
                Text(if (current.original == null) "New encounter" else "Edit encounter", style = MaterialTheme.typography.titleLarge)
                Box(Modifier.weight(1f)) {
                    FormhausForm(
                        definition = definition,
                        initialValues = initial,
                        engineOptions = remember { FormEngineOptions(hiddenValues = HiddenValues.CLEAR) },
                        renderer = FormRendererOptions(onCancel = { confirmExit = true }),
                        restoring = current.restoring,
                        onSnapshotChange = { latestSnapshot = it },
                        onSubmit = { answers, _ ->
                            if (busy) SubmitResult.Rejected(formErrors = listOf("Wait for saving to finish"))
                            else {
                                busy = true
                                try {
                                    val value = SessoForm.record(answers, current.original, HubTimestamp.nowEpochMs())
                                    withContext(Dispatchers.IO) { store.save(data.profile, value, current.original, current.consumeDraft) }
                                    state = data.copy(
                                        encounters = (data.encounters.filterNot { it.id == value.id } + value).sortedByDescending { it.inizio },
                                        draft = if (current.consumeDraft) null else data.draft,
                                    )
                                    closeEditor()
                                    SubmitResult.Ok
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: IllegalArgumentException) {
                                    SubmitResult.Rejected(formErrors = listOf(e.message ?: "Check the values"))
                                } catch (_: Exception) {
                                    SubmitResult.Rejected(formErrors = listOf("Saving failed. Try again without closing the form."))
                                } finally { busy = false }
                            }
                        },
                    )
                }
            }
            else -> {
                Text("Sex", style = MaterialTheme.typography.headlineMedium)
                val draft = data.draft
                val rows = data.encounters
                Text(stringResource(R.string.sex_count, rows.size))
                val relevant = rows.filter { it.anale && it.lube != null }
                if (relevant.isNotEmpty()) Text("Lubricant in anal encounters: ${relevant.count { it.lube == true } }/ ${relevant.size}")
                Button(onClick = { openEditor(null) }, enabled = !busy && draft == null && !data.invalidDraft, modifier = Modifier.fillMaxWidth()) { Text("New encounter") }
                if (data.invalidDraft) {
                    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Unreadable draft. The saved encounters are intact.")
                            TextButton(onClick = { confirmDiscardDraft = true }, enabled = !busy) { Text("Delete draft") }
                        }
                    }
                }
                if (draft != null) {
                    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Draft not completed", style = MaterialTheme.typography.titleMedium)
                            val original = rows.firstOrNull { it.id == draft.encounterId }
                            val valid = draft.encounterId == null || (original != null && original.updated_at == draft.originalUpdatedAt)
                            if (!valid) Text("The original encounter changed. This draft cannot overwrite the updated record.")
                            Row {
                                TextButton(onClick = { openEditor(original, draft) }, enabled = valid && !busy) { Text("Riprendi") }
                                TextButton(onClick = { confirmDiscardDraft = true }, enabled = !busy) { Text("Delete draft") }
                            }
                        }
                    }
                }
                val list = rememberLazyListState()
                val unavailable = stringResource(R.string.sex_unavailable)
                LaunchedEffect(request, unavailable) {
                    if (request.getStringExtra(EncounterValueSource.EXTRA_PROFILE) == data.profile) {
                        val target = request.getStringExtra(EncounterValueSource.EXTRA_RECORD) ?: return@LaunchedEffect
                        val position = rows.indexOfFirst { it.id == target }
                        if (position >= 0) list.scrollToItem(position) else error = unavailable
                    }
                }
                HubValueHost(revision = data, load = { loadEncounters(it, data) }, onOpen = { ref ->
                    val position = if (ref.moduleId == "sesso") rows.indexOfFirst { it.id == ref.canonicalId } else -1
                    if (position >= 0) scope.launch { list.scrollToItem(position) }
                    position >= 0
                }) {
                    LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                        if (rows.isEmpty()) item { Text("No encounters recorded") }
                        items(rows, key = { it.id }) { item ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(HubTimestamp.format(item.inizio), style = MaterialTheme.typography.titleMedium)
                                    item.fine?.let { Text(stringResource(R.string.sex_end, HubTimestamp.format(it))) }
                                    val fields = LocalHubValues.current.index.fields(encounterRef(item.id))
                                    @Composable fun linked(field: String, fallback: String) {
                                        val value = fields.firstOrNull { it.field == field }
                                        if (value != null) HubDescribedValue(value, MaterialTheme.typography.bodyLarge)
                                        else Text(fallback)
                                    }
                                    item.partner_id?.let { linked("partner", data.catalog.people.firstOrNull { it.id == item.partner_id }?.label
                                        ?: stringResource(R.string.sex_contact_missing)) }
                                    item.luogo_id?.let { linked("place", data.catalog.places.firstOrNull { it.id == item.luogo_id }?.label
                                        ?: stringResource(R.string.sex_place_missing)) }
                                    item.timer_session_id?.let { linked("session", data.catalog.sessions.firstOrNull { it.id == item.timer_session_id }?.label
                                        ?: stringResource(R.string.sex_timer_missing)) }
                                    item.voto?.let { linked("rating", stringResource(R.string.sex_rating, it)) }
                                    HubRecordTags(encounterRef(item.id))
                                    val features = fields.filter { !it.personalTag && it.field !in setOf("partner", "place", "session", "rating", "linked") }
                                    val main = features.filter { (it.key as? HubValueKey.Field)?.value != "false" }.take(3)
                                    if (main.isNotEmpty()) HubValueLine(main)
                                    HubValueDetails(features - main.toSet())
                                    WorkflowyEntryButton(encounterRef(item.id))
                                    if (item.video != null || item.audio != null || item.workflowy != null) Row {
                                        listOf("Video" to item.video, "Audio" to item.audio, "Workflowy" to item.workflowy).forEach { (label, link) ->
                                            if (link != null && SessoForm.safeLink(link)) TextButton(onClick = {
                                                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                                                catch (_: Exception) { error = "No application can open this link" }
                                            }) { Text(label) }
                                        }
                                    }
                                    Row {
                                        TextButton(onClick = { openEditor(item) }, enabled = !busy && draft == null && !data.invalidDraft) { Text("Edit") }
                                        TextButton(onClick = { pendingDelete = item }, enabled = !busy && draft == null && !data.invalidDraft) { Text("Delete") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmExit) AlertDialog(
        onDismissRequest = { confirmExit = false },
        title = { Text("Leave the form?") },
        text = { Text("Unsaved changes will be lost. You can save a draft before leaving.") },
        confirmButton = { TextButton(onClick = ::closeEditor) { Text("Quit without saving") } },
        dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Continue") } },
    )
    if (confirmDiscardDraft) AlertDialog(
        onDismissRequest = { confirmDiscardDraft = false },
        title = { Text("Delete the draft?") },
        text = { Text("Any existing saved encounter will remain intact.") },
        confirmButton = { TextButton(onClick = {
            val data = state ?: return@TextButton
            confirmDiscardDraft = false
            action {
                withContext(Dispatchers.IO) { store.discardDraft(data.profile) }
                state = data.copy(draft = null, invalidDraft = false)
            }
        }) { Text("Delete draft") } },
        dismissButton = { TextButton(onClick = { confirmDiscardDraft = false }) { Text("Cancel") } },
    )
    pendingDelete?.let { item -> AlertDialog(
        onDismissRequest = { pendingDelete = null },
        title = { Text("Delete this encounter?") },
        text = { Text(HubTimestamp.format(item.inizio)) },
        confirmButton = { TextButton(onClick = {
            val data = state ?: return@TextButton
            pendingDelete = null
            action {
                withContext(Dispatchers.IO) { store.delete(data.profile, item) }
                state = data.copy(encounters = data.encounters.filterNot { it.id == item.id })
            }
        }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
    ) }
}
