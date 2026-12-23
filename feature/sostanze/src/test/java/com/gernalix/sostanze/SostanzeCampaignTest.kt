package com.gernalix.sostanze

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTitle
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import com.gernalix.sostanze.data.*
import com.gernalix.sostanze.domain.*
import com.gernalix.sostanze.ui.groupSubstanceTags
import com.gernalix.sostanze.ui.successRecordedMessage
import com.supercontacts.app.data.local.ContactEntity
import com.supercontacts.app.data.local.ContactFieldEntity
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import androidx.room.withTransaction
import com.gernalix.sostanze.hub.SubstancesHistoryUndo
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])

class SostanzeCampaignTest {
    private fun intakeTransaction(db: PersonalHubDatabase, id: Long) = MutationEventStore.recent(db.openHelper.readableDatabase)
        .first { it.eventType == "substances.intake.created" && it.entityId == id.toString() }.transactionId

    private fun intakeEditTransaction(db: PersonalHubDatabase, id: Long) = db.openHelper.readableDatabase.query(
        "SELECT m.transaction_id FROM mutation_events m JOIN hub_local_changes l ON l.transaction_id=m.transaction_id WHERE m.event_type='substances.intake.updated' AND m.entity_id=? ORDER BY l.sequence DESC LIMIT 1",
        arrayOf(id.toString()),
    ).use { it.moveToFirst(); it.getString(0) }

    private fun intakeDeletionTransaction(db: PersonalHubDatabase, id: Long) = db.openHelper.readableDatabase.query(
        "SELECT m.transaction_id FROM mutation_events m JOIN hub_local_changes l ON l.transaction_id=m.transaction_id WHERE m.event_type='substances.intake.deleted' AND m.entity_id=? ORDER BY l.sequence DESC LIMIT 1",
        arrayOf(id.toString()),
    ).use { it.moveToFirst(); it.getString(0) }

