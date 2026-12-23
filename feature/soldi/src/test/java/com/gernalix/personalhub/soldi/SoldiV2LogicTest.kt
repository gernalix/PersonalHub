package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceRecurrence
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft
import com.gernalix.personalhub.contracts.database.HubEntityRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

class SoldiV2LogicTest {
    @Test
    fun revolutScreenshotAutofillParsesAmountsRateFeeAndAccounts() {
        val eur = FinanceAccount(id = "eur", name = "Revolut EUR", currency = "EUR")
        val dkk = FinanceAccount(id = "dkk", name = "Revolut DKK", currency = "DKK")
        val text = """
            €1 = kr. 7.4496
            EUR
            -€200
            balance €200
            DKK
            +kr.1,482.47
            balance kr. 1,735.84
            after kr. 7.45 fee
        """.trimIndent()

        val parsed = RevolutScreenshotParser.parse(text, listOf(eur, dkk))
        assertNotNull(parsed)
        requireNotNull(parsed)
        assertEquals("200", parsed.sourceAmount)
        assertEquals("EUR", parsed.sourceCurrency)
        assertEquals("1482.47", parsed.targetAmount)
        assertEquals("DKK", parsed.targetCurrency)
        assertEquals("7.4496", parsed.quotedRate)
        assertEquals("7.45", parsed.feeAmount)
        assertEquals("DKK", parsed.feeCurrency)
        assertEquals("eur", parsed.sourceAccountId)
        assertEquals("dkk", parsed.targetAccountId)
    }

    @Test
    fun delayedScreenshotPreservesCurrentDraftFieldsAndIgnoresAnotherEditor() {
        val original = SoldiEditor.Transfer(TransferUiState(transferId = "same-transfer", notes = "Original"))
        val candidate = requireNotNull(RevolutScreenshotParser.parse(
            "-EUR 100\n+DKK 745",
            listOf(
                FinanceAccount(id = "eur", name = "Revolut EUR", currency = "EUR"),
                FinanceAccount(id = "dkk", name = "Revolut DKK", currency = "DKK"),
            ),
        ))
        val edited = original.copy(state = original.state.copy(
            title = "Manual title",
            notes = "Edited while reading",
            occurredAt = "2026-10-05T18:00:00Z",
            reminderAt = "2026-10-05T19:00:00Z",
            tags = "Travel",
            category = "Expenses",
            contextRefs = setOf(HubEntityRef("places", "place", "fixture")),
        ))
        val result = original.updateIfActive(edited) { it.withRevolutScreenshot(candidate) } as SoldiEditor.Transfer
        assertSame(original.session, result.session)
        assertEquals(edited.state.copy(
            crossCurrency = true,
            sourceAccountId = "eur",
            targetAccountId = "dkk",
            sourceAmount = "100",
            targetAmount = "745",
        ), result.state)

        val reopened = SoldiEditor.Transfer(edited.state)
        assertSame(reopened, original.updateIfActive(reopened) { error("Stale read updated a reopened transfer") })
        assertNull(original.updateIfActive(null) { error("Stale read reopened the editor") })
    }

    @Test
    fun screenshotDoesNotLeaveAnAccountInTheWrongCurrency() {
        val dkk = FinanceAccount(id = "dkk", name = "Revolut DKK", currency = "DKK")
        val candidate = requireNotNull(RevolutScreenshotParser.parse("-EUR 100\n+DKK 745", listOf(dkk)))
        val previous = TransferUiState(sourceAccountId = "dkk", targetAccountId = "dkk")
        val imported = previous.withRevolutScreenshot(candidate)
        assertNull(imported.sourceAccountId)
        assertEquals("dkk", imported.targetAccountId)
        assertEquals("100", imported.sourceAmount)
        assertEquals("745", imported.targetAmount)
    }

    @Test
    fun changingTransactionDateKeepsTheDraftSessionDistinctFromANewEditor() {
        val original = SoldiEditor.Transaction(TransactionDraft(), EntryKind.EXPENSE)
        val updated = original.copy(draft = original.draft.copy(occurredAt = "2026-10-05T18:00:00Z"))
        assertSame(original.session, updated.session)
        assertNotSame(updated.session, SoldiEditor.Transaction(updated.draft, updated.kind).session)
    }

    @Test
    fun effectiveRateUsesNetReceivedAmount() {
        assertEquals("7.41235", FinanceCapsule.effectiveRate("200", "1482.47").toPlainString())
    }

    @Test
    fun lastBusinessDaySkipsWeekend() {
        val rule = recurrence(lastBusinessDay = true, dayOfMonth = null)
        assertEquals(LocalDate.of(2026, 5, 29), FinanceCapsule.occurrenceDate(rule, YearMonth.of(2026, 5)))
    }

    @Test
    fun monthlyDayClampsToEndOfShortMonth() {
        val rule = recurrence(lastBusinessDay = false, dayOfMonth = 31)
        assertEquals(LocalDate.of(2027, 2, 28), FinanceCapsule.occurrenceDate(rule, YearMonth.of(2027, 2)))
    }

    private fun recurrence(lastBusinessDay: Boolean, dayOfMonth: Int?) = FinanceRecurrence(
        id = "rule",
        title = "Test",
        amount = "-10",
        currency = "DKK",
        accountId = "account",
        dayOfMonth = dayOfMonth,
        lastBusinessDay = lastBusinessDay,
        startDate = "2026-01-01",
    )
}
