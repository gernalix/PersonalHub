package com.gernalix.personalhub.soldi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.core.ui.photo.HubSquarePhotoThumbnail
import com.gernalix.personalhub.core.hubcontext.HubRecordTags
import com.gernalix.personalhub.core.hubcontext.HubValueText
import com.gernalix.personalhub.core.hubcontext.hubDay
import com.gernalix.personalhub.core.hubcontext.LocalHubValues
import com.gernalix.personalhub.contracts.database.HubEntityRef
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

private sealed interface LedgerEntry {
    val date: LocalDate
    val key: String
}

private data class RowEntry(val row: TransactionView) : LedgerEntry {
    override val date: LocalDate = localDate(row.value.occurredAt)
    override val key: String = "row:${row.value.id}"
}

private data class TransferEntry(
    val transfer: FinanceTransfer,
    val source: TransactionView,
    val target: TransactionView,
) : LedgerEntry {
    override val date: LocalDate = localDate(source.value.occurredAt)
    override val key: String = "transfer:${transfer.id}"
}

private data class MacroEntry(
    val macro: FinanceMacro,
    val children: List<TransactionView>,
) : LedgerEntry {
    override val date: LocalDate = localDate(macro.occurredAt)
    override val key: String = "macro:${macro.id}"
}

@Composable
internal fun TransactionsScreenV2(
    month: YearMonth,
    onMonth: (YearMonth) -> Unit,
    accounts: List<FinanceAccount>,
    rows: List<TransactionView>,
    transfers: List<FinanceTransfer>,
    macros: List<FinanceMacro>,
    tagsByTransaction: Map<Long, List<String>>,
    photoByTransaction: Map<Long, FinanceAttachment>,
    photosByProduct: Map<String, FinanceAttachment>,
    options: ViewOptions,
    onEdit: (TransactionView) -> Unit,
    onEditTransfer: (FinanceTransfer, TransactionView, TransactionView) -> Unit,
    onNewExpense: () -> Unit,
    onNewIncome: () -> Unit,
    onNewTransfer: () -> Unit,
    onCreateSinceWhen: (TransactionView) -> Unit = {},
    bankingMetadata: Map<String, BankingTransactionMetadata> = emptyMap(),
    facetIndex: SoldiFacetIndex = SoldiFacetIndex(),
    onFacet: (SoldiFacet) -> Unit = {},
    onBrowseFacets: () -> Unit = {},
) {
    val logicalEntries = remember(month, rows, transfers, macros, options.hideFuture) {
        buildLedgerEntries(month, rows, transfers, macros, options.hideFuture)
    }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val accountMap = remember(accounts) { accounts.associateBy { it.id } }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        MonthHeader(month, onMonth)
        TextButton(onClick = onBrowseFacets) { Text(androidx.compose.ui.res.stringResource(R.string.soldi_facet_browse)) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AssistChip(onClick = onNewExpense, label = { Text("Expense") })
            AssistChip(onClick = onNewIncome, label = { Text("Income") })
            AssistChip(onClick = onNewTransfer, label = { Text("Transfer") })
        }
        Spacer(Modifier.height(4.dp))
        if (logicalEntries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No transactions") }
        } else if (options.groupByDay) {
            val groups = logicalEntries.groupBy { it.date }.toSortedMap(compareByDescending { it })
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                groups.forEach { (date, entries) ->
                    item(key = "day:$date") {
                        DayGroupCardV2(
                            date = date,
                            entries = entries,
                            allRows = rows,
                            accountMap = accountMap,
                            tagsByTransaction = tagsByTransaction,
                            photoByTransaction = photoByTransaction,
                            photosByProduct = photosByProduct,
                            showBalance = options.dailyBalance,
                            expanded = expanded,
                            onEdit = onEdit,
                            onEditTransfer = onEditTransfer,
                            onCreateSinceWhen = onCreateSinceWhen,
                            bankingMetadata = bankingMetadata,
                            facetIndex = facetIndex,
                            onFacet = onFacet,
                        )
                    }
                }
                item { Spacer(Modifier.height(80.dp)) }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(logicalEntries, key = { it.key }) { entry ->
                    Card(Modifier.fillMaxWidth()) {
                        LedgerEntryContent(
                            entry = entry,
                            accountMap = accountMap,
                            tagsByTransaction = tagsByTransaction,
                            photoByTransaction = photoByTransaction,
                            photosByProduct = photosByProduct,
                            expanded = expanded,
                            onEdit = onEdit,
                            onEditTransfer = onEditTransfer,
                            onCreateSinceWhen = onCreateSinceWhen,
                            bankingMetadata = bankingMetadata,
                            facetIndex = facetIndex,
                            onFacet = onFacet,
                        )
                    }
                }
                item { Spacer(Modifier.height(80.dp)) }
            }
        }
    }
}

