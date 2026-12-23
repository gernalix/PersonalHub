package com.gernalix.personalhub.soldi

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.core.ui.HubFieldGroup
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gernalix.personalhub.core.database.capsules.soldi.*
import kotlinx.coroutines.launch
import java.time.YearMonth
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun CardsScreen(capsule: FinanceCapsule, accounts: List<FinanceAccount>, archive: BankingArchiveData = BankingArchiveData(), onFacet: (SoldiFacet) -> Unit = {}) {
    val cards by capsule.cards.collectAsStateWithLifecycle(emptyList())
    var editing by remember { mutableStateOf<FinanceCard?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { editing = null }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Cards", style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.banking_cards_origin))
        Button(onClick = { editing = FinanceCard(name = "", network = "", bank = "", accountId = null, lastFour = "", expiry = "", manualStatus = "Active", number = null) }) { Text("Add card") }
        cards.forEach { card ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val key = archive.cardAccounts.keys.singleOrNull { key ->
                        key.id == card.id || (key.bank.equals(card.bank, ignoreCase = true) && key.lastFour == card.lastFour &&
                            cards.count { it.bank.equals(key.bank, ignoreCase = true) && it.lastFour == key.lastFour } == 1)
                    }
                    val account = accounts.firstOrNull { it.id == card.accountId }
                    val label = when {
                        key != null && card.name == key.label -> cardFacet(key).label
                        card.bank.isNotBlank() && card.name.startsWith("${card.bank} ", ignoreCase = true) ->
                            card.name.drop(card.bank.length).trim()
                        else -> card.name
                    }
                    HubFieldGroup(HubFieldRole.Card, stringResource(R.string.soldi_facet_card)) {
                        SoldiFieldValue(label, key?.let(::cardFacet), onFacet, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                    com.gernalix.personalhub.core.hubcontext.HubRecordTags(
                        com.gernalix.personalhub.contracts.database.HubEntityRef("soldi", "card", card.id))
                    val info = listOf(card.network, card.bank.takeUnless { account?.name?.contains(it, true) == true }.orEmpty(), card.number ?: card.lastFour).filter {
                        it.isNotBlank() && !label.contains(it, ignoreCase = true)
                    }
                    if (info.isNotEmpty()) Text(info.joinToString(" · "))
                    val unknown = stringResource(R.string.banking_card_unknown)
                    Text(stringResource(R.string.banking_card_expiry_status, card.expiry.ifBlank { unknown }, displayCardStatus(card.manualStatus).ifBlank { unknown }))
                    if (key != null) {
                        val movements = archive.transactions.values.filter { it.card == key }.flatMap { it.versions }
                        var showMovements by remember(card.id) { mutableStateOf(false) }
                        Text(stringResource(R.string.banking_card_detected))
                        if (movements.isNotEmpty()) TextButton(onClick = { showMovements = true }) { Text(stringResource(R.string.banking_data_title)) }
                        if (showMovements) BankingArchiveDialog(movements, onDismiss = { showMovements = false })
                    }
                    account?.let {
                        HubFieldGroup(HubFieldRole.Account, stringResource(R.string.soldi_facet_account)) {
                            SoldiFieldValue(it.accountLabel(), SoldiFacet(SoldiFacetKey(SoldiFacetKind.ACCOUNT, it.id), it.accountLabel()), onFacet)
                        }
                    }
                    Row {
                        TextButton(onClick = { editing = card }) { Text("Edit") }
                    }
                }
            }
        }
    }
    editing?.let { card ->
        CardEditor(card, accounts, onClose = { editing = null }, onSave = { value -> capsule.saveCard(value); editing = null }, onDelete = { capsule.deleteCard(card.id); editing = null })
    }
}

@Composable
private fun CardEditor(card: FinanceCard, accounts: List<FinanceAccount>, onClose: () -> Unit,
    onSave: suspend (FinanceCard) -> Unit, onDelete: suspend () -> Unit) {
    var name by remember(card.id) { mutableStateOf(card.name) }
    var network by remember(card.id) { mutableStateOf(card.network) }
    var bank by remember(card.id) { mutableStateOf(card.bank) }
    var account by remember(card.id) { mutableStateOf(card.accountId) }
    var lastFour by remember(card.id) { mutableStateOf(card.lastFour) }
    var expiry by remember(card.id) { mutableStateOf(card.expiry) }
    var status by remember(card.id) { mutableStateOf(card.manualStatus) }
    var number by remember(card.id) { mutableStateOf(card.number.orEmpty()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DisposableEffect(card.id) { onDispose { number = "" } }
    AlertDialog(onDismissRequest = { if (!busy) onClose() }, title = { Text("Card") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Card name") })
            OutlinedTextField(network, { network = it }, label = { Text("Circuito") })
            OutlinedTextField(bank, { bank = it }, label = { Text("Banca") })
            AccountField(accounts, account, "Optional account") { account = it.id }
            TextButton(onClick = { account = null }) { Text("No account") }
            OutlinedTextField(lastFour, { if (it.length <= 4 && it.all(Char::isDigit)) lastFour = it }, label = { Text("Ultime 4 cifre") })
            OutlinedTextField(expiry, { expiry = it }, label = { Text("Expiry (MM/YYYY)") })
            OutlinedTextField(status, { status = it }, label = { Text("Manual status") })
            OutlinedTextField(
                number, { number = it.filter { digit -> digit in '0'..'9' }.take(19) },
                label = { Text("Full number") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { deleting = true }, enabled = !busy) { Text("Delete card") }
        } },
        confirmButton = { Button(enabled = !busy, onClick = {
            scope.launch {
                busy = true
                try {
                    require(name.isNotBlank())
                    if (expiry.isNotBlank()) {
                        val parts = expiry.split('/')
                        require(parts.size == 2 && parts[0].length == 2 && parts[1].length == 4)
                        YearMonth.of(parts[1].toInt(), parts[0].toInt())
                    }
                    require(number.isEmpty() || number.length in 12..19)
                    val suffix = if (number.isNotEmpty()) number.takeLast(4) else lastFour
                    require(suffix.length == 4 && suffix.all { it in '0'..'9' })
                    onSave(card.copy(name = name.trim(), network = network.trim(), bank = bank.trim(), accountId = account,
                        lastFour = suffix, expiry = expiry, manualStatus = status.trim(), number = number.ifEmpty { null }))
                } catch (_: Exception) { error = "Saving failed. Check the card data." }
                finally { busy = false }
            }
        }) { Text(if (busy) "Saving…" else "Save") } },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text("Cancel") } })
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, text = { Text("Delete this card?") },
        confirmButton = { TextButton(onClick = { scope.launch { try { onDelete() } catch (_: Exception) { error = "Could not delete the item"; deleting = false } } }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } })
}

private fun displayCardStatus(value: String): String = when (value) {
    "Attiva" -> "Active"
    else -> value
}
