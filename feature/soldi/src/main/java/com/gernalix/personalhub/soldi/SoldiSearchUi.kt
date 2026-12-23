package com.gernalix.personalhub.soldi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAttachment
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceOwnedItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinancePhotoSearchEntry
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import com.gernalix.personalhub.core.ui.photo.HubPhotoGrid
import com.gernalix.personalhub.core.ui.photo.HubPhotoGridItem
import com.gernalix.personalhub.core.ui.photo.HubSquarePhotoThumbnail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class SoldiSearchMode {
    SEARCH, PHOTOS, OBJECT;

    fun usesTextQuery(query: String): Boolean = this != OBJECT && query.isNotBlank()
}

internal class FinanceSearchQuery(query: String) {
    val normalized = query.trim().lowercase(Locale.ROOT)
    private val alternatives = normalized.split(Regex("\\s+or\\s+")).map { group ->
        group.split(Regex("\\s+")).filter(String::isNotBlank)
    }

    fun matches(
        row: TransactionView,
        tags: List<String>,
        account: FinanceAccount?,
        attachments: List<FinanceAttachment>,
        photoSearchEntries: List<FinancePhotoSearchEntry> = emptyList(),
        ownedItems: List<FinanceOwnedItem> = emptyList(),
    ): Boolean {
        if (normalized.isEmpty()) return true
        val searchable = financeSearchText(row, tags, account, attachments, photoSearchEntries, ownedItems)
        val normalizedTags = tags.map { it.lowercase(Locale.ROOT) }
        return alternatives.any { group ->
            group.all { token ->
                when {
                    token == "untagged" || token == "no:tags" || token == "#none" -> normalizedTags.isEmpty()
                    token.startsWith("-#") -> normalizedTags.none { token.removePrefix("-#") in it }
                    token.startsWith("#") -> normalizedTags.any { token.removePrefix("#") in it }
                    token.startsWith("-") -> token.removePrefix("-").let { it.isNotEmpty() && it !in searchable }
                    else -> token in searchable
                }
            }
        }
    }
}

private fun financeSearchText(
    row: TransactionView,
    tags: List<String>,
    account: FinanceAccount?,
    attachments: List<FinanceAttachment>,
    photoSearchEntries: List<FinancePhotoSearchEntry>,
    ownedItems: List<FinanceOwnedItem>,
): String {
    val value = row.value
    return buildList {
        add(row.title)
        add(row.chain.orEmpty())
        add(row.place.orEmpty())
        add(row.person.orEmpty())
        add(account?.name.orEmpty())
        add(account?.currency.orEmpty())
        addAll(tags)

        // Every persisted transaction field participates in search, even when
        // it is intentionally not rendered in the result row.
        add(value.id.toString())
        add(value.accountId)
        add(value.uuid)
        add(value.titleId?.toString().orEmpty())
        addAll(row.lineItems.map { it.name })
        add(value.amount)
        add(value.currency)
        add(value.chainId?.toString().orEmpty())
        add(value.placeId.orEmpty())
        add(value.fromReceipt.toString())
        add(value.notes)
        add(value.occurredAt.toString())
        add(value.createdAt.toString())
        add(value.updatedAt.toString())
        add(value.personId?.toString().orEmpty())
        add(value.macroId.orEmpty())
        add(value.recurrenceId.orEmpty())
        add(value.occurrenceKey.orEmpty())
        add(value.reminderAt?.toString().orEmpty())
        add(row.category)

        add(searchableDate(value.occurredAt))
        value.reminderAt?.let { add(searchableDate(it)) }

        attachments.forEach { attachment ->
            add(attachment.id)
            add(attachment.kind)
            add(attachment.uri)
            add(attachment.title)
            add(attachment.mimeType.orEmpty())
            add(attachment.createdAt.toString())
        }
        photoSearchEntries.forEach { index ->
            add(index.ocrText)
            add(index.labels)
        }
        ownedItems.forEach { item ->
            add(item.uuid)
            add(item.name)
        }
    }.joinToString("\n").lowercase(Locale.ROOT)
}

private val searchableDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd dd/MM/yyyy HH:mm", Locale.ROOT)

