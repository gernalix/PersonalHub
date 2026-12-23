package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import java.math.BigDecimal
import java.time.Instant

/** Current bank balances are not ledger transactions or historical balance adjustments. */
internal data class BankingDisplayState(
    val snapshot: BankingSnapshot?,
    val accountLinks: Map<String, String>,
)

internal data class AccountDisplayBalance(
    val amount: BigDecimal?,
    val ledgerAmount: BigDecimal,
    val bankLinked: Boolean,
    val bankType: String? = null,
    val fetchedAt: Instant? = null,
    val stale: Boolean = false,
)

internal fun accountDisplayBalances(
    accounts: List<FinanceAccount>,
    rows: List<FinanceTransaction>,
    banking: BankingDisplayState?,
    now: Instant = Instant.now(),
): Map<String, AccountDisplayBalance> = accounts.associate { account ->
    val ledger = FinanceCapsule.balance(account, rows, now)
    val linkedIds = banking?.accountLinks.orEmpty().filterValues { it == account.id }.keys
    val snapshot = banking?.snapshot
    val result = when {
        banking == null -> AccountDisplayBalance(null, ledger, false)
        linkedIds.isEmpty() -> AccountDisplayBalance(ledger, ledger, false)
        else -> {
            val providerId = linkedIds.singleOrNull()
            val provider = snapshot?.accounts?.singleOrNull { it.id == providerId }
            val candidates = if (snapshot != null && provider != null && account.currency in provider.currencies) {
                snapshot.balances.filter { it.accountId == provider.id && it.currency == account.currency }
            } else emptyList()
            val available = candidates.filter { it.type == "ITAV" }.distinct()
            val booked = candidates.filter { it.type == "ITBD" }.distinct()
            // Do not silently substitute a different balance type when available values conflict.
            val chosen = if (available.isNotEmpty()) available.singleOrNull() else booked.singleOrNull()
            val stale = snapshot == null || !snapshot.cache.complete ||
                bankingCacheIsStale(snapshot.cache, now) || (providerId != null && providerId in snapshot.partialAccounts)
            AccountDisplayBalance(chosen?.amount, ledger, true, chosen?.type, snapshot?.cache?.fetchedAt, stale)
        }
    }
    account.id to result
}

/** A currency total is unknown if any included account in that currency is unknown. */
internal fun currentDisplayTotals(
    accounts: List<FinanceAccount>,
    balances: Map<String, AccountDisplayBalance>,
): Map<String, BigDecimal?> = accounts.filter { it.included }.groupBy { it.currency }.toSortedMap()
    .mapValues { (_, group) ->
        val amounts = group.map { balances[it.id]?.amount }
        if (amounts.any { it == null }) null else amounts.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add)
    }
