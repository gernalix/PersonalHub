package com.gernalix.personalhub.soldi

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.Identity
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.format.DateTimeFormatter
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun GmailReceiptsScreen(accounts: List<FinanceAccount>, rows: List<TransactionView>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { GmailReceiptStore(context) }
    val bank = remember { BankingRepository(context) }
    var catalog by remember { mutableStateOf(GmailCatalog()) }
    var snapshot by remember { mutableStateOf<BankingSnapshot?>(null) }
    var state by remember { mutableStateOf(BankingReconciliationState()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var receiptConfirm by remember { mutableStateOf<ReceiptBankMatch?>(null) }
    var removeSource by remember { mutableStateOf(false) }
    var pendingPdf by remember { mutableStateOf<GmailReceipt?>(null) }
    var appointmentEditing by remember { mutableStateOf<GmailReceipt?>(null) }
    var editing by remember { mutableStateOf<GmailReceipt?>(null) }
    var localConfirm by remember { mutableStateOf<Pair<String,String>?>(null) }
    suspend fun reload() = withContext(Dispatchers.IO) {
        Triple(store.read(), bank.cached(), bank.reconciliationState())
    }.also { (c, s, r) -> catalog = c; snapshot = s; state = r }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block(); reload() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: GmailApiFailure) { message = when(e.status) {
                401,403 -> "Authorize Gmail for read-only. If access is denied, check the Google Cloud configuration of the app."
                429 -> "Gmail limit reached: try again later."
                else -> "Gmail not available. The previous archive is stored."
            } }
            catch (_: Exception) { message = "Operation not completed. Check connection, account and data; the previous archive is stored." }
            finally { busy = false }
        }
    }
    suspend fun useToken(token: String) {
        val pdf = pendingPdf
        pendingPdf = null
        if (pdf != null) {
            val transport = GoogleGmailTransport(token)
            val expectedAccount = withContext(Dispatchers.IO) { store.read().account }
            require(expectedAccount != null && withContext(Dispatchers.IO) { transport.get("profile").getString("emailAddress") } == expectedAccount)
            editing = readGmailInvoicePdf(context, pdf, transport)
        }
        else { catalog = GmailReceiptClient(store, GoogleGmailTransport(token)).sync(); message = "Receipts updated. No transactions were created." }
    }
    fun sync(token: String) = action { useToken(token) }
    val authorize = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val token = runCatching { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result.data).accessToken }.getOrNull()
            if (!token.isNullOrBlank()) sync(token) else message = "Gmail authorization not completed."
        } else message = "Authorization canceled."
    }
    LaunchedEffect(Unit) { try { reload() } catch (_: Exception) { message = "Archive not readable. No data has been replaced." } }
    val visible = catalog.receipts.filterNot { it.messageId in catalog.excluded || (it.kind == "appointment" && catalog.appointments.any { e -> e.messageId == it.messageId }) }
    val receiptMatches = receiptBankCandidates(visible, snapshot, catalog.links, uniqueOnly = false)
    val localCandidates = snapshot?.let { bankingLocalCandidates(it, state, accounts.associateBy { a -> a.id }, rows) }.orEmpty()
    fun bankLabel(key: String): String {
        val row = snapshot?.transactions?.firstOrNull { "${it.accountId}:${it.id}" == key }
        return row?.let { "${it.description.orEmpty()} · ${it.amount.toPlainString()} ${currencyLabel(it.currency)} · ${it.date?.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")).orEmpty()}" }
            ?: "transaction not present in the current cache"
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Gmail and reconciliation", style = MaterialTheme.typography.titleLarge)
            Text("Browse receipts, orders, and invoices. Parsers extract explicit fields, and incomplete records need review. Linking preserves transactions and balances.")
            catalog.account?.let { Text(it) }
            if (catalog.status == "authorization") Text("Google Login to Authorize Again")
            if (catalog.status == "failed") Text("Last update failed: previous data stored")
            catalog.updatedAt?.let { Text("Updated on ${it.atZone(java.time.ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))}") }
            Button(enabled = !busy, onClick = { pendingPdf = null; action {
                val auth = GmailAuthorization.request(context)
                if (auth.hasResolution()) authorize.launch(IntentSenderRequest.Builder(requireNotNull(auth.pendingIntent).intentSender).build())
                else useToken(auth.accessToken ?: throw GmailApiFailure(401))
            } }) { Text("Authorize / update Gmail") }
            Text("Initial history: ${catalog.days} days. We only store useful metadata in the main database, without email body or attachments.", style = MaterialTheme.typography.bodySmall)
            Row {
                listOf(30,90,365).forEach { days -> TextButton(enabled = !busy && catalog.days != days, onClick = { action {
                    withContext(Dispatchers.IO) { store.update { it.copy(days = days, history = null) } }
                } }) { Text("$days giorni") } }
            }
            Row {
                Checkbox(checked = catalog.automatic, enabled = !busy, onCheckedChange = { enabled -> action {
                    catalog = withContext(Dispatchers.IO) { store.update { it.copy(automatic = enabled) } }
                    GmailReceiptWork.schedule(context, enabled)
                } })
                Text("Update every day", Modifier.padding(top = 12.dp))
            }
            Text("Requires valid Google consent; Android may delay the update. If consent expires, authorizes again here.", style = MaterialTheme.typography.bodySmall)
            if (catalog.account != null) TextButton(enabled = !busy, onClick = { removeSource = true }) { Text("Remove Gmail Import from PH") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it) }
        }
        item {
            Text("PersonalHub ↔ bank transactions", style = MaterialTheme.typography.titleMedium)
            Text("First associate accounts in Banks. Same account, currency and amount, with one day tolerance. In case of multiple candidates choose the correct transaction.")
            if (localCandidates.isEmpty()) Text("No comparison available: updates Banks and checks the association of accounts.")
        }
        localCandidates.forEach { (key, candidates) ->
            item(key = "bank-$key") {
                Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                    Text(bankLabel(key))
                    val fixed = state.matchedTransactions[key]
                    if (fixed != null) {
                        Text(if (fixed in candidates) "Link saved" else "Association to be revised: PersonalHub transaction modified or absent")
                        TextButton(enabled = !busy, onClick = { action { withContext(Dispatchers.IO) { bank.removeLocalMatch(key) } } }) { Text("Remove Association") }
                    } else {
                        if (candidates.isEmpty()) Text("PersonalHub transaction missing. Review the suggestion in Banking.")
                        candidates.forEach { uuid ->
                            val local = rows.firstOrNull { it.value.uuid == uuid }
                            OutlinedButton(enabled = !busy, onClick = { localConfirm = key to uuid }) {
                                Text("Associa a ${local?.title.orEmpty()} · ${local?.value?.occurredAt?.let { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd/MM/yyyy")) }.orEmpty()}")
                            }
                        }
                    }
                } }
            }
        }
        if (catalog.appointments.isNotEmpty()) item { Text("Gmail appointments", style = MaterialTheme.typography.titleMedium) }
        items(catalog.appointments.sortedBy { it.startsAt }, key = { "event-${it.uid}" }) { event ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text(event.title, style = MaterialTheme.typography.titleMedium)
                Text(event.dateOnly?.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")) ?: event.startsAt.atZone(java.time.ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm z")))
                if (event.location.isNotBlank()) Text(event.location)
                TextButton(onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://mail.google.com/mail/u/${Uri.encode(catalog.account.orEmpty())}/#all/${Uri.encode(event.messageId)}")))
                }) { Text("Open Gmail Invitation") }
                if (event.cancelled) Text("Appointment canceled in the source: check any counters already created")
                else TextButton(onClick = {
                    val source = com.gernalix.personalhub.contracts.database.SinceWhenSourceDescriptor(
                        entityType = "gmail_appointment", entityId = "${catalog.account}:${event.uid}", defaultCounterTitle = event.title,
                        timestampSources = listOf(com.gernalix.personalhub.contracts.database.SinceWhenTimestampSource("start", "Appuntamento", (event.dateOnly?.atStartOfDay(java.time.ZoneId.systemDefault())?.toInstant() ?: event.startsAt).toEpochMilli(), true)),
                    )
                    context.startActivity(Intent(Intent.ACTION_VIEW, com.gernalix.personalhub.contracts.database.HubDeepLinkContract.sinceWhenCreateUri(source)).setPackage(context.packageName))
                }) { Text("Rivedi in Countdown / Since When") }
            } }
        }
        item { Text("Receipts, orders, and messages to review", style = MaterialTheme.typography.titleMedium); if (visible.isEmpty()) Text("No receipts imported.") }
        items(visible, key = { "receipt-${it.messageId}" }) { receipt ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text(receipt.merchant ?: receipt.subject, style = MaterialTheme.typography.titleMedium)
                Text(receipt.subject); Text(receipt.sender, style = MaterialTheme.typography.bodySmall)
                Text(listOfNotNull(receipt.date?.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), receipt.amount?.let { "$it ${currencyLabel(receipt.currency.orEmpty())}" }).joinToString(" · ").ifBlank { "Amount or date to be verified" })
                receipt.orderId?.let { Text("Ordine: $it") }
                receipt.tracking?.let { Text("Tracking: $it") }
                if (receipt.kind == "appointment") OutlinedButton(enabled = !busy, onClick = { appointmentEditing = receipt }) { Text("Check appointment") }
                if (!receipt.available) Text("Message removed or excluded in Gmail: saved link for revision")
                else if (!receipt.complete) Text("Incomplete data: check the source before associating")
                val linked = catalog.links[receipt.messageId]
                if (linked != null) {
                    Text("Banca: ${bankLabel(linked)}")
                    val localId = state.matchedTransactions[linked] ?: state.acceptedSuggestions[linked]
                    Text(localId?.let { uuid -> rows.firstOrNull { it.value.uuid == uuid }?.title?.let { "PersonalHub transaction: $it" } } ?: "PersonalHub transaction not yet associated or available")
                    TextButton(enabled = !busy, onClick = { action { withContext(Dispatchers.IO) { store.update { it.copy(links = it.links - receipt.messageId) } } } }) { Text("Unlink receipt") }
                } else receiptMatches.filter { it.messageId == receipt.messageId }.forEach { match ->
                    OutlinedButton(enabled = !busy, onClick = { receiptConfirm = match }) { Text("Check and connect: ${bankLabel(match.bankKey)}") }
                }
                if (linked == null && receipt.available && receipt.kind == "receipt") TextButton(enabled = !busy, onClick = {
                    pendingPdf = receipt
                    action {
                        val auth = GmailAuthorization.request(context)
                        if (auth.hasResolution()) authorize.launch(IntentSenderRequest.Builder(requireNotNull(auth.pendingIntent).intentSender).build())
                        else useToken(auth.accessToken ?: throw GmailApiFailure(401))
                    }
                }) { Text("Extract fields from PDF invoice") }
                if (linked == null && receipt.kind != "appointment") OutlinedButton(enabled = !busy, onClick = { editing = receipt }) { Text("Verify / complete fields") }
                TextButton(onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://mail.google.com/mail/u/${Uri.encode(catalog.account.orEmpty())}/#all/${Uri.encode(receipt.messageId)}")))
                }) { Text("Open Gmail source") }
                TextButton(enabled = !busy && linked == null, onClick = { action { withContext(Dispatchers.IO) { store.update { it.copy(excluded = it.excluded + receipt.messageId) } } } }) { Text("Exclude receipt") }
            } }
        }
        if (catalog.excluded.isNotEmpty()) item { TextButton(enabled = !busy, onClick = { action { withContext(Dispatchers.IO) { store.update { it.copy(excluded = emptySet()) } } } }) { Text("Restore excluded receipts") } }
        item { Spacer(Modifier.height(24.dp)) }
    }
    if (removeSource) AlertDialog(onDismissRequest = { removeSource = false }, title = { Text("Remove Gmail source from PH") },
        text = { Text("Remove imported metadata, exclusions, and receipt links. Stop updates. Keep original emails and accounting transactions. You can import again or choose another Google account.") },
        confirmButton = { TextButton(onClick = { removeSource = false; action {
            withContext(Dispatchers.IO) { store.update { GmailCatalog() } }
            GmailReceiptWork.schedule(context, false)
        } }) { Text("Remove from PersonalHub") } }, dismissButton = { TextButton(onClick = { removeSource = false }) { Text("Cancel") } })
    appointmentEditing?.let { receipt -> GmailAppointmentReviewDialog(receipt, onDismiss = { appointmentEditing = null }, onSave = { event ->
        appointmentEditing = null
        action { withContext(Dispatchers.IO) { store.update { current ->
            require(current.receipts.any { it.messageId == receipt.messageId && it.available })
            current.copy(appointments = current.appointments.filterNot { it.uid == event.uid } + event)
        } } }
    }) }
    editing?.let { receipt -> GmailReceiptReviewDialog(receipt,
        onDismiss = { editing = null },
        onSave = { updated -> editing = null; action { withContext(Dispatchers.IO) { store.review(updated) } } },
    ) }
    receiptConfirm?.let { match -> AlertDialog(onDismissRequest = { receiptConfirm = null }, title = { Text("Link receipt to transaction") },
        text = { Text(bankLabel(match.bankKey)) }, confirmButton = { TextButton(onClick = { receiptConfirm = null; action { withContext(Dispatchers.IO) { store.link(match) { bank.cached() } } } }) { Text("Confirm") } },
        dismissButton = { TextButton(onClick = { receiptConfirm = null }) { Text("Cancel") } }) }
    localConfirm?.let { (key, uuid) -> AlertDialog(onDismissRequest = { localConfirm = null }, title = { Text("Match PersonalHub transaction") },
        text = { Text("${bankLabel(key)} \n ${rows.firstOrNull { it.value.uuid == uuid } ?.title.orEmpty()} \n Each PersonalHub transaction can only be used once.") },
        confirmButton = { TextButton(onClick = { localConfirm = null; action { withContext(Dispatchers.IO) { bank.confirmLocalMatch(key, uuid, accounts, rows) } } }) { Text("Confirm") } },
        dismissButton = { TextButton(onClick = { localConfirm = null }) { Text("Cancel") } }) }
}

