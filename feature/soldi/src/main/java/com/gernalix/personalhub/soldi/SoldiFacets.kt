package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceLineItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceProduct
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import com.gernalix.personalhub.contracts.database.HubEntityRef
import java.util.Locale
import com.gernalix.personalhub.core.hubcontext.HubValueRecord

internal enum class SoldiFacetKind(val labelRes: Int) {
    ACCOUNT(R.string.soldi_facet_account), CARD(R.string.soldi_facet_card),
    MERCHANT(R.string.soldi_facet_merchant), CHAIN(R.string.soldi_facet_chain),
    CATEGORY(R.string.soldi_facet_category), PERSON(R.string.soldi_facet_person),
    PLACE(R.string.soldi_facet_place), CURRENCY(R.string.soldi_facet_currency),
    PRODUCT(R.string.soldi_facet_product), TAG(R.string.soldi_facet_tag),
    QUANTITY(R.string.soldi_facet_quantity), DIRECTION(R.string.soldi_facet_direction),
    SOURCE(R.string.soldi_facet_source), RECURRENCE(R.string.soldi_facet_recurrence),
    MACRO(R.string.soldi_facet_macro), NOTES(R.string.soldi_facet_notes),
    BANK(R.string.soldi_facet_bank), STATUS(R.string.soldi_facet_status), RAW(R.string.soldi_facet_bank_field),
}

internal data class SoldiFacetKey(val kind: SoldiFacetKind, val identity: String, val path: String? = null) {
    override fun toString(): String = "SoldiFacetKey($kind)"
}
internal data class SoldiFacet(val key: SoldiFacetKey, val label: String) {
    override fun toString(): String = "SoldiFacet(${key.kind})"
}

internal data class SoldiFacetIndex(
    val transactions: Map<String, List<SoldiFacet>> = emptyMap(),
    val products: Map<String, List<SoldiFacet>> = emptyMap(),
    val bankMovements: Map<String, List<SoldiFacet>> = emptyMap(),
    val repeatedKeys: Set<SoldiFacetKey> = emptySet(),
    val targets: Map<SoldiFacetKey, Set<HubEntityRef>> = emptyMap(),
    val ledger: List<HubValueRecord> = emptyList(),
) {
    fun forTransaction(row: TransactionView): List<SoldiFacet> =
        (transactions[row.value.uuid].orEmpty() + row.lineItems.flatMap { products[it.uuid].orEmpty() })
            .distinctBy(SoldiFacet::key)

    fun matchingProducts(row: TransactionView, key: SoldiFacetKey): List<FinanceLineItem> =
        if (transactions[row.value.uuid].orEmpty().any { it.key == key }) row.lineItems
        else row.lineItems.filter { item -> products[item.uuid].orEmpty().any { it.key == key } }

    fun matches(row: TransactionView, key: SoldiFacetKey): Boolean = forTransaction(row).any { it.key == key }

    fun matchingBankMovements(key: SoldiFacetKey): List<String> =
        bankMovements.filterValues { facets -> facets.any { it.key == key } }.keys.toList()

    fun catalog(): List<SoldiFacet> = (transactions.values.flatten() + products.values.flatten() + bankMovements.values.flatten())
        .distinctBy(SoldiFacet::key).sortedBy { it.label.lowercase(Locale.ROOT) }
}

private fun facet(kind: SoldiFacetKind, label: String?, identity: String? = label): SoldiFacet? =
    label?.takeIf { it.isNotBlank() }?.let { text ->
        SoldiFacet(SoldiFacetKey(kind, identity?.takeIf(String::isNotBlank) ?: text), text)
    }

/** Keep the issuer in the ID, never in the compact label adjacent to the account. */
internal fun cardFacet(card: BankCardKey): SoldiFacet =
    SoldiFacet(SoldiFacetKey(SoldiFacetKind.CARD, card.id), "•••• ${card.lastFour}")

private val nonSemanticPath = Regex(
    """(?i)(?:^|[._])(?:id|uuid|iban|bic|identifier|identification|reference|token|key|hash|timestamp|date|time|amount|price|amounts|fee|cost|rate|balance|quantity|number|currency|status|credit_debit_indicator|exchange)(?:$|[._\[])"""
)
private val rawNumber = Regex("""[-+]?[\d\s,.:/-]+""")

private fun rawFields(value: Any?, path: String = ""): List<SoldiFacet> = when (value) {
    is JSONObject -> value.keys().asSequence().flatMap { name -> rawFields(value.opt(name), if (path.isEmpty()) name else "$path.$name").asSequence() }.toList()
    is JSONArray -> (0 until value.length()).flatMap { rawFields(value.opt(it), "$path[]") }
    null, JSONObject.NULL -> emptyList()
    else -> (value as? String)?.trim()?.takeIf {
        it.isNotBlank() && it.length <= 120 && !rawNumber.matches(it) && !nonSemanticPath.containsMatchIn(path) &&
            it.any(Char::isLetter) && !it.contains("://") && !it.contains('@')
    }?.let { text ->
        listOf(SoldiFacet(SoldiFacetKey(SoldiFacetKind.RAW, "${value.javaClass.simpleName}:$text", path), text))
    }.orEmpty()
}

