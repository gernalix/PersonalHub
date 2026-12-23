package com.gernalix.personalhub.shipments

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

@Composable
internal fun ParserPacksScreen(
    packs: List<ParserPack>,
    busy: Boolean,
    onError: (Exception) -> Unit,
    onActivate: (ParserPack) -> Unit,
    onRemove: (ParserPack) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedJson by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = remember(selectedJson) { selectedJson?.let(::decodePack) }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<ParserPack?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<ParsedShipment?>(null) }
    var tried by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                selectedJson = withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openInputStream(uri)).use(::readParserPack).encode().toString()
                }
                tried = false
                result = null
                status = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                onError(IllegalArgumentException("Invalid Parser Pack. Check its format, limits, and fields."))
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val json = exporting
        exporting = null
        if (uri != null && json != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use { it.write(json) }
                }
                status = "Parser Pack esportato"
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                onError(IllegalArgumentException("Export failed"))
            }
        }
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Text("Parser Pack", style = MaterialTheme.typography.headlineSmall)
            Text("Local rules for dao, GLS, PostNord, and Bring. Sync uses the Gmail source in Finance.")
            OutlinedButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, enabled = !busy) {
                Text("Importa JSON")
            }
            status?.let { Text(it) }
        }
        if (selected != null) item {
            Text("Da confermare · ${selected.id} v${selected.version}", style = MaterialTheme.typography.titleMedium)
            Text("${selected.carrier.label} · ${selected.senders.sorted().joinToString(", ")}")
            Text("Oggetti: ${selected.subjects.joinToString(", ")}")
            Text("Statuses: ${selected.statuses.joinToString(", ") { it.status.label }.ifBlank { "none" }}")
            ShipmentActions {
                Button(onClick = { confirm = true }, enabled = !busy) { Text("Activate Parser Pack") }
                TextButton(onClick = { selectedJson = null; tried = false; result = null }) { Text("Discard Import") }
            }
        }
        item {
            Text("Anteprima locale", style = MaterialTheme.typography.titleMedium)
            Text("Paste From, Subject, an empty line and the text of the email. The preview simulates the sender and does not save the email.")
            ShipmentField("Test Email", pasted, limit = MAX_MAIL_TEXT, multiline = true) {
                pasted = it; tried = false; result = null
            }
            Button(onClick = {
                result = previewMail(pasted)?.let { mail ->
                    parseShipment(mail, selected?.let(::listOf) ?: packs, preview = true)
                }
                tried = true
            }) { Text("Prova parsing") }
            if (tried && result == null) Text("No compatible rules or ambiguous identifiers")
            result?.let { row ->
                Text("${row.carrier.label} · ${row.status?.label ?: "Stato da confermare"}")
                listOfNotNull(row.tracking?.let { "Tracking $it" }, row.reference?.let { "Ordine $it" }, row.shop,
                    row.eta?.let { "Estimated delivery ${it.displayDate()}" }, row.deadline?.let { "Pick up by ${it.displayDate()}" },
                    row.pickupCode?.let { "Pickup code $it" }).forEach { Text(it) }
            }
        }
        item { Text("Imported and active packs", style = MaterialTheme.typography.titleMedium) }
        items(packs, key = { it.id }) { pack ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text("${pack.id} v${pack.version} · ${pack.carrier.label}")
                ShipmentActions {
                    OutlinedButton(onClick = {
                        exporting = pack.encode().toString(2)
                        exporter.launch("${pack.id}-v${pack.version}.json")
                    }) { Text("Esporta JSON") }
                    TextButton(onClick = { deleting = pack }, enabled = !busy) { Text("Remove pack") }
                }
            }
        }
    }
    if (confirm && selected != null) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Attivare ${selected.id} v${selected.version}?") },
        text = { Text("These rules will process Gmail emails with a compatible authenticated sender and may generate reminders.") },
        confirmButton = { Button(onClick = { confirm = false; onActivate(selected) }) { Text("Confirm Activation") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
    LaunchedEffect(packs, selected) {
        if (selected != null && selected in packs) {
            selectedJson = null
            tried = false
            result = null
            status = "Active Parser Pack"
        }
    }
    deleting?.let { pack -> ConfirmDeletion("Rimuovere ${pack.id}?", { deleting = null }, { onRemove(pack) }) }
}

internal fun previewMail(raw: String): ShipmentMail? {
    val split = raw.replace("\r\n", "\n").split("\n\n", limit = 2)
    if (split.size != 2) return null
    fun header(name: String) = split.first().lineSequence().filter { it.substringBefore(':').equals(name, true) }
        .map { it.substringAfter(':').trim() }.toList().singleOrNull()
    return ShipmentMail(header("From") ?: return null, header("Subject") ?: return null, split[1], null, Instant.EPOCH)
}
