package com.gernalix.personalhub.core.database.capsules.soldi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FinanceTransactionLinesTest {
    @Test fun receiptPostsOnceAndRowsSurviveReopenWithoutChangingTotal() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "lines-${UUID.randomUUID()}.db"
        var db = PersonalHubDatabase.openTemporary(context, name)
        try {
            val finance = FinanceCapsule(db)
            val account = FinanceAccount(name = "Test", currency = "DKK", openingBalance = "100")
            finance.saveAccount(account)
            val result = finance.importReceipt(FinanceReceiptImport("Shop", "2026-11-11T10:00:00Z", "DKK", account.id,
                listOf(FinanceReceiptImportItem("Milk", "Milk", null, "6", quantity = "2"), FinanceReceiptImportItem("Bread", "Bread", null, "4")), total = "12.50"))
            val id = result.map { it.transactionId }.distinct().single()
            assertEquals(1,db.financeDao().allTransactions().size)
            assertTrue(db.financeDao().macros().first().isEmpty())
            assertEquals("87.5",FinanceCapsule.balance(account,db.financeDao().allTransactions(), java.time.Instant.parse("2026-11-12T00:00:00Z")).toPlainString())
            assertEquals("3",db.financeDao().lineItems(id).first().unitPrice)
            assertEquals("2",db.financeDao().lineItems(id).first().quantity)
            assertEquals(1,db.financeDao().searchTransactionViews("Milk",10).size)
            db.close(); db = PersonalHubDatabase.openTemporary(context,name)
            val row = db.financeDao().transactions().first().single()
            assertEquals(2,row.lineItems.size);assertEquals("-12.5",row.value.amount)
            val capsule = FinanceCapsule(db)
            capsule.saveTransaction(TransactionDraft(id=id,title="Shop",accountId=account.id,amount="-12.50"))
            assertTrue(db.financeDao().lineItems(id).isEmpty())
            assertEquals("-12.5",db.financeDao().transaction(id)!!.amount)
            assertTrue(SyncJournal.tables(db.openHelper.readableDatabase).contains("finance_line_items"))
            assertFalse(SyncJournal.tables(db.openHelper.readableDatabase).contains("finance_cards"))
            capsule.deleteTransaction(id)
            db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally { db.close();context.deleteDatabase(name) }
    }
}