private fun buildLedgerEntries(
    month: YearMonth,
    rows: List<TransactionView>,
    transfers: List<FinanceTransfer>,
    macros: List<FinanceMacro>,
    hideFuture: Boolean,
): List<LedgerEntry> {
    val now = Instant.now()
    val monthRows = rows.filter { row ->
        YearMonth.from(localDate(row.value.occurredAt)) == month &&
            (!hideFuture || row.value.occurredAt <= now.toEpochMilli())
    }
    val rowMap = rows.associateBy { it.value.id }
    val transferMap = buildMap<Long, FinanceTransfer> {
        transfers.forEach { transfer ->
            put(transfer.sourceTransactionId, transfer)
            put(transfer.targetTransactionId, transfer)
        }
    }
    val macroMap = macros.associateBy { it.id }

    val result = mutableListOf<LedgerEntry>()
    val handledTransfers = mutableSetOf<String>()
    val handledMacros = mutableSetOf<String>()

    monthRows.forEach { row ->
        row.value.macroId?.let { macroId ->
            if (macroId !in handledMacros) {
                val allChildren = monthRows.filter { it.value.macroId == macroId }
                val macro = macroMap[macroId]
                if (macro != null) result += MacroEntry(macro, allChildren)
                handledMacros += macroId
            }
            return@forEach
        }

        val transfer = transferMap[row.value.id]
        if (transfer != null) {
            if (transfer.id !in handledTransfers) {
                val source = rowMap[transfer.sourceTransactionId]
                val target = rowMap[transfer.targetTransactionId]
                if (source != null && target != null) {
                    if (YearMonth.from(localDate(source.value.occurredAt)) == month) result += TransferEntry(transfer, source, target)
                }
                handledTransfers += transfer.id
            }
            return@forEach
        }

        result += RowEntry(row)
    }
    // Preserve the DAO's occurredAt/id order within a day; string keys misorder row:10 after row:9.
    return result.sortedByDescending { it.date }
}

@Composable
private fun DayGroupCardV2(
    date: LocalDate,
    entries: List<LedgerEntry>,
    allRows: List<TransactionView>,
    accountMap: Map<String, FinanceAccount>,
    tagsByTransaction: Map<Long, List<String>>,
    photoByTransaction: Map<Long, FinanceAttachment>,
    photosByProduct: Map<String, FinanceAttachment>,
    showBalance: Boolean,
    expanded: MutableMap<String, Boolean>,
    onEdit: (TransactionView) -> Unit,
    onEditTransfer: (FinanceTransfer, TransactionView, TransactionView) -> Unit,
    onCreateSinceWhen: (TransactionView) -> Unit,
    bankingMetadata: Map<String, BankingTransactionMetadata>,
    facetIndex: SoldiFacetIndex,
    onFacet: (SoldiFacet) -> Unit,
) {
    val rawDayRows = allRows.filter { localDate(it.value.occurredAt) == date }
    val dayTotals = rawDayRows.groupBy { it.value.currency }.mapValues { (_, list) ->
        list.fold(BigDecimal.ZERO) { sum, row -> sum + BigDecimal(row.value.amount) }
    }
    val end = date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().minusMillis(1)
    val balances = FinanceCapsule.totals(accountMap.values.toList(), allRows.map { it.value }, end)

    val locale = Locale.ENGLISH
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        HubValueText(date.dayOfMonth.toString(), hubDay(date),
                            style = LocalTextStyle.current.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold))
                        Text(date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale), fontSize = 10.sp)
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    val weekday = rawDayRows.firstOrNull()?.let {
                        LocalHubValues.current.index.field(HubEntityRef("soldi","transaction",it.value.uuid), "calendar.weekday")
                    }
                    HubValueText(date.dayOfWeek.getDisplayName(TextStyle.FULL, locale), weekday,
                        style = LocalTextStyle.current.copy(fontWeight = FontWeight.SemiBold))
                    if (showBalance) {
                        Text(
                            balances.entries.joinToString(" · ") { compactMoney(it.value, it.key) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    dayTotals.forEach { (currency, amount) ->
                        Text(money(amount, currency), color = amountColor(amount), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }
            }
            HorizontalDivider()
            entries.forEachIndexed { index, entry ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LedgerEntryContent(entry, accountMap, tagsByTransaction, photoByTransaction, photosByProduct, expanded, onEdit, onEditTransfer, onCreateSinceWhen, bankingMetadata, facetIndex, onFacet)
            }
        }
    }
}

