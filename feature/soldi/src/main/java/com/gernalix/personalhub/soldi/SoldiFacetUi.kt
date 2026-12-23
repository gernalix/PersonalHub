package com.gernalix.personalhub.soldi

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceLineItem
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.core.ui.HubInputDialog
import com.gernalix.personalhub.core.ui.HubFieldGroup
import com.gernalix.personalhub.core.ui.HubFieldFlow
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.core.database.DatabaseProfiles
import androidx.compose.ui.platform.LocalContext

private val LocalSoldiIndex = compositionLocalOf<SoldiFacetIndex?> { null }

@Composable
internal fun SoldiValueHost(index: SoldiFacetIndex, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSoldiIndex provides index) {
        HubValueHost(revision = index, load = {
            index.ledger.forEach { row -> record(row) }
            index.transactions.values.asSequence().flatten().mapNotNull { field ->
                val kind = when (field.key.kind) {
                    SoldiFacetKind.CARD -> "card"
                    SoldiFacetKind.ACCOUNT -> "account"
                    SoldiFacetKind.RECURRENCE -> "recurrence"
                    SoldiFacetKind.MACRO -> "macro"
                    else -> return@mapNotNull null
                }
                HubEntityRef("soldi", kind, field.key.identity) to field.label
            }.distinctBy { it.first }.forEach { (ref, title) ->
                if (ref.entityKind == "card") request(ref)
                else record(HubValueRecord(ref, title, destination = null))
            }
            index.products.forEach { (id, fields) ->
                fields.firstOrNull { it.key.kind == SoldiFacetKind.PRODUCT }?.let {
                    record(HubValueRecord(HubEntityRef("soldi", "line_item", id), it.label))
                }
            }
            index.targets.values.forEach { targets -> targets.forEach(::request) }
        }, content = content)
    }
}

@Composable
internal fun soldiAction(field: SoldiFacet?, open: (SoldiFacet) -> Unit): (() -> Unit)? {
    if (field == null) return null
    val index = LocalSoldiIndex.current ?: return null
    val links = LocalHubValues.current.index
    if (field.key !in index.repeatedKeys &&
        index.targets[field.key].orEmpty().none { target ->
            links.matches(HubValueKey.Entity(target)).any { it.ref.moduleId != "soldi" } ||
                links.matches(HubValueKey.Entity(target)).size >= 2
        }) return null
    return { open(field) }
}

@Composable
private fun facetLabel(facet: SoldiFacet): String = when {
    facet.key.kind == SoldiFacetKind.TAG -> "#${facet.label.removePrefix("#")}"
    facet.key.path == null -> "${stringResource(facet.key.kind.labelRes)}: ${facet.label}"
    else -> "${facet.key.path}: ${facet.label}"
}

/** Field values use the common accent/underline convention; only personal tags use chips. */
@Composable
internal fun SoldiFieldValue(value: String, facet: SoldiFacet?, onFacet: (SoldiFacet) -> Unit,
    modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyMedium, maxLines: Int = Int.MAX_VALUE,
    normalColor: Color = LocalContentColor.current, normalDecoration: TextDecoration = TextDecoration.None) {
    HubLinkedText(value, soldiAction(facet, onFacet), modifier, style, normalColor, maxLines, normalDecoration)
}

private val primaryFields = listOf(SoldiFacetKind.CATEGORY, SoldiFacetKind.ACCOUNT, SoldiFacetKind.CARD)
private val summaryFields = primaryFields + listOf(SoldiFacetKind.MERCHANT, SoldiFacetKind.TAG)

internal fun List<SoldiFacet>.additionalFields() = filterNot { it.key.kind in summaryFields }

