package com.gernalix.personalhub.soldi

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(AndroidJUnit4::class)
class BankingSyncAvdTest {
    @get:Rule val compose = createAndroidComposeRule<BankingRenderTestActivity>()

    @Test fun openingBankingImportsOnlyConfirmedMovementsAndReplaysWithoutDuplicates() {
        val context = compose.activity.applicationContext
        check(android.os.Build.MODEL.contains("sdk", ignoreCase = true) && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.packageName == "com.gernalix.personalhub.soldi.test")

        val fixture = BankingFixture()
        val repository = BankingRepository(context, fixture::read)
        check(!repository.configuration().configured && repository.archivedRecords() == 0L)
        repository.configure(BankingSecureStore.DEFAULT_BASE_URL, BankingFixture.FIXTURE_CREDENTIAL)
        val db = PersonalHubDatabase.get(context)
        val capsule = FinanceCapsule(db)
        var showLedger by mutableStateOf(false)

        compose.setContent {
            val accounts by capsule.accounts.collectAsState(emptyList())
            val rows by capsule.transactions.collectAsState(emptyList())
            SoldiTheme {
                if (showLedger) {
                    TransactionsScreenV2(
                        month = YearMonth.from(fixture.day), onMonth = {}, accounts = accounts, rows = rows,
                        transfers = emptyList(), macros = emptyList(), tagsByTransaction = emptyMap(),
                        photoByTransaction = emptyMap(), photosByProduct = emptyMap(),
                        options = ViewOptions(groupByDay = false), onEdit = {}, onEditTransfer = { _, _, _ -> },
                        onNewExpense = {}, onNewIncome = {}, onNewTransfer = {},
                    )
                } else {
                    BankingScreen(repository = repository, localAccounts = accounts, localRows = rows)
                }
            }
        }

        fun awaitSummary(imported: Int) {
            val summary = context.getString(R.string.banking_sync_summary, 6, imported, 0, 1, 0)
            compose.waitUntil(20_000) { compose.onAllNodesWithText(summary).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(summary).assertIsDisplayed()
        }

        fun checkLedger() = runBlocking {
            val rows = db.financeDao().allTransactions()
            val links = repository.reconciliationState().accountLinks
            val revolut = links.getValue(BankingFixture.REVOLUT)
            val lunar = links.getValue(BankingFixture.LUNAR)
            assertEquals(3, rows.size)
            assertEquals(setOf("DKK"), rows.map { it.currency }.toSet())
            assertEquals(setOf(
                bankingImportUuid(BankingFixture.REVOLUT, "shared-id"),
                bankingImportUuid(BankingFixture.REVOLUT, "historic"),
                bankingImportUuid(BankingFixture.LUNAR, "shared-id"),
            ), rows.map { it.uuid }.toSet())
            assertEquals(0, rows.filter { it.accountId == revolut }
                .sumOf { BigDecimal(it.amount) }.compareTo(BigDecimal("-25")))
            assertEquals(0, rows.single { it.accountId == lunar }.amount.toBigDecimal().compareTo(BigDecimal("12")))
        }

        awaitSummary(imported = 3)
        checkLedger()
        assertEquals(2L, repository.archivedRecords())
        assertEquals(2L, BankingRawArchiveStore(context).cursor().seq)

        compose.onNodeWithText(context.getString(R.string.banking_refresh)).performClick()
        awaitSummary(imported = 0)
        checkLedger()
        assertEquals(2L, repository.archivedRecords())
        assertEquals(listOf(0, 1, 2), fixture.archiveCursors.toList())
        assertEquals(4, fixture.revolutPages.size)
        assertTrue(fixture.revolutPages.all { it.endsWith("&history=1") })

        compose.runOnIdle { showLedger = true }
        compose.onNodeWithText("Synthetic Revolut booked").assertIsDisplayed()
        compose.onNodeWithText("Synthetic Lunar booked").assertIsDisplayed()
        compose.onNodeWithText("Synthetic Revolut archive only").assertDoesNotExist()
        compose.onNodeWithText("Synthetic Revolut pending").assertDoesNotExist()
        compose.onNodeWithText("Synthetic Revolut canceled").assertDoesNotExist()
    }
}

private class BankingFixture {
    val day: LocalDate = LocalDate.now().minusDays(1)
    val archiveCursors = ConcurrentLinkedQueue<Int>()
    val revolutPages = ConcurrentLinkedQueue<String>()
    private val cache = JSONObject().put("fetched_at", Instant.now().toString()).put("age_seconds", 0)
        .put("stale", false).put("complete", true)

