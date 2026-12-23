package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class BankingReconciliationTest {
    private val fetchedAt = Instant.parse("2026-10-17T12:00:00Z")
    private val bankAccount = BankingAccount("bank-1", "Revolut", listOf("EUR"), listOf("ITBD", "ITAV"))
    private val localAccount = FinanceAccount("ph-1", "Revolut PH", "EUR", openingBalance = "100.00")
    private val linked = BankingReconciliationState(accountLinks = mapOf(bankAccount.id to localAccount.id))

    @Test fun bookedBalanceUsesExactDecimalAndExplainedDifferenceOnly() {
        val snapshot = snapshot(
            bankBalance = "70.00",
            rows = listOf(
                bankTransaction("missing", "-20.00", "BOOK", "Synthetic shop"),
                bankTransaction("pending", "-5.00", "PDNG", "Pending fixture"),
            ),
        )
        val localRows = listOf(localTransaction("existing", "-10.00", "2026-10-16T08:00:00Z"))
        val result = reconcileBanking(snapshot, linked, listOf(localAccount), localRows, fetchedAt)
        val comparison = result.comparisons.single()

        assertEquals(BankingComparisonState.COMPARABLE, comparison.state)
        assertEquals(0, BigDecimal("90.00").compareTo(comparison.phBalance))
        assertEquals(0, BigDecimal("-20.00").compareTo(comparison.difference))
        assertEquals(BankingComparisonCause.MISSING_PH_TRANSACTIONS, comparison.cause)
        assertEquals(1, comparison.pendingCount)
        assertEquals("missing", result.suggestions.single().providerTransactionId)
        assertTrue(validateBankingSuggestion(
            result.suggestions.single(),
            result.suggestions.single().toEditor().draft.copy(amount = "-20.00"),
            snapshot,
            linked,
            listOf(localAccount),
            localRows,
            fetchedAt,
        ))
    }

    @Test fun optionalBalanceDateUsesTheFreshBookedReadingAndPreservesItsProvenance() {
        val base = snapshot(bankBalance = "90.00")
        val missingDate = base.copy(balances = base.balances.map {
            it.copy(referenceDate = null, lastChangedAt = fetchedAt.minusSeconds(3 * 86400L))
        })
        val localRows = listOf(
            localTransaction("existing", "-10", "2026-10-16T08:00:00Z"),
            localTransaction("future", "-50", "2026-10-18T08:00:00Z"),
        )
        val comparison = reconcileBanking(missingDate, linked, listOf(localAccount), localRows, fetchedAt).comparisons.single()
        assertEquals(BankingComparisonState.COMPARABLE, comparison.state)
        assertNull(comparison.balanceReferenceDate)
        assertEquals(fetchedAt, comparison.fetchedAt)
        assertEquals(0, BigDecimal("90.00").compareTo(comparison.phBalance))
        assertEquals(0, comparison.difference!!.signum())
        assertEquals(1, comparison.futurePhCount)
        val dated = reconcileBanking(base, linked, listOf(localAccount), emptyList(), fetchedAt).comparisons.single()
        assertEquals(LocalDate.of(2026, 10, 17), dated.balanceReferenceDate)
    }

    @Test fun absentBalanceDateDoesNotBypassFreshnessCompletenessOrBookedType() {
        val base = snapshot(bankBalance = "100.00").let { value ->
            value.copy(balances = value.balances.map { it.copy(referenceDate = null, lastChangedAt = null) })
        }
        val cases = listOf(
            base.copy(cache = base.cache.copy(stale = true)) to BankingComparisonState.STALE,
            base.copy(cache = base.cache.copy(fetchedAt = null)) to BankingComparisonState.STALE,
            base.copy(cache = base.cache.copy(complete = false)) to BankingComparisonState.INCOMPLETE,
            base.copy(partialAccounts = setOf(bankAccount.id)) to BankingComparisonState.PARTIAL,
            base.copy(balances = base.balances.map { it.copy(type = "ITAV") }) to BankingComparisonState.NO_BOOKED_BALANCE,
        )
        cases.forEach { (value, expected) ->
            assertEquals(expected, reconcileBanking(value, linked, listOf(localAccount), emptyList(), fetchedAt).comparisons.single().state)
        }
        assertEquals(BankingComparisonState.COMPARABLE,
            reconcileBanking(base, linked, listOf(localAccount), emptyList(), fetchedAt).comparisons.single().state)
        for (date in listOf(LocalDate.of(2026, 10, 16), LocalDate.of(2026, 10, 18))) {
            val dated = base.copy(balances = base.balances.map { it.copy(referenceDate = date) })
            assertEquals(BankingComparisonState.REFERENCE_DATE_MISMATCH,
                reconcileBanking(dated, linked, listOf(localAccount), emptyList(), fetchedAt).comparisons.single().state)
        }
    }

    @Test fun stalePartialReferenceCurrencyAndBalanceTypeFailClosed() {
        val base = snapshot(bankBalance = "100.00")
        assertEquals(
            BankingComparisonState.STALE,
            reconcileBanking(base.copy(cache = base.cache.copy(stale = true)), linked, listOf(localAccount), emptyList(), fetchedAt)
                .comparisons.single().state,
        )
        assertEquals(
            BankingComparisonState.PARTIAL,
            reconcileBanking(base.copy(partialAccounts = setOf(bankAccount.id)), linked, listOf(localAccount), emptyList(), fetchedAt)
                .comparisons.single().state,
        )
        assertEquals(
            BankingComparisonState.REFERENCE_DATE_MISMATCH,
            reconcileBanking(base.copy(balances = base.balances.map { it.copy(referenceDate = LocalDate.of(2026, 10, 16)) }), linked,
                listOf(localAccount), emptyList(), fetchedAt).comparisons.single().state,
        )
        assertEquals(
            BankingComparisonState.CURRENCY_MISMATCH,
            reconcileBanking(base, linked, listOf(localAccount.copy(currency = "DKK")), emptyList(), fetchedAt).comparisons.single().state,
        )
        assertEquals(
            BankingComparisonState.NO_BOOKED_BALANCE,
            reconcileBanking(base.copy(balances = base.balances.map { it.copy(type = "ITAV") }), linked,
                listOf(localAccount), emptyList(), fetchedAt).comparisons.single().state,
        )
    }

    @Test fun existingAndAcceptedMovementsAreNeverSuggestedAgain() {
        val snapshot = snapshot(
            bankBalance = "90.00",
            rows = listOf(bankTransaction("same", "-10", "BOOK", "Fixture")),
        )
        val existing = listOf(localTransaction("local", "-10.0", "2026-10-17T08:00:00Z"))
        assertTrue(reconcileBanking(snapshot, linked, listOf(localAccount), existing, fetchedAt).suggestions.isEmpty())

        val accepted = linked.copy(acceptedSuggestions = mapOf("bank-1:same" to "local-uuid"))
        assertTrue(reconcileBanking(snapshot, accepted, listOf(localAccount), emptyList(), fetchedAt).suggestions.isEmpty())
    }

    @Test fun futureEntriesAndAmbiguousMatchesStaySeparate() {
        val snapshot = snapshot(
            bankBalance = "100.00",
            rows = listOf(bankTransaction("same", "-10", "BOOK", "Fixture")),
        )
        val rows = listOf(
            localTransaction("a", "-10", "2026-10-17T08:00:00Z"),
            localTransaction("b", "-10.00", "2026-10-16T08:00:00Z"),
            localTransaction("future", "25", "2026-10-18T08:00:00Z"),
        )
        val comparison = reconcileBanking(snapshot, linked, listOf(localAccount), rows, fetchedAt).comparisons.single()
        assertEquals(1, comparison.ambiguousCount)
        assertEquals(1, comparison.futurePhCount)
        assertEquals(BankingComparisonCause.FUTURE_PH_SEPARATE, comparison.cause)
    }

    @Test fun alertRequiresTwoEqualReadingsAndDoesNotRepeatUntilChange() {
        val comparison = reconcileBanking(snapshot(bankBalance = "80"), linked, listOf(localAccount), emptyList(), fetchedAt).comparisons
        val enabled = linked.copy(alertPreferences = BankingAlertPreferences(true, BigDecimal("10")))
        val first = advanceBankingAlerts(enabled, comparison)
        assertTrue(first.accountIdsToNotify.isEmpty())
        val second = advanceBankingAlerts(first.state, comparison)
        assertEquals(listOf(bankAccount.id), second.accountIdsToNotify)

        val fingerprint = requireNotNull(second.state.observedAlerts[bankAccount.id])
        val posted = second.state.copy(notifiedAlerts = mapOf(bankAccount.id to fingerprint))
        assertTrue(advanceBankingAlerts(posted, comparison).accountIdsToNotify.isEmpty())

        val changed = reconcileBanking(snapshot(bankBalance = "70"), linked, listOf(localAccount), emptyList(), fetchedAt).comparisons
        assertTrue(advanceBankingAlerts(posted, changed).accountIdsToNotify.isEmpty())
    }

    @Test fun oneLocalTransactionCannotExplainTwoBankMovements() {
        val snapshot = snapshot("90", listOf(bankTransaction("one", "-10", "BOOK", "Fixture"), bankTransaction("two", "-10", "BOOK", "Fixture")))
        val rows = listOf(localTransaction("local", "-10", "2026-10-17T08:00:00Z"))
        val result = reconcileBanking(snapshot, linked, listOf(localAccount), rows, fetchedAt)
        assertEquals(2, result.comparisons.single().ambiguousCount)
        assertTrue(result.suggestions.isEmpty())
        val fixed = linked.copy(matchedTransactions = mapOf("bank-1:one" to "local"))
        val resolved = reconcileBanking(snapshot, fixed, listOf(localAccount), rows, fetchedAt)
        assertEquals("two", resolved.suggestions.single().providerTransactionId)
        assertEquals(0, resolved.comparisons.single().ambiguousCount)
    }

    @Test fun persistentMatchMustStillMatchTheLiveLocalTransaction() {
        val snapshot = snapshot("90", listOf(bankTransaction("one", "-10", "BOOK", "Fixture")))
        val fixed = linked.copy(matchedTransactions = mapOf("bank-1:one" to "local"))
        val rows = listOf(localTransaction("local", "-11", "2026-10-17T08:00:00Z"))
        assertEquals(1, reconcileBanking(snapshot, fixed, listOf(localAccount), rows, fetchedAt).suggestions.size)
    }

    @Test fun missingBankAccountsAreCreatedOnceAndEveryBankGetsItsOwnLink() {
        val lunar = BankingAccount("bank-2", "Lunar", listOf("DKK"), listOf("ITBD"))
        val first = planBankingAccountRecovery(listOf(bankAccount, lunar), BankingReconciliationState(), emptyList())
        assertEquals(2, first.missingAccounts.size)
        assertEquals(2, first.accountLinks.size)
        assertEquals(2, first.accountLinks.values.toSet().size)
        assertTrue(first.missingAccounts.all { it.openingBalance == "0" && it.openedAt == 0L })
        assertEquals("EUR", first.missingAccounts.first { it.id == first.accountLinks.getValue(bankAccount.id) }.currency)

        val second = planBankingAccountRecovery(
            listOf(bankAccount, lunar),
            BankingReconciliationState(accountLinks = first.accountLinks),
            first.missingAccounts,
        )
        assertTrue(second.missingAccounts.isEmpty())
        assertEquals(first.accountLinks, second.accountLinks)
    }

    @Test fun deletedLocalAccountIsRebuiltWithItsPreviousIdentity() {
        val recovered = planBankingAccountRecovery(listOf(bankAccount), linked, emptyList())
        assertEquals(listOf("ph-1"), recovered.missingAccounts.map { it.id })
        assertEquals(linked.accountLinks, recovered.accountLinks)
        val afterRestart = planBankingAccountRecovery(listOf(bankAccount), linked, recovered.missingAccounts)
        assertTrue(afterRestart.missingAccounts.isEmpty())
        assertEquals(linked.accountLinks, afterRestart.accountLinks)
    }

    @Test fun existingMappingAndUnrelatedManualAccountAreNeverModified() {
        val manual = FinanceAccount("manual-1", "Revolut (EUR)", "EUR", openingBalance = "77")
        val intact = planBankingAccountRecovery(listOf(bankAccount), linked,
            listOf(localAccount, manual))
        assertTrue(intact.missingAccounts.isEmpty())
        assertEquals(linked.accountLinks, intact.accountLinks)

        val unmapped = planBankingAccountRecovery(listOf(bankAccount), BankingReconciliationState(),
            listOf(manual))
        assertEquals(1, unmapped.missingAccounts.size)
        assertNotEquals(manual.id, unmapped.accountLinks[bankAccount.id])
        assertEquals("77", manual.openingBalance)
    }

    @Test fun staleWrongCurrencyAndDuplicateLinksNeverHijackExistingAccounts() {
        val dkkAccount = localAccount.copy(currency = "DKK")
        val stale = planBankingAccountRecovery(listOf(bankAccount), linked, listOf(dkkAccount))
        assertEquals(1, stale.missingAccounts.size)
        assertNotEquals(dkkAccount.id, stale.accountLinks[bankAccount.id])
        assertEquals("EUR", stale.missingAccounts.single().currency)

        val lunar = BankingAccount("bank-2", "Lunar", listOf("EUR"), listOf("ITBD"))
        val duplicate = linked.copy(accountLinks = linked.accountLinks + (lunar.id to localAccount.id))
        val plan = planBankingAccountRecovery(listOf(bankAccount, lunar), duplicate, listOf(localAccount))
        assertEquals(localAccount.id, plan.accountLinks[bankAccount.id])
        assertNotEquals(localAccount.id, plan.accountLinks[lunar.id])
        assertEquals(1, plan.missingAccounts.size)
    }

    @Test fun deterministicIdCollisionFallsBackWithoutOverwritingAnAccount() {
        val firstCandidate = java.util.UUID.nameUUIDFromBytes(
            "soldi.banking.account.v1:bank-1:EUR:0".toByteArray(Charsets.UTF_8),
        ).toString()
        val unrelated = FinanceAccount(firstCandidate, "Unrelated", "DKK", openingBalance = "50")
        val plan = planBankingAccountRecovery(listOf(bankAccount), BankingReconciliationState(), listOf(unrelated))
        assertEquals(1, plan.missingAccounts.size)
        assertNotEquals(firstCandidate, plan.accountLinks[bankAccount.id])
        assertEquals("EUR", plan.missingAccounts.single().currency)
        assertEquals("50", unrelated.openingBalance)
    }

    @Test fun multiCurrencyBankAccountCannotBeMappedToOneArbitrarilyChosenLedgerCurrency() {
        val mixed = bankAccount.copy(currencies = listOf("EUR", "DKK"))
        val plan = planBankingAccountRecovery(listOf(mixed), BankingReconciliationState(), emptyList())
        assertTrue(plan.missingAccounts.isEmpty())
        assertTrue(plan.accountLinks.isEmpty())
    }

    @Test fun automaticImportIsIdempotentAndDoesNotTouchManualMatches() {
        val bank = bankTransaction("new", "-12", "BOOK", "Shop")
        val input = snapshot("88", listOf(bank))
        val first = planBankingImport(input, linked, listOf(localAccount), emptyList(), fetchedAt)
        assertEquals(listOf(bank), first.imports)
        val uuid = bankingImportUuid(bank.accountId, bank.id)
        assertEquals(uuid, bankingImportUuid(bank.accountId, bank.id))
        assertNotEquals(uuid, bankingImportUuid("other", bank.id))
        val imported = localTransaction(uuid, "-12", "2026-10-17T00:00:00Z")
        val after = linked.copy(acceptedSuggestions = mapOf("bank-1:new" to uuid))
        assertTrue(planBankingImport(input, after, listOf(localAccount), listOf(imported), fetchedAt).imports.isEmpty())
        val manual = localTransaction("manual", "-12", "2026-10-17T00:00:00Z")
        val match = planBankingImport(input, linked, listOf(localAccount), listOf(manual), fetchedAt)
        assertEquals(mapOf("bank-1:new" to "manual"), match.matches)
        assertTrue(match.imports.isEmpty())
    }

    @Test fun acquiredHistoryUsesTheSameIdentityAndNeverImportsNonBookedRows() {
        val historyDate = LocalDate.of(2026, 3, 3)
        val booked = bankTransaction("archive", "-12", "BOOK", "Shop").copy(date = historyDate)
        val nonBooked = bankingTransactionStatuses.filterNot { it == "BOOK" }.map { status ->
            booked.copy(id = "non-booked-$status", status = status)
        }
        val input = snapshot("88", listOf(booked, booked) + nonBooked)
        val first = planBankingImport(input, linked, listOf(localAccount), emptyList(), fetchedAt)
        assertEquals(listOf(booked), first.imports)
        assertEquals(1, first.pending)
        val uuid = bankingImportUuid(booked.accountId, booked.id)
        val accepted = linked.copy(acceptedSuggestions = mapOf("bank-1:archive" to uuid))
        val ledger = listOf(localTransaction(uuid, "-12", "2026-03-03T12:00:00Z"))
        val replay = planBankingImport(input, accepted, listOf(localAccount), ledger, fetchedAt)
        assertTrue(replay.imports.isEmpty())
        assertEquals(0, replay.review)
    }

    @Test fun autoImportLeavesAmbiguityPendingAndInvalidDataForReview() {
        val row = bankTransaction("one", "-12", "BOOK", "Shop")
        val manual = localTransaction("manual", "-12", "2026-10-17T00:00:00Z")
        val duplicateManual = localTransaction("manual2", "-12", "2026-10-17T00:00:00Z")
        val ambiguous = planBankingImport(snapshot("88", listOf(row)), linked, listOf(localAccount), listOf(manual, duplicateManual), fetchedAt)
        assertEquals(1, ambiguous.review)
        assertTrue(ambiguous.imports.isEmpty())
        val collisions = planBankingImport(snapshot("88", listOf(row, row.copy(amount = BigDecimal("-13")))), linked, listOf(localAccount), emptyList(), fetchedAt)
        assertEquals(1, collisions.review)
        assertTrue(collisions.imports.isEmpty())
        val pending = bankTransaction("pending", "-1", "PDNG", "Pending")
        val input = snapshot("88", listOf(row, pending))
        assertEquals(1, planBankingImport(input, linked, listOf(localAccount), emptyList(), fetchedAt).pending)
        for (invalid in listOf(input.copy(cache = input.cache.copy(stale = true)), input.copy(cache = input.cache.copy(complete = false)), input.copy(partialAccounts = setOf(bankAccount.id)))) {
            assertTrue(planBankingImport(invalid, linked, listOf(localAccount), emptyList(), fetchedAt).imports.isEmpty())
        }
        assertTrue(planBankingImport(input, linked, listOf(localAccount.copy(openedAt = fetchedAt.toEpochMilli())), emptyList(), fetchedAt).imports.isEmpty())
        assertTrue(planBankingImport(input, linked, listOf(localAccount.copy(currency = "DKK")), emptyList(), fetchedAt).imports.isEmpty())
        assertTrue(planBankingImport(input, BankingReconciliationState(), listOf(localAccount), emptyList(), fetchedAt).imports.isEmpty())
    }

    @Test fun automaticMatchMustBeOneToOneInBothDirections() {
        val rows = listOf(bankTransaction("one", "-12", "BOOK", "A"), bankTransaction("two", "-12", "BOOK", "B"))
        val local = localTransaction("manual", "-12", "2026-10-17T00:00:00Z")
        val plan = planBankingImport(snapshot("88", rows), linked, listOf(localAccount), listOf(local), fetchedAt)
        assertEquals(2, plan.review)
        assertTrue(plan.matches.isEmpty())
        assertTrue(plan.imports.isEmpty())
    }

    private fun snapshot(
        bankBalance: String,
        rows: List<BankingTransaction> = emptyList(),
    ) = BankingSnapshot(
        accounts = listOf(bankAccount),
        balances = listOf(BankingBalance(
            bankAccount.id, bankAccount.bank, "ITBD", BigDecimal(bankBalance), "EUR",
            LocalDate.of(2026, 10, 17), fetchedAt,
        )),
        transactions = rows,
        cache = BankingCacheInfo(fetchedAt, 60, false, true, null, fetchedAt.plusSeconds(21_600)),
    )

    private fun bankTransaction(id: String, amount: String, status: String, description: String) = BankingTransaction(
        id, bankAccount.id, bankAccount.bank, BigDecimal(amount), "EUR",
        if (amount.startsWith("-")) "DBIT" else "CRDT", status, LocalDate.of(2026, 10, 17), description,
    )

    private fun localTransaction(uuid: String, amount: String, occurredAt: String) = TransactionView(
        value = FinanceTransaction(
            accountId = localAccount.id,
            uuid = uuid,
            titleId = null,

            amount = amount,
            currency = "EUR",
            chainId = null,
            placeId = null,
            notes = "",
            occurredAt = Instant.parse(occurredAt).toEpochMilli(),
            createdAt = 0,
            updatedAt = 0,
        ),
        title = "Fixture",
        chain = null,
        place = null,
    )
}