    @Test fun deletionUndoRestoresSameIdentityPrescriptionAndCanonicalLinksAfterRestock() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.5)) as SubstanceSaveOutcome.Saved).id
        val prescription = repository.savePrescription(PrescriptionEntity(substanceId = id,
            prescriptionEpochDay = LocalDate.now().toEpochDay(), quantityPrescribed = 3.0,
            refillEveryMonths = 1, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0))
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO hub_entity_bindings(id,module_id,entity_kind,canonical_id,lifecycle,updated_at) VALUES('delete-binding','substances','intake',?,'ACTIVE',1)", arrayOf(original.canonicalId))
        sql.execSQL("INSERT INTO hub_contexts(id,title,created_at,updated_at) VALUES('delete-context','Kept context',1,1)")
        sql.execSQL("INSERT INTO hub_context_members(context_id,entity_id,role,position,entity_canonical_id) VALUES('delete-context','delete-binding','',0,?)", arrayOf(original.canonicalId))
        assertTrue(repository.deleteIntake(intake))
        val transaction = intakeDeletionTransaction(db, intake)
        assertTrue(SubstancesHistoryUndo.available(sql, transaction))
        repository.setStock(id, 10.0)
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(original, db.dao().intakeById(intake))
        assertEquals(9.5, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertEquals(2, requireNotNull(db.dao().prescriptionById(prescription)).remainingDoses)
        sql.query("SELECT entity_canonical_id FROM hub_context_members WHERE context_id='delete-context'").use {
            assertTrue(it.moveToFirst()); assertEquals(original.canonicalId, it.getString(0))
        }
        sql.query("SELECT lifecycle FROM hub_entities WHERE canonical_id=?", arrayOf(original.canonicalId)).use {
            assertTrue(it.moveToFirst()); assertEquals("ACTIVE", it.getString(0))
        }
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
    }

    @Test fun deletionUndoClampsHistoricalConsumptionAndKeepsLaterIntake() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 5.0).copy(prn = true)) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id, quantity = 2.0) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.deleteIntake(intake)
        val transaction = intakeDeletionTransaction(db, intake)
        val laterId = (repository.recordIntake(id, quantity = 3.0, idempotencyKey = "after-deletion") as IntakeOutcome.Recorded).id
        val later = requireNotNull(db.dao().intakeById(laterId))
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(original.copy(appliedStockDelta = 0.0), db.dao().intakeById(intake))
        assertEquals(later, db.dao().intakeById(laterId))
        assertEquals(0.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun deletionUndoGroupRejectsAllMembersWhenAParentUnitChanged() = database { db, repository ->
        val first = (repository.saveSubstance(substance("First deleted")) as SubstanceSaveOutcome.Saved).id
        val second = (repository.saveSubstance(substance("Second deleted")) as SubstanceSaveOutcome.Saved).id
        val firstIntake = (repository.recordIntake(first) as IntakeOutcome.Recorded).id
        val secondIntake = (repository.recordIntake(second) as IntakeOutcome.Recorded).id
        db.withTransaction { repository.deleteIntake(firstIntake); repository.deleteIntake(secondIntake) }
        val transaction = intakeDeletionTransaction(db, firstIntake)
        assertEquals(transaction, intakeDeletionTransaction(db, secondIntake))
        db.dao().updateSubstance(requireNotNull(db.dao().substanceById(second)).copy(stockUnit = "ml"))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertNull(db.dao().intakeById(firstIntake)); assertNull(db.dao().intakeById(secondIntake))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(first)).stockCurrent, 0.0)
        assertTrue(LocalHistoryStore.byTransaction(db.openHelper.readableDatabase, transaction).all { it.revertedBy == null })
    }

    @Test fun deletionUndoOnlyReversesTheActualPrescriptionRefund() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val prescription = repository.savePrescription(PrescriptionEntity(substanceId = id,
            prescriptionEpochDay = LocalDate.now().toEpochDay(), quantityPrescribed = 3.0,
            refillEveryMonths = 1, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0))
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        db.dao().updatePrescriptionRemaining(prescription, 4)
        repository.deleteIntake(intake)
        assertTrue(SubstancesHistoryUndo.undo(db, intakeDeletionTransaction(db, intake)))
        assertEquals(4, requireNotNull(db.dao().prescriptionById(prescription)).remainingDoses)
    }

    @Test fun quickUndoIsRecordedAsCompensationAndDoesNotOfferRecursiveUndo() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        assertTrue(repository.undoLastIntake(id))
        val transaction = intakeDeletionTransaction(db, intake)
        assertTrue(MutationEventStore.byTransaction(db.openHelper.readableDatabase, transaction).all { it.actorSource == "hub_undo" })
        assertFalse(SubstancesHistoryUndo.available(db.openHelper.readableDatabase, transaction))
    }

    @Test fun deletionUndoRejectsAnIdentityThatWasRecreatedLater() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.deleteIntake(intake)
        val transaction = intakeDeletionTransaction(db, intake)
        db.dao().insertIntake(original)
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(original, db.dao().intakeById(intake))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun unclassifiedLegacyDeletionIsNotAssumedToBeAUserDelete() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        db.dao().deleteIntake(requireNotNull(db.dao().intakeById(intake)))
        assertFalse(SubstancesHistoryUndo.available(db.openHelper.readableDatabase, intakeDeletionTransaction(db, intake)))
    }

    @Test fun deletionUndoRejectsAReusedTapKeyWithoutDuplicatingTheNewReceipt() = database { db, repository ->
        val id = (repository.saveSubstance(substance().copy(prn = true)) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id, idempotencyKey = "same-tap") as IntakeOutcome.Recorded).id
        repository.deleteIntake(intake)
        val transaction = intakeDeletionTransaction(db, intake)
        val replacement = (repository.recordIntake(id, idempotencyKey = "same-tap") as IntakeOutcome.Recorded).id
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertNull(db.dao().intakeById(intake)); assertNotNull(db.dao().intakeById(replacement))
        assertEquals(8.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun editUndoPreservesOriginalShortfallInsteadOfConsumingALaterRestock() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.5)) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.editIntake(intake, original.timestampMs + 60_000, 2.0)
        val transaction = intakeEditTransaction(db, intake)
        repository.setStock(id, 10.0)
        assertTrue(SubstancesHistoryUndo.available(db.openHelper.readableDatabase, transaction))
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(original, db.dao().intakeById(intake))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
    }

    @Test fun editUndoClampsInventoryAndPreservesLaterIntakeWithoutTruncatingRequestedQuantity() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 10.0).copy(prn = true)) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id, quantity = 5.0) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.editIntake(intake, original.timestampMs + 60_000, 1.0)
        val transaction = intakeEditTransaction(db, intake)
        val laterId = (repository.recordIntake(id, quantity = 4.0, idempotencyKey = "later") as IntakeOutcome.Recorded).id
        val later = requireNotNull(db.dao().intakeById(laterId))
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(original.copy(appliedStockDelta = -2.0), db.dao().intakeById(intake))
        assertEquals(later, db.dao().intakeById(laterId))
        assertEquals(0.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun timeEditUndoRestoresDistinctLegacyTimestampsAndKeepsCanonicalBinding() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val initial = requireNotNull(db.dao().intakeById(intake))
        val legacy = initial.copy(timestampMs = initial.timestampMs + 123, timestampUtc = initial.timestampUtc + 456)
        db.dao().updateIntake(legacy)
        repository.editIntake(intake, initial.timestampMs + 60_000, legacy.quantity)
        val transaction = intakeEditTransaction(db, intake)
        db.openHelper.writableDatabase.execSQL("INSERT INTO hub_entity_bindings(id,module_id,entity_kind,canonical_id,lifecycle,updated_at) VALUES('kept-edit-binding','substances','intake',?,'ACTIVE',1)", arrayOf(legacy.canonicalId))
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(legacy, db.dao().intakeById(intake))
        assertEquals(8.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        db.openHelper.readableDatabase.query("SELECT lifecycle FROM hub_entity_bindings WHERE id='kept-edit-binding'").use {
            assertTrue(it.moveToFirst()); assertEquals("ACTIVE", it.getString(0))
        }
    }

    @Test fun editUndoRejectsAChangedLaterVersionEvenWhenValuesHaveBeenPutBack() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.editIntake(intake, original.timestampMs + 60_000, 2.0)
        val transaction = intakeEditTransaction(db, intake)
        val changed = requireNotNull(db.dao().intakeById(intake))
        db.dao().updateIntake(changed.copy(timestampMs = changed.timestampMs + 1))
        db.dao().updateIntake(changed)
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(changed, db.dao().intakeById(intake))
        assertTrue(LocalHistoryStore.byTransaction(db.openHelper.readableDatabase, transaction).all { it.revertedBy == null })
    }

    @Test fun multiEditUndoRollsBackEarlierMembersWhenAnotherOwnerRejectsItsUnits() = database { db, repository ->
        val first = (repository.saveSubstance(substance("First edited group")) as SubstanceSaveOutcome.Saved).id
        val second = (repository.saveSubstance(substance("Second edited group")) as SubstanceSaveOutcome.Saved).id
        val firstIntake = (repository.recordIntake(first) as IntakeOutcome.Recorded).id
        val secondIntake = (repository.recordIntake(second) as IntakeOutcome.Recorded).id
        val beforeFirst = requireNotNull(db.dao().intakeById(firstIntake))
        val beforeSecond = requireNotNull(db.dao().intakeById(secondIntake))
        db.withTransaction {
            repository.editIntake(firstIntake, beforeFirst.timestampMs, 2.0)
            repository.editIntake(secondIntake, beforeSecond.timestampMs, 2.0)
        }
        val transaction = intakeEditTransaction(db, firstIntake)
        val changedFirst = requireNotNull(db.dao().intakeById(firstIntake))
        val changedSecond = requireNotNull(db.dao().intakeById(secondIntake))
        val invalidUnit = requireNotNull(db.dao().substanceById(second)).copy(stockUnit = "ml")
        db.dao().updateSubstance(invalidUnit)
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(changedFirst, db.dao().intakeById(firstIntake))
        assertEquals(changedSecond, db.dao().intakeById(secondIntake))
        assertEquals(6.0, requireNotNull(db.dao().substanceById(first)).stockCurrent, 0.0)
        assertEquals(invalidUnit, db.dao().substanceById(second))
        assertTrue(LocalHistoryStore.byTransaction(db.openHelper.readableDatabase, transaction).all { it.revertedBy == null })
    }

    @Test fun editUndoRejectsWrongTypedBeforeValueRatherThanAcknowledgingAnUnchangedReceipt() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.editIntake(intake, original.timestampMs, 2.0)
        val current = requireNotNull(db.dao().intakeById(intake))
        val transaction = intakeEditTransaction(db, intake)
        val sql = db.openHelper.writableDatabase
        val row = LocalHistoryStore.byTransaction(sql, transaction).single { it.table == "intake_events" }
        val encoded = sql.query("SELECT before_payload FROM hub_local_changes WHERE sequence=?", arrayOf(row.sequence))
            .use { it.moveToFirst(); it.getString(0).split(':').toMutableList() }
        encoded[row.columns.indexOf("quantity")] = "t626164"
        sql.execSQL("UPDATE hub_local_changes SET before_payload=? WHERE sequence=?", arrayOf<Any>(encoded.joinToString(":"), row.sequence))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(current, db.dao().intakeById(intake))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun editUndoRejectsLedgerPayloadReferringToAnotherSubstance() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        repository.editIntake(intake, original.timestampMs, 2.0)
        val current = requireNotNull(db.dao().intakeById(intake))
        val transaction = intakeEditTransaction(db, intake)
        val sql = db.openHelper.writableDatabase
        val row = LocalHistoryStore.byTransaction(sql, transaction).single { it.table == "stock_adjustments" }
        val encoded = sql.query("SELECT after_payload FROM hub_local_changes WHERE sequence=?", arrayOf(row.sequence))
            .use { it.moveToFirst(); it.getString(0).split(':').toMutableList() }
        encoded[row.columns.indexOf("substance_id")] = "i9223372036854775807"
        sql.execSQL("UPDATE hub_local_changes SET after_payload=? WHERE sequence=?", arrayOf<Any>(encoded.joinToString(":"), row.sequence))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(current, db.dao().intakeById(intake))
        assertEquals(6.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun historyUndoCompensatesRecordedTapAndPrescriptionAndRetainsBothHistorySides() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.5)) as SubstanceSaveOutcome.Saved).id
        val prescription = repository.savePrescription(PrescriptionEntity(substanceId = id,
            prescriptionEpochDay = LocalDate.now().toEpochDay(), quantityPrescribed = 3.0,
            refillEveryMonths = 1, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0))
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val transaction = intakeTransaction(db, intake)
        val sql = db.openHelper.writableDatabase
        assertTrue(SubstancesHistoryUndo.available(sql, transaction))
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertNull(db.dao().intakeById(intake))
        assertEquals(0.5, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertEquals(3, requireNotNull(db.dao().prescriptionById(prescription)).remainingDoses)
        assertTrue(MutationEventStore.byTransaction(sql, transaction).isNotEmpty())
        val compensation = requireNotNull(LocalHistoryStore.byTransaction(sql, transaction).first().revertedBy)
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == compensation })
        assertTrue(MutationEventStore.byTransaction(sql, compensation).all { it.actorSource == "hub_undo" })
        assertFalse(SubstancesHistoryUndo.available(sql, compensation))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
    }

    @Test fun seededIntakesAndUndoMatchEffectiveStockDespiteLaterRestocks() = database { db, repository ->
        val sql = db.openHelper.writableDatabase
        val zone = ZoneId.systemDefault()
        val firstDay = LocalDate.now().minusDays(60)
        for (seed in listOf(2, 112, 20261210)) {
            val random = Random(seed)
            var stock = random.nextInt(10)
            val id = (repository.saveSubstance(substance("Synthetic $seed", stock / 2.0)
                .copy(prn = true, startEpochDay = firstDay.toEpochDay())) as SubstanceSaveOutcome.Saved).id
            val keptIntakes = mutableSetOf<Long>()
            repeat(12) { step ->
                val label = "seed=$seed step=$step"
                val key = "synthetic-$seed-$step"
                val at = firstDay.plusDays(step.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
                val requested = random.nextInt(1, 12)
                val consumed = minOf(stock, requested)
                val intake = repository.recordIntake(id, timestampMs = at, idempotencyKey = key, quantity = requested / 4.0)
                    as IntakeOutcome.Recorded
                val transaction = intakeTransaction(db, intake.id)
                stock -= consumed
                keptIntakes += intake.id
                assertEquals(label, -consumed / 2.0, requireNotNull(db.dao().intakeById(intake.id)).appliedStockDelta, 0.0)
                assertEquals(label, IntakeOutcome.Duplicate, repository.recordIntake(id, timestampMs = at, idempotencyKey = key))
                assertEquals(label, stock / 2.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)

                if (random.nextBoolean()) {
                    stock = random.nextInt(16)
                    repository.setStock(id, stock / 2.0)
                }
                if (random.nextBoolean()) {
                    assertTrue(label, SubstancesHistoryUndo.undo(db, transaction))
                    assertFalse(label, SubstancesHistoryUndo.undo(db, transaction))
                    assertNull(label, db.dao().intakeById(intake.id))
                    keptIntakes -= intake.id
                    stock += consumed
                }
                assertEquals(label, stock / 2.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
                assertEquals(label, keptIntakes, db.dao().intakesByIds(keptIntakes.toList()).map { it.id }.toSet())
                // FTS validation must hold the same gate as the fixture's asynchronous Room writers.
                DatabaseGate.access {
                    sql.query("PRAGMA integrity_check").use {
                        assertTrue(label, it.moveToFirst())
                        assertEquals(label, "ok", it.getString(0))
                        assertFalse(label, it.moveToNext())
                    }
                    sql.query("PRAGMA foreign_key_check").use { assertFalse(label, it.moveToFirst()) }
                }
            }
        }
    }

    @Test fun historyUndoMacroPreservesLaterStockAndRestoresAllMembers() = database { db, repository ->
        val first = (repository.saveSubstance(substance("First history macro", 0.0)) as SubstanceSaveOutcome.Saved).id
        val second = (repository.saveSubstance(substance("Second history macro", 0.5)) as SubstanceSaveOutcome.Saved).id
        val macro = repository.saveMacro(MacroEntity(name = "History macro"), listOf(first, second))
        val ids = repository.recordMacro(macro).map { (it as IntakeOutcome.Recorded).id }
        val transaction = intakeTransaction(db, ids.first())
        repository.setStock(first, 10.0); repository.setStock(second, 10.0)
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(first)).stockCurrent, 0.0)
        assertEquals(10.5, requireNotNull(db.dao().substanceById(second)).stockCurrent, 0.0)
        assertTrue(db.dao().intakesByIds(ids).isEmpty())
    }

    @Test fun macroUndoRollsBackEarlierRefundWhenTheSecondLedgerWriteFailsAndCanRetry() = database { db, repository ->
        val first = (repository.saveSubstance(substance("First refund")) as SubstanceSaveOutcome.Saved).id
        val second = (repository.saveSubstance(substance("Second refund")) as SubstanceSaveOutcome.Saved).id
        val macro = repository.saveMacro(MacroEntity(name = "Refund rollback"), listOf(first, second))
        val ids = repository.recordMacro(macro).map { (it as IntakeOutcome.Recorded).id }
        val transaction = intakeTransaction(db, ids.first())
        val sql = db.openHelper.writableDatabase
        val before = db.dao().intakesByIds(ids)
        fun ledgerCount(): Long = sql.query("SELECT count(*) FROM stock_adjustments").use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        val beforeCount = ledgerCount()
        sql.execSQL("""
            CREATE TRIGGER fixture_reject_second_refund BEFORE INSERT ON stock_adjustments
            WHEN NEW.substance_id = $second AND NEW.delta > 0
            BEGIN SELECT RAISE(ABORT, 'Fixture refund rejected'); END
        """.trimIndent())
        try {
            assertFalse(SubstancesHistoryUndo.undo(db, transaction))
            assertEquals(before, db.dao().intakesByIds(ids))
            assertEquals(beforeCount, ledgerCount())
            assertEquals(8.0, requireNotNull(db.dao().substanceById(first)).stockCurrent, 0.0)
            assertEquals(8.0, requireNotNull(db.dao().substanceById(second)).stockCurrent, 0.0)
            assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
        } finally {
            sql.execSQL("DROP TRIGGER fixture_reject_second_refund")
        }
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertTrue(db.dao().intakesByIds(ids).isEmpty())
        assertEquals(beforeCount + 2, ledgerCount())
        assertEquals(10.0, requireNotNull(db.dao().substanceById(first)).stockCurrent, 0.0)
        assertEquals(10.0, requireNotNull(db.dao().substanceById(second)).stockCurrent, 0.0)
    }

    @Test fun historyUndoRejectsEditedReceiptWithoutMarkingOriginalReverted() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val transaction = intakeTransaction(db, intake)
        val row = requireNotNull(db.dao().intakeById(intake))
        repository.editIntake(intake, row.timestampMs, 2.0)
        val current = requireNotNull(db.dao().intakeById(intake))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(current, db.dao().intakeById(intake))
        assertEquals(6.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertTrue(LocalHistoryStore.byTransaction(db.openHelper.readableDatabase, transaction).all { it.revertedBy == null })
    }

    @Test fun historyUndoBalancesRepeatedFractionalIntakesOfTheSameSubstance() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.3).copy(dosePerIntake = 0.1, prn = true)) as SubstanceSaveOutcome.Saved).id
        val ids = db.withTransaction {
            listOf("fraction-first", "fraction-second").map { key ->
                (repository.recordIntake(id, idempotencyKey = key) as IntakeOutcome.Recorded).id
            }
        }
        val transaction = intakeTransaction(db, ids.first())
        assertTrue(SubstancesHistoryUndo.undo(db, transaction))
        assertTrue(db.dao().intakesByIds(ids).isEmpty())
        assertEquals(0.3, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.000000000001)
    }

    @Test fun historyUndoRejectsUnrelatedStockChangeInsideTheSameGroup() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = db.withTransaction {
            val recorded = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
            db.dao().updateStock(id, 12.0)
            recorded
        }
        val transaction = intakeTransaction(db, intake)
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertNotNull(db.dao().intakeById(intake))
        assertEquals(12.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun historyUndoPreservesLaterCanonicalBindingAndDoesNotDeleteItsTarget() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val row = requireNotNull(db.dao().intakeById(intake))
        val transaction = intakeTransaction(db, intake)
        db.openHelper.writableDatabase.execSQL("INSERT INTO hub_entity_bindings(id,module_id,entity_kind,canonical_id,lifecycle,updated_at) VALUES('later-binding','substances','intake',?,'ACTIVE',1)", arrayOf(row.canonicalId))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(row, db.dao().intakeById(intake))
        assertEquals(8.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun corruptLocalPayloadIsRejectedWithoutThrowingOrChangingTheReceipt() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val transaction = intakeTransaction(db, intake)
        val row = requireNotNull(db.dao().intakeById(intake))
        db.openHelper.writableDatabase.execSQL("UPDATE hub_local_changes SET after_payload='not-a-typed-payload' WHERE transaction_id=? AND table_name='intake_events' AND operation='INSERT'", arrayOf(transaction))
        assertFalse(SubstancesHistoryUndo.undo(db, transaction))
        assertEquals(row, db.dao().intakeById(intake))
        assertEquals(8.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }
    @Test fun undoGroupWithMissingMemberRejectsEverythingBeforeWriting() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val recorded = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val before = requireNotNull(db.dao().substanceById(id))
        val adjustments = db.dao().observeStockAdjustments().first()
        assertFalse(repository.undoIntakes(listOf(recorded, Long.MAX_VALUE)))
        assertEquals(before, db.dao().substanceById(id))
        assertNotNull(db.dao().intakeById(recorded))
        assertEquals(adjustments, db.dao().observeStockAdjustments().first())
    }

    @Test fun guardedUndoRefundsOnlyEffectiveDecrementAndPreservesLaterIntakeAndRestock() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.5).copy(prn = true)) as SubstanceSaveOutcome.Saved).id
        val first = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(first))
        assertEquals(-0.5, original.appliedStockDelta, 0.0)
        repository.setStock(id, 10.0)
        val second = (repository.recordIntake(id, idempotencyKey = "second") as IntakeOutcome.Recorded).id
        val later = requireNotNull(db.dao().intakeById(second))
        assertEquals(8.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertTrue(repository.undoIntakesIfUnchanged(listOf(original)))
        assertEquals(8.5, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertNull(db.dao().intakeById(first))
        assertEquals(later, db.dao().intakeById(second))
        assertFalse(repository.undoIntakesIfUnchanged(listOf(original)))
        assertEquals(8.5, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun guardedUndoRejectsAnEditedIntakeWithoutChangingCurrentStock() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val first = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(first))
        assertEquals(IntakeEditOutcome.Updated, repository.editIntake(first, original.timestampMs, 2.0))
        val changed = requireNotNull(db.dao().intakeById(first))
        val stock = requireNotNull(db.dao().substanceById(id)).stockCurrent
        assertFalse(repository.undoIntakesIfUnchanged(listOf(original)))
        assertEquals(changed, db.dao().intakeById(first))
        assertEquals(stock, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun macroRecordsOneLogicalGroupAndGuardedUndoRestoresEverySuccessfulMember() = database { db, repository ->
        val first = (repository.saveSubstance(substance("First macro", 0.0)) as SubstanceSaveOutcome.Saved).id
        val second = (repository.saveSubstance(substance("Second macro", 0.5)) as SubstanceSaveOutcome.Saved).id
        val macro = repository.saveMacro(MacroEntity(name = "Grouped macro"), listOf(first, second))
        val ids = repository.recordMacro(macro).map { (it as IntakeOutcome.Recorded).id }
        val intakes = db.dao().intakesByIds(ids)
        val events = com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore.recent(db.openHelper.readableDatabase)
            .filter { it.entityType == "intake" && it.entityId in ids.map(Long::toString) }
        assertEquals(2, events.size)
        assertEquals(1, events.map { it.transactionId }.distinct().size)
        assertTrue(repository.undoIntakesIfUnchanged(intakes))
        assertTrue(db.dao().intakesByIds(ids).isEmpty())
        assertEquals(0.0, requireNotNull(db.dao().substanceById(first)).stockCurrent, 0.0)
        assertEquals(0.5, requireNotNull(db.dao().substanceById(second)).stockCurrent, 0.0)
    }

    @Test fun undoDoesNotDecreasePrescriptionAlreadyAboveItsPackageCount() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val prescription = repository.savePrescription(PrescriptionEntity(substanceId = id,
            prescriptionEpochDay = LocalDate.now().toEpochDay(), quantityPrescribed = 3.0,
            refillEveryMonths = 1, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0))
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        db.dao().updatePrescriptionRemaining(prescription, 4)
        assertTrue(repository.undoIntakes(listOf(intake)))
        assertEquals(4, requireNotNull(db.dao().prescriptionById(prescription)).remainingDoses)
    }

    @Test fun changedStockUnitRejectsUndoWithoutDeletingTheReceipt() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val intake = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val original = requireNotNull(db.dao().intakeById(intake))
        val changed = requireNotNull(db.dao().substanceById(id)).copy(stockUnit = "ml")
        db.dao().updateSubstance(changed)
        assertFalse(repository.undoIntakesIfUnchanged(listOf(original)))
        assertEquals(changed, db.dao().substanceById(id))
        assertEquals(original, db.dao().intakeById(intake))
    }

    @Test fun successRecordedMessageUsesCurrentTappedTitle() {
        assertEquals("Pregabalin added", successRecordedMessage("%1\$s added", "Pregabalin"))
        assertEquals("Coffee added", successRecordedMessage("%1\$s added", "Coffee"))
    }

    @Test fun intakeAtZeroOrInsufficientStockIsRecordedAndStockNeverGoesNegative() = database { db, repository ->
        val emptyId = (repository.saveSubstance(substance("Pregabalin", stock = 0.0)) as SubstanceSaveOutcome.Saved).id
        val lowId = (repository.saveSubstance(substance("Low stock", stock = 1.0)) as SubstanceSaveOutcome.Saved).id

        val emptyIntake = repository.recordIntake(emptyId, idempotencyKey = "zero-stock")
        val lowIntake = repository.recordIntake(lowId, idempotencyKey = "low-stock")
        assertTrue(emptyIntake is IntakeOutcome.Recorded)
        assertTrue(lowIntake is IntakeOutcome.Recorded)
        assertEquals(IntakeOutcome.InvalidQuantity, repository.recordIntake(lowId, idempotencyKey = "nan-quantity", quantity = Double.NaN))

        assertEquals(0.0, db.dao().substanceById(emptyId)!!.stockCurrent, 0.0)
        assertEquals(0.0, db.dao().substanceById(lowId)!!.stockCurrent, 0.0)
        assertEquals(2, repository.historyPage(10).size)
        val recorded = db.dao().recentIntakes().associateBy { it.substanceId }
        assertEquals(0.0, recorded.getValue(emptyId).appliedStockDelta, 0.0)
        assertEquals(-1.0, recorded.getValue(lowId).appliedStockDelta, 0.0)
    }

    @Test fun editingBeyondStockRecordsTheFullQuantityAndRefundsOnlyTheEffectiveConsumption() = database { db, repository ->
        for (initialStock in listOf(0.0, 1.0, 50.0)) {
            val id = (repository.saveSubstance(substance("Edit stock $initialStock", initialStock)) as SubstanceSaveOutcome.Saved).id
            val event = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
            val at = requireNotNull(db.dao().intakeById(event)).timestampUtc
            assertEquals(IntakeEditOutcome.Updated, repository.editIntake(event, at, 40.0))
            var intake = requireNotNull(db.dao().intakeById(event))
            assertEquals(40.0, intake.quantity, 0.0)
            assertEquals(-initialStock, intake.appliedStockDelta, 0.0)
            assertEquals(0.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
            assertEquals(IntakeEditOutcome.Updated, repository.editIntake(event, at, 2.0))
            intake = requireNotNull(db.dao().intakeById(event))
            assertEquals(-minOf(initialStock, 4.0), intake.appliedStockDelta, 0.0)
            assertEquals((initialStock - 4.0).coerceAtLeast(0.0), requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
            assertTrue(repository.deleteIntake(event))
            assertEquals(initialStock, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        }
    }

    @Test fun unchangedOrTimeOnlyIntakeEditsDoNotConsumeLaterRestocks() = database { db, repository ->
        val id = (repository.saveSubstance(substance("Shortfall restock", 1.0)) as SubstanceSaveOutcome.Saved).id
        val event = (repository.recordIntake(id) as IntakeOutcome.Recorded).id
        val intake = requireNotNull(db.dao().intakeById(event))
        assertTrue(repository.adjustStock(id, 10.0, "Synthetic restock") is StockOutcome.Applied)
        fun historyCount() = db.openHelper.readableDatabase.query("SELECT count(*) FROM hub_local_changes").use { c -> check(c.moveToFirst()); c.getLong(0) }
        val count = historyCount()
        assertEquals(IntakeEditOutcome.Updated, repository.editIntake(event, intake.timestampUtc, intake.quantity))
        assertEquals(count, historyCount())
        assertEquals(IntakeEditOutcome.Updated, repository.editIntake(event, intake.timestampUtc - 1000, intake.quantity))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertEquals(-1.0, requireNotNull(db.dao().intakeById(event)).appliedStockDelta, 0.0)
        assertTrue(repository.deleteIntake(event))
        assertEquals(11.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun database(block: suspend (PersonalHubDatabase, SostanzeRepository) -> Unit) = runBlocking {
        val name = "substances-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try { block(db, SostanzeRepository(db)) } finally { db.close(); context.deleteDatabase(name) }
    }

    private fun substance(name: String = "Medicine", stock: Double = 10.0) = SubstanceEntity(
        name = name, type = SubstanceTypes.FARMACO, stockCurrent = stock, stockUnit = "mg",
        dosePerIntake = 2.0, doseUnit = "mg", dailyFrequency = 2,
        startEpochDay = LocalDate.now().minusDays(1).toEpochDay(), forever = true,
    )

    @Test fun oneCustomDoseUsesActualMilligramsAndLeavesButtonAndPlanAlone() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 100.0).copy(dosePerIntake = 10.0)) as SubstanceSaveOutcome.Saved).id
        val rx = repository.savePrescription(PrescriptionEntity(substanceId = id,
            prescriptionEpochDay = LocalDate.now().toEpochDay(), quantityPrescribed = 4.0,
            refillEveryMonths = 1, packageDoseCount = 4, remainingDoses = 4, doseMg = 10.0))
        val original = requireNotNull(db.dao().substanceById(id))
        val now = System.currentTimeMillis()
        val saved = repository.recordChosenDose(id, 25.125, "mg", "once", now) as IntakeOutcome.Recorded
        val receipt = requireNotNull(db.dao().intakeById(saved.id))
        assertEquals(25.125, receipt.dose, 0.0)
        assertEquals("25.125 mg", receipt.doseLabel)
        assertEquals(1.0, receipt.quantity, 0.0)
        assertEquals(-25.125, receipt.appliedStockDelta, 0.0)
        assertEquals(original.copy(stockCurrent = 74.875), db.dao().substanceById(id))
        assertEquals(3, requireNotNull(db.dao().prescriptionById(rx)).remainingDoses)
        assertEquals(1, SostanzeEngine.doseState(original.toPlan(), listOf(receipt.toRecord()), emptyList(),
            listOf(original.toPlan()), now).dosesDoneToday)
        assertEquals(IntakeOutcome.Duplicate, repository.recordChosenDose(id, 25.125, "mg", "once", now))
        assertTrue(SubstancesHistoryUndo.undo(db, intakeTransaction(db, saved.id)))
        assertEquals(original, db.dao().substanceById(id))
        assertEquals(4, requireNotNull(db.dao().prescriptionById(rx)).remainingDoses)
        val quick = repository.recordIntake(id) as IntakeOutcome.Recorded
        assertEquals(10.0, requireNotNull(db.dao().intakeById(quick.id)).dose, 0.0)
        assertEquals(90.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun doseEditorAndUndoRetainHistoricalShortfallsAndLaterRefills() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.5)) as SubstanceSaveOutcome.Saved).id
        val saved = repository.recordChosenDose(id, 1.125, "mg", "first") as IntakeOutcome.Recorded
        val first = requireNotNull(db.dao().intakeById(saved.id))
        assertEquals(1.125, first.dose, 0.0)
        assertEquals(-0.5, first.appliedStockDelta, 0.0)
        assertEquals(0.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertEquals(IntakeEditOutcome.Updated, repository.editIntakeDoseIfUnchanged(first, null, 2.75))
        val correction = intakeEditTransaction(db, first.id)
        assertEquals(first.copy(dose = 2.75), db.dao().intakeById(first.id))
        repository.setStock(id, 10.0)
        assertTrue(SubstancesHistoryUndo.undo(db, correction))
        assertEquals(first, db.dao().intakeById(saved.id))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertFalse(SubstancesHistoryUndo.undo(db, correction))
        assertEquals(IntakeEditOutcome.Updated, repository.editIntakeDoseIfUnchanged(first, null, 4.25))
        val later = intakeEditTransaction(db, first.id)
        assertEquals(first.copy(dose = 4.25, appliedStockDelta = -4.25), db.dao().intakeById(first.id))
        assertEquals(6.25, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertEquals(IntakeEditOutcome.Changed, repository.editIntakeDoseIfUnchanged(first, null, 5.0))
        assertTrue(SubstancesHistoryUndo.undo(db, later))
        assertEquals(first, db.dao().intakeById(saved.id))
        assertEquals(10.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun legacyTotalsPreserveQuantityAndTimeOnlyEditsDoNotSpendALaterRefill() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.0)) as SubstanceSaveOutcome.Saved).id
        val saved = repository.recordIntake(id, quantity = 2.5) as IntakeOutcome.Recorded
        val initial = requireNotNull(db.dao().intakeById(saved.id))
        assertEquals("5 mg", initial.doseLabel)
        repository.setStock(id, 50.0)
        val at = initial.timestampMs - 81_234
        assertEquals(IntakeEditOutcome.Updated, repository.editIntakeDoseIfUnchanged(initial, null, 5.0))
        assertEquals(initial, db.dao().intakeById(saved.id))
        assertEquals(IntakeEditOutcome.Updated, repository.editIntakeDoseIfUnchanged(initial, at, 5.0))
        val timed = initial.copy(timestampMs = at, timestampUtc = at)
        assertEquals(timed, db.dao().intakeById(saved.id))
        assertEquals(50.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertEquals(IntakeEditOutcome.Updated, repository.editIntakeDoseIfUnchanged(timed, null, 12.5))
        val edited = requireNotNull(db.dao().intakeById(saved.id))
        assertEquals("12.5 mg", edited.doseLabel)
        assertEquals(timed.copy(dose = 5.0, appliedStockDelta = -12.5), edited)
        assertEquals(37.5, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
        assertTrue(SubstancesHistoryUndo.undo(db, intakeEditTransaction(db, saved.id)))
        assertEquals(timed, db.dao().intakeById(saved.id))
        assertEquals(50.0, requireNotNull(db.dao().substanceById(id)).stockCurrent, 0.0)
    }

    @Test fun invalidDoseChangedUnitAndEmptyStockAreDistinguished() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 0.0)) as SubstanceSaveOutcome.Saved).id
        for (invalid in listOf(0.0, -0.5, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(IntakeOutcome.InvalidQuantity, repository.recordChosenDose(id, invalid, "mg", "input"))
        }
        assertEquals(IntakeOutcome.UnsupportedUnits, repository.recordChosenDose(id, 2.0, "ml", "input"))
        assertTrue(db.dao().recentIntakes().isEmpty())
        val key = (repository.recordChosenDose(id, 0.125, "mg", "input") as IntakeOutcome.Recorded).id
        val saved = requireNotNull(db.dao().intakeById(key))
        assertEquals("0.125 mg", saved.doseLabel)
        assertEquals(0.0, saved.appliedStockDelta, 0.0)
        assertEquals(IntakeEditOutcome.Invalid, repository.editIntakeDoseIfUnchanged(saved, null, 0.0))
        assertEquals(saved, db.dao().intakeById(key))
        assertEquals("0.3 ml", doseLabel(0.1, 3.0, "ml"))
    }

    @Test fun canonicalIdentityTrueUpdateArchiveAndNoSeed() = database { db, repository ->
        repository.initialize()
        assertEquals(0, db.dao().substanceCount())
        val id = (repository.saveSubstance(substance("  Vitamin D  ")) as SubstanceSaveOutcome.Saved).id
        assertTrue(repository.saveSubstance(substance("vitamin d")) is SubstanceSaveOutcome.Duplicate)
        val event = (repository.recordIntake(id, idempotencyKey = "first") as IntakeOutcome.Recorded).id
        val original = db.dao().substanceById(id)!!
        assertTrue(repository.saveSubstance(original.copy(name = "Vitamin D3")) is SubstanceSaveOutcome.Saved)
        assertEquals(event, db.dao().intakeById(event)!!.id)
        repository.archiveSubstance(id)
        assertEquals(IntakeOutcome.Archived, repository.recordIntake(id, idempotencyKey = "archived"))
        assertTrue(repository.saveSubstance(substance(" vitamin d3 ")) is SubstanceSaveOutcome.RestoreRequired)
        repository.restoreSubstance(id)
        assertFalse(db.dao().substanceById(id)!!.archived)
        db.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun stockLedgerIdempotencyHistoryEditDeleteAndPrescriptionUndoAreExact() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val prescriptionId = repository.savePrescription(
            PrescriptionEntity(substanceId = id, prescriptionEpochDay = LocalDate.now().toEpochDay(),
                quantityPrescribed = 3.0, refillEveryMonths = 1, orderEpochDay = LocalDate.now().toEpochDay(),
                packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0)
        )
        val intakeId = (repository.recordIntake(id, idempotencyKey = "tap") as IntakeOutcome.Recorded).id
        assertEquals(IntakeOutcome.Duplicate, repository.recordIntake(id, idempotencyKey = "tap"))
        assertEquals(8.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertEquals(2, db.dao().prescriptionById(prescriptionId)!!.remainingDoses)
        assertEquals(IntakeEditOutcome.Updated, repository.editIntake(intakeId, System.currentTimeMillis() - 1000, 2.0))
        assertEquals(6.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertTrue(repository.deleteIntake(intakeId))
        assertEquals(10.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertEquals(3, db.dao().prescriptionById(prescriptionId)!!.remainingDoses)
        assertTrue(repository.historyPage(10).isEmpty())
        assertEquals(StockOutcome.Insufficient(10.0), repository.adjustStock(id, -11.0, null))
        assertEquals(StockOutcome.NoChange, repository.adjustStock(id, 0.0, null))
        assertTrue(repository.setStock(id, 4.5) is StockOutcome.Applied)
        assertEquals(4.5, db.dao().substanceById(id)!!.stockCurrent, 0.0)
    }

    @Test fun settingStockStoresTheExactTargetAndItsLedgerBalance() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = 1e16)) as SubstanceSaveOutcome.Saved).id
        val result = repository.setStock(id, 1.0) as StockOutcome.Applied
        assertEquals(1.0, result.resultingStock, 0.0)
        assertEquals(1.0, requireNotNull(repository.substanceById(id)).stockCurrent, 0.0)
        assertEquals(1.0, db.dao().observeStockAdjustments().first().single().resultingStock, 0.0)
    }

    @Test fun manualStockRejectsOverflowAndStaleUnitsWithoutWriting() = database { db, repository ->
        val id = (repository.saveSubstance(substance(stock = Double.MAX_VALUE)) as SubstanceSaveOutcome.Saved).id
        val original = repository.substanceById(id)
        assertEquals(StockOutcome.Invalid, repository.adjustStock(id, Double.POSITIVE_INFINITY, null))
        assertEquals(StockOutcome.Invalid, repository.adjustStock(id, Double.MAX_VALUE, null, expectedUnit = "mg"))
        assertEquals(StockOutcome.Invalid, repository.setStock(id, -1.0))
        assertEquals(StockOutcome.UnitChanged, repository.adjustStock(id, -1.0, null, expectedUnit = "ml"))
        assertEquals(original, repository.substanceById(id))
        repository.archiveSubstance(id)
        assertEquals(StockOutcome.NotFound, repository.adjustStock(id, -1.0, null, expectedUnit = "mg"))
        assertTrue(db.dao().observeStockAdjustments().first().isEmpty())
    }

    @Test fun changingTheStockUnitDoesNotRecordADeltaBetweenDifferentUnits() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val original = requireNotNull(repository.substanceById(id))
        val replacement = original.copy(stockCurrent = 20.0, stockUnit = "ml", doseUnit = "ml")
        assertEquals(SubstanceSaveOutcome.Saved(id), repository.saveSubstance(replacement))
        assertEquals(replacement, repository.substanceById(id))
        assertTrue(db.dao().observeStockAdjustments().first().isEmpty())
    }

    @Test fun weeklyPrescriptionWithoutDailyPlanIsNotAlreadyTaken() = database { db, repository ->
        val prescriptionId = repository.createPrescription(PrescriptionDraft("Weekly fixture", 12, doseMg = 4.0, frequencyPeriod = "WEEK", frequencyCount = 2))
        val prescription = requireNotNull(db.dao().prescriptionById(prescriptionId))
        val entity = requireNotNull(db.dao().substanceById(prescription.substanceId))
        val plan = entity.toPlan()
        val state = SostanzeEngine.doseState(plan, emptyList(), emptyList(), listOf(plan), System.currentTimeMillis())
        assertEquals(0, state.dosesPlannedToday)
        assertEquals(DoseSection.LATER, state.section)
        assertTrue(state.canRecord)
        assertFalse(state.hasMissedDose)
        assertTrue(repository.recordIntake(entity.id) is IntakeOutcome.Recorded)
        assertEquals(11, requireNotNull(db.dao().prescriptionById(prescriptionId)).remainingDoses)
    }

    @Test fun correctingWeeklyPrescriptionInitializesMissingDailyPlanWithoutChangingStockOrIdentity() = database { db, repository ->
        val prescriptionId = repository.createPrescription(PrescriptionDraft("Schedule fixture", 12, doseMg = 2.0, frequencyPeriod = "WEEK", frequencyCount = 2))
        val original = requireNotNull(db.dao().prescriptionById(prescriptionId))
        repository.setStock(original.substanceId, 48.0)
        val before = requireNotNull(db.dao().substanceById(original.substanceId))
        assertEquals(PrescriptionEditOutcome.Saved, repository.editPrescriptionIfUnchanged(original,
            original.copy(frequencyPeriod = "DAY", frequencyCount = 3, doseMg = 4.0)))
        val repaired = requireNotNull(db.dao().substanceById(original.substanceId))
        assertEquals(before.copy(dailyFrequency = 3, dosePerIntake = 4.0), repaired)
        val plan = repaired.toPlan()
        val state = SostanzeEngine.doseState(plan, emptyList(), emptyList(), listOf(plan), System.currentTimeMillis())
        assertEquals(DoseSection.DUE_TODAY, state.section)
        assertEquals(3, state.dosesPlannedToday)
        assertTrue(state.canRecord)
        val intake = repository.recordIntake(repaired.id) as IntakeOutcome.Recorded
        assertEquals(4.0, requireNotNull(db.dao().intakeById(intake.id)).dose, 0.0)
        assertEquals(44.0, requireNotNull(db.dao().substanceById(repaired.id)).stockCurrent, 0.0)
        assertEquals(11, requireNotNull(db.dao().prescriptionById(prescriptionId)).remainingDoses)
    }

    @Test fun newDailyPrescriptionRepairsOnlyAnUnscheduledButton() = database { db, repository ->
        val id = (repository.saveSubstance(substance("Existing fixture", stock = 48.0).copy(dailyFrequency = 0)) as SubstanceSaveOutcome.Saved).id
        val before = requireNotNull(db.dao().substanceById(id))
        val first = repository.createPrescription(PrescriptionDraft("Existing fixture", 12, doseMg = 4.0, frequencyPeriod = "DAY", frequencyCount = 3))
        assertEquals(id, requireNotNull(db.dao().prescriptionById(first)).substanceId)
        val repaired = requireNotNull(db.dao().substanceById(id))
        assertEquals(before.copy(dailyFrequency = 3, dosePerIntake = 4.0), repaired)
        repository.createPrescription(PrescriptionDraft("Existing fixture", 12, doseMg = 8.0, frequencyPeriod = "DAY", frequencyCount = 2))
        assertEquals(repaired, db.dao().substanceById(id))
        val prnId = (repository.saveSubstance(substance("PRN fixture").copy(dailyFrequency = 0, prn = true)) as SubstanceSaveOutcome.Saved).id
        val prnBefore = requireNotNull(db.dao().substanceById(prnId))
        repository.createPrescription(PrescriptionDraft("PRN fixture", 12, doseMg = 8.0, frequencyPeriod = "DAY", frequencyCount = 2))
        assertEquals(prnBefore, db.dao().substanceById(prnId))
    }

    @Test fun sameNamePrescriptionsReuseOneCanonicalSubstanceAndRemainIndependent() = database { db, repository ->
        val today = LocalDate.now().toEpochDay()
        val first = repository.createPrescription(PrescriptionDraft(" Aspirin ", 20, doseMg = 100.0, frequencyPeriod = "DAY", frequencyCount = 1, orderEpochDay = today - 1))
        val second = repository.createPrescription(PrescriptionDraft("aspirin", 30, doseMg = 100.0, frequencyPeriod = "WEEK", frequencyCount = 2, orderEpochDay = today))
        assertEquals(1, db.dao().substanceCount())
        assertNotEquals(first, second)
        repository.savePrescription(db.dao().prescriptionById(first)!!.copy(remainingDoses = 9))
        assertEquals(30, db.dao().prescriptionById(second)!!.remainingDoses)
        repository.deletePrescription(first)
        assertNotNull(db.dao().prescriptionById(second))
        assertTrue(repository.recentMatchingCosts("aspirin").size <= 5)
    }

    @Test fun prescriptionEditorKeepsConcurrentIntakeAndRejectsMissingRows() = database { db, repository ->
        val substanceId = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val today = LocalDate.now().toEpochDay()
        val id = repository.savePrescription(PrescriptionEntity(substanceId = substanceId,
            prescriptionEpochDay = today, quantityPrescribed = 3.0, refillEveryMonths = 1,
            orderEpochDay = today, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.12345))
        val dao = db.dao()
        val sql = db.openHelper.readableDatabase
        val original = requireNotNull(dao.prescriptionById(id))
        val before = MutationEventStore.recent(sql)
        assertEquals(PrescriptionEditOutcome.Saved, repository.editPrescriptionIfUnchanged(original, original))
        assertEquals(before, MutationEventStore.recent(sql))
        assertEquals(original, dao.prescriptionById(id))

        assertTrue(repository.recordIntake(substanceId) is IntakeOutcome.Recorded)
        val afterIntake = requireNotNull(dao.prescriptionById(id))
        assertEquals(2, afterIntake.remainingDoses)
        assertEquals(PrescriptionEditOutcome.Changed, repository.editPrescriptionIfUnchanged(original, original.copy(doseMg = 4.0)))
        assertEquals(afterIntake, dao.prescriptionById(id))

        val edited = afterIntake.copy(frequencyCount = 2)
        assertEquals(PrescriptionEditOutcome.Saved, repository.editPrescriptionIfUnchanged(afterIntake, edited))
        assertEquals(edited, dao.prescriptionById(id))
        assertEquals(PrescriptionEditOutcome.Invalid, repository.editPrescriptionIfUnchanged(edited, edited.copy(doseMg = Double.POSITIVE_INFINITY)))
        assertEquals(edited, dao.prescriptionById(id))

        repository.deletePrescription(id)
        assertEquals(PrescriptionEditOutcome.Missing, repository.editPrescriptionIfUnchanged(edited, edited.copy(frequencyCount = 3)))
        assertTrue(runCatching { repository.savePrescription(edited) }.isFailure)
        assertNull(dao.prescriptionById(id))
    }

    @Test fun rejectingNonFinitePrescriptionDoseRollsBackNewSubstance() = database { db, repository ->
        val draft = PrescriptionDraft("Invalid dose fixture", 20, doseMg = Double.POSITIVE_INFINITY,
            frequencyPeriod = "DAY", frequencyCount = 1)
        assertTrue(runCatching { repository.createPrescription(draft) }.isFailure)
        assertEquals(0, db.dao().substanceCount())
    }

    @Test fun prescriptionPrefillUsesStablePeopleAndRecentSoldiIdentities() = database { db, repository ->
        val now = System.currentTimeMillis()
        val contactId = db.contactsDao().insertContact(ContactEntity(createdAt = now, updatedAt = now))
        val nameFieldId = db.contactsDao().insertField(
            ContactFieldEntity(
                contactId = contactId,
                fieldType = "name",
                value = "Dr Alice",
                addedAt = now,
                isPrimary = true,
            )
        )
        assertEquals(contactId, repository.doctorChoices("Alice").single().id)
        assertTrue(repository.doctorChoices("%_").isEmpty())
        db.contactsDao().updateField(
            db.contactsDao().getFieldById(nameFieldId)!!.copy(value = "Dr Alice Renamed_", editedAt = now + 1)
        )
        assertEquals("Dr Alice Renamed_", repository.doctorChoices("rENAMED_").single().name)

        val finance = db.financeDao()
        finance.add(FinanceAccount(id = "qa-account", name = "QA", currency = "EUR"))
        val titleId = finance.add(FinanceTitle(name = "Aspirin"))
        val costIds = (1..6).map { index ->
            finance.add(
                FinanceTransaction(
                    accountId = "qa-account",
                    uuid = "qa-aspirin-$index",
                    titleId = titleId,

                    amount = "-${index}.00",
                    currency = "EUR",
                    chainId = null,
                    placeId = null,
                    notes = "",
                    occurredAt = java.time.Instant.parse("2026-09-0${index}T12:00:00Z").toEpochMilli(),
                    createdAt = java.time.Instant.parse("2026-09-0${index}T12:00:00Z").toEpochMilli(),
                    updatedAt = java.time.Instant.parse("2026-09-0${index}T12:00:00Z").toEpochMilli(),
                )
            )
        }
        val choices = repository.recentMatchingCosts(" aspirin ")
        assertEquals(5, choices.size)
        assertEquals(costIds.last(), choices.first().id)
        assertFalse(choices.any { it.id == costIds.first() })

        val today = LocalDate.now().toEpochDay()
        repository.createPrescription(
            PrescriptionDraft(
                name = "Aspirin",
                packageDoseCount = 24,
                doseMg = 150.0,
                frequencyPeriod = "WEEK",
                frequencyCount = 3,
                orderEpochDay = today - 2,
                prescriptionEpochDay = today - 3,
                doctorContactId = contactId,
                financeTransactionId = choices.first().id,
            )
        )
        val prefill = repository.prescriptionPrefill(" ASPIRIN ")!!
        assertEquals(24, prefill.packageDoseCount)
        assertEquals(150.0, prefill.doseMg, 0.0)
        assertEquals("WEEK", prefill.frequencyPeriod)
        assertEquals(3, prefill.frequencyCount)
        assertEquals(contactId, prefill.doctorContactId)
        assertEquals(choices.first().id, prefill.financeTransactionId)
    }

    @Test fun editingSameInteractionTwicePersistsNewestValues() = database { db, repository ->
        val source = (repository.saveSubstance(substance("Source")) as SubstanceSaveOutcome.Saved).id
        repository.saveInteractionRule(InteractionRuleEntity(sourceSubstanceId = source, avoidBeforeHours = 1.0, avoidAfterHours = 2.0), InteractionTargetKinds.ALL_PRESENT_AND_FUTURE, null)
        val id = db.dao().allInteractionRules().single().id
        repository.saveInteractionRule(InteractionRuleEntity(id, source, 3.0, 4.0), InteractionTargetKinds.ALL_PRESENT_AND_FUTURE, null)
        repository.saveInteractionRule(InteractionRuleEntity(id, source, 5.0, 6.0), InteractionTargetKinds.ALL_PRESENT_AND_FUTURE, null)
        assertEquals(5.0, db.dao().allInteractionRules().single().avoidBeforeHours, 0.0)
        assertEquals(6.0, db.dao().allInteractionRules().single().avoidAfterHours, 0.0)
        assertEquals(1, db.dao().allInteractionTargets().size)
    }

    @Test fun backdatedIntakeUsesTheApplicableInteractionWindowBeyondTheRecentList() = database { db, repository ->
        val source = (repository.saveSubstance(substance("Source")) as SubstanceSaveOutcome.Saved).id
        val target = (repository.saveSubstance(substance("Target")) as SubstanceSaveOutcome.Saved).id
        repository.saveInteractionRule(
            InteractionRuleEntity(sourceSubstanceId = source, avoidBeforeHours = 0.0, avoidAfterHours = 2.0),
            InteractionTargetKinds.SPECIFIC,
            target,
        )
        val now = LocalDate.now().atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val earlier = now - 3_600_000
        val sourceIntake = IntakeEventEntity(
            substanceId = source, timestampMs = earlier, timestampUtc = earlier, dose = 2.0, doseUnit = "mg",
        )
        db.dao().insertIntake(sourceIntake)
        db.dao().insertIntakes(List(1_000) { index ->
            val future = now + 86_400_000 + index
            sourceIntake.copy(timestampMs = future, timestampUtc = future)
        })

        assertTrue(repository.recordIntake(target, timestampMs = now) is IntakeOutcome.Blocked)
    }

    @Test fun savedSubstanceTagsAreVisibleUnderTheLocalIdUsedByTheEditor() = database { db, repository ->
        val id = (repository.saveSubstance(substance("Tagged")) as SubstanceSaveOutcome.Saved).id
        repository.setSubstanceTags(id, listOf("Evening"))
        val assignments = repository.tagAssignments.first()
        assertEquals(db.dao().substanceById(id)!!.canonicalId, assignments.single().canonicalId)

        val projected = groupSubstanceTags(db.dao().allSubstances(), repository.tags.first(), assignments)

        assertEquals(listOf("Evening"), projected.getValue(id).map { it.name })
    }

    @Test fun staleSubstanceEditsCannotOverwriteRecentIntakeOrConfiguration() = database { db, repository ->
        val id = (repository.saveSubstance(substance()) as SubstanceSaveOutcome.Saved).id
        val original = requireNotNull(repository.substanceById(id))
        assertTrue(repository.recordIntake(id) is IntakeOutcome.Recorded)
        val afterIntake = requireNotNull(repository.substanceById(id))
        assertEquals(8.0, afterIntake.stockCurrent, 0.0)
        assertEquals(SubstanceSaveOutcome.Changed, repository.editSubstanceIfUnchanged(
            original, original.copy(stockCurrent = 12.0), null, preserveCurrentStock = false,
        ))
        assertEquals(afterIntake, repository.substanceById(id))

        val renamed = original.copy(name = "Renamed after intake")
        assertEquals(SubstanceSaveOutcome.Saved(id), repository.editSubstanceIfUnchanged(
            original, renamed, null, preserveCurrentStock = true,
        ))
        val current = requireNotNull(repository.substanceById(id))
        assertEquals(renamed.name, current.name)
        assertEquals(afterIntake.stockCurrent, current.stockCurrent, 0.0)
        assertEquals(SubstanceSaveOutcome.Changed, repository.editSubstanceIfUnchanged(
            original, original.copy(dosePerIntake = 3.0), null, preserveCurrentStock = true,
        ))
        assertEquals(current, repository.substanceById(id))
        assertEquals(1, db.dao().observeStockAdjustments().first().size)
    }

    @Test fun substanceTagEditsKeepNewAssignmentsAndDoNotDuplicateGlobalTags() = database { db, repository ->
        val id = (repository.saveSubstance(substance("Tag conflict"), listOf("Original")) as SubstanceSaveOutcome.Saved).id
        val original = requireNotNull(repository.substanceById(id))
        val initialTags = repository.tagsForSubstance(id).associate { it.id to it.name }
        val edited = original.copy(name = "Edited config")

        repository.setSubstanceTags(id, listOf("Newer local"))
        assertEquals(SubstanceSaveOutcome.Changed, repository.editSubstanceIfUnchanged(
            original, edited, SubstanceTagEdit(initialTags, listOf("Stale replacement")), preserveCurrentStock = true,
        ))
        assertEquals(original, repository.substanceById(id))
        val newerTags = repository.tagsForSubstance(id).associate { it.id to it.name }
        assertEquals(listOf("Newer local"), newerTags.values.toList())

        val tagEngine = com.gernalix.personalhub.core.hubcontext.SharedTagEngine(db)
        val global = tagEngine.getOrCreate(com.gernalix.personalhub.contracts.database.HubTagNamespaces.GLOBAL, "Shared tag")
        tagEngine.assign(com.gernalix.personalhub.contracts.database.HubEntityRef("substances", "substance", original.canonicalId), listOf(global.id))
        assertEquals(SubstanceSaveOutcome.Saved(id), repository.editSubstanceIfUnchanged(
            original, edited, SubstanceTagEdit(newerTags, listOf("New local choice")), preserveCurrentStock = true,
        ))
        val saved = repository.tagsForSubstance(id)
        assertEquals(setOf("Shared tag", "New local choice"), saved.map { it.name }.toSet())
        assertEquals(global.id, saved.single { it.name == "Shared tag" }.id)
    }

    @Test fun scheduleInteractionAndDepletionBoundariesAreDeterministic() {
        val zone = ZoneId.of("Europe/Copenhagen")
        val date = LocalDate.of(2026, 9, 7) // Monday
        val plan = substance().copy(id = 1, startEpochDay = date.toEpochDay(), doseTimesCsv = "08:00,20:00", daysMask = 1).toPlan()
        assertTrue(SostanzeEngine.isRegimenActive(plan, date))
        assertFalse(SostanzeEngine.isRegimenActive(plan, date.plusDays(1)))
        assertEquals(2, SostanzeEngine.scheduledTimesMs(plan, date, zone).size)
        assertEquals(date.plusDays(5), SostanzeEngine.depletionDate(10, 2, "DAY", date))
        assertEquals(date.plusDays(14), SostanzeEngine.depletionDate(4, 2, "WEEK", date))
        val now = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val source = plan.copy(id = 2, name = "Source")
        val rule = InteractionRulePlan(9, 2, 0.0, 2.0, InteractionEnforcementMode.BLOCK, false, setOf(1))
        val state = SostanzeEngine.doseState(plan, listOf(IntakeRecord(1, 2, now - 60_000, 1.0)), listOf(rule), listOf(plan, source), now, zone)
        assertEquals(DoseSection.BLOCKED, state.section)
        assertTrue(state.canRecord) // command returns Blocked after the tap
        assertEquals(1, SostanzeEngine.interactionEndNotifications(listOf(state, state)).size)
        assertTrue(SostanzeEngine.missedDoseNotifications(listOf(state), now).isEmpty())
    }


}
