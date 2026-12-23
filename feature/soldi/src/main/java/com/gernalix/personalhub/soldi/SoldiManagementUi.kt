package com.gernalix.personalhub.soldi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.core.ui.HubTimeFormat
import com.gernalix.personalhub.core.ui.HubFieldGroup
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.core.hubcontext.HubRecordTags
import com.gernalix.personalhub.contracts.database.HubEntityRef
import androidx.compose.ui.res.stringResource
import java.math.BigDecimal
import java.time.LocalDate
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun AccountsScreenV2(
    accounts: List<FinanceAccount>,
    balances: Map<String, AccountDisplayBalance>,
    onEdit: (FinanceAccount) -> Unit,
    onIncluded: (FinanceAccount, Boolean) -> Unit,
    onFacet: (SoldiFacet) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Accounts", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        accounts.groupBy { it.currency }.toSortedMap().forEach { (currency, group) ->
            item(key = "currency:$currency") {
                HubFieldGroup(HubFieldRole.Currency, stringResource(R.string.soldi_facet_currency)) {
                    SoldiFieldValue(currencyLabel(currency), currencyFacet(currency), onFacet, style = MaterialTheme.typography.titleMedium)
                }
            }
            items(group, key = { it.id }) { account ->
                Card(Modifier.fillMaxWidth().clickable { onEdit(account) }) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(account.included, { onIncluded(account, it) })
                        val balance = balances[account.id]
                        Column(Modifier.weight(1f)) {
                            val label = account.accountLabel()
                            val field = SoldiFacet(SoldiFacetKey(SoldiFacetKind.ACCOUNT, account.id), label)
                            HubFieldGroup(HubFieldRole.Account, stringResource(R.string.soldi_facet_account)) {
                                SoldiFieldValue(label, field, onFacet, style = MaterialTheme.typography.titleSmall)
                            }
                            HubRecordTags(HubEntityRef("soldi", "account", account.id))
                            Text(
                                when {
                                    balance?.amount == null -> "Balance not available"
                                    balance.bankType == "ITAV" -> "Balance available (bank)"
                                    balance.bankType == "ITBD" -> "Accounting balance (bank)"
                                    else -> "PersonalHub balance"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (balance?.bankLinked == true) {
                                balance.fetchedAt?.let {
                                    val timestamp = java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT)
                                        .withZone(java.time.ZoneId.systemDefault()).format(it)
                                    Text(
                                        if (balance.stale) "Last read not updated: $timestamp" else "Last read: $timestamp",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (balance.stale) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text("PH registry: ${money(balance.ledgerAmount, currency)}", style = MaterialTheme.typography.bodySmall)
                                balance.amount?.subtract(balance.ledgerAmount)?.takeIf { it.signum() != 0 }?.let {
                                    Text("Difference: ${money(it, currency)}", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        Text(balance?.amount?.let { money(it, currency) } ?: "—", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
internal fun CategoriesScreenV2(rows: List<TransactionView>, index: SoldiFacetIndex, onFacet: (SoldiFacet) -> Unit) {
    val categories = rows.filter { it.category.isNotBlank() }
        .groupBy { it.category }
        .toSortedMap(String.CASE_INSENSITIVE_ORDER)
    var selected by remember { mutableStateOf<String?>(null) }

    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Categories", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("The categories are hierarchical as text (e.g. Spending › Supermarket); tags remain independent and multiple.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        categories.forEach { (category, categoryRows) ->
            item(key = category) {
                Card(Modifier.fillMaxWidth().clickable { selected = category }) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth()) {
                            val field = index.transactions[categoryRows.first().value.uuid]?.firstOrNull {
                                it.key.kind == SoldiFacetKind.CATEGORY
                            }
                            Box(Modifier.weight(1f)) {
                                HubFieldGroup(HubFieldRole.Category, stringResource(R.string.soldi_facet_category)) {
                                    SoldiFieldValue(category, field, onFacet, style = MaterialTheme.typography.titleSmall)
                                }
                            }
                            Text("${categoryRows.size} transactions", style = MaterialTheme.typography.bodySmall)
                        }
                        categoryRows.groupBy { it.value.currency }.toSortedMap().forEach { (currency, currencyRows) ->
                            val total = currencyRows.fold(BigDecimal.ZERO) { sum, row -> sum + BigDecimal(row.value.amount) }
                            Text(money(total, currency), color = amountColor(total), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        if (categories.isEmpty()) item { Text("No category used yet.") }
        item { Spacer(Modifier.height(80.dp)) }
    }

    selected?.let { category ->
        val categoryRows = categories[category].orEmpty().sortedByDescending { it.value.occurredAt }
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(category) },
            text = {
                LazyColumn {
                    items(categoryRows, key = { it.value.id }) { row ->
                        SoldiPurchaseSummary(row, index.transactions[row.value.uuid].orEmpty(),
                            onFacet = { selected = null; onFacet(it) })
                        Text(formatDateTime(row.value.occurredAt), style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                    }
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("Close") } },
        )
    }
}

private enum class RecurrenceFilter { ACTIVE, EXPIRED, ALL }

@Composable
internal fun RecurrencesScreenV2(
    recurrences: List<FinanceRecurrence>,
    onFacet: (SoldiFacet) -> Unit,
    nextOccurrence: suspend (FinanceRecurrence) -> LocalDate?,
    onEdit: (FinanceRecurrence) -> Unit,
    onToggle: (FinanceRecurrence, Boolean) -> Unit,
    onChangeNextAmount: (FinanceRecurrence, LocalDate, String, String?, RecurrenceEditScope) -> Unit,
) {
    var filter by remember { mutableStateOf(RecurrenceFilter.ACTIVE) }
    var amountEdit by remember { mutableStateOf<Pair<FinanceRecurrence, LocalDate>?>(null) }
    val nextDates = remember { mutableStateMapOf<String, LocalDate?>() }
    val today = LocalDate.now()

    LaunchedEffect(recurrences.map { it.id to it.updatedAt }) {
        recurrences.forEach { nextDates[it.id] = nextOccurrence(it) }
    }

    val shown = recurrences.filter { rule ->
        val ended = rule.endDate?.let(LocalDate::parse)?.isBefore(today) == true
        when (filter) {
            RecurrenceFilter.ACTIVE -> rule.enabled && !ended
            RecurrenceFilter.EXPIRED -> ended || !rule.enabled
            RecurrenceFilter.ALL -> true
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Recurring transactions", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(
                    RecurrenceFilter.ACTIVE to "Active",
                    RecurrenceFilter.EXPIRED to "Expired",
                    RecurrenceFilter.ALL to "All",
                ).forEach { (value, label) ->
                    FilterChip(selected = filter == value, onClick = { filter = value }, label = { Text(label) }, modifier = Modifier.weight(1f))
                }
            }
        }
        items(shown, key = { it.id }) { rule ->
            Card(Modifier.fillMaxWidth().clickable { onEdit(rule) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(40.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(rule.title.firstOrNull()?.uppercase() ?: "€", fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        val field = SoldiFacet(SoldiFacetKey(SoldiFacetKind.RECURRENCE, rule.id), rule.title)
                        SoldiFieldValue(rule.title, field, onFacet, style = MaterialTheme.typography.titleSmall)
                        HubRecordTags(HubEntityRef("soldi", "recurrence", rule.id))
                        val amountText = if (rule.kind == "TRANSFER" && rule.targetAmount != null) {
                            "${money(BigDecimal(rule.amount), rule.currency)} → ${rule.targetAmount}"
                        } else money(BigDecimal(rule.amount), rule.currency)
                        Text("$amountText · ${recurrenceScheduleLabel(rule)}", style = MaterialTheme.typography.bodySmall)
                        nextDates[rule.id]?.let { date ->
                            Text("Next: ${HubTimeFormat.localDate(date, "dd/MM/yyyy")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { amountEdit = rule to date }, contentPadding = PaddingValues(0.dp)) { Text("Edit next amount") }
                        }
                    }
                    Switch(rule.enabled, { onToggle(rule, it) })
                }
            }
        }
        if (shown.isEmpty()) item { Text("No recurrence in this section.") }
        item { Spacer(Modifier.height(80.dp)) }
    }

    amountEdit?.let { (rule, date) ->
        RecurrenceAmountDialogV2(
            rule = rule,
            date = date,
            onDismiss = { amountEdit = null },
            onSave = { amount, targetAmount, scope ->
                onChangeNextAmount(rule, date, amount, targetAmount, scope)
                amountEdit = null
            },
        )
    }
}

@Composable
private fun RecurrenceAmountDialogV2(
    rule: FinanceRecurrence,
    date: LocalDate,
    onDismiss: () -> Unit,
    onSave: (String, String?, RecurrenceEditScope) -> Unit,
) {
    var amount by remember(rule.id, date) { mutableStateOf(BigDecimal(rule.amount).abs().stripTrailingZeros().toPlainString()) }
    var targetAmount by remember(rule.id, date) { mutableStateOf(rule.targetAmount.orEmpty()) }
    var scope by remember { mutableStateOf(RecurrenceEditScope.ONLY_THIS) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Amount") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Occurrence ${HubTimeFormat.localDate(date, "dd/MM/yyyy")}")
                OutlinedTextField(amount, { amount = it }, label = { Text(if (rule.kind == "TRANSFER") "Amount to be drawn" else "Amount") }, singleLine = true)
                if (rule.kind == "TRANSFER") {
                    OutlinedTextField(targetAmount, { targetAmount = it }, label = { Text("Amount to be received") }, singleLine = true)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(scope == RecurrenceEditScope.ONLY_THIS, { scope = RecurrenceEditScope.ONLY_THIS })
                    Text("Just this one")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(scope == RecurrenceEditScope.THIS_AND_FOLLOWING, { scope = RecurrenceEditScope.THIS_AND_FOLLOWING })
                    Text("This and all subsequent")
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(amount, targetAmount.takeIf { rule.kind == "TRANSFER" }, scope) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
