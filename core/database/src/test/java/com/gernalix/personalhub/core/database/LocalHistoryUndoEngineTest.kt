package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubResource
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalHistoryUndoEngineTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: PersonalHubDatabase
    private val sql get() = database.openHelper.writableDatabase
    private val dao get() = database.hubResourceDao()

    @Before fun setup() { database = PersonalHubDatabase.openTemporary(context, "local-domain-undo-test.db") }
    @After fun cleanup() { database.close(); context.deleteDatabase("local-domain-undo-test.db") }
    private suspend fun resource(id: String = "resource") = HubResource(id, "note", "Before $id", "  Exact\nText  ", false, 1, 2).also { dao.insert(it) }
    private fun latest(id: String) = MutationEventStore.recent(sql).first { it.entityType == "resource" && it.entityId == id }.transactionId
    private fun conflict(reason: HubActivityUndoConflict, result: HubActivityUndoResult) = assertEquals(HubActivityUndoResult.Conflict(reason), result)

    @Test fun documentRenameRestoresTitleWithoutChangingReferenceOrPermissionAndCannotRepeat() = runBlocking {
        val row = HubResource("document", "saf_document", "Original document", "content://synthetic/doc/42", true, 1, 2)
        dao.insert(row)
        dao.update(row.copy(title = "Changed title", updatedAt = 3))
        val transaction = latest(row.id)
        assertEquals(MutationUndoTarget.Local(transaction), MutationUndoResolver.resolve(sql, transaction))
        assertTrue(LocalHistoryUndoEngine.undo(database, transaction) is HubActivityUndoResult.Success)
        assertEquals(row, dao.resource(row.id))
        val changes = LocalHistoryStore.byTransaction(sql, transaction)
        assertTrue(changes.all { it.revertedBy != null })
        val compensation = requireNotNull(changes.first().revertedBy)
        assertFalse(LocalHistoryUndoEngine.available(sql, compensation))
        assertNull(MutationUndoResolver.resolve(sql, compensation))
        assertFalse(LocalHistoryUndoEngine.available(sql, transaction))
        assertTrue(LocalHistoryUndoEngine.undo(database, transaction) is HubActivityUndoResult.Conflict)
        assertEquals(row, dao.resource(row.id))
    }

    @Test fun groupedNoteEditsRestoreEveryRowAndExactWhitespaceInOneCompensation() = runBlocking {
        val first = resource("first"); val second = resource("second")
        database.withTransaction {
            dao.update(first.copy(value = "Changed first", updatedAt = 3))
            dao.update(second.copy(title = "Changed second", updatedAt = 3))
        }
        val transaction = latest(first.id)
        assertEquals(transaction, latest(second.id))
        assertEquals(2, LocalHistoryStore.byTransaction(sql, transaction).size)
        assertTrue(LocalHistoryUndoEngine.undo(database, transaction) is HubActivityUndoResult.Success)
        assertEquals(first, dao.resource(first.id)); assertEquals(second, dao.resource(second.id))
        assertEquals(1, LocalHistoryStore.byTransaction(sql, transaction).map { it.revertedBy }.distinct().size)
    }

    @Test fun staleMemberRejectsEntireGroupWithoutPartialUndoOrRevertedMarkers() = runBlocking {
        val first = resource("first"); val second = resource("second")
        val changedFirst = first.copy(value = "Changed first", updatedAt = 3)
        val changedSecond = second.copy(title = "Changed second", updatedAt = 3)
        database.withTransaction { dao.update(changedFirst); dao.update(changedSecond) }
        val transaction = latest(first.id)
        val newest = changedSecond.copy(title = "Newer draft", updatedAt = 4)
        dao.update(newest)
        conflict(HubActivityUndoConflict.STALE, LocalHistoryUndoEngine.undo(database, transaction))
        assertEquals(changedFirst, dao.resource(first.id)); assertEquals(newest, dao.resource(second.id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun laterRoundTripOnOwnedMetadataInvalidatesUndoForTheWholeGroup() = runBlocking {
        val first = resource("first")
        val second = resource("second")
        val changedFirst = first.copy(value = "Changed first", updatedAt = 3)
        val changedSecond = second.copy(title = "Changed second", updatedAt = 3)
        database.withTransaction { dao.update(changedFirst); dao.update(changedSecond) }
        val transaction = latest(first.id)

        dao.update(changedSecond.copy(title = "Later title"))
        dao.update(changedSecond)
        conflict(HubActivityUndoConflict.STALE, LocalHistoryUndoEngine.undo(database, transaction))
        assertEquals(changedFirst, dao.resource(first.id))
        assertEquals(changedSecond, dao.resource(second.id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun groupedSameRowEditsPreserveLaterChangeToAnUnownedField() = runBlocking {
        val row = resource()
        val changed = row.copy(title = "Final title", updatedAt = 3)
        database.withTransaction {
            dao.update(row.copy(title = "Intermediate", updatedAt = 3))
            dao.update(changed)
        }
        val transaction = latest(row.id)
        dao.update(changed.copy(value = "Later note"))

        assertTrue(LocalHistoryUndoEngine.undo(database, transaction) is HubActivityUndoResult.Success)
        assertEquals(row.copy(value = "Later note"), dao.resource(row.id))
    }

    @Test fun laterPermissionOrTypeChangeInvalidatesOldEditorEvenIfTitleStillMatches() = runBlocking {
        val row = resource()
        val changed = row.copy(title = "Changed title", updatedAt = 3)
        dao.update(changed)
        val transaction = latest(row.id)
        val nowDocument = changed.copy(kind = "saf_document", persistedPermission = true)
        dao.update(nowDocument)
        conflict(HubActivityUndoConflict.STALE, LocalHistoryUndoEngine.undo(database, transaction))
        assertEquals(nowDocument, dao.resource(row.id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun mixedUnsupportedGroupAndCreationAreNeverPartiallyAuthorized() = runBlocking {
        val row = resource()
        assertFalse(LocalHistoryUndoEngine.available(sql, latest(row.id)))
        database.withTransaction {
            dao.update(row.copy(title = "Changed"))
            sql.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('unsupported-account','Synthetic','DKK','0',1,1)")
        }
        val transaction = latest(row.id)
        assertFalse(LocalHistoryUndoEngine.available(sql, transaction))
        conflict(HubActivityUndoConflict.NOT_REVERSIBLE, LocalHistoryUndoEngine.undo(database, transaction))
        assertEquals("Changed", dao.resource(row.id)?.title)
    }

    @Test fun deletedThenRecreatedIdentityDoesNotMakeOldTitleEditReversible() = runBlocking {
        val row = resource()
        val changed = row.copy(title = "Changed")
        dao.update(changed)
        val transaction = latest(row.id)
        dao.delete(row.id); dao.insert(changed)
        conflict(HubActivityUndoConflict.STALE, LocalHistoryUndoEngine.undo(database, transaction))
        assertEquals(changed, dao.resource(row.id))
    }
}