@Composable
private fun PersonalTags(tags: List<SoldiFacet>, onFacet: (SoldiFacet) -> Unit) {
    if (tags.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        tags.distinctBy { it.key }.forEach { tag ->
            val open = soldiAction(tag, onFacet)
            if (open != null) HubPersonalTag(tag.label, open)
            else Text(tag.label.trimStart('#'), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Keep short card labels intact, even when the account name or the user's font is large. */
@Composable
internal fun SoldiPurchaseSummary(
    row: TransactionView, fields: List<SoldiFacet>, onFacet: (SoldiFacet) -> Unit,
    modifier: Modifier = Modifier, fallback: String = "", trailing: (@Composable () -> Unit)? = null,
) {
    val type = MaterialTheme.typography
    fun field(kind: SoldiFacetKind) = fields.firstOrNull { it.key.kind == kind }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                SoldiFieldValue(row.title, field(SoldiFacetKind.MERCHANT), onFacet,
                    modifier = Modifier.padding(end = 8.dp), style = type.titleMedium.copy(fontWeight = FontWeight.Bold))
                val amount = java.math.BigDecimal(row.value.amount)
                Text(money(amount, row.value.currency), maxLines = 1,
                    style = type.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = amountColor(amount))
            }
            trailing?.invoke()
        }
        val visible = primaryFields.mapNotNull(::field)
        if (visible.isNotEmpty()) HubFieldFlow(Modifier.fillMaxWidth()) {
            visible.forEach { value ->
                val role = value.key.kind.role()
                HubFieldGroup(role, stringResource(value.key.kind.labelRes)) {
                    SoldiFieldValue(value.label, value, onFacet, style = type.bodyMedium, maxLines = 1)
                }
            }
        } else if (fallback.isNotBlank()) Text(fallback, style = type.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        PersonalTags(fields.filter { it.key.kind == SoldiFacetKind.TAG }, onFacet)
    }
}

@Composable
internal fun SoldiProductSummary(
    item: FinanceLineItem, currency: String, fields: List<SoldiFacet>, onFacet: (SoldiFacet) -> Unit,
) {
    val product = fields.firstOrNull { it.key.kind == SoldiFacetKind.PRODUCT }
    HubFieldFlow(Modifier.fillMaxWidth()) {
        HubFieldGroup(HubFieldRole.Product, stringResource(R.string.soldi_facet_product)) {
            SoldiFieldValue(product?.label ?: item.name, product, onFacet, style = MaterialTheme.typography.titleSmall, maxLines = 1)
        }
        val count = item.quantity.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: item.quantity
        val price = item.unitPrice.toBigDecimalOrNull()?.let { money(it, currency) } ?: item.unitPrice
        val quantity = fields.firstOrNull { it.key.kind == SoldiFacetKind.QUANTITY }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SoldiFieldValue(count, quantity, onFacet, maxLines = 1)
            Text(" × $price", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        }
    }
    HubRecordTags(HubEntityRef("soldi", "line_item", item.uuid))
}

private fun SoldiFacetKind.role(): HubFieldRole? = when (this) {
    SoldiFacetKind.CARD -> HubFieldRole.Card
    SoldiFacetKind.ACCOUNT, SoldiFacetKind.BANK -> HubFieldRole.Account
    SoldiFacetKind.CATEGORY -> HubFieldRole.Category
    SoldiFacetKind.PERSON -> HubFieldRole.Person
    SoldiFacetKind.PLACE -> HubFieldRole.Place
    SoldiFacetKind.PRODUCT -> HubFieldRole.Product
    SoldiFacetKind.QUANTITY -> HubFieldRole.Measure
    SoldiFacetKind.CURRENCY -> HubFieldRole.Currency
    SoldiFacetKind.MACRO -> HubFieldRole.Macro
    SoldiFacetKind.CHAIN -> HubFieldRole.Chain
    SoldiFacetKind.STATUS -> HubFieldRole.Status
    else -> null
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SoldiFacetValues(facets: List<SoldiFacet>, onFacet: (SoldiFacet) -> Unit, maxVisible: Int = 3) {
    if (facets.isEmpty()) return
    var browse by remember { mutableStateOf(false) }
    val distinct = facets.distinctBy { it.key }
    val fields = distinct.filter { it.key.kind != SoldiFacetKind.TAG }
    val tags = distinct.filter { it.key.kind == SoldiFacetKind.TAG }
    val visible = fields.take(maxVisible)
    HubFieldFlow {
        visible.forEach { facet ->
            val role = facet.key.kind.role()
            val label = facet.key.path ?: stringResource(facet.key.kind.labelRes)
            if (role != null) HubFieldGroup(role, label) {
                SoldiFieldValue(facet.label, facet, onFacet, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            } else Column {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SoldiFieldValue(facet.label, facet, onFacet, maxLines = 2)
            }
        }
        if (fields.size > visible.size) TextButton(onClick = { browse = true }, contentPadding = PaddingValues(0.dp)) {
            Text("+${fields.size - visible.size}")
        }
    }
    PersonalTags(tags, onFacet)
    if (browse) SoldiFacetBrowser(distinct, onSelect = { browse = false; onFacet(it) }, onDismiss = { browse = false })
}

@Composable
internal fun SoldiFacetBrowser(facets: List<SoldiFacet>, onSelect: (SoldiFacet) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    HubInputDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.soldi_facet_browse), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.banking_data_close)) }
                }
                com.gernalix.personalhub.core.ui.HubSearchField(value = query, onValueChange = { query = it },
                    label = stringResource(R.string.soldi_facet_find), modifier = Modifier.fillMaxWidth(), singleLine = true)
                LazyColumn {
                    items(facets.filter { query.isBlank() || it.label.contains(query, true) || (it.key.kind == SoldiFacetKind.CURRENCY && it.key.identity.contains(query, true)) || it.key.kind.name.contains(query, true) || it.key.path?.contains(query, true) == true }) { facet ->
                        if (facet.key.kind == SoldiFacetKind.TAG) SoldiFacetValues(listOf(facet), onSelect)
                        else ListItem(
                            overlineContent = { Text(facet.key.path ?: stringResource(facet.key.kind.labelRes)) },
                            headlineContent = { SoldiFieldValue(facet.label, facet, onSelect) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
internal fun SoldiFacetResults(
    facet: SoldiFacet, index: SoldiFacetIndex, rows: List<TransactionView>, archive: BankingArchiveData,
    onOpenTransaction: (TransactionView) -> Unit, onSelectFacet: (SoldiFacet) -> Unit, onDismiss: () -> Unit,
) {
    val links = LocalHubValues.current.index
    val context = LocalContext.current
    val profile = remember(context) { DatabaseProfiles.activeProfileId(context) }
    val related = remember(links, facet.key, index) {
        index.targets[facet.key].orEmpty().flatMap { links.matches(HubValueKey.Entity(it)) }.distinctBy { it.ref }
    }
    val sections = remember(facet.key) { HubResultSections() }
    val otherModules = remember(related) { related.filter { it.ref.moduleId != "soldi" }.groupBy { it.groupModule } }
    val linkedTransactions = remember(related) {
        related.mapNotNull { it.ref.takeIf { ref -> ref.moduleId == "soldi" && ref.entityKind == "transaction" }?.canonicalId }.toSet()
    }
    val matching = remember(facet.key, index, rows, linkedTransactions) {
        rows.filter { it.value.uuid in linkedTransactions || index.matches(it, facet.key) }.sortedByDescending { it.value.occurredAt }
    }
    val matchingProducts = remember(matching, index, facet.key, linkedTransactions) {
        matching.flatMap { row ->
            val products = if (row.value.uuid in linkedTransactions) row.lineItems else index.matchingProducts(row, facet.key)
            products.map { row to it }
        }
    }
    val bank = remember(index, facet.key, archive) { index.matchingBankMovements(facet.key).mapNotNull { id -> archive.transactions[id]?.let { id to it } } }
    HubInputDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(facetLabel(facet), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.banking_data_close)) }
                }
                Text(stringResource(R.string.soldi_facet_results, matching.size, matchingProducts.size, bank.size))
                if (links.incomplete) Text(stringResource(com.gernalix.personalhub.core.hubcontext.R.string.hub_value_partial))
                if (otherModules.isEmpty() && matching.isEmpty() && matchingProducts.isEmpty() && bank.isEmpty()) Text(stringResource(R.string.soldi_facet_empty))
                LazyColumn(Modifier.fillMaxSize(), state = sections.listState, contentPadding = PaddingValues(bottom = 16.dp)) {
                    otherModules.forEach { (module, records) ->
                        hubValueGroup(sections, module, records, profile, dismiss = onDismiss)
                    }
                    hubResultRows(sections, "soldi.transactions", matching, R.string.soldi_facet_transactions,
                        key = { it.value.uuid }) { row ->
                        val fields = index.transactions[row.value.uuid].orEmpty()
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                            SoldiPurchaseSummary(row, fields, onSelectFacet)
                            ResultFooter(row, fields.additionalFields(), onSelectFacet) { onDismiss(); onOpenTransaction(row) }
                        }
                    }
                    hubResultRows(sections, "soldi.products", matchingProducts, R.string.soldi_facet_products,
                        key = { it.second.uuid }) { (row, item) ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                            SoldiProductSummary(item, row.value.currency, index.products[item.uuid].orEmpty(), onSelectFacet)
                            SoldiFieldValue(row.title, index.forTransaction(row).firstOrNull { it.key.kind == SoldiFacetKind.MERCHANT }, onSelectFacet)
                            ResultFooter(row, emptyList(), onSelectFacet) { onDismiss(); onOpenTransaction(row) }
                        }
                    }
                    hubResultRows(sections, "soldi.bank", bank, R.string.soldi_facet_bank_movements,
                        key = { it.first }) { (id, metadata) ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                            val fields = index.bankMovements[id].orEmpty()
                            SoldiFacetValues(fields, onSelectFacet, maxVisible = 5)
                            BankingMetadata(metadata, onSelectFacet, showCard = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultFooter(
    row: TransactionView, extra: List<SoldiFacet>, onFacet: (SoldiFacet) -> Unit, open: () -> Unit,
) {
    var expanded by remember(row.value.uuid) { mutableStateOf(false) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(formatDateTime(row.value.occurredAt), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = open) { Text(stringResource(R.string.soldi_facet_edit)) }
        if (extra.isNotEmpty()) com.gernalix.personalhub.core.ui.HubDisclosure(expanded,
            stringResource(if (expanded) R.string.soldi_less else R.string.soldi_more)) { expanded = !expanded }
    }
    if (expanded) {
        SoldiFacetValues(extra, onFacet, maxVisible = 5)
        PurchaseTime(row)
    }
}

@Composable
internal fun PurchaseTime(row: TransactionView) {
    val index = LocalHubValues.current.index
    val owner = HubEntityRef("soldi", "transaction", row.value.uuid)
    HubValueDetails(index.fields(owner).filter { it.field.startsWith("calendar.") })
}
