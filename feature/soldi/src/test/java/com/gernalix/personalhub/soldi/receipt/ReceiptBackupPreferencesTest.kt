package com.gernalix.personalhub.soldi.receipt

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceProduct
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceReceiptImport
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceReceiptImportItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceReceiptImportResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceiptBackupPreferencesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val legacy get() = context.getSharedPreferences("soldi_receipt_import", 0)
    private val canonical get() = DatabasePreferences(context, "soldi_receipt_import")
    private val aliases get() = DatabasePreferences(context, "soldi_receipt_product_aliases")

    @Before fun reset() {
        DatabaseGate.resume()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        legacy.edit().clear().commit()
        context.getSharedPreferences("soldi_receipt_product_aliases", 0).edit().clear().commit()
    }
    @After fun cleanup() = reset()

    @Test fun selectionMigratesOnlyTheBooleanAndFutureWritesStayCanonical() {
        legacy.edit().putBoolean("chatgpt_enrichment_enabled", true).putString("token", "fixture-not-a-secret").commit()
        val preferences = ReceiptEnrichmentPreferences(context)
        assertTrue(preferences.chatGptEnabled())
        assertEquals(setOf("chatgpt_enrichment_enabled"), canonical.all.keys)
        preferences.setChatGptEnabled(false)
        assertFalse(ReceiptEnrichmentPreferences(context).chatGptEnabled())
        assertTrue(legacy.getBoolean("chatgpt_enrichment_enabled", false))
    }

    @Test fun restoredDisabledChoiceWinsOverStaleLocalEnabledChoice() {
        canonical.edit().putBoolean("chatgpt_enrichment_enabled", false).commit()
        legacy.edit().putBoolean("chatgpt_enrichment_enabled", true).commit()
        assertFalse(ReceiptEnrichmentPreferences(context).chatGptEnabled())
    }

    @Test fun restoredEmptyNamespaceKeepsTheDefaultAndDoesNotAcquireStaleChoice() {
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT INTO hub_preferences(namespace,json) VALUES('soldi_receipt_import','{}')")
        legacy.edit().putBoolean("chatgpt_enrichment_enabled", true).commit()
        assertFalse(ReceiptEnrichmentPreferences(context).chatGptEnabled())
        assertTrue(canonical.all.isEmpty())
    }

    @Test fun aliasBatchKeepsNormalizedKeysAndMatchesRestoredProductsByUuid() = runBlocking {
        val store = ReceiptProductAliasStore(context)
        val milk = FinanceProduct(id = 1, name = "Whole milk")
        val other = FinanceProduct(id = 2, name = "Øko Mælk 1L")
        val bread = FinanceProduct(id = 3, name = "Bread")
        aliases.edit().putString("alias:existing", bread.uuid).commit()

        store.rememberAll(listOf(
            FinanceReceiptImportResult("ØKO MÆLK 1000 ml", other, 42),
            FinanceReceiptImportResult("oko malk 1 l", milk, 42),
            FinanceReceiptImportResult("Wheat Bread", bread, 42),
            FinanceReceiptImportResult("", other, 42),
        ))

        val restoredMilk = milk.copy(id = 80)
        assertEquals(mapOf(
            "alias:existing" to bread.uuid,
            "alias:oko malk 1l" to milk.uuid,
            "alias:wheat bread" to bread.uuid,
        ), aliases.all)
        assertEquals(listOf(restoredMilk, restoredMilk, bread, null), ReceiptProductMatcher.matchAll(
            listOf("Øko Mælk 1000 ml", "OKO MALK 1L", "WHEAT BREAD", "unrelated"),
            listOf(restoredMilk, other, bread),
            store,
        ))
    }

    @Test fun failedAliasCommitLeavesTheReceiptAndExistingAliasesIntact() = runBlocking {
        val database = PersonalHubDatabase.get(context)
        val store = ReceiptProductAliasStore(context)
        val before = mapOf("alias:existing" to "fixture-uuid")
        aliases.edit().putString("alias:existing", "fixture-uuid").commit()
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TEMP TRIGGER reject_receipt_alias_write
            BEFORE INSERT ON hub_preferences
            WHEN NEW.namespace = 'soldi_receipt_product_aliases'
            BEGIN SELECT RAISE(ABORT, 'Fixture alias commit failed'); END
            """.trimIndent(),
        )
        val imported = FinanceCapsule(database).importReceipt(FinanceReceiptImport(
            merchant = "Fixture shop",
            occurredAt = "2026-10-12T14:00:00Z",
            currency = "DKK",
            accountId = null,
            items = listOf(
                FinanceReceiptImportItem("First product", "First product", null, "6"),
                FinanceReceiptImportItem("Second product", "Second product", null, "4"),
            ),
            total = "10",
        ))

        val failure = runCatching { store.rememberAll(imported) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("Fixture alias commit failed"))
        assertEquals(before, aliases.all)
        val written = database.financeDao().allTransactions().single()
        assertEquals(imported.first().transactionId, written.id)
        assertEquals("-10", written.amount)
        assertEquals(2, database.financeDao().lineItems(written.id).size)
    }

    @Test fun anAliasStoreCannotWriteAfterItsDatabaseIsReopened() = runBlocking {
        val store = ReceiptProductAliasStore(context)
        PersonalHubDatabase.resetForTests()
        val product = FinanceProduct(name = "Fixture product")
        val result = runCatching { store.rememberAll(listOf(FinanceReceiptImportResult("Raw name", product, 1))) }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertFalse(aliases.contains("alias:raw name"))
    }
}
