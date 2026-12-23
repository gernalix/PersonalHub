package com.example.multitimetracker.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.capsules.chains.public.ChainDefinitionChange as Change
import com.example.multitimetracker.model.*
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChainDefinitionTransitionsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val database get() = PersonalHubDatabase.get(context)
    private val sql get() = database.openHelper.writableDatabase
    private fun root() = sql.query("SELECT json FROM snapshot WHERE id=1").use { it.moveToFirst(); it.getString(0) }
    private fun change(command: Change) = ChainDefinitionTransitions.change(context, SnapshotStore.loadForUpdate(context).version, command)
    private fun undo(tx: String) = ChainDefinitionTransitions.undo(context, database, tx)
    private fun available(tx: String) = ChainDefinitionTransitions.available(sql, tx)
    private fun state() = root() + listOf("mutation_events", "hub_local_changes").map { table -> sql.query("SELECT count(*) FROM $table").use { it.moveToFirst(); it.getLong(0) } }.toString()
    @Before fun setup() {
        DatabaseGate.resume(); PersonalHubDatabase.closeInstance(); context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        SnapshotStore.save(context, tasks = emptyList(), tags = emptyList(), closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1,
            appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
            chains = listOf(TaskChain(7, "Original", listOf(TaskChainStep("First"), TaskChainStep("Next")))))
    }
    @After fun cleanup() { PersonalHubDatabase.closeInstance(); context.deleteDatabase(PersonalHubDatabase.DB_NAME); DatabaseGate.resume() }
    @Test fun updateAndInversePreserveUnknownPropertiesAndUnrelatedSnapshotFields() {
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[0].future',42,'$.chains[0].steps[0].future','keep') WHERE id=1")
        val before = JSONObject(root()).getJSONArray("chains").toString()
        val tx = requireNotNull(change(Change.Update(7, "Updated", listOf(TaskChainStep("Edited"))))).value
        assertTrue(available(tx))
        assertEquals("keep", JSONObject(root()).getJSONArray("chains").getJSONObject(0).getJSONArray("steps").getJSONObject(0).getString("future"))
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
        assertTrue(undo(tx))
        assertEquals(before, JSONObject(root()).getJSONArray("chains").toString())
        assertEquals(123456L, JSONObject(root()).getLong("appUsageMs"))
        assertFalse(available(tx)); assertFalse(undo(tx))
    }
    @Test fun createUndoKeepsTombstoneAndPurgingNeverReusesItsHistoricalId() {
        val tx = requireNotNull(change(Change.Create("New", emptyList()))).value
        val created = SnapshotStore.load(context)!!.chains.last().id
        assertTrue(undo(tx)); assertTrue(SnapshotStore.load(context)!!.chains.last().isDeleted)
        val purged = requireNotNull(change(Change.Purge(created))).value
        assertFalse(available(purged)); assertFalse(undo(purged))
        change(Change.Create("Another", emptyList()))
        assertTrue(SnapshotStore.load(context)!!.chains.last().id > created)
    }
    @Test fun deleteAndRestoreHaveIndependentInversesWithExactSavedFlags() {
        val original = JSONObject(root()).getJSONArray("chains").toString()
        val deleted = requireNotNull(change(Change.Delete(7))).value
        assertTrue(available(deleted)); assertTrue(undo(deleted))
        assertEquals(original, JSONObject(root()).getJSONArray("chains").toString())
        change(Change.Delete(7))
        val deletedImage = JSONObject(root()).getJSONArray("chains").toString()
        val restored = requireNotNull(change(Change.Restore(7))).value
        assertTrue(available(restored)); assertTrue(undo(restored))
        assertEquals(deletedImage, JSONObject(root()).getJSONArray("chains").toString())
    }
    private fun attach(): Long {
        val id = SessionRepository(context).insertSession("Running", System.currentTimeMillis(), null, emptySet())
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.activeChainRun',json(?)) WHERE id=1", arrayOf(JSONObject().put("chainId", 7).put("stepIndex", 1).put("currentSessionId", id).toString()))
        return id
    }
    @Test fun deleteAndRemovingCurrentStepDetachWithoutStoppingAndUndoReattaches() {
        val id = attach(); val before = SessionRepository(context).readSessionById(id)
        for (command in listOf(Change.Delete(7), Change.Update(7, "Shorter", emptyList()))) {
            val tx = requireNotNull(change(command)).value
            assertNull(SnapshotStore.load(context)?.activeChainRun)
            assertEquals(before, SessionRepository(context).readSessionById(id))
            assertTrue(available(tx)); assertTrue(undo(tx))
            assertEquals(id, SnapshotStore.load(context)?.activeChainRun?.currentSessionId)
        }
    }
    @Test fun changedThenRestoredSessionInvalidatesAssociationRestoration() {
        val id = attach(); val tx = requireNotNull(change(Change.Delete(7))).value
        sql.execSQL("UPDATE sessions SET title='Other' WHERE id=?", arrayOf(id))
        sql.execSQL("UPDATE sessions SET title='Running' WHERE id=?", arrayOf(id))
        val before = state(); assertFalse(available(tx)); assertFalse(undo(tx)); assertEquals(before, state())
    }
    @Test fun changedThenRestoredDefinitionAndAssociationRejectUndo() {
        for (field in listOf("chains", "activeChainRun")) {
            val tx = requireNotNull(change(Change.Update(7, "Changed $field", emptyList()))).value
            val saved = root()
            val mutation = if (field == "chains") "json_set(json,'$.chains[0].name','Other')" else "json_set(json,'$.activeChainRun',json('{\"chainId\":7,\"stepIndex\":0,\"currentSessionId\":99}'))"
            sql.execSQL("UPDATE snapshot SET json=$mutation WHERE id=1"); sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(saved))
            assertFalse(available(tx)); assertFalse(undo(tx))
        }
    }
    @Test fun identicalSaveAndMissingReferencesWriteNothing() {
        val before = state()
        assertNull(change(Change.Update(7, "Original", listOf(TaskChainStep("First"), TaskChainStep("Next")))))
        assertNull(change(Change.Restore(7))); assertNull(change(Change.Delete(999))); assertNull(change(Change.PurgeDeleted))
        assertEquals(before, state())
    }
    @Test fun invalidTagsStaleVersionAndExternalTransactionCannotPartiallyCommit() {
        val before = state()
        try { change(Change.Update(7, "Invalid", listOf(TaskChainStep(tagIds = setOf(999))))); fail() } catch (_: IllegalArgumentException) { }
        assertEquals(before, state())
        val old = SnapshotStore.loadForUpdate(context).version
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',5) WHERE id=1")
        try { ChainDefinitionTransitions.change(context, old, Change.Delete(7)); fail() } catch (_: StaleSnapshotWrite) { }
        sql.beginTransaction()
        try { try { change(Change.Delete(7)); fail() } catch (_: IllegalStateException) { } } finally { sql.endTransaction() }
        assertFalse(SnapshotStore.load(context)!!.chains.single().isDeleted)
    }
    @Test fun failedOutcomeAndFailedInverseWriteRollBackTogether() {
        val before = state()
        sql.execSQL("CREATE TRIGGER reject_definition BEFORE INSERT ON mutation_events WHEN NEW.actor_source='timer_chain_definition' BEGIN SELECT RAISE(ABORT,'Synthetic'); END")
        try { try { change(Change.Delete(7)); fail() } catch (_: android.database.sqlite.SQLiteException) { } }
        finally { sql.execSQL("DROP TRIGGER reject_definition") }
        assertEquals(before, state())
        val tx = requireNotNull(change(Change.Delete(7))).value; val deleted = state()
        sql.execSQL("CREATE TRIGGER ignore_inverse BEFORE UPDATE ON snapshot BEGIN SELECT RAISE(IGNORE); END")
        try { try { undo(tx); fail() } catch (_: IllegalStateException) { } } finally { sql.execSQL("DROP TRIGGER ignore_inverse") }
        assertEquals(deleted, state()); assertTrue(available(tx))
    }
    @Test fun purgeDeletedKeepsLiveDefinitionsAndCannotUndoPermanentRemoval() {
        change(Change.Create("Live", emptyList())); change(Change.Delete(7))
        val tx = requireNotNull(change(Change.PurgeDeleted)).value
        assertEquals(listOf("Live"), SnapshotStore.load(context)!!.chains.map { it.name })
        assertFalse(available(tx)); assertFalse(undo(tx))
    }
    @Test fun ordinarySnapshotSaveDoesNotInvalidateCreatedOrRestoredDefinitions() {
        fun roundTrip() {
            val snapshot = requireNotNull(SnapshotStore.load(context))
            SnapshotStore.save(context, tasks = emptyList(), tags = snapshot.tags, closedSessions = emptyList(), tagSessions = emptyList(),
                installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
                chains = snapshot.chains, activeChainRun = snapshot.activeChainRun)
        }
        val created = requireNotNull(change(Change.Create("New", emptyList()))).value
        roundTrip(); assertTrue(available(created))
        val deleted = requireNotNull(change(Change.Delete(7))).value
        roundTrip(); assertTrue(available(deleted))
        val restored = requireNotNull(change(Change.Restore(7))).value
        roundTrip(); assertTrue(available(restored))
    }

}
