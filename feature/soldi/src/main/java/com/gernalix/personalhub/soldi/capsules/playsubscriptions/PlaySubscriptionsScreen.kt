package com.gernalix.personalhub.soldi.capsules.playsubscriptions

import com.gernalix.personalhub.soldi.BankingRepository
import com.gernalix.personalhub.soldi.currencyLabel
import com.gernalix.personalhub.soldi.FinanceReminderScheduler
import android.app.Activity
import android.content.Intent
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.Identity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun PlaySubscriptionsScreen(onRequestNotifications: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { PlaySubscriptionStore(context) }
    var catalog by remember { mutableStateOf(PlayCatalog()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var matches by remember { mutableStateOf(emptyList<PlayBankMatch>()) }
    var confirm by remember { mutableStateOf<PlayBankMatch?>(null) }
    var details by remember { mutableStateOf<PlaySubscription?>(null) }
    suspend fun reload() = withContext(Dispatchers.IO) { store.read() }.also { catalog = it }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block(); reload() }
            catch (e: CancellationException) { throw e }
            catch (_: PlayAuthorizationNeeded) { message = "Authorize Google Play to import or renew access." }
            catch (e: PlayApiFailure) { message = when(e.statusCode) {
                401, 403 -> "Google access not available: verification of permission, duration of consent and configuration of the Google Cloud app."
                429 -> "Google allows a new export after 24 hours. Please try again later."
                else -> "Google did not complete the export. Please try again later."
            } }
            catch (_: Exception) { message = "Operation not completed. Check the file or connection; previous data is stored." }
            finally { busy = false }
        }
    }
    fun sync(token: String) = action {
        val previousImport = catalog.importedAt
        catalog = PlayPortabilityClient(context).sync(token)
        PlaySubscriptionWork.schedule(context, catalog)
        message = when {
            catalog.job != null -> "Google is preparing the archive. PersonalHub will keep checking automatically."
            catalog.importedAt != previousImport -> "Updated subscriptions."
            else -> "A new export is available at least 24 hours after the previous export."
        }
    }
    val authorize = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val auth = runCatching { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result.data) }.getOrNull()
            val token = auth?.accessToken
            if (!token.isNullOrBlank()) sync(token) else message = "Google authorization not completed."
        } else message = "Authorization canceled."
    }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }
        if (uri != null) action {
            val rows = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use(PlaySubscriptionJson::read) ?: error("File not readable") }
            catalog = withContext(Dispatchers.IO) { store.import(rows) }
            FinanceReminderScheduler.reschedule(context)
            message = "Import ${rows.size} subscriptions, without creating charges."
        }
    }
    LaunchedEffect(Unit) { reload() }
    // Background sync may complete while this screen is visible.
    LaunchedEffect(catalog.job) {
        while (catalog.job != null) { kotlinx.coroutines.delay(15000); reload() }
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Google Play subscriptions", style = MaterialTheme.typography.titleLarge)
            Text("Import subscriptions to see upcoming renewals and forecasts. Actual charges appear in bank transactions.")
            Text("History includes subscriptions with renewal turned off. PersonalHub merges identical entries and excludes subscriptions missing from the latest export from forecasts.", style = MaterialTheme.typography.bodySmall)
            Button(enabled = !busy, onClick = {
                action {
                    val auth = PlayAuthorization.request(context)
                    if (auth.hasResolution()) authorize.launch(IntentSenderRequest.Builder(requireNotNull(auth.pendingIntent).intentSender).build())
                    else {
                        val token = auth.accessToken ?: throw PlayAuthorizationNeeded()
                        catalog = PlayPortabilityClient(context).sync(token)
                        PlaySubscriptionWork.schedule(context, catalog)
                    }
                }
            }) { Text("Import / update from Google Play") }
            OutlinedButton(enabled = !busy, onClick = { importFile.launch(Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "application/zip", "application/x-zip-compressed"))) }) { Text("Importa Google Takeout (JSON o ZIP)") }
            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, "https://play.google.com/store/account/subscriptions".toUri())) }) { Text("Manage on Google Play") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it) }
            Text(when (catalog.status) {
                "pending" -> "Google export in preparation"
                "authorization" -> "Access to be authorised again"
                "failed" -> "Last update failed; previous data stored"
                else -> catalog.importedAt?.let { "Imported on ${playDate(it)}" } ?: "No imports made"
            })
        }
        item {
            Row {
                Checkbox(catalog.automatic, enabled = !busy, onCheckedChange = { enabled -> action {
                    catalog = withContext(Dispatchers.IO) { store.update { it.copy(automatic = enabled) } }
                    PlaySubscriptionWork.schedule(context, catalog)
                } })
                Text("Automatically update every 24 hours", Modifier.padding(top = 12.dp))
            }
            Text("It requires valid Google consent. With one-time access, it authorizes a new export. Android can delay activities in the background.", style = MaterialTheme.typography.bodySmall)
            Row {
                Checkbox(catalog.reminders, enabled = !busy, onCheckedChange = { enabled ->
                    if (enabled) onRequestNotifications()
                    action {
                        catalog = withContext(Dispatchers.IO) { store.update { it.copy(reminders = enabled) } }
                        FinanceReminderScheduler.reschedule(context)
                    }
                })
                Text("Notify 3 days before renewals", Modifier.padding(top = 12.dp))
            }
        }
        item {
            Text("Expected normalised expenditure", style = MaterialTheme.typography.titleMedium)
            val totals = catalog.forecastSubscriptions.mapNotNull { sub -> sub.currency?.let { currency -> sub.annualCost()?.let { currency to it } } }.groupBy({ it.first }, { it.second })
            if (totals.isEmpty()) Text("Price and periodicity not yet available to estimate expenditure.")
            totals.toSortedMap().forEach { (currency, values) ->
                val annual = values.fold(BigDecimal.ZERO, BigDecimal::add)
                Text("${annual.divide(BigDecimal(12), 2, RoundingMode.HALF_UP)} ${currencyLabel(currency)} / month · ${annual.setScale(2, RoundingMode.HALF_UP)} ${currencyLabel(currency)} / year")
            }
            val unknown = catalog.subscriptions.count { it.key in catalog.unconfirmedKeys || it.annualCost() == null }
            if (unknown > 0) Text("$unknown subscriptions excluded from estimation: incomplete data, disabled renewal or unconfirmed status.", style = MaterialTheme.typography.bodySmall)
        }
        items(catalog.subscriptions, key = { it.key }) { sub ->
            Card(onClick = { details = sub }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(sub.title, style = MaterialTheme.typography.titleMedium)
                    Text(if (sub.key in catalog.unconfirmedKeys) "Not confirmed in last export" else playState(sub.state))
                    Text(if (sub.amount != null && sub.currency != null) "${sub.amount.stripTrailingZeros().toPlainString()} ${currencyLabel(sub.currency)}" else "Price not available")
                    sub.renewal?.let { Text("Next renewal: ${playDate(it)}") }
                    sub.expiration?.let { Text("Scadenza: ${playDate(it)}") }
                    Text("Addebiti associati: ${catalog.links.values.count { it == sub.key }}")
                }
            }
        }
        item {
            Text("Reconciliation of banks", style = MaterialTheme.typography.titleMedium)
            Text("Search for Revolut/Lunar account charges compatible for amount, currency, description and date. Each association requires confirmation.")
            OutlinedButton(enabled = !busy, onClick = { action {
                matches = withContext(Dispatchers.IO) { playBankMatches(catalog.subscriptions, BankingRepository(context).cached(), catalog.links.keys) }
                message = if (matches.isEmpty()) "No unique charge in the full and updated bank cache. Update Banks and try again." else null
            } }) { Text("Compare with bank charges") }
            Text("Saved associations: ${catalog.links.size}. The association does not create transactions and does not modify balances.", style = MaterialTheme.typography.bodySmall)
        }
        items(matches, key = { it.bankKey }) { match ->
            OutlinedButton(onClick = { confirm = match }, enabled = !busy) { Text("${match.title}: ${match.amount} ${currencyLabel(match.currency)} · ${match.date.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))}") }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
    confirm?.let { match -> AlertDialog(onDismissRequest = { confirm = null }, title = { Text("Associa addebito") },
        text = { Text("Link ${match.amount} ${currencyLabel(match.currency)} from ${match.date.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))} to ${match.title}?") },
        confirmButton = { TextButton(onClick = { confirm = null; action {
            withContext(Dispatchers.IO) {
                val current = store.read()
                require(match in playBankMatches(current.subscriptions, BankingRepository(context).cached(), current.links.keys))
                store.link(match)
            }
            matches = matches.filterNot { it.bankKey == match.bankKey }
        } }) { Text("Associa") } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } }) }
    details?.let { sub -> AlertDialog(onDismissRequest = { details = null }, title = { Text(sub.title) },
        text = { Column {
            Text(playState(sub.state))
            Text(sub.period?.let { "Billing frequency: ${playPeriod(it)}" } ?: "Billing frequency unavailable")
            val changes = playChangeDescriptions(sub.sourceJson)
            Text("Changes registered by Google: ${changes.size}")
            changes.takeLast(10).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text("Payment details and changes are handled on Google Play.")
        } }, confirmButton = { TextButton(onClick = { details = null }) { Text("Close") } }) }
}
internal fun playChangeDescriptions(source: String): List<String> {
    val value = org.json.JSONObject(source).opt("userChangeRecord")
    val rows = when (value) {
        is org.json.JSONArray -> (0 until value.length()).mapNotNull { value.optJSONObject(it) }
        is org.json.JSONObject -> listOf(value)
        else -> emptyList()
    }
    return rows.map { row ->
        val action = when ((row.text("type") ?: row.text("changeType"))?.uppercase()) {
            "CANCELLATION", "CANCEL", "CANCELLED", "CANCELED" -> "Cancellation"
            "REACTIVATION", "REACTIVATE" -> "Reactivation"
            "PAYMENT_METHOD_CHANGE", "PAYMENT_METHOD_CHANGED", "UPDATEPAYMENTMETHOD" -> "Payment method changed"
            "CONFIRMPRICECHANGE" -> "Price change confirmed"
            else -> "Subscription changed"
        }
        val date = (row.text("timestamp") ?: row.text("changeTime") ?: row.text("date"))?.let { runCatching { playDate(Instant.parse(it)) }.getOrNull() }
        if (date == null) action else "$action · $date"
    }
}
internal fun playState(state: String) = when(state.uppercase().removePrefix("SUBSCRIPTION_STATE_")) {
    "ACTIVE" -> "Active"; "CANCELED", "CANCELLED" -> "Renewal turned off"; "EXPIRED" -> "Expired"
    "PAUSED" -> "Paused"; "ON_HOLD" -> "Payment on hold"; "IN_GRACE_PERIOD" -> "Grace period"
    else -> "Status not confirmed"
}
private fun playDate(instant: Instant) = instant.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))
private fun playPeriod(period: java.time.Period): String = listOf(
    period.years to "year", period.months to "month", period.days to "day",
).filter { (count, _) -> count != 0 }
    .joinToString(", ") { (count, unit) -> "$count $unit" + if (count == 1) "" else "s" }