private fun searchableDate(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(searchableDateFormatter)

@Composable
internal fun SoldiSearchScreen(
    mode: SoldiSearchMode,
    query: String,
    onQueryChange: (String) -> Unit,
    rows: List<TransactionView>,
    accounts: List<FinanceAccount>,
    tagsByTransaction: Map<Long, List<String>>,
    attachments: List<FinanceAttachment>,
    photoSearchEntries: List<FinancePhotoSearchEntry>,
    ownedItems: List<FinanceOwnedItem>,
    semanticMatches: List<FinanceSemanticMatch>,
    objectMatches: List<FinanceSemanticMatch>,
    onBack: () -> Unit,
    onPhotos: () -> Unit,
    onFindObject: () -> Unit,
    onSearchMode: () -> Unit,
    onOpenTransaction: (TransactionView) -> Unit,
    facetIndex: SoldiFacetIndex = SoldiFacetIndex(),
    onFacet: (SoldiFacet) -> Unit = {},
    onBrowseFacets: () -> Unit = {},
) {
    val accountMap = remember(accounts) { accounts.associateBy { it.id } }
    val attachmentMap = remember(attachments) { attachments.groupBy { it.transactionId } }
    val rowMap = remember(rows) { rows.associateBy { it.value.id } }
    val indexMap = remember(photoSearchEntries) { photoSearchEntries.groupBy { it.transactionId } }
    val ownedMap = remember(ownedItems) { ownedItems.groupBy { it.sourceTransactionId } }
    val semanticByTransaction = remember(semanticMatches) {
        semanticMatches.groupBy { it.transactionId }.mapValues { (_, values) -> values.maxBy { it.score } }
    }

    if (mode == SoldiSearchMode.OBJECT) {
        SoldiObjectMatches(
            matches = objectMatches,
            attachments = attachments.associateBy { it.id },
            rows = rowMap,
            onBack = onSearchMode,
            onFindObject = onFindObject,
            onOpenTransaction = onOpenTransaction,
        )
        return
    }

    val search = remember(query) { FinanceSearchQuery(query) }
    val textMatches = remember(search) {
        mutableStateOf<Set<Long>?>(null)
    }
    LaunchedEffect(textMatches, rows, tagsByTransaction, accountMap, attachmentMap, indexMap, ownedMap) {
        if (search.normalized.isNotEmpty()) {
            textMatches.value = withContext(Dispatchers.Default) {
                buildSet {
                    for (row in rows) {
                        ensureActive()
                        val id = row.value.id
                        val matches = search.matches(
                            row,
                            tagsByTransaction[id].orEmpty(),
                            accountMap[row.value.accountId],
                            attachmentMap[id].orEmpty(),
                            indexMap[id].orEmpty(),
                            ownedMap[id].orEmpty(),
                        )
                        if (matches) add(id)
                    }
                }
            }
        }
    }
    val textMatchIds = textMatches.value
    val matchesAll = search.normalized.isEmpty()
    val loading = !matchesAll && textMatchIds == null

    if (mode == SoldiSearchMode.PHOTOS) {
        val semanticAttachmentIds = remember(semanticMatches) { semanticMatches.mapTo(hashSetOf()) { it.attachmentId } }
        val photoItems = remember(attachments, rowMap, matchesAll, loading, textMatchIds, semanticAttachmentIds) {
            if (loading) emptyList() else attachments
                .asSequence()
                .filter(FinanceAttachment::isDisplayPhoto)
                .mapNotNull { attachment ->
                    val row = rowMap[attachment.transactionId] ?: return@mapNotNull null
                    val direct = matchesAll || textMatchIds?.contains(row.value.id) == true
                    val semantic = !matchesAll && attachment.id in semanticAttachmentIds
                    row.takeIf { direct || semantic }?.let { attachment to it }
                }
                .sortedWith(
                    compareByDescending<Pair<FinanceAttachment, TransactionView>> { it.second.value.occurredAt }
                        .thenByDescending { it.first.createdAt },
                )
                .toList()
        }
        SoldiPhotoOnlyGrid(
            photos = photoItems,
            loading = loading,
            onBack = onSearchMode,
            onFindObject = onFindObject,
            onOpenTransaction = onOpenTransaction,
        )
        return
    }

    val results = remember(rows, matchesAll, loading, textMatchIds, semanticByTransaction) {
        if (loading) emptyList() else rows
            .asSequence()
            .map { row ->
                val direct = matchesAll || textMatchIds?.contains(row.value.id) == true
                Triple(row, direct, semanticByTransaction[row.value.id])
            }
            .filter { (_, direct, semantic) -> direct || semantic != null }
            .sortedWith(
                compareByDescending<Triple<TransactionView, Boolean, FinanceSemanticMatch?>> {
                    (if (it.second) 1f else 0f) + (it.third?.score ?: 0f)
                }.thenByDescending { it.first.value.occurredAt },
            )
            .toList()
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("‹") }
            Text(
                "Search",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onFindObject) { Text("Find Object") }
            TextButton(onClick = onPhotos) { Text("📷") }
        }
        HorizontalDivider()
        TextButton(onClick = onBrowseFacets) { Text(androidx.compose.ui.res.stringResource(R.string.soldi_facet_browse)) }
        com.gernalix.personalhub.core.ui.HubSearchField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            label = "Search in all transactions and photos",
        )
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (results.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No results")
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(results, key = { it.first.value.id }) { result ->
                    val row = result.first
                    val indexes = indexMap[row.value.id].orEmpty()
                    val ocrHit = !matchesAll && indexes.any {
                        search.normalized in it.ocrText.lowercase(Locale.ROOT)
                    }
                    val photo = preferredTransactionPhoto(attachmentMap[row.value.id].orEmpty())
                    SoldiSearchResultRow(
                        row = row,
                        account = accountMap[row.value.accountId],
                        tags = tagsByTransaction[row.value.id].orEmpty(),
                        photo = photo,
                        ownedItems = ownedMap[row.value.id].orEmpty(),
                        semanticScore = result.third?.score,
                        ocrHit = ocrHit,
                        onClick = { onOpenTransaction(row) },
                        index = facetIndex,
                        onFacet = onFacet,
                    )
                    HorizontalDivider()
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun SoldiSearchResultRow(
    row: TransactionView,
    account: FinanceAccount?,
    tags: List<String>,
    photo: FinanceAttachment?,
    ownedItems: List<FinanceOwnedItem>,
    semanticScore: Float?,
    ocrHit: Boolean,
    onClick: () -> Unit,
    index: SoldiFacetIndex,
    onFacet: (SoldiFacet) -> Unit,
) {
    val fields = index.transactions[row.value.uuid].orEmpty()
    val more = fields.additionalFields()
    var expanded by remember(row.value.uuid) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (photo != null) {
            HubSquarePhotoThumbnail(photo.toHubPhoto(LocalContext.current), size = 52.dp)
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            SoldiPurchaseSummary(row, fields, onFacet, fallback =
                listOfNotNull(account?.accountLabel(), row.category.takeIf(String::isNotBlank), tags.joinToString(" · ").ifBlank { null }).joinToString(" · ")) {
                if (more.isNotEmpty() || row.lineItems.isNotEmpty()) com.gernalix.personalhub.core.ui.HubDisclosure(
                    expanded, androidx.compose.ui.res.stringResource(if (expanded) R.string.soldi_less else R.string.soldi_more)
                ) { expanded = !expanded }
            }
            // Owned objects have their own identities. Never join them to receipt lines by name.
            if (ownedItems.isNotEmpty()) Text(ownedItems.joinToString(" · ") { it.name }, style = MaterialTheme.typography.bodySmall)
            if (expanded) {
                row.lineItems.forEach { item ->
                    SoldiProductSummary(item, row.value.currency, index.products[item.uuid].orEmpty(), onFacet)
                }
                SoldiFacetValues(more, onFacet, maxVisible = 5)
                PurchaseTime(row)
            }
            if (ocrHit) {
                Text("Text found in the photo", style = MaterialTheme.typography.bodySmall)
            }
            semanticScore?.let {
                Text(
                    "Visual match " + String.format(Locale.ROOT, "%.2f", it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(formatDateTime(row.value.occurredAt), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

    }
}

@Composable
private fun SoldiPhotoOnlyGrid(
    photos: List<Pair<FinanceAttachment, TransactionView>>,
    loading: Boolean,
    onBack: () -> Unit,
    onFindObject: () -> Unit,
    onOpenTransaction: (TransactionView) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹") }
            Text("Foto", modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            TextButton(onClick = onFindObject) { Text("Find Object") }
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            val context = LocalContext.current
            val items = remember(photos, context) {
                photos.map { (attachment, row) -> HubPhotoGridItem(attachment.toHubPhoto(context), row) }
            }
            HubPhotoGrid(photos = items, onOpenOwner = onOpenTransaction, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun SoldiObjectMatches(
    matches: List<FinanceSemanticMatch>,
    attachments: Map<String, FinanceAttachment>,
    rows: Map<Long, TransactionView>,
    onBack: () -> Unit,
    onFindObject: () -> Unit,
    onOpenTransaction: (TransactionView) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹") }
            Column(Modifier.weight(1f)) {
                Text("Find This Object", fontWeight = FontWeight.SemiBold)
                Text("Possible matches, not certain identifications", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onFindObject) { Text("New photo") }
        }
        HorizontalDivider()
        if (matches.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No candidate similar enough")
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(matches, key = { it.attachmentId }) { match ->
                    val attachment = attachments[match.attachmentId]
                    val row = rows[match.transactionId]
                    if (attachment != null && row != null) {
                        Row(
                            Modifier.fillMaxWidth().clickable { onOpenTransaction(row) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HubSquarePhotoThumbnail(attachment.toHubPhoto(LocalContext.current), size = 56.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.title, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Somiglianza " + String.format(Locale.ROOT, "%.2f", match.score),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
