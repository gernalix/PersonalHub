package com.example.multitimetracker.persistence

import android.content.Context
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChainRunTransitionsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val database get() = PersonalHubDatabase.get(context)
    private val sql get() = database.openHelper.writableDatabase
    private lateinit var run: ActiveChainRun

    @Before fun setup() {
        DatabaseGate.resume()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        saveFixture(null)
        val id = SessionRepository(context).insertSession("Synthetic running timer", 100, null, emptySet())
        run = ActiveChainRun(7, 0, id)
        saveFixture(run)
    }

    @After fun cleanup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        DatabaseGate.resume()
    }

    private fun saveFixture(active: ActiveChainRun?, usage: Long = 0) = SnapshotStore.save(
        context, tasks = emptyList(), tags = emptyList(), closedSessions = emptyList(), tagSessions = emptyList(),
        installAtMs = 1, appUsageMs = usage, activeSessionStart = emptyMap(), activeTagStart = emptyList(),
        tagParents = emptyList(), chains = listOf(TaskChain(7, "Synthetic chain", listOf(TaskChainStep("Step")))),
        activeChainRun = active)

    private fun stop() = ChainRunTransitions.stop(context, SnapshotStore.loadForUpdate(context).version, run)
    private fun root() = requireNotNull(SnapshotSqlite.readSnapshot(context))
    private fun assertRejected(block: () -> Unit) {
        try { block(); fail("Expected the stale/invalid command to be rejected") }
        catch (_: IllegalStateException) { }
    }

    @Test fun stopAndUndoPreserveTheExactRunningSessionAndCommitAnOwnerOutcome() {
        val session = SessionRepository(context).readSessionById(run.currentSessionId)
        val result = stop()
        assertNull(SnapshotStore.load(context)?.activeChainRun)
        assertEquals(session, SessionRepository(context).readSessionById(run.currentSessionId))
        assertEquals(result.version.revision, SnapshotFieldRevisions.read(sql, "*"))
        val event = MutationEventStore.byTransaction(sql, result.value).single()
        assertEquals("timer.chain.stopped", event.eventType)
        assertTrue(ChainRunTransitions.available(sql, result.value))
        assertTrue(ChainRunTransitions.undo(context, database, result.value))
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
        assertEquals(session, SessionRepository(context).readSessionById(run.currentSessionId))
        assertFalse(ChainRunTransitions.undo(context, database, result.value))
    }

    @Test fun unrelatedNormalBackgroundSaveDoesNotInvalidateChainUndoOrLoseItsUsage() {
        val result = stop()
        val version = SnapshotFieldRevisions.read(sql, "activeChainRun")
        saveFixture(null, 99)
        assertEquals(version, SnapshotFieldRevisions.read(sql, "activeChainRun"))
        assertTrue(ChainRunTransitions.undo(context, database, result.value))
        assertEquals(99L, SnapshotStore.load(context)?.appUsageMs)
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
    }

    @Test fun staleLoadedSourceCannotStopTheCurrentChain() {
        val loaded = SnapshotStore.loadForUpdate(context)
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',99) WHERE id=1")
        val before = root()
        assertRejected { ChainRunTransitions.stop(context, loaded.version, run) }
        assertEquals(before, root())
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
    }

    @Test fun chainAssociationABARejectsAnOldUndo() {
        val result = stop()
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.activeChainRun',json(?)) WHERE id=1",
            arrayOf("{\"chainId\":7,\"stepIndex\":0,\"currentSessionId\":${run.currentSessionId}}"))
        sql.execSQL("UPDATE snapshot SET json=json_remove(json,'$.activeChainRun') WHERE id=1")
        assertFalse(ChainRunTransitions.available(sql, result.value))
        assertFalse(ChainRunTransitions.undo(context, database, result.value))
    }

    @Test fun chainDefinitionABARejectsAnOldUndo() {
        val result = stop()
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[0].name','Changed') WHERE id=1")
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[0].name','Synthetic chain') WHERE id=1")
        assertFalse(ChainRunTransitions.undo(context, database, result.value))
    }

    @Test fun sessionABARejectsAnOldUndoEvenWithIdenticalFinalRowValues() {
        val result = stop()
        sql.execSQL("UPDATE sessions SET start_ms=start_ms+1 WHERE id=?", arrayOf(run.currentSessionId))
        sql.execSQL("UPDATE sessions SET start_ms=start_ms-1 WHERE id=?", arrayOf(run.currentSessionId))
        assertFalse(ChainRunTransitions.undo(context, database, result.value))
    }

    @Test fun outcomeFailureRollsBackStopAndItsRevisionTogether() {
        val before = root()
        val revision = SnapshotFieldRevisions.read(sql, "activeChainRun")
        sql.execSQL("CREATE TRIGGER qa_chain_outcome_failure BEFORE INSERT ON mutation_events WHEN NEW.actor_source='timer_chain_stop' BEGIN SELECT RAISE(ABORT,'synthetic outcome failure'); END")
        try {
            try { stop(); fail("Missing outcome must abort the domain write") }
            catch (error: Exception) { assertTrue(error.toString().contains("synthetic outcome failure")) }
            assertEquals(before, root())
            assertEquals(revision, SnapshotFieldRevisions.read(sql, "activeChainRun"))
        } finally { sql.execSQL("DROP TRIGGER qa_chain_outcome_failure") }
        assertTrue(ChainRunTransitions.available(sql, stop().value))
    }

    @Test fun undoOutcomeFailureRollsBackTheRestorationAndAllowsAnHonestRetry() {
        val result = stop()
        val before = root()
        val revision = SnapshotFieldRevisions.read(sql, "activeChainRun")
        sql.execSQL("CREATE TRIGGER qa_chain_undo_failure BEFORE INSERT ON mutation_events WHEN NEW.actor_source='hub_undo' BEGIN SELECT RAISE(ABORT,'synthetic inverse failure'); END")
        try {
            try { ChainRunTransitions.undo(context, database, result.value); fail("Missing inverse outcome must abort restoration") }
            catch (error: Exception) { assertTrue(error.toString().contains("synthetic inverse failure")) }
            assertEquals(before, root())
            assertEquals(revision, SnapshotFieldRevisions.read(sql, "activeChainRun"))
            assertTrue(ChainRunTransitions.available(sql, result.value))
        } finally { sql.execSQL("DROP TRIGGER qa_chain_undo_failure") }
        assertTrue(ChainRunTransitions.undo(context, database, result.value))
    }

    @Test fun closedSessionCannotBeRelinkedByAnOldUndo() {
        val result = stop()
        sql.execSQL("UPDATE sessions SET end_ms=200 WHERE id=?", arrayOf(run.currentSessionId))
        assertFalse(ChainRunTransitions.undo(context, database, result.value))
    }

    @Test fun stopCannotCertifyAnUncommittedOuterTransaction() {
        val loaded = SnapshotStore.loadForUpdate(context)
        sql.beginTransaction()
        try { assertRejected { ChainRunTransitions.stop(context, loaded.version, run) } }
        finally { sql.endTransaction() }
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
    }

    @Test fun existingAdvanceControllerEmitsStartOnlyAfterTheNextRowExists() {
        val repository = SessionRepository(context)
        repository.updateSessionTimes(run.currentSessionId, 100, 200)
        sql.execSQL("UPDATE snapshot SET json=json_insert(json,'$.chains[0].steps[#]',json('{\"name\":\" Next step \",\"link\":\"\",\"tagIds\":[]}')) WHERE id=1")
        val snapshot = requireNotNull(SnapshotStore.load(context))
        val emitted = mutableListOf<com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent>()
        var persisted = 0
        val core = com.example.multitimetracker.core.session.DefaultSessionCore(context)
        val vm = com.example.multitimetracker.capsules.chains.controller.ChainsCapsuleViewModel(
            object : com.example.multitimetracker.capsules.system.ChainsCapsuleAccess {
                override fun hostStateFlow() = kotlinx.coroutines.flow.MutableStateFlow(
                    com.example.multitimetracker.capsules.chains.state.ChainsHostState(tags = emptyList(), isReadOnly = false))
                override fun appContextOrNull() = context
                override fun blockWriteIfNeeded() = false
                override suspend fun changeChainDefinition(change: com.example.multitimetracker.capsules.chains.public.ChainDefinitionChange) = error("Not this command")
                override suspend fun startChainRun(chainId: Long, startMs: Long) = error("Not this command")
                override suspend fun stopChainRun(expected: ActiveChainRun) = error("Not this command")
                override fun requireSessionOnlyMode() = Unit
                override fun sessionCore(context: Context) = core
                override fun launchIo(reason: String, block: suspend () -> Unit) = error("Advance is already in its caller's coroutine")
                override fun handleTimeFenceEvents(events: List<com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent>, nowMs: Long) {
                    events.forEach { assertNotNull(repository.readSessionById(it.sessionId)) }
                    emitted += events
                }
                override fun logUserEvent(action: String, entityType: String?, entityId: Long?, summary: String, payload: org.json.JSONObject?, undoable: Boolean) = Unit
                override fun persist() { persisted++ }
                override fun scheduleAutoBackup() = Unit
                override fun scheduleSessionsRefresh(context: Context, nowMs: Long) = Unit
            })
        try {
            vm.replaceSnapshot(com.example.multitimetracker.capsules.chains.public.ChainsSnapshot(snapshot.chains, snapshot.activeChainRun))
            kotlinx.coroutines.runBlocking { vm.advanceOnSessionStop(run.currentSessionId, 300, context) }
            val next = requireNotNull(vm.snapshot().activeChainRun)
            assertEquals(1, next.stepIndex)
            assertNotEquals(run.currentSessionId, next.currentSessionId)
            assertEquals("Next step", repository.readSessionById(next.currentSessionId)?.title)
            assertNull(repository.readSessionById(next.currentSessionId)?.endMs)
            assertEquals(200L, repository.readSessionById(run.currentSessionId)?.endMs)
            assertEquals(next.currentSessionId, emitted.single().sessionId)
            assertEquals(com.example.multitimetracker.model.TimeFenceTrigger.ON_START, emitted.single().trigger)
            assertEquals(0, persisted) // The outer stop command still owns final persistence.
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
