package com.gernalix.personalhub.soldi

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONObject

@Composable
internal fun BankingMetadata(metadata: BankingTransactionMetadata, onFacet: ((SoldiFacet) -> Unit)? = null, showCard: Boolean = true) {
    var open by remember { mutableStateOf(false) }
    if (showCard) metadata.card?.let { card ->
        val selected = onFacet?.let { cardFacet(card) }
        SoldiFieldValue(stringResource(R.string.banking_card_label, cardFacet(card).label), selected, onFacet ?: {}, style = MaterialTheme.typography.bodyMedium)
    }
    if (metadata.cards.size > 1) Text(stringResource(R.string.banking_card_conflict))
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.banking_data_title)) }
    if (open) BankingArchiveDialog(metadata.versions, onDismiss = { open = false })
}

@Composable
internal fun BankingArchiveDialog(responses: List<BankingArchivedResponse>, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<BankingArchivedResponse?>(null) }
    val filtered = remember(query, responses) {
        responses.filter { response -> listOf(response.bank, response.kind, response.observedAt, response.payload)
            .any { it.contains(query, ignoreCase = true) } }
    }
    Dialog(onDismissRequest = { if (selected != null) selected = null else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.banking_data_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { if (selected != null) selected = null else onDismiss() }) {
                        Text(stringResource(if (selected != null) R.string.banking_data_back else R.string.banking_data_close))
                    }
                }
                val record = selected
                if (record == null) {
                    com.gernalix.personalhub.core.ui.HubSearchField(value = query, onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(), label = stringResource(R.string.banking_data_search), singleLine = true)
                    Text(stringResource(R.string.banking_data_responses, filtered.size))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(filtered, key = { it.namespace }) { response ->
                            OutlinedCard(onClick = { selected = response }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    Text("${response.bank} · ${response.kind.replace('_', ' ')}")
                                    response.summary?.takeIf(String::isNotBlank)?.let { Text(it) }
                                    Text(response.observedAt, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                } else {
                    Text("${record.bank} · ${record.kind.replace('_', ' ')}")
                    Text(record.observedAt)
                    SelectionContainer { Text(record.account, style = MaterialTheme.typography.bodySmall) }
                    var original by remember(record) { mutableStateOf(false) }
                    TextButton(onClick = { original = !original }) {
                        Text(stringResource(if (original) R.string.banking_data_formatted else R.string.banking_data_original))
                    }
                    val display = remember(record, original) {
                        if (original) record.payload else runCatching { JSONObject(record.payload).toString(2) }.getOrDefault(record.payload)
                    }
                    LazyColumn {
                        // Bound text layout work, without truncating the response or hiding fields.
                        items(display.chunked(2048)) { chunk ->
                            SelectionContainer { Text(chunk, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        }
    }
}