@Composable
private fun LedgerEntryContent(
    entry: LedgerEntry,
    accountMap: Map<String, FinanceAccount>,
    tagsByTransaction: Map<Long, List<String>>,
    photoByTransaction: Map<Long, FinanceAttachment>,
    photosByProduct: Map<String, FinanceAttachment>,
    expanded: MutableMap<String, Boolean>,
    onEdit: (TransactionView) -> Unit,
    onEditTransfer: (FinanceTransfer, TransactionView, TransactionView) -> Unit,
    onCreateSinceWhen: (TransactionView) -> Unit,
    bankingMetadata: Map<String, BankingTransactionMetadata>,
    facetIndex: SoldiFacetIndex,
    onFacet: (SoldiFacet) -> Unit,
) {
    when (entry) {
        is RowEntry -> {
            val row = entry.row
            val fields = facetIndex.transactions[row.value.uuid].orEmpty()
            val show = expanded[entry.key] == true
            val photo = photoByTransaction[row.value.id]
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (photo != null) {
                    HubSquarePhotoThumbnail(photo.toHubPhoto(LocalContext.current), size = 48.dp)
                    Spacer(Modifier.width(10.dp))
                }
                SoldiPurchaseSummary(row, fields, onFacet, Modifier.weight(1f).clickable { onEdit(row) },
                    fallback = listOfNotNull(row.category.takeIf(String::isNotBlank), accountMap[row.value.accountId]?.accountLabel(),
                        bankingMetadata[row.value.uuid]?.card?.let { cardFacet(it).label }, tagsByTransaction[row.value.id]?.joinToString(" · "))
                        .joinToString(" · ")) {
                    com.gernalix.personalhub.core.ui.HubDisclosure(show, androidx.compose.ui.res.stringResource(if (show) R.string.soldi_hide_products else R.string.soldi_show_products)) {
                        expanded[entry.key] = !show
                    }
                }
            }
            if (show) {
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (row.lineItems.isEmpty()) Text("No detailed product", style = MaterialTheme.typography.bodySmall)
                    row.lineItems.forEach { line ->
                        Row(Modifier.fillMaxWidth().clickable { onEdit(row) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            val photo = photosByProduct[line.uuid]
                            if (photo != null && photo.transactionId == row.value.id) {
                                HubSquarePhotoThumbnail(photo.toHubPhoto(LocalContext.current), size = 40.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                val fields = facetIndex.products[line.uuid].orEmpty()
                                if (fields.isEmpty()) Text("${line.name} · ${line.quantity} × ${money(BigDecimal(line.unitPrice), row.value.currency)}", style = MaterialTheme.typography.bodyMedium)
                                else SoldiProductSummary(line, row.value.currency, fields, onFacet)
                            }
                        }
                    }
                    SoldiFacetValues(fields.additionalFields(), onFacet, maxVisible = 5)
                    PurchaseTime(row)
                    bankingMetadata[row.value.uuid]?.let { BankingMetadata(it, onFacet, showCard = fields.none { v -> v.key.kind == SoldiFacetKind.CARD }) }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { onEdit(row) }) { Text("Edit") }
                        TextButton(onClick = { onCreateSinceWhen(row) }) {
                            Text(androidx.compose.ui.res.stringResource(R.string.since_when_create_counter))
                        }
                    }
                }
            }
        }
        is TransferEntry -> {
            val sourceAmount = BigDecimal(entry.source.value.amount)
            val targetAmount = BigDecimal(entry.target.value.amount)
            val sameCurrency = entry.source.value.currency == entry.target.value.currency
            val title = if (sameCurrency) "Transfer" else "Currency exchange"
            val subtitle = listOfNotNull(
                accountMap[entry.source.value.accountId]?.accountLabel(),
                accountMap[entry.target.value.accountId]?.accountLabel(),
            ).joinToString(" → ")
            TransactionLineV2(
                title = title,
                subtitle = subtitle,
                amount = "${money(sourceAmount, entry.source.value.currency)} → ${money(targetAmount, entry.target.value.currency)}",
                amountValue = BigDecimal.ZERO,
                leading = "⇄",
                neutralAmount = true,
                onClick = { onEditTransfer(entry.transfer, entry.source, entry.target) },
            )
            SoldiFacetValues(facetIndex.forTransaction(entry.source) + facetIndex.forTransaction(entry.target), onFacet)
            bankingMetadata[entry.source.value.uuid]?.let { BankingMetadata(it, onFacet) }
            bankingMetadata[entry.target.value.uuid]?.let { BankingMetadata(it, onFacet) }
        }
        is MacroEntry -> {
            val totalByCurrency = entry.children.groupBy { it.value.currency }.mapValues { (_, rows) ->
                rows.fold(BigDecimal.ZERO) { sum, row -> sum + BigDecimal(row.value.amount) }
            }
            TransactionLineV2(
                title = entry.macro.title,
                subtitle = "${entry.children.size} purchases · tap to expand",
                amount = totalByCurrency.entries.joinToString(" · ") { money(it.value, it.key) },
                amountValue = totalByCurrency.values.fold(BigDecimal.ZERO, BigDecimal::add),
                leading = "▣",
                onClick = { expanded[entry.macro.id] = !(expanded[entry.macro.id] ?: false) },
            )
            HubRecordTags(HubEntityRef("soldi", "macro", entry.macro.id))
            if (expanded[entry.macro.id] == true) {
                entry.children.forEach { child ->
                    Row(
                        Modifier.fillMaxWidth().padding(start = 28.dp).clickable { onEdit(child) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("└", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(4.dp))
                        photoByTransaction[child.value.id]?.let { photo ->
                            HubSquarePhotoThumbnail(photo.toHubPhoto(LocalContext.current), size = 36.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            val fields = facetIndex.transactions[child.value.uuid].orEmpty()
                            SoldiPurchaseSummary(child, fields, onFacet)
                            child.lineItems.forEach { line ->
                                SoldiProductSummary(line, child.value.currency, facetIndex.products[line.uuid].orEmpty(), onFacet)
                            }
                            SoldiFacetValues(fields.additionalFields(), onFacet)
                            PurchaseTime(child)
                            bankingMetadata[child.value.uuid]?.let { BankingMetadata(it, onFacet, showCard = fields.none { v -> v.key.kind == SoldiFacetKind.CARD }) }
                        }
                        TransactionSinceWhenMenu { onCreateSinceWhen(child) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransactionLineV2(
    title: String,
    subtitle: String,
    amount: String,
    amountValue: BigDecimal,
    leading: String,
    neutralAmount: Boolean = false,
    photo: FinanceAttachment? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (photo != null) {
            HubSquarePhotoThumbnail(photo.toHubPhoto(LocalContext.current), size = 48.dp)
        } else {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(34.dp)) {
                Box(contentAlignment = Alignment.Center) { Text(leading, fontWeight = FontWeight.Bold) }
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(amount, color = if (neutralAmount) MaterialTheme.colorScheme.onSurface else amountColor(amountValue),
            style = LocalTextStyle.current.copy(fontWeight = FontWeight.SemiBold, fontSize = 12.sp))

    }
}

@Composable
private fun TransactionSinceWhenMenu(onCreate: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text("⋮") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(androidx.compose.ui.res.stringResource(R.string.since_when_create_counter)) },
                onClick = {
                    expanded = false
                    onCreate()
                },
            )
        }
    }
}
