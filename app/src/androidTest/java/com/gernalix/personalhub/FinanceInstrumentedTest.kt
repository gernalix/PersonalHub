package com.gernalix.personalhub

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.gernalix.personalhub.contracts.database.HubCreateRequest
import com.gernalix.personalhub.contracts.database.HubResourceKinds
import com.gernalix.personalhub.core.hubcontext.ResourceHubAdapter
import com.gernalix.personalhub.core.ui.photo.selectedPhotoType
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.ui.test.*
import com.gernalix.luoghi.data.PlaceDeleteResult
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.*
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.soldi.SoldiActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Only the separate QA installation. Never opens an original Soldi source or real PH sandbox. */
@RunWith(AndroidJUnit4::class)
class FinanceInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun guard() {
        check(context.packageName == "com.gernalix.personalhub.qa") { "Only the isolated QA package is allowed" }
        check(DatabaseVault.folder(context)?.contains("PersonalHubSoldiQA") == true) { "Select the isolated SAF test folder" }
    }
    private fun guardQaPackage() {
        check(context.packageName == "com.gernalix.personalhub.qa") { "Only the isolated QA package is allowed" }
    }
    private fun scalar(sql: String) = PersonalHubDatabase.get(context).openHelper.readableDatabase.query(sql).use { it.moveToFirst(); it.getLong(0) }
    private fun cleanupPlacePolicyRows() {
        PersonalHubDatabase.get(context).openHelper.writableDatabase.apply {
            execSQL("DELETE FROM finance_transaction_tags WHERE transactionId IN (SELECT id FROM finance_transactions WHERE notes='QA place delete policy')")
            execSQL("DELETE FROM finance_transactions WHERE notes='QA place delete policy'")
            execSQL("DELETE FROM finance_stores WHERE placeId LIKE '761284-%'")
            execSQL("DELETE FROM places WHERE uuid LIKE '761284-%'")
        }
    }
    private fun exportedCount(expected: Long, amount: String? = null) {
        val expectedGeneration = scalar("SELECT generation FROM hub_generation")
        val deadline = System.currentTimeMillis() + 45_000
        while (System.currentTimeMillis() < deadline) {
            val receipt = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
            if (DatabaseVault.exportedGeneration(context) < expectedGeneration ||
                receipt.getLong("bundle_exported_at", 0L) <= 1L) {
                Thread.sleep(250)
                continue
            }
            val local = File.createTempFile("finance-qa-readback-", ".db", context.cacheDir)
            try {
                if (DatabaseVault.validate(context, readAutomaticProfile(context, local)) >= expectedGeneration) {
                    SQLiteDatabase.openDatabase(local.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("SELECT COUNT(*) FROM finance_transactions", null).use { assertTrue(it.moveToFirst()); assertEquals(expected, it.getLong(0)) }
                        if (amount != null) {
                            db.rawQuery("SELECT amount FROM finance_transactions", null).use {
                                assertTrue(it.moveToFirst())
                                assertEquals(0, java.math.BigDecimal(amount).compareTo(java.math.BigDecimal(it.getString(0))))
                            }
                        }
                        db.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
                    }
                    advanceSyntheticInterval(context)
                    return
                }
            } catch (_: Exception) { /* A provider rotation is retried until the bounded deadline. */ }
            finally { SQLiteDatabase.deleteDatabase(local) }
            Thread.sleep(300)
        }
        fail("Automatic SAF export did not converge: ${DatabaseVault.error(context)}")
    }

    @get:org.junit.Rule val compose = androidx.compose.ui.test.junit4.v2.createEmptyComposeRule()

    private fun await(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(25_000) {
            runCatching { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
        return compose.onNode(matcher)
    }

    private fun field(value: String) = hasText(value) and hasSetTextAction()

    private fun transactionField(value: String): SemanticsNodeInteraction {
        await(hasScrollToIndexAction()).performScrollToNode(field(value))
        return await(field(value))
    }

    @Test fun soldiEditorsFiltersAndNavigationSurviveActivityRecreation() {
        guardQaPackage()
        check(DatabaseStartupGate.status(context).ready)
        val accountId = "finance-lifecycle-account"
        runBlocking {
            val finance = FinanceCapsule(PersonalHubDatabase.get(context))
            finance.saveAccount(FinanceAccount(id = accountId, name = "QA lifecycle account", currency = "DKK"))
            finance.saveTransaction(TransactionDraft(
                title = "QA lifecycle transaction", amount = "-5", accountId = accountId,
                lineItems = listOf(LineItemDraft(name = "QA lifecycle product", unitPrice = "5")),
            ))
        }
        val plus = hasText("+") and hasClickAction()
        val back = hasText("‹") and hasClickAction()
        ActivityScenario.launch(SoldiActivity::class.java).use { scenario ->
            await(plus).performClick()
            transactionField("Titolo").performTextReplacement("QA unsaved transaction")
            transactionField("Amount").performTextReplacement("12.34")
            transactionField("Photo URL (HTTPS)").assertIsDisplayed()
            val addPhoto = hasText("Add photo") and hasClickAction()
            await(hasScrollToIndexAction()).performScrollToNode(addPhoto)
            await(addPhoto).assertIsDisplayed()
            compose.onNodeWithText("Add photos or PDFs").assertDoesNotExist()
            val addProduct = hasText("Add product to transaction") and hasClickAction()
            await(hasScrollToIndexAction()).performScrollToNode(addProduct)
            await(addProduct).performClick()
            transactionField("Prodotto 1").performTextReplacement("QA unsaved product")
            fun assertDraft() {
                transactionField("QA unsaved transaction").assertExists()
                transactionField("12.34").assertExists()
                transactionField("QA unsaved product").assertExists()
                assertEquals(0L, scalar("SELECT count(*) FROM finance_transactions WHERE amount='-12.34'"))
                assertEquals(1L, scalar("SELECT count(*) FROM finance_transactions"))
                assertEquals(1L, scalar("SELECT count(*) FROM finance_line_items"))
            }
            assertDraft()
            scenario.recreate()
            assertDraft()
            await(back).performClick()

            await(hasText("Accounts") and hasClickAction()).performClick()
            await(hasText("QA lifecycle account", substring = true)).assertExists()
            await(plus).performClick()
            await(field("Account name")).performTextReplacement("QA unsaved account")
            await(field("Initial balance")).performTextReplacement("123")
            // Confirm both edits reached the form before recreating the Activity.
            // Text input is dispatched asynchronously by the test IME.
            compose.waitForIdle()
            await(field("QA unsaved account")).assertExists()
            await(field("123")).assertExists()
            assertEquals(1L, scalar("SELECT count(*) FROM finance_accounts"))
            scenario.recreate()
            await(field("QA unsaved account")).assertExists()
            await(field("123")).assertExists()
            assertEquals(1L, scalar("SELECT count(*) FROM finance_accounts"))
            await(back).performClick()
            await(hasText("QA lifecycle account", substring = true)).assertExists()
            assertEquals(1L, scalar("SELECT count(*) FROM finance_accounts"))

            await(hasText("Home") and hasClickAction()).performClick()
            await(hasText("🔍") and hasClickAction()).performClick()
            await(field("Search in all transactions and photos")).performTextReplacement("lifecycle product")
            await(hasText("QA lifecycle transaction")).assertExists()
            scenario.recreate()
            await(field("lifecycle product")).assertExists()
            await(hasText("QA lifecycle transaction")).assertExists()
            await(back).performClick()
            await(plus).assertExists()
            assertEquals(1L, scalar("SELECT count(*) FROM finance_transactions"))
        }
    }

    @Test fun onlyOriginalPhotosCanBeAddedToSharedResourcesAndFinance() = runBlocking {
        guard()
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val resolver = context.contentResolver
        val root = requireNotNull(DocumentFile.fromTreeUri(context, Uri.parse(DatabaseVault.folder(context))))
        fun source(name: String, type: String, bytes: ByteArray): Uri {
            val file = requireNotNull(root.createFile(type, name))
            requireNotNull(resolver.openOutputStream(file.uri)).use { it.write(bytes) }
            return file.uri
        }
        val picture = java.io.ByteArrayOutputStream().use { out ->
            val bitmap = android.graphics.Bitmap.createBitmap(3, 3, android.graphics.Bitmap.Config.ARGB_8888)
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
            bitmap.recycle()
            out.toByteArray()
        }
        val document = "%PDF-1.7\nSynthetic fixture\n%%EOF".toByteArray()
        val photo = source("photo.png", "image/png", picture)
        val pdf = source("proof.pdf", "application/pdf", document)
        val fake = source("renamed.png", "image/png", document)
        assertEquals("image/png", selectedPhotoType(resolver, photo))
        assertEquals("image/png", resolver.getType(fake))
        val db = PersonalHubDatabase.get(context)
        val finance = FinanceCapsule(context)
        val payment = finance.saveTransaction(TransactionDraft(title = "Photo contract", amount = "-2"))
        val resources = ResourceHubAdapter(context)
        fun request(uri: Uri) = HubCreateRequest("Fixture",
            mapOf("kind" to HubResourceKinds.SAF_DOCUMENT, "value" to uri.toString()))
        for (invalid in listOf(pdf, fake)) {
            assertNull(selectedPhotoType(resolver, invalid))
            assertNull(resources.create(request(invalid)))
            try {
                finance.addAttachment(payment, AttachmentDraft("PHOTO_URI", invalid.toString(), mimeType = "image/png"))
                fail("Non-photo bytes were accepted")
            } catch (_: IllegalArgumentException) {
                assertTrue(db.financeDao().attachmentsOnce(payment).isEmpty())
            }
        }
        assertEquals(0, scalar("SELECT COUNT(*) FROM hub_resources"))
        assertNotNull(resources.create(request(photo)))
        val saved = finance.addAttachment(payment, AttachmentDraft("PHOTO_URI", photo.toString(), mimeType = "image/png"))
        val original = java.io.ByteArrayOutputStream()
        assertTrue(FinanceAttachmentBackup.writeSaved(db.openHelper.readableDatabase, saved.id, saved.uri, original))
        assertArrayEquals(picture, original.toByteArray())
    }

    @Test fun syntheticCrudPersistsAndReachesAutoExport() = runBlocking {
        guard()
        advanceSyntheticInterval(context)
        val db = PersonalHubDatabase.get(context)
        val finance = FinanceCapsule(db)
        assertEquals(0, scalar("SELECT count(*) FROM finance_transactions"))
        assertEquals(0, scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE '%receipt%'"))
        val id = finance.saveTransaction(TransactionDraft(title = "QA synthetic product", lineItems = listOf(com.gernalix.personalhub.core.database.capsules.soldi.LineItemDraft(name = "QA synthetic product", unitPrice = "2.5")),  amount = "-2.50", tags = "qa", fromReceipt = true))
        exportedCount(1, "-2.50")
        finance.saveTransaction(TransactionDraft(id = id, title = "QA synthetic product", lineItems = listOf(com.gernalix.personalhub.core.database.capsules.soldi.LineItemDraft(name = "QA synthetic product", unitPrice = "2.5")),  amount = "-3.75", tags = "qa", fromReceipt = false))
        exportedCount(1, "-3.75")
        val reopened = PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DATABASE_NAME)
        try {
            val record = reopened.financeDao().transaction(id)!!
            assertEquals("-3.75", record.amount)
            assertFalse(record.fromReceipt)
        } finally { reopened.close() }
        finance.deleteTransaction(id)
        exportedCount(0)
        assertEquals(0, scalar("SELECT count(*) FROM finance_transaction_tags"))
        // Leave one explicitly synthetic record for UI/read/reopen QA; original Soldi has never been read.
        finance.saveTransaction(TransactionDraft(title = "QA UI transaction", amount = "-10", fromReceipt = true))
        exportedCount(1, "-10")
    }

    @Test fun placeDeleteArchivesFinanceReferencesAndPreservesFinanceHistory() = runBlocking {
        guardQaPackage()
        cleanupPlacePolicyRows()
        val db = PersonalHubDatabase.get(context)
        val places = PlaceRepository(context)
        val placeDao = db.placeDao()
        val financeDao = db.financeDao()
        val finance = FinanceCapsule(db)
        try {
            val freePlace = "761284-free-place"
            placeDao.upsertPlace(PlaceEntity(uuid = freePlace, nickname = "QA delete free"))
            assertEquals(PlaceDeleteResult.Deleted, places.deletePlace(freePlace))
            assertNull(placeDao.getPlace(freePlace))

            val transactionPlace = "761284-transaction-place"
            placeDao.upsertPlace(PlaceEntity(uuid = transactionPlace, nickname = "QA delete transaction"))
            val transactionId = finance.saveTransaction(
                TransactionDraft(
                    title = "QA place linked transaction",
                    amount = "-4.20",
                    placeId = transactionPlace,
                    notes = "QA place delete policy",
                )
            )
            // Current saves use shared links. Seed the historical transaction
            // column explicitly to exercise the legacy deletion safeguard.
            db.openHelper.writableDatabase.execSQL(
                "UPDATE finance_transactions SET placeId=? WHERE id=?",
                arrayOf<Any>(transactionPlace, transactionId),
            )
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
                "DELETE FROM finance_stores WHERE placeId=?",
                arrayOf(transactionPlace),
            )
            assertEquals(PlaceDeleteResult.ArchivedBecauseReferenced, places.deletePlace(transactionPlace))
            assertTrue(requireNotNull(placeDao.getPlace(transactionPlace)).archived)
            assertEquals(transactionPlace, requireNotNull(financeDao.transaction(transactionId)).placeId)

            val storePlace = "761284-store-place"
            placeDao.upsertPlace(PlaceEntity(uuid = storePlace, nickname = "QA delete store"))
            financeDao.add(FinanceStore(storePlace, chainId = null))
            assertEquals(PlaceDeleteResult.ArchivedBecauseReferenced, places.deletePlace(storePlace))
            assertTrue(requireNotNull(placeDao.getPlace(storePlace)).archived)
            assertNotNull(financeDao.store(storePlace))

            assertEquals(PlaceDeleteResult.NotFound, places.deletePlace("761284-missing-place"))
        } finally {
            cleanupPlacePolicyRows()
        }
    }
}