internal fun buildSoldiFacetIndex(
    rows: List<TransactionView>, accounts: List<FinanceAccount>, tags: Map<Long, List<String>>,
    ledgerMetadata: Map<String, BankingTransactionMetadata>, archive: BankingArchiveData,
    state: BankingReconciliationState, products: List<FinanceProduct>,
    macroNames: Map<String, String> = emptyMap(), recurrenceNames: Map<String, String> = emptyMap(),
    personIds: Map<Long, String> = emptyMap(), tagIds: Map<String, String> = emptyMap(),
    categoryIds: Map<String, String> = emptyMap(),
    contextRefs: Map<String, Set<HubEntityRef>> = emptyMap(),
): SoldiFacetIndex {
    val accountMap = accounts.associateBy { it.id }
    val productByName = products.groupBy { it.name.trim().lowercase(Locale.ROOT) }.mapValues { (_, matches) -> matches.singleOrNull() }
    val productById = products.associateBy { it.id }
    val rawByBankMovement = archive.transactions.mapValues { (_, metadata) ->
        metadata.versions.flatMap { version -> rawFields(runCatching { JSONObject(version.payload) }.getOrNull()) }.distinctBy { it.key }
    }
    // Raw provider values qualify when they occur on distinct movements, not repeated snapshots of one movement.
    val repeatedRaw = rawByBankMovement.values.flatten().groupingBy { it.key }.eachCount().filterValues { it > 1 }.keys
    val bankFacets = archive.transactions.mapValues { (id, metadata) ->
        val response = metadata.versions.firstOrNull()
        val raw = response?.let { runCatching { JSONObject(it.payload) }.getOrNull() }
        val accountId = id.substringBefore(':')
        val linkedAccount = state.accountLinks[accountId]?.let(accountMap::get)
        val bank = response?.bank
        val bankAmount = raw?.optJSONObject("transaction_amount")
        val currency = bankAmount?.optString("currency").orEmpty()
        val direction = when (raw?.optString("credit_debit_indicator")) { "DBIT" -> "Expense"; "CRDT" -> "Income"; else -> null }
        val remittance = raw?.opt("remittance_information")
        val merchant = when (remittance) {
            is JSONArray -> (0 until remittance.length()).joinToString(" · ") { remittance.optString(it) }
            is String -> remittance
            else -> raw?.optJSONObject("creditor")?.optString("name")
        }
        buildList {
            addAll(listOfNotNull(facet(SoldiFacetKind.ACCOUNT, linkedAccount?.accountLabel() ?: bank?.let { accountLabel(it, currency) }, linkedAccount?.id ?: accountId),
                metadata.card?.let(::cardFacet), facet(SoldiFacetKind.MERCHANT, merchant), facet(SoldiFacetKind.BANK, bank), currencyFacet(currency),
                facet(SoldiFacetKind.STATUS, raw?.optString("status")), facet(SoldiFacetKind.DIRECTION, direction)))
            addAll(rawByBankMovement[id].orEmpty().filter { it.key in repeatedRaw })
        }.distinctBy { it.key }
    }
    val targets = mutableMapOf<SoldiFacetKey, MutableSet<HubEntityRef>>()
    fun target(field: SoldiFacet?, ref: HubEntityRef) {
        if (field != null && ref.canonicalId.isNotBlank()) targets.getOrPut(field.key) { linkedSetOf() }.add(ref)
    }
    val transactionFields = rows.associate { row ->
        val t = row.value
        val associated = contextRefs[t.uuid].orEmpty()
        val personId = t.personCanonicalId?.takeIf(String::isNotBlank) ?: personIds[t.personId]
            ?: associated.singleOrNull { it.moduleId == "people" && it.entityKind == "person" }?.canonicalId
        val placeId = t.placeId?.takeIf(String::isNotBlank)
            ?: associated.singleOrNull { it.moduleId == "places" && it.entityKind == "place" }?.canonicalId
        // Text fallback may be displayed, but must never merge two namesakes.
        val person = facet(SoldiFacetKind.PERSON, row.person, personId ?: t.personId?.let { "local:$it" } ?: "tx:${t.uuid}")
        val place = facet(SoldiFacetKind.PLACE, row.place, placeId ?: "tx:${t.uuid}")
        if (personId != null) target(person, HubEntityRef("people", "person", personId))
        if (placeId != null) target(place, HubEntityRef("places", "place", placeId))
        val direction = if (BigDecimal(t.amount).signum() < 0) "Expense" else "Income"
        val metadata = ledgerMetadata[t.uuid]
        val linkedBank = metadata?.versions.orEmpty().map { it.bank }.distinct()
        val rawFacets = metadata?.versions.orEmpty().flatMap { rawFields(runCatching { JSONObject(it.payload) }.getOrNull()) }
            .filter { it.key in repeatedRaw }
        t.uuid to buildList {
            addAll(listOfNotNull(facet(SoldiFacetKind.ACCOUNT, accountMap[t.accountId]?.accountLabel(), t.accountId),
                metadata?.card?.let(::cardFacet), facet(SoldiFacetKind.MERCHANT, row.title, t.titleId?.let { "id:$it" }),
                facet(SoldiFacetKind.CHAIN, row.chain, t.chainId?.let { "id:$it" }), facet(SoldiFacetKind.CATEGORY, row.category, categoryIds[row.category]),
                person, place,
                currencyFacet(t.currency), facet(SoldiFacetKind.DIRECTION, direction),
                facet(SoldiFacetKind.SOURCE, if (t.fromReceipt) "Receipt" else "No receipt"),
                facet(SoldiFacetKind.RECURRENCE, t.recurrenceId?.let(recurrenceNames::get), t.recurrenceId),
                facet(SoldiFacetKind.MACRO, t.macroId?.let(macroNames::get), t.macroId), facet(SoldiFacetKind.NOTES, t.notes)))
            tags[t.id].orEmpty().mapNotNullTo(this) { name ->
                val field = facet(SoldiFacetKind.TAG, name, tagIds[name])
                tagIds[name]?.let { target(field, HubEntityRef("tags", "tag", it)) }
                field
            }
            linkedBank.mapNotNullTo(this) { facet(SoldiFacetKind.BANK, it) }
            metadata?.versions.orEmpty().mapNotNullTo(this) { version ->
                facet(SoldiFacetKind.STATUS, runCatching { JSONObject(version.payload).optString("status") }.getOrNull())
            }
            addAll(rawFacets)
        }.distinctBy { it.key }
    }
    val productFields = rows.flatMap { row -> row.lineItems.map { item ->
        val product = item.productId?.let(productById::get) ?: productByName[item.name.trim().lowercase(Locale.ROOT)]
        val field = facet(SoldiFacetKind.PRODUCT, item.name.ifBlank { product?.name.orEmpty() },
            item.productId?.let { "id:$it" } ?: product?.id?.let { "id:$it" } ?: "name:${item.name.trim().lowercase(Locale.ROOT)}")
        target(field, HubEntityRef("soldi", "line_item", item.uuid))
        val quantity = item.quantity.toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it.scale() in -32..32 }
            ?.stripTrailingZeros()?.toPlainString()
        item.uuid to listOfNotNull(field, facet(SoldiFacetKind.QUANTITY, quantity))
    } }.toMap()
    val links = state.acceptedSuggestions + state.matchedTransactions
    val rowsByUuid = rows.associateBy { it.value.uuid }
    val linkedBankFacets = bankFacets.mapValues { (key, fields) ->
        val uuid = links[key] ?: bankingImportUuid(key.substringBefore(':'), key.substringAfter(':'))
        val row = rowsByUuid[uuid]
        (transactionFields[uuid].orEmpty() + fields + row?.lineItems.orEmpty().flatMap { productFields[it.uuid].orEmpty() }).distinctBy { it.key }
    }
    // A reconciled bank movement, its payload versions and its ledger row describe one purchase.
    val first = mutableMapOf<SoldiFacetKey, String>()
    val repeated = mutableSetOf<SoldiFacetKey>()
    fun count(owner: String, fields: List<SoldiFacet>) {
        fields.forEach { if (first.getOrPut(it.key) { owner } != owner) repeated += it.key }
    }
    transactionFields.forEach { (id, fields) -> count("tx:$id", fields) }
    productFields.forEach { (id, fields) -> count("line:$id", fields) }
    bankFacets.forEach { (id, fields) ->
        val uuid = links[id] ?: bankingImportUuid(id.substringBefore(':'), id.substringAfter(':'))
        count(if (uuid in rowsByUuid) "tx:$uuid" else "bank:$id", fields)
    }
    val ledger = rows.map { row ->
        val item = row.value
        HubValueRecord(HubEntityRef("soldi","transaction",item.uuid),
            row.title.ifBlank { item.notes.orEmpty().ifBlank { row.category } },
            "${item.amount} ${currencyLabel(item.currency)}",item.occurredAt)
    }
    return SoldiFacetIndex(transactionFields, productFields, linkedBankFacets, repeated, targets, ledger)
}
