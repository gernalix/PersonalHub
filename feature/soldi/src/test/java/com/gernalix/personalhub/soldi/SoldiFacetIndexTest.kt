package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceLineItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceProduct
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SoldiFacetIndexTest {
    private val firstAccount = FinanceAccount(id = "a", name = "Checking", currency = "DKK")
    private val secondAccount = FinanceAccount(id = "b", name = "Checking", currency = "DKK")
    private val product = FinanceProduct(id = 1, name = "Coffee")
    private fun row(id: Long, account: String, productIds: List<Long>): TransactionView {
        return TransactionView(FinanceTransaction(id = id, uuid = "tx$id", accountId = account, titleId = 7,
            amount = "-50.00", currency = "DKK", chainId = 8, placeId = "place", notes = "", occurredAt = 1000L,
            createdAt = 1000L, updatedAt = 1000L, personId = 6), "Shop", "Chain", "Place", "Person", "Food",
            productIds.mapIndexed { i, productId -> FinanceLineItem(id = id * 10 + i, transactionId = id,
                name = if (productId == 1L) "Coffee" else "Bread", quantity = if (i == 0) "1.00" else "2",
                unitPrice = "25.0", productId = productId, uuid = "line$id:$i") })
    }

    @Test fun exactAccountAndProductIdentityFilterAllRowsAndOnlyMatchingPurchasedLines() {
        val first = row(1, "a", listOf(1, 2))
        val second = row(2, "b", listOf(1))
        val third = row(3, "a", listOf(2))
        val rows = listOf(first, second, third)
        val index = buildSoldiFacetIndex(rows, listOf(firstAccount, secondAccount), mapOf(1L to listOf("holiday")),
            emptyMap(), BankingArchiveData(), BankingReconciliationState(), listOf(product, FinanceProduct(id = 2, name = "Bread")))
        val account = index.forTransaction(first).single { it.key.kind == SoldiFacetKind.ACCOUNT }
        assertEquals(listOf(first, third), rows.filter { index.matches(it, account.key) })
        assertEquals(first.lineItems, index.matchingProducts(first, account.key))
        val coffee = index.products.getValue(first.lineItems[0].uuid).single { it.key.kind == SoldiFacetKind.PRODUCT }
        assertEquals(listOf(first, second), rows.filter { index.matches(it, coffee.key) })
        assertEquals(listOf(first.lineItems[0]), index.matchingProducts(first, coffee.key))
        assertTrue(index.matchingProducts(third, coffee.key).isEmpty())
        val tag = index.forTransaction(first).single { it.key.kind == SoldiFacetKind.TAG }
        assertEquals(listOf(first), rows.filter { index.matches(it, tag.key) })
        assertFalse(index.catalog().any { it.label.startsWith("25") || it.label.startsWith("-50") })
        val quantity = index.products.getValue(first.lineItems[0].uuid).single { it.key.kind == SoldiFacetKind.QUANTITY }
        assertEquals("1",quantity.label)
        assertTrue(quantity.key in index.repeatedKeys)
        assertEquals(listOf(first.lineItems[0]),index.matchingProducts(first,quantity.key))
        assertEquals(listOf(first,second,third),rows.filter { index.matches(it,quantity.key) })
        assertEquals(3,index.ledger.size)
        assertEquals("Checking 🇩🇰", account.label)
        assertTrue(account.key in index.repeatedKeys)
        assertTrue(coffee.key in index.repeatedKeys)
        assertFalse(tag.key in index.repeatedKeys)
        assertEquals(2, index.targets.getValue(coffee.key).size)
    }

    @Test fun cardKeysRemainBankSpecificAndRawFieldsRequireDistinctMovements() {
        val first = row(1, "a", listOf(1))
        val second = row(2, "b", listOf(2))
        val a = BankCardKey("Revolut", "1234")
        val b = BankCardKey("Lunar", "1234")
        fun metadata(key: BankCardKey, id: String, extra: String) = BankingTransactionMetadata(setOf(key), listOf(
            BankingArchivedResponse(id, key.bank, id, "transactions_page", "2026-12-01", """{"status":"BOOK","transaction_amount":{"amount":"50","currency":"DKK"},"unit_price":"25 DKK","transaction_id":"same","new_field":"shared","unique":"$extra"}""")))
        val aData = metadata(a, "rawa", "one")
        val bData = metadata(b, "rawb", "two")
        val archive = BankingArchiveData(transactions = mapOf("a:one" to aData, "b:two" to bData))
        val state = BankingReconciliationState(accountLinks = mapOf("a" to "a", "b" to "b"), matchedTransactions = mapOf("a:one" to "tx1", "b:two" to "tx2"))
        val index = buildSoldiFacetIndex(listOf(first, second), listOf(firstAccount, secondAccount), emptyMap(),
            mapOf("tx1" to aData, "tx2" to bData), archive, state, listOf(product))
        assertEquals("•••• 1234", cardFacet(a).label)
        assertEquals(cardFacet(a).label, cardFacet(b).label)
        assertNotEquals(cardFacet(a).key, cardFacet(b).key)
        assertTrue(index.catalog().filter { it.key.kind == SoldiFacetKind.RAW }.all { it.key.path == "new_field" })
        assertTrue(index.matches(first, cardFacet(a).key))
        assertFalse(cardFacet(a).key in index.repeatedKeys)
        assertFalse(cardFacet(b).key in index.repeatedKeys)
        assertFalse(index.matches(second, cardFacet(a).key))
        assertEquals(listOf("a:one"), index.matchingBankMovements(cardFacet(a).key))
        val shared = index.forTransaction(first).single { it.key.kind == SoldiFacetKind.RAW && it.key.path == "new_field" }
        assertTrue(index.matches(second, shared.key))
        assertEquals(2, index.matchingBankMovements(shared.key).size)
        assertFalse(index.catalog().any { it.key.kind == SoldiFacetKind.RAW && it.key.path == "unique" })
    }

    @Test fun flagDisplayDoesNotChangeTheCurrencyOrCardIdentity() {
        assertEquals("Revolut 🇩🇰", accountLabel("Revolut (DKK)", "DKK"))
        assertEquals("Revolut 🇩🇰", accountLabel("Revolut - dkk", "DKK"))
        assertEquals("Revolut 🇩🇰", accountLabel("Revolut 🇩🇰", "DKK"))
        assertEquals("🇩🇰", currencyLabel(" dkk "))
        assertEquals("🇸🇪", currencyLabel("SEK"))
        assertEquals("🇳🇴", currencyLabel("NOK"))
        assertEquals("DKX", currencyLabel("DKX"))
        assertEquals("Travel 🇪🇺", accountLabel("Travel · EUR", "EUR"))
        assertEquals("🇬🇧", currencyLabel("GBP"))
        assertEquals("🇺🇸", currencyLabel("USD"))
        assertEquals("XAU", currencyLabel("XAU"))
        assertEquals("EUR", currencyFacet("EUR")!!.key.identity)
        assertEquals("Old GBP account 🇩🇰", accountLabel("Old GBP account", "DKK"))
    }

    @Test fun contextOnlyCounterpartiesKeepTheirOriginalIds() {
        val rows = (1L..3L).map { id ->
            val t = row(id, "a", emptyList())
            t.copy(value = t.value.copy(personId = null, placeId = null))
        }
        val a = com.gernalix.personalhub.contracts.database.HubEntityRef("people", "person", "a")
        val b = a.copy(canonicalId = "b")
        val contextRefs = mapOf("tx1" to setOf(a), "tx2" to setOf(a), "tx3" to setOf(b))
        val index = buildSoldiFacetIndex(rows, listOf(firstAccount), emptyMap(), emptyMap(), BankingArchiveData(),
            BankingReconciliationState(), emptyList(), contextRefs = contextRefs)
        val person = index.forTransaction(rows.first()).single { it.key.kind == SoldiFacetKind.PERSON }
        assertEquals(setOf(a), index.targets[person.key])
        assertTrue(index.matches(rows[1], person.key))
        assertFalse(index.matches(rows[2], person.key))
        assertFalse(index.repeatedKeys.any { it.kind == SoldiFacetKind.PLACE })
    }
}
