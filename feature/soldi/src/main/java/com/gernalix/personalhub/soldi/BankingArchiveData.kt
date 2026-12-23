package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCard
import org.json.JSONObject
import java.util.UUID

internal data class BankCardKey(val bank: String, val lastFour: String) {
    val id: String get() = UUID.nameUUIDFromBytes("bank-card:$bank:$lastFour".toByteArray(Charsets.UTF_8)).toString()
    val label: String get() = "$bank •••• $lastFour"
    override fun toString(): String = "BankCardKey(redacted)"
}

internal data class BankingArchivedResponse(
    val namespace: String,
    val bank: String,
    val account: String,
    val kind: String,
    val observedAt: String,
    val payload: String,
    val summary: String? = null,
) {
    override fun toString(): String = "BankingArchivedResponse(redacted)"
}

internal data class BankingTransactionMetadata(
    val cards: Set<BankCardKey>,
    val versions: List<BankingArchivedResponse>,
) {
    val card: BankCardKey? get() = cards.singleOrNull()
}

internal data class BankingArchiveData(
    val responses: List<BankingArchivedResponse> = emptyList(),
    val cardAccounts: Map<BankCardKey, Set<String>> = emptyMap(),
    val transactions: Map<String, BankingTransactionMetadata> = emptyMap(),
) {
    fun ledgerMetadata(state: BankingReconciliationState): Map<String, BankingTransactionMetadata> {
        val links = state.acceptedSuggestions + state.matchedTransactions
        return transactions.entries.groupBy { (key, _) ->
            links[key] ?: bankingImportUuid(key.substringBefore(':'), key.substringAfter(':'))
        }.mapValues { (_, entries) ->
            BankingTransactionMetadata(entries.flatMap { it.value.cards }.toSet(), entries.flatMap { it.value.versions })
        }
    }

    /** Project cards from the original observations, reusing an existing locally saved card if unique. */
    fun cards(saved: List<FinanceCard>, state: BankingReconciliationState): List<FinanceCard> =
        saved + cardAccounts.entries.sortedBy { it.key.label }.mapNotNull { (key, accounts) ->
            if (saved.any { it.id == key.id } || saved.count { it.bank.equals(key.bank, ignoreCase = true) && it.lastFour == key.lastFour } == 1) {
                return@mapNotNull null
            }
            FinanceCard(id = key.id, name = key.label, network = "", bank = key.bank,
                accountId = accounts.map(state.accountLinks::get).distinct().singleOrNull(),
                lastFour = key.lastFour, expiry = "", manualStatus = "", number = null)
        }
}

private val cardIssuer = Regex("\\b(card|kort|visa|mastercard|maestro|carta|pan)\\b", RegexOption.IGNORE_CASE)
private val lastFour = Regex("[0-9]{4}")
private val maskedFour = Regex("[*•●xX]{2,}[ -]*([0-9]{4})\\b")

internal fun bankCardKeys(bank: String, raw: JSONObject): Set<BankCardKey> = buildSet {
    if (bank == "Revolut") {
        for (role in listOf("debtor", "creditor")) {
            val ids = raw.optJSONArray("${role}_account_additional_identification") ?: continue
            for (i in 0 until ids.length()) {
                val item = ids.optJSONObject(i) ?: continue
                if (!cardIssuer.containsMatchIn(item.optString("issuer") + " " + item.optString("scheme_name"))) continue
                val value = item.optString("identification")
                val suffix = value.takeIf(lastFour::matches) ?: maskedFour.matchEntire(value)?.groupValues?.get(1)
                if (suffix != null) add(BankCardKey(bank, suffix))
            }
        }
    }
    if (bank == "Lunar") {
        // The provider repeats the masked card suffix in the creditor and remittance text.
        val creditor = raw.optJSONObject("creditor")?.optString("name").orEmpty()
        val remittance = raw.opt("remittance_information")?.toString().orEmpty()
        val creditorSuffixes = maskedFour.findAll(creditor).map { it.groupValues[1] }.toSet()
        val remittanceSuffixes = maskedFour.findAll(remittance).map { it.groupValues[1] }.toSet()
        for (suffix in creditorSuffixes intersect remittanceSuffixes) add(BankCardKey(bank, suffix))
    }
}

internal fun projectBankingArchive(records: List<BankingRawArchiveRecord>): BankingArchiveData {
    val responses = mutableListOf<BankingArchivedResponse>()
    val accounts = mutableMapOf<BankCardKey, MutableSet<String>>()
    val versions = mutableMapOf<String, MutableList<BankingArchivedResponse>>()
    val cards = mutableMapOf<String, MutableSet<BankCardKey>>()
    for (record in records) {
        val envelope = JSONObject(record.json)
        val response = BankingArchivedResponse(record.namespace, envelope.getString("bank"), envelope.getString("account_id"),
            envelope.getString("kind"), envelope.getString("observed_at"), envelope.getString("payload_json"))
        responses += response
        val ids = envelope.optJSONArray("transaction_ids")
        if (response.kind !in listOf("transactions_page", "transaction_details")) continue
        val payload = runCatching { JSONObject(response.payload) }.getOrNull() ?: continue
        val rows = when (response.kind) {
            "transactions_page" -> payload.optJSONArray("transactions") ?: continue
            "transaction_details" -> org.json.JSONArray().put(payload)
            else -> continue
        }
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val found = bankCardKeys(response.bank, row)
            found.forEach { accounts.getOrPut(it) { mutableSetOf() }.add(response.account) }
            val id = ids?.optString(i)?.takeIf { it.matches(Regex("[0-9a-f]{24}")) } ?: continue
            val key = "${response.account}:$id"
            cards.getOrPut(key) { mutableSetOf() }.addAll(found)
            val description = row.optJSONArray("remittance_information")?.let { texts ->
                (0 until texts.length()).mapNotNull { texts.optString(it).takeIf(String::isNotBlank) }.joinToString(" · ")
            } ?: row.optJSONObject("creditor")?.optString("name").orEmpty()
            val amount = row.optJSONObject("transaction_amount")
            val summary = listOf(description, row.optString("booking_date"), amount?.optString("amount").orEmpty(),
                amount?.optString("currency").orEmpty()).filter { it.isNotBlank() && it != "null" }.joinToString(" · ")
            val version = response.copy(namespace = "${response.namespace}:$i", payload = row.toString(2), summary = summary)
            versions.getOrPut(key) { mutableListOf() }.add(version)
        }
    }
    return BankingArchiveData(responses.sortedByDescending { it.observedAt }, accounts,
        versions.mapValues { (key, items) -> BankingTransactionMetadata(cards[key].orEmpty(),
            items.sortedByDescending { it.observedAt }.distinctBy { it.kind to it.payload }) })
}