@Composable
private fun GmailReceiptReviewDialog(receipt: GmailReceipt, onDismiss: () -> Unit, onSave: (GmailReceipt) -> Unit) {
    val context = LocalContext.current
    var merchant by remember(receipt) { mutableStateOf(receipt.merchant.orEmpty()) }
    var order by remember(receipt) { mutableStateOf(receipt.orderId.orEmpty()) }
    var date by remember(receipt) { mutableStateOf(receipt.date?.toString().orEmpty()) }
    var amount by remember(receipt) { mutableStateOf(receipt.amount?.toPlainString().orEmpty()) }
    var currency by remember(receipt) { mutableStateOf(receipt.currency.orEmpty()) }
    var pasted by remember { mutableStateOf("") }
    var aiText by remember { mutableStateOf("") }
    var ai by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Verify data in Gmail source") }, text = {
        androidx.compose.foundation.rememberScrollState().let { scroll ->
            Column(Modifier.then(Modifier.verticalScroll(scroll))) {
                Text("Save only values that you checked. Leave missing fields empty.")
                OutlinedTextField(merchant, { merchant = it }, label = { Text("Venditore") })
                OutlinedTextField(order, { order = it }, label = { Text("Ordine / fattura") })
                OutlinedTextField(date, { date = it }, label = { Text("Date (YYYY-MM-DD)") })
                OutlinedTextField(amount, { amount = it }, label = { Text("Total") })
                OutlinedTextField(currency, { currency = it }, label = { Text("Currency (EUR, DKK…)") })
                TextButton(onClick = { ai = !ai }) { Text("Optional AI Help") }
                if (ai) {
                    Text("You can share only the text you choose here with an AI app. Please check that it does not contain data you want to keep private. No automatic sending.")
                    OutlinedTextField(aiText, { aiText = it }, label = { Text("Text of receipt to be analysed") })
                    OutlinedButton(enabled = aiText.isNotBlank(), onClick = {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, GmailReceiptReview.prompt(receipt, aiText)), "Scegli l’app AI"))
                    }) { Text("Share selected text") }
                    OutlinedTextField(pasted, { pasted = it }, label = { Text("JSON response from the AI") })
                    TextButton(onClick = {
                        runCatching { GmailReceiptReview.apply(receipt, pasted) }.onSuccess {
                            merchant = it.merchant.orEmpty(); order = it.orderId.orEmpty(); date = it.date?.toString().orEmpty()
                            amount = it.amount?.toPlainString().orEmpty(); currency = it.currency.orEmpty(); error = null
                        }.onFailure { error = "Invalid reply or referring to another message." }
                    }) { Text("Load proposal to verify") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
    }, confirmButton = { TextButton(onClick = {
        runCatching { GmailReceiptReview.fields(receipt, merchant, order, date, amount, currency) }
            .onSuccess(onSave).onFailure { error = "Check date, positive total and currency." }
    }) { Text("Confirm reviewed details") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
