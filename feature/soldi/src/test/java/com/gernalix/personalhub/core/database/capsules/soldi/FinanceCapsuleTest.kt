package com.gernalix.personalhub.core.database.capsules.soldi

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.FinanceAttachmentBackup
import com.gernalix.personalhub.core.database.HubPhotoMediaStore
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseVault
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.gernalix.personalhub.soldi.FinancePhotoSemanticEngine
import com.gernalix.personalhub.soldi.FinanceSemanticModelSpec
import com.gernalix.personalhub.soldi.SoldiAttachmentProvider
import java.io.FileNotFoundException
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])

class FinanceCapsuleTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun database(block: suspend (PersonalHubDatabase, FinanceCapsule) -> Unit) = runBlocking {
        val name = "finance-${UUID.randomUUID()}.db"
        val owner = PersonalHubDatabase.openTemporary(context, name)
        try { block(owner, FinanceCapsule(owner)) } finally { owner.close(); context.deleteDatabase(name) }
    }
    private fun scalar(db: PersonalHubDatabase, sql: String): Long = db.openHelper.writableDatabase.query(sql).use { it.moveToFirst(); it.getLong(0) }
    private suspend fun rejects(block: suspend () -> Unit) { try { block(); fail("Expected rejection") } catch (e: Exception) { /* the enclosing assertions verify no partial writes */ } }

    @Test fun productPhotoAssociationSurvivesReorderAndFailedEdit() = database { db, finance ->
        val account = FinanceAccount(id = "photo-account", name = "Fixture", currency = "DKK")
        finance.saveAccount(account)
        val first = LineItemDraft(name = "A", unitPrice = "1", uuid = "line-a")
        val second = LineItemDraft(name = "B", unitPrice = "2", uuid = "line-b")
        val draft = TransactionDraft(title = "Purchase", amount = "-3", accountId = account.id, lineItems = listOf(first, second))
        val id = finance.saveTransaction(draft)
        val attachment = finance.addAttachment(id, AttachmentDraft("PHOTO_ITEM:line-a", "content://fixture/original", mimeType = "image/jpeg"))
        val bytes = byteArrayOf(1, 2, 3, 4)
        com.gernalix.personalhub.core.database.FinanceAttachmentBackup.capture(db.openHelper.writableDatabase, attachment.id, attachment.uri, bytes.inputStream())
        finance.saveTransaction(draft.copy(id = id, lineItems = listOf(second, first)))
        assertEquals(listOf("line-b", "line-a"), db.financeDao().lineItems(id).map { it.uuid })
        assertEquals(attachment.id, db.financeDao().attachmentsOnce(id).single().id)
        val saved = java.io.ByteArrayOutputStream()
        assertTrue(com.gernalix.personalhub.core.database.FinanceAttachmentBackup.writeSaved(db.openHelper.readableDatabase, attachment.id, attachment.uri, saved))
        assertArrayEquals(bytes, saved.toByteArray())
        rejects { finance.saveTransaction(draft.copy(id = id, lineItems = listOf(first.copy(name = "")))) }
        assertEquals(attachment.id, db.financeDao().attachmentsOnce(id).single().id)
        finance.saveTransaction(draft.copy(id = id, lineItems = listOf(second)))
        assertTrue(db.financeDao().attachmentsOnce(id).isEmpty())
    }

    @Test fun newAttachmentsArePhotosOnlyAndExistingDocumentsRemainReadable() = database { db, finance ->
        val id = finance.saveTransaction(TransactionDraft(title = "Earlier transaction", amount = "-2"))
        val old = FinanceAttachment(transactionId = id, kind = "URI", uri = "content://fixture/old", mimeType = "application/pdf")
        db.financeDao().add(old)
        val before = scalar(db, "SELECT generation FROM hub_generation")
        listOf(
            AttachmentDraft("URI", old.uri),
            AttachmentDraft("DOCUMENT", old.uri, mimeType = "application/pdf"),
            AttachmentDraft("PHOTO_URI", old.uri, mimeType = "application/pdf"),
            AttachmentDraft("PHOTO_ITEM:line", old.uri, mimeType = "text/plain"),
            AttachmentDraft("PHOTO_URL", "http://example.org/image"),
        ).forEach { draft -> rejects { finance.addAttachment(id, draft) } }
        assertEquals(before, scalar(db, "SELECT generation FROM hub_generation"))
        assertEquals(listOf(old), db.financeDao().attachmentsOnce(id))
    }

    @Test fun retainingLegacyPhotosReusesMatchingBytesAndRetriesChangedSources() = database { db, finance ->
        val transaction = finance.saveTransaction(TransactionDraft(title = "Photos", amount = "-3"))
        val kept = finance.addAttachment(transaction, AttachmentDraft("PHOTO_URI", "content://fixture/kept"))
        val changed = FinanceAttachment(transactionId = transaction, kind = "FILE",
            uri = "content://fixture/current", mimeType = "IMAGE/JPEG")
        db.financeDao().add(changed)
        val missing = finance.addAttachment(transaction, AttachmentDraft("PHOTO_URI", "content://fixture/missing"))
        val sqlite = db.openHelper.writableDatabase
        assertTrue(FinanceAttachmentBackup.savedAttachmentSources(sqlite).isEmpty())
        val existing = byteArrayOf(1, 2, 3)
        val replacement = byteArrayOf(4, 5, 6)
        FinanceAttachmentBackup.capture(sqlite, kept.id, kept.uri, existing.inputStream())
        FinanceAttachmentBackup.capture(sqlite, changed.id, "content://fixture/stale", existing.inputStream())
        val opened = mutableListOf<String>()
        val resolver = shadowOf(context.contentResolver)
        for (row in listOf(kept, changed, missing)) {
            resolver.registerInputStreamSupplier(Uri.parse(row.uri)) {
                opened.add(row.id)
                replacement.inputStream()
            }
        }
        val permissionContext = object : ContextWrapper(context) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int =
                PackageManager.PERMISSION_GRANTED
        }
        FinanceCapsule(db, permissionContext).retainLegacyPhotos()

        assertEquals(setOf(changed.id, missing.id), opened.toSet())
        assertEquals(2, opened.size)
        for ((row, bytes) in listOf(kept to existing, changed to replacement, missing to replacement)) {
            val saved = java.io.ByteArrayOutputStream()
            assertTrue(FinanceAttachmentBackup.writeSaved(sqlite, row.id, row.uri, saved))
            assertArrayEquals(bytes, saved.toByteArray())
        }
    }

    @Test fun transactionTagsObserveEditsRenamesAndRemovalWithoutChangingTransactionIds() = database { db, finance ->
        val id = finance.saveTransaction(TransactionDraft(title = "Milk", amount = "-3", tags = "food"))
        val uuid = db.financeDao().transaction(id)!!.uuid
        val ref = HubEntityRef("soldi", "transaction", uuid)
        val shared = SharedTagEngine(db)
        coroutineScope {
            val updates = Channel<Map<String, List<String>>>(Channel.UNLIMITED)
            val observer = launch { finance.transactionTagNames.collect { updates.send(it) } }
            suspend fun awaitTags(expected: List<String>) = withTimeout(10_000) {
                while (updates.receive()[uuid].orEmpty() != expected) { /* await Room invalidation */ }
            }
            try {
                awaitTags(listOf("food"))
                shared.replaceByNames(ref, HubTagNamespaces.SOLDI, listOf("weekly"))
                awaitTags(listOf("weekly"))
                val tag = shared.tags(ref).single()
                shared.rename(tag.id, "Groceries")
                awaitTags(listOf("Groceries"))
                // Global tags must not leak into the transaction's local tag list.
                shared.replaceByNames(ref, HubTagNamespaces.GLOBAL, listOf("global"))
                shared.replaceByNames(ref, HubTagNamespaces.SOLDI, emptyList())
                awaitTags(emptyList())
                assertEquals(listOf(id), db.financeDao().allTransactions().map { it.id })
            } finally {
                observer.cancelAndJoin()
                updates.close()
            }
        }
    }

    @Test fun productsChainsTagsAndPlacesAreSharedWithAtomicCrudAndJournal() = database { db, finance ->
        db.openHelper.writableDatabase.execSQL("INSERT INTO places(uuid,nickname,created_at,updated_at,archived) VALUES ('qa-place','QA place',1,1,0)")
        val d = TransactionDraft(title = "Milk", lineItems = listOf(LineItemDraft(name = "Milk", unitPrice = "2.5")), amount = "-12,50", chain = "Shop", placeId = "qa-place", tags = "food, food, weekly")
        val first = finance.saveTransaction(d)
        val second = finance.saveTransaction(d)
        assertNotEquals(db.financeDao().lineItems(first).single().uuid, db.financeDao().lineItems(second).single().uuid)
        assertEquals(d.lineItems.single().uuid, db.financeDao().lineItems(first).single().uuid)
        assertEquals(1, scalar(db, "SELECT count(*) FROM finance_products"))
        assertEquals(1, scalar(db, "SELECT count(*) FROM finance_chains"))
        assertEquals(1, scalar(db, "SELECT count(*) FROM places"))
        assertEquals(2, scalar(db, "SELECT count(*) FROM hub_tags WHERE namespace='soldi'"))
        assertEquals(4, scalar(db, "SELECT count(*) FROM hub_tag_assignments WHERE target_binding_id IN (SELECT id FROM hub_entity_bindings WHERE module_id='soldi' AND entity_kind='transaction')"))
        val created = db.financeDao().transaction(first)!!.createdAt
        finance.saveTransaction(d.copy(id = first, amount = "-15", tags = "weekly"))
        assertEquals(created, db.financeDao().transaction(first)!!.createdAt)
        assertEquals("-15", db.financeDao().transaction(first)!!.amount)
        val generation = scalar(db, "SELECT generation FROM hub_generation")
        rejects { finance.saveTransaction(d.copy(title = "Rollback product", placeId = "missing")) }
        assertEquals(generation, scalar(db, "SELECT generation FROM hub_generation"))
        assertEquals(1, scalar(db, "SELECT count(*) FROM finance_products"))
        rejects { finance.deleteProduct(db.financeDao().productId("Milk")!!) }
        finance.deleteTransaction(first); finance.deleteTransaction(second)
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_transaction_tags"))
        finance.deleteProduct(db.financeDao().productId("Milk")!!)
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_products"))
        db.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun receiptOriginIsOnlyABooleanAndMoneyAndTimeRemainExact() = database { db, finance ->
        val id = finance.saveTransaction(TransactionDraft(title = "External purchase", amount = "-123.45", fromReceipt = true))
        assertTrue(db.financeDao().transaction(id)!!.fromReceipt)
        finance.saveTransaction(TransactionDraft(id = id, title = "External purchase", amount = "-123.45", fromReceipt = false))
        assertFalse(db.financeDao().transaction(id)!!.fromReceipt)
        assertEquals(0, scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND (name LIKE '%receipt%' OR name LIKE '%soldi%')"))
        val before = scalar(db, "SELECT generation FROM hub_generation")
        rejects { finance.saveTransaction(TransactionDraft(title = "invalid", amount = "NaN")) }
        assertEquals(before, scalar(db, "SELECT generation FROM hub_generation"))
        assertEquals("2026-09-04T10:00:00Z", FinanceCapsule.utc("2026-09-04T12:00:00+02:00"))
        assertEquals("12345678901234567890.01", FinanceCapsule.decimal("12345678901234567890,01"))
    }

    @Test fun editorTransactionDoesNotCommitMovementOrRecurrenceWhenAnAttachmentFails() = database { db, finance ->
        val dao = db.financeDao()
        val account = finance.saveAccount(FinanceAccount(name = "Fixture debit", currency = "DKK"))
        val day = LocalDate.of(2026, 10, 12)
        val draft = TransactionDraft(
            title = "Fixture payment", amount = "-50", accountId = account, tags = "fixture-expense",
            occurredAt = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toString(),
        )
        val recurrence = RecurrenceDraft(
            title = draft.title, amount = draft.amount, currency = draft.currency, accountId = account,
            dayOfMonth = day.dayOfMonth, startDate = day.toString(), tags = draft.tags,
        )
        val attachment = AttachmentDraft("PHOTO_URI", "content://fixture/accepted", mimeType = "image/png")
        val rejected = AttachmentDraft("PHOTO_URI", "content://fixture/rejected", mimeType = "image/png")
        rejectFixtureAttachment(db)
        val beforeGeneration = scalar(db, "SELECT generation FROM hub_generation")

        rejects { finance.saveTransactionFromEditor(draft, recurrence, listOf(attachment, rejected)) }
        assertEquals(beforeGeneration, scalar(db, "SELECT generation FROM hub_generation"))
        assertTrue(dao.allTransactions().isEmpty())
        assertTrue(dao.enabledRecurrences().isEmpty())
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_attachments"))
        assertEquals(0, scalar(db, "SELECT count(*) FROM hub_tags WHERE name='fixture-expense'"))

        val saved = finance.saveTransactionFromEditor(draft, recurrence, listOf(attachment))
        assertEquals(saved, dao.transactionByUuid(saved.uuid))
        assertEquals(listOf(saved.id), dao.allTransactions().map { it.id })
        assertEquals(dao.enabledRecurrences().single().id, saved.recurrenceId)
        assertEquals(day.toString(), saved.occurrenceKey)
        assertEquals(listOf(attachment.uri), dao.attachmentsOnce(saved.id).map { it.uri })
        assertTrue(finance.materializeDueRecurrences(day).isEmpty())
    }

    @Test fun editorTransferRollsBackBothLegsAndKeepsTheRecurringOccurrenceOnEdit() = database { db, finance ->
        val dao = db.financeDao()
        val source = finance.saveAccount(FinanceAccount(name = "Fixture source", currency = "DKK"))
        val target = finance.saveAccount(FinanceAccount(name = "Fixture target", currency = "DKK"))
        val day = LocalDate.of(2026, 10, 12)
        val draft = TransferDraft(
            title = "Fixture transfer", sourceAccountId = source, targetAccountId = target,
            sourceAmount = "120", targetAmount = "120",
            occurredAt = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toString(),
        )
        val recurrence = RecurrenceDraft(
            title = draft.title, amount = draft.sourceAmount, currency = "DKK", accountId = source,
            dayOfMonth = day.dayOfMonth, startDate = day.toString(), kind = "TRANSFER",
            targetAccountId = target, targetAmount = draft.targetAmount,
        )
        val attachment = AttachmentDraft("PHOTO_URI", "content://fixture/accepted", mimeType = "image/png")
        val rejected = AttachmentDraft("PHOTO_URI", "content://fixture/rejected", mimeType = "image/png")
        rejectFixtureAttachment(db)

        rejects { finance.saveTransferFromEditor(draft, recurrence, listOf(attachment, rejected)) }
        assertTrue(dao.allTransactions().isEmpty())
        assertTrue(dao.enabledRecurrences().isEmpty())
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_transfers"))
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_attachments"))

        val saved = finance.saveTransferFromEditor(draft, recurrence, listOf(attachment))
        val originalLegs = dao.allTransactions()
        val edit = draft.copy(
            transferId = saved.id, title = "Edited transfer", sourceAmount = "130", targetAmount = "130",
            occurredAt = day.plusDays(1).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toString(),
        )
        rejects { finance.saveTransferFromEditor(edit, null, listOf(rejected)) }
        assertEquals(originalLegs, dao.allTransactions())
        assertEquals(listOf(attachment.uri), dao.attachmentsOnce(saved.sourceTransactionId).map { it.uri })

        assertEquals(saved, finance.saveTransferFromEditor(edit, null, emptyList()))
        val legs = dao.allTransactions()
        assertEquals(setOf("-130", "130"), legs.map { it.amount }.toSet())
        assertEquals(setOf(saved.sourceTransactionId, saved.targetTransactionId), legs.map { it.id }.toSet())
        assertEquals(setOf(dao.enabledRecurrences().single().id), legs.map { it.recurrenceId }.toSet())
        assertEquals(setOf(day.toString()), legs.map { it.occurrenceKey }.toSet())
        assertTrue(finance.materializeDueRecurrences(day).isEmpty())

        val sql = db.openHelper.writableDatabase
        val historyCount = scalar(db, "SELECT count(*) FROM mutation_events")
        sql.execSQL("""CREATE TRIGGER reject_second_leg BEFORE DELETE ON finance_transactions
            WHEN OLD.id = ${saved.targetTransactionId}
            BEGIN SELECT RAISE(ABORT, 'synthetic second leg fault'); END""")
        rejects { finance.deleteTransaction(saved.sourceTransactionId) }
        assertEquals(legs, dao.allTransactions())
        assertEquals(listOf(attachment.uri), dao.attachmentsOnce(saved.sourceTransactionId).map { it.uri })
        assertEquals(1, scalar(db, "SELECT count(*) FROM finance_transfers"))
        assertEquals(historyCount, scalar(db, "SELECT count(*) FROM mutation_events"))
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        sql.execSQL("DROP TRIGGER reject_second_leg")
        finance.deleteTransaction(saved.sourceTransactionId)
        assertTrue(dao.attachmentsOnce(saved.sourceTransactionId).isEmpty())
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_transfers"))
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        rejects { finance.saveTransferFromEditor(edit, null, emptyList()) }
        assertTrue(dao.allTransactions().isEmpty())
    }

    private fun rejectFixtureAttachment(db: PersonalHubDatabase) {
        db.openHelper.writableDatabase.execSQL(
            """
            CREATE TEMP TRIGGER reject_fixture_attachment
            BEFORE INSERT ON finance_attachments
            WHEN NEW.uri = 'content://fixture/rejected'
            BEGIN SELECT RAISE(ABORT, 'Fixture attachment failed'); END
            """.trimIndent(),
        )
    }

    @Test fun photoBackfillContinuesWhenTheCurrentAttachmentIsDeletedDuringRead() = database { _, finance ->
        val transactionId = finance.saveTransaction(TransactionDraft(title = "Fixture photo", amount = "-5"))
        val deleted = finance.addAttachment(transactionId, AttachmentDraft("PHOTO_URI", "content://fixture/deleted"))
        val remaining = finance.addAttachment(transactionId, AttachmentDraft("PHOTO_URI", "content://fixture/remaining"))
        val reading = CompletableDeferred<Unit>()
        val deletedFromDatabase = CompletableDeferred<Unit>()
        val resolver = shadowOf(context.contentResolver)
        val deletedUri = Uri.parse(SoldiAttachmentProvider.reference(context, deleted.id, deleted.uri))
        val remainingUri = Uri.parse(SoldiAttachmentProvider.reference(context, remaining.id, remaining.uri))
        resolver.registerInputStreamSupplier(deletedUri) {
            reading.complete(Unit)
            runBlocking { withTimeout(10_000) { deletedFromDatabase.await() } }
            throw FileNotFoundException("Fixture source was deleted")
        }
        resolver.registerInputStreamSupplier(remainingUri) {
            throw FileNotFoundException("Fixture source is unreadable")
        }

        FinancePhotoSemanticEngine(context, finance).use { engine ->
            coroutineScope {
                val backfill = async { engine.backfill(listOf(deleted, remaining)) }
                try {
                    withTimeout(10_000) { reading.await() }
                    finance.deleteAttachment(deleted.id)
                } finally {
                    deletedFromDatabase.complete(Unit)
                }
                withTimeout(10_000) { backfill.await() }
            }
        }

        assertNull(finance.photoIndex(deleted.id))
        val processed = requireNotNull(finance.photoIndex(remaining.id))
        assertEquals("ERROR", processed.status)
        assertEquals("Fixture source is unreadable", processed.error)
    }

    @Test fun photoIndexCannotPublishForAReplacedSourceAndReusesIdenticalBytes() = database { db, finance ->
        val id = finance.saveTransaction(TransactionDraft(title = "Fixture photo", amount = "-5"))
        val original = finance.addAttachment(id, AttachmentDraft("PHOTO_URI", "content://fixture/original"))
        val bytes = byteArrayOf(3, 1, 4)
        val embedding = byteArrayOf(6, 2, 8)
        val originalIndex = FinancePhotoIndex(
            attachmentId = original.id,
            transactionId = id,
            sourceRef = original.uri,
            sourceHash = HubPhotoMediaStore.sha256(bytes),
            modelId = FinanceSemanticModelSpec.MODEL_ID,
            modelVersion = FinanceSemanticModelSpec.MODEL_VERSION,
            embedding = embedding,
            ocrText = "Fixture OCR",
            status = "READY",
        )
        assertTrue(finance.putPhotoIndexIfAttachmentCurrent(original, originalIndex))
        val replacement = original.copy(uri = "content://fixture/replacement")
        db.openHelper.writableDatabase.execSQL(
            "UPDATE finance_attachments SET uri=? WHERE id=?", arrayOf(replacement.uri, replacement.id),
        )
        assertFalse(finance.putPhotoIndexIfAttachmentCurrent(original, originalIndex.copy(status = "ERROR")))
        assertTrue(finance.photoSearchEntries.first().isEmpty())
        assertTrue(finance.photoSearchVectors(FinanceSemanticModelSpec.MODEL_ID, FinanceSemanticModelSpec.MODEL_VERSION).isEmpty())

        val reads = AtomicInteger()
        val replacementUri = Uri.parse(SoldiAttachmentProvider.reference(context, replacement.id, replacement.uri))
        shadowOf(context.contentResolver).registerInputStreamSupplier(replacementUri) {
            reads.incrementAndGet()
            bytes.inputStream()
        }
        FinancePhotoSemanticEngine(context, finance).use { engine ->
            engine.backfill(listOf(replacement))
            engine.backfill(listOf(replacement))
        }
        val ready = requireNotNull(finance.photoIndex(replacement.id))
        assertEquals(replacement.id, finance.photoSearchEntries.first().single().attachmentId)
        assertEquals("READY", ready.status)
        assertEquals(replacement.uri, ready.sourceRef)
        assertEquals("Fixture OCR", ready.ocrText)
        assertArrayEquals(embedding, ready.embedding)
        assertEquals(1, reads.get())

        finance.deleteAttachment(replacement.id)
        assertFalse(finance.putPhotoIndexIfAttachmentCurrent(replacement, ready.copy(status = "ERROR")))
        assertNull(finance.photoIndex(replacement.id))
    }

    @Test fun searchProjectionIgnoresProgressAndLoadsOnlyCurrentModelVectors() = database { _, finance ->
        val id = finance.saveTransaction(TransactionDraft(title = "Fixture catalog", amount = "-5"))
        val ready = finance.addAttachment(id, AttachmentDraft("PHOTO_URI", "content://fixture/ready"))
        val pending = finance.addAttachment(id, AttachmentDraft("PHOTO_URI", "content://fixture/pending"))
        val oldModel = finance.addAttachment(id, AttachmentDraft("PHOTO_URI", "content://fixture/old-model"))
        val index = FinancePhotoIndex(
            attachmentId = ready.id,
            transactionId = id,
            sourceRef = ready.uri,
            sourceHash = "fixture-hash",
            modelId = FinanceSemanticModelSpec.MODEL_ID,
            modelVersion = FinanceSemanticModelSpec.MODEL_VERSION,
            ocrText = "Fixture text",
            embedding = byteArrayOf(1, 2, 3, 4),
            status = "READY",
        )
        assertTrue(finance.putPhotoIndexIfAttachmentCurrent(ready, index))
        assertTrue(finance.putPhotoIndexIfAttachmentCurrent(oldModel, index.copy(
            attachmentId = oldModel.id, sourceRef = oldModel.uri, modelVersion = "previous",
        )))
        val before = finance.photoSearchEntries.first()
        val progress = index.copy(
            attachmentId = pending.id, sourceRef = pending.uri, embedding = null, ocrText = "", status = "INDEXING",
        )
        assertTrue(finance.putPhotoIndexIfAttachmentCurrent(pending, progress))
        assertEquals(before, finance.photoSearchEntries.first())
        assertTrue(finance.putPhotoIndexIfAttachmentCurrent(pending, progress.copy(status = "ERROR")))
        assertEquals(before, finance.photoSearchEntries.first())
        val vectors = finance.photoSearchVectors(index.modelId, index.modelVersion)
        assertEquals(ready.id, vectors.single().attachmentId)
        assertArrayEquals(index.embedding, vectors.single().embedding)
        assertTrue(before.all { it.ocrText == "Fixture text" })
    }

    @Test fun semanticIndexAndOwnedItemsRespectAttachmentAndTransactionLifecycle() = database { db, finance ->
        val transactionId = finance.saveTransaction(
            TransactionDraft(title = "Jacket", amount = "-100", currency = "DKK"),
        )
        val attachment = finance.addAttachment(
            transactionId,
            AttachmentDraft(
                kind = "PHOTO_URI",
                uri = "content://qa/jacket",
                title = "front",
                mimeType = "image/jpeg",
            ),
        )
        assertTrue(finance.putPhotoIndexIfAttachmentCurrent(
            attachment,
            FinancePhotoIndex(
                attachmentId = attachment.id,
                transactionId = transactionId,
                sourceRef = attachment.uri,
                sourceHash = "sha",
                modelId = "tinyclip",
                modelVersion = "1",
                embedding = byteArrayOf(1, 2, 3, 4),
                status = "READY",
            ),
        ))
        val owned = finance.trackOwnedItem(transactionId, "Black jacket", attachment.id)
        assertEquals("Black jacket", finance.ownedItem(owned.uuid)?.name)
        assertEquals(attachment.id, finance.ownedItem(owned.uuid)?.primaryAttachmentId)
        assertEquals(1, scalar(db, "SELECT count(*) FROM finance_photo_index"))

        finance.deleteAttachment(attachment.id)
        assertEquals(0, scalar(db, "SELECT count(*) FROM finance_photo_index"))
        assertNull(finance.ownedItem(owned.uuid)?.primaryAttachmentId)

        finance.removeOwnedItem(owned.uuid)
        assertNull(finance.ownedItem(owned.uuid))

        val second = finance.trackOwnedItem(transactionId, "Replacement")
        finance.deleteTransaction(transactionId)
        assertNull(finance.ownedItem(second.uuid))
        db.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

}
