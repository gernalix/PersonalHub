package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class BankingDisplayBalancesTest {
    private val now = Instant.parse("2026-10-17T01:00:00Z")
    private val account = FinanceAccount("local-eur", "Bank EUR", "EUR")
    private val provider = BankingAccount("bank-eur", "Bank", listOf("EUR"), listOf("ITAV", "ITBD"))
    private val cache = BankingCacheInfo(now, 0L, false, true, null, null)
    private val links = mapOf(provider.id to account.id)
    private fun balance(type: String, amount: String, currency: String = "EUR", id: String = provider.id) =
        BankingBalance(id, provider.bank, type, BigDecimal(amount), currency, LocalDate.of(2026, 10, 16), null)
    private fun state(vararg balances: BankingBalance, info: BankingCacheInfo = cache, partial: Set<String> = emptySet()) =
        BankingDisplayState(BankingSnapshot(listOf(provider), balances.toList(), emptyList(), info, partial), links)
    private fun resolve(state: BankingDisplayState?) =
        accountDisplayBalances(listOf(account), emptyList(), state, now).getValue(account.id)

    @Test fun availableOnlyIsDisplayedEvenWithZeroLedgerAndPreviousReferenceDate() {
        val result = resolve(state(balance("ITAV", "42.17")))
        assertEquals(BigDecimal("42.17"), result.amount)
        assertEquals(BigDecimal.ZERO, result.ledgerAmount)
        assertEquals("ITAV", result.bankType)
        assertEquals(now, result.fetchedAt)
        assertFalse(result.stale)
    }

    @Test fun prefersAvailableWithoutDoubleCountingAndFallsBackToBooked() {
        assertEquals(BigDecimal("42.17"), resolve(state(balance("ITAV", "42.17"), balance("ITBD", "50.00"))).amount)
        val booked = resolve(state(balance("ITBD", "50.00")))
        assertEquals(BigDecimal("50.00"), booked.amount)
        assertEquals("ITBD", booked.bankType)
    }

    @Test fun missingOrAmbiguousBankDataNeverBecomesLedgerZero() {
        assertNull(resolve(null).amount)
        assertNull(resolve(BankingDisplayState(null, links)).amount)
        assertNull(resolve(state(balance("ITAV", "42.17", "USD"))).amount)
        assertNull(resolve(state(balance("ITAV", "42.17", id = "other-bank"))).amount)
        assertNull(resolve(state(balance("ITAV", "42.17"), balance("ITAV", "12.00"), balance("ITBD", "50.00"))).amount)
        assertEquals(BigDecimal.ZERO, resolve(state(balance("ITAV", "0"))).amount)
    }

    @Test fun staleAndPartialLastKnownBalanceIsExplicit() {
        val stale = resolve(state(balance("ITAV", "42.17"), info = cache.copy(stale = true)))
        assertEquals(BigDecimal("42.17"), stale.amount)
        assertTrue(stale.stale)
        assertTrue(resolve(state(balance("ITAV", "42.17"), partial = setOf(provider.id))).stale)
        assertTrue(resolve(state(balance("ITAV", "42.17"), info = cache.copy(complete = false))).stale)
    }

    @Test fun currencyTotalsUseBankAndManualLedgerButNeverPartialSums() {
        val manual = FinanceAccount("cash", "Cash", "EUR", openingBalance = "8.00")
        val excluded = FinanceAccount("excluded", "Excluded", "EUR", openingBalance = "999", included = false)
        val usd = FinanceAccount("usd", "Cash USD", "USD", openingBalance = "3")
        val accounts = listOf(account, manual, excluded, usd)
        val good = accountDisplayBalances(accounts, emptyList(), state(balance("ITAV", "42.17")), now)
        assertEquals(BigDecimal("50.17"), currentDisplayTotals(accounts, good)["EUR"])
        assertEquals(BigDecimal("3"), currentDisplayTotals(accounts, good)["USD"])
        val missing = accountDisplayBalances(accounts, emptyList(), BankingDisplayState(null, links), now)
        assertNull(currentDisplayTotals(accounts, missing)["EUR"])
        assertEquals(BigDecimal("3"), currentDisplayTotals(accounts, missing)["USD"])
    }
}
