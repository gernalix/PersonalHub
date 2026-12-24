package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.soldi.SoldiActivity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.io.File

/** Emulator-only and isolated package. Never touches physical data or relaxes physical-only guards. */
@RunWith(AndroidJUnit4::class)
class SoldiTransactionsCardsQaDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @TableProbe("finance_cards")
    @Test fun oneReceiptManyProductsArrowEditAndPlainCard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(Build.MODEL.contains("sdk", true) && Build.HARDWARE in setOf("goldfish", "ranchu"))
        val marker = "Soldi QA ${UUID.randomUUID().toString().take(8)}"
        var db = PersonalHubDatabase.get(context)
        val capsule = FinanceCapsule(db)
        val account = FinanceAccount(name=marker,currency="DKK",openingBalance="100")
        val id = runBlocking {
            // Only fixtures owned by this emulator-only suite; preserve every other card.
            db.financeDao().cards().first().filter { it.name.startsWith("Soldi QA ") }.forEach { capsule.deleteCard(it.id) }
            capsule.saveAccount(account)
            val receipt = capsule.importReceipt(FinanceReceiptImport(marker, java.time.Instant.now().toString(), "DKK", account.id,
                listOf(FinanceReceiptImportItem("milk", "$marker milk", null, "6", quantity="2"), FinanceReceiptImportItem("bread", "$marker bread", null, "4")), total="12.50"))
            assertEquals(1,receipt.map { it.transactionId }.distinct().size)
            val id = receipt.first().transactionId
            assertEquals(2,db.financeDao().lineItems(id).size)
            assertEquals("-12.5",db.financeDao().transaction(id)!!.amount)
            assertEquals("87.5",FinanceCapsule.balance(account,db.financeDao().allTransactions()).toPlainString())
            assertTrue(db.financeDao().macros().first().isEmpty())
            id
        }
        ActivityScenario.launch<SoldiActivity>(Intent(context, SoldiActivity::class.java)).use {
            compose.waitUntil(20_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("$marker milk",substring=true).assertDoesNotExist()
            compose.onAllNodesWithContentDescription("Show products").onFirst().performClick()
            compose.onNodeWithText("$marker milk",substring=true).assertIsDisplayed()
            compose.onNodeWithText("2", useUnmergedTree = true).assertIsDisplayed()
            compose.onAllNodesWithText(" × ", substring = true, useUnmergedTree = true).assertCountEquals(2)
            compose.onAllNodesWithContentDescription("Hide products").onFirst().performClick()
            compose.onNodeWithText(marker).performClick()
            compose.onNodeWithText("Edit transaction").assertIsDisplayed()
            androidx.test.uiautomator.UiDevice.getInstance(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()).pressBack()
        }
        PersonalHubDatabase.closeInstance(); db=PersonalHubDatabase.get(context)
        runBlocking { assertEquals(2,db.financeDao().lineItems(id).size) }
        val pan = CharArray(16) { ('0'.code+(it+3)%10).toChar() }.concatToString()
        ActivityScenario.launch<SoldiActivity>(Intent(context, SoldiActivity::class.java)).use {
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Cards").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Cards").performClick()
            compose.onNodeWithText("Add card").performClick()
            compose.onNodeWithText("Card name").performTextInput(marker)
            compose.onNodeWithText("Expiry (MM/YYYY)").performScrollTo().performTextInput("12/2030")
            compose.onNode(hasSetTextAction() and hasText("Full number")).performScrollTo().performTextInput(pan)
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithText(pan, substring=true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(pan,substring=true).assertIsDisplayed()
            runBlocking {
                val card = db.financeDao().cards().first().single { it.name == marker }
                assertNotNull(card.number)
                assertEquals(pan, card.number)
                assertFalse(card.toString().contains(pan))
                assertFalse(com.gernalix.personalhub.core.database.capsules.sync.SyncJournal.tables(db.openHelper.readableDatabase).contains("finance_cards"))
                // Independent SQLite copy proves the complete card number is available for analysis.
                val copy = DatabaseVault.backupCurrent(context)
                android.database.sqlite.SQLiteDatabase.openDatabase(copy.path,null,android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { readback ->
                    readback.rawQuery("SELECT number FROM finance_cards WHERE id=?",arrayOf(card.id)).use { c ->
                        assertTrue(c.moveToFirst());assertEquals(card.number,c.getString(0))
                    }
                    readback.rawQuery("PRAGMA integrity_check",null).use { c -> assertTrue(c.moveToFirst());assertEquals("ok",c.getString(0)) }
                    readback.rawQuery("PRAGMA foreign_key_check",null).use { c -> assertFalse(c.moveToFirst()) }
                }
                assertTrue(String(copy.readBytes(),Charsets.ISO_8859_1).contains(pan))
                copy.delete()
            }

        }
    }
}