    fun read(url: String, credential: String): String {
        check(credential == FIXTURE_CREDENTIAL)
        val path = url.removePrefix(BankingSecureStore.DEFAULT_BASE_URL)
        return when {
            path.startsWith("/archive?") -> archive(path)
            path == "/accounts" -> JSONObject().put("cache", cache).put("transaction_history", true)
                .put("accounts", JSONArray().put(account(REVOLUT, "Revolut")).put(account(LUNAR, "Lunar")))
            path == "/accounts/$REVOLUT/balances" -> balances(REVOLUT)
            path == "/accounts/$LUNAR/balances" -> balances(LUNAR)
            path == "/accounts/$REVOLUT/transactions?days=90&page=1&page_size=100&history=1" -> {
                revolutPages.add(path)
                transactions(REVOLUT, 2, debit(), transaction("pending", "-33", "PDNG", "Synthetic Revolut pending"))
            }
            path == "/accounts/$REVOLUT/transactions?days=90&page=2&page_size=100&history=1" -> {
                revolutPages.add(path)
                transactions(REVOLUT, null, debit(),
                    transaction("historic", "-5", "BOOK", "Synthetic Revolut historic", day.minusDays(100)),
                    transaction("canceled", "-55", "CNCL", "Synthetic Revolut canceled"))
            }
            path == "/accounts/$LUNAR/transactions?days=90&page=1&page_size=100&history=1" ->
                transactions(LUNAR, null, transaction("shared-id", "12", "BOOK", "Synthetic Lunar booked"))
            else -> error("Unexpected synthetic Banking request")
        }.toString()
    }

    private fun account(id: String, bank: String) = JSONObject().put("account_id", id).put("bank", bank)
        .put("currencies", JSONArray().put("DKK")).put("balance_types", JSONArray().put("ITBD"))

    private fun balances(id: String) = JSONObject().put("account_id", id).put("cache", cache)
        .put("balances", JSONArray().put(JSONObject().put("type", "ITBD").put("amount", "100")
            .put("currency", "DKK")))

    private fun debit() = transaction("shared-id", "-20", "BOOK", "Synthetic Revolut booked")

    private fun transaction(id: String, amount: String, status: String, title: String, date: LocalDate = day) =
        JSONObject().put("transaction_id", id).put("amount", amount).put("currency", "DKK")
            .put("direction", if (amount.startsWith("-")) "DBIT" else "CRDT").put("status", status)
            .put("booking_date", date.toString()).put("description", title)

    private fun transactions(id: String, next: Int?, vararg rows: JSONObject) =
        JSONObject().put("account_id", id).put("cache", cache)
            .put("pagination", JSONObject().put("next_page", next ?: JSONObject.NULL))
            .put("transactions", JSONArray(rows.toList()))

    private fun archive(path: String): JSONObject {
        val after = path.removePrefix("/archive?after=").removeSuffix("&limit=100").toInt()
        archiveCursors.add(after)
        val records = JSONArray()
        if (after < 2) {
            val raw = JSONObject().put("transaction_id", if (after == 0) "archive-only" else "historic")
                .put("status", "BOOK").put("credit_debit_indicator", "DBIT")
                .put("booking_date", (if (after == 0) day else day.minusDays(100)).toString())
                .put("transaction_amount", JSONObject().put("currency", "DKK").put("amount", if (after == 0) "71" else "5"))
                .put("remittance_information", JSONArray().put(if (after == 0) "Synthetic Revolut archive only" else "Synthetic Revolut historic"))
            val payload = JSONObject().put("transactions", JSONArray().put(raw)).toString()
            val sha = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
                .joinToString("") { "%02x".format(it) }
            records.put(JSONObject().put("seq", after + 1).put("bank", "Revolut")
                .put("account_id", REVOLUT).put("kind", "transactions_page").put("sha256", sha)
                .put("observed_at", cache.getString("fetched_at")).put("payload_json", payload))
        }
        return JSONObject().put("schema", "personalhub-banking-archive/v1")
            .put("archive_id", "0123456789abcdef0123456789abcdef")
            .put("next_cursor", minOf(after + 1, 2)).put("has_more", after == 0).put("records", records)
    }

    companion object {
        const val REVOLUT = "0123456789abcdef01234567"
        const val LUNAR = "abcdef0123456789abcdef01"
        const val FIXTURE_CREDENTIAL = "synthetic-avd-banking-only"
    }
}
