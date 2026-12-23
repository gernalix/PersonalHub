package com.example.multitimetracker.persistence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.shouldEmitStartForRunningSessionMetaUpdate
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.core.session.SessionCore
import com.example.multitimetracker.capsules.sessions.controller.SessionOwnerCapsuleViewModel
import com.example.multitimetracker.capsules.system.SessionOwnerCapsuleAccess
import com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.example.multitimetracker.hub.TimerSessionHubAdapter
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntityAdapter
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.hubcontext.HubContextRepository
import com.gernalix.personalhub.core.hubcontext.HubAdapterRegistry
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionRepositoryMutationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val sql get() = PersonalHubDatabase.get(context).openHelper.writableDatabase
    private val owner get() = SessionRepository(context)

    @Before fun setup() {
        HubContextRuntime.initialize(context, emptyList())
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", Context.MODE_PRIVATE).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        SnapshotStore.save(context, tasks = emptyList(), tags = listOf(tag(1), tag(2), tag(3), tag(4, 1)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())
        // Alarm reconciliation reads this portable namespace. Initialize its one-time
        // migration before measuring whether an editor command performs any writes.
        RandomTimerStore.migrateForBackup(context)
    }

    @After fun cleanup() {
        HubContextRuntime.initialize(context, emptyList())
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun tag(id: Long, minutes: Int? = null) = Tag(id, "Tag $id", timedDurationMinutes = minutes,
        activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
    private fun scalar(query: String): Long = sql.query(query).use { it.moveToFirst(); it.getLong(0) }
    private fun counters() = listOf(scalar("SELECT generation FROM hub_generation WHERE id=1"),
        scalar("SELECT count(*) FROM hub_local_changes"), scalar("SELECT count(*) FROM mutation_events"))
    private fun lastTransaction() = sql.query("SELECT transaction_id FROM hub_local_changes ORDER BY sequence DESC LIMIT 1")
        .use { it.moveToFirst(); it.getString(0) }

    @Test fun randomTimerMetadataKeepsItsChosenDurationInsteadOfUsingTimedTagDuration() {
        val id = owner.insertSession("", 1_000, null, emptySet(), expectedEndMsOverride = 601_000)
        RandomTimerStore.saveRun(context, id, 10)
        assertTrue(owner.updateSessionMeta(id, "Named random", setOf(4)))
        assertEquals(601_000L, owner.readSessionById(id)?.expectedEndMs)
        assertEquals(10, RandomTimerStore.targetMinutes(context, id))
    }

    @Test fun randomTimerClockAndCompletionKeepItsChosenDurationAndClampAtItsDeadline() {
        val id = owner.insertSession("", 1_000, null, emptySet(), expectedEndMsOverride = 601_000)
        RandomTimerStore.saveRun(context, id, 10)
        assertTrue(owner.updateSessionTimes(id, 2_000, null))
        assertEquals(602_000L, owner.readSessionById(id)?.expectedEndMs)
        assertTrue(owner.updateSessionTimes(id, 2_000, 999_000))
        assertEquals(602_000L, owner.readSessionById(id)?.endMs)
        assertEquals(602_000L, owner.readSessionById(id)?.expectedEndMs)
    }

    @Test fun unchangedRandomTimerMetadataAndClockDoNotWriteAnything() {
        val id = owner.insertSession("Random", 1_000, null, emptySet(), expectedEndMsOverride = 601_000)
        RandomTimerStore.saveRun(context, id, 10)
        val before = counters()
        assertFalse(owner.updateSessionMeta(id, "Random", emptySet()))
        assertFalse(owner.updateSessionTimes(id, 1_000, null))
        assertEquals(before, counters())
    }

    @Test fun automaticRandomTimerExpiryPreservesDeadlineAndUnansweredResult() {
        val start = System.currentTimeMillis() - 120_000
        val id = owner.insertSession("", start, null, emptySet(), expectedEndMsOverride = start + 60_000)
        RandomTimerStore.saveRun(context, id, 1)
        com.example.multitimetracker.TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), System.currentTimeMillis(), notify = false)
        val completed = requireNotNull(owner.readSessionById(id))
        assertEquals(start + 60_000, completed.endMs)
        assertEquals(start + 60_000, completed.expectedEndMs)
        assertEquals(completed, RandomTimerStore.unansweredCompletedSession(context, owner.readAllSessions()))
        RandomTimerStore.markAnswered(context, id)
        assertNull(RandomTimerStore.unansweredCompletedSession(context, owner.readAllSessions()))
    }

    @Test fun randomResultSkipsStaleIdsAndRunsWithoutADuration() {
        val ordinaryId = owner.insertSession("Ordinary", 1_000, 31_000, emptySet())
        val timedId = owner.insertSession("Timed", 2_000, 62_000, setOf(4))
        val missingTargetId = owner.insertSession("Missing target", 3_000, 63_000, setOf(4))
        RandomTimerStore.saveRun(context, ordinaryId, 1)
        RandomTimerStore.saveRun(context, timedId, 10)
        RandomTimerStore.saveRun(context, missingTargetId, 1)
        sql.execSQL(
            "UPDATE hub_preferences SET json=json_remove(json,?) WHERE namespace='random_timer_runs'",
            arrayOf("$.target_$missingTargetId"),
        )
        assertNull(RandomTimerStore.unansweredCompletedSession(context, owner.readAllSessions()))

        val randomId = owner.insertSession("", 4_000, null, emptySet(), expectedEndMsOverride = 64_000)
        // A deliberately stopped Random Timer can end before its deadline.
        RandomTimerStore.saveRun(context, randomId, 1)
        assertTrue(owner.updateSessionTimes(randomId, 4_000, 34_000))
        val random = requireNotNull(owner.readSessionById(randomId))
        val candidates = owner.readAllSessions().filterNot { it.id == randomId } + random
        assertEquals(random, RandomTimerStore.unansweredCompletedSession(context, candidates))
        RandomTimerStore.markAnswered(context, randomId)
        assertNull(RandomTimerStore.unansweredCompletedSession(context, candidates))
    }

    @Test fun latestTimerResultDoesNotReopenAfterDismissalOrAfterANewerOrdinarySession() {
        val start = 10_000L
        val deadline = start + 60_000L
        val id = owner.insertSession("Random", start, deadline, emptySet(), expectedEndMsOverride = deadline)
        RandomTimerStore.saveRun(context, id, 1)
        val completed = requireNotNull(owner.readSessionById(id))
        val ordinary = completed.copy(id = id + 1, startMs = deadline, endMs = deadline + 10_000, expectedEndMs = null)

        assertEquals(completed, RandomTimerStore.resultToPrompt(context, listOf(completed)))
        assertNull(RandomTimerStore.resultToPrompt(context, listOf(completed, ordinary)))

        RandomTimerStore.dismissResult(context, completed)
        assertNull(RandomTimerStore.resultToPrompt(context, listOf(completed)))
        assertEquals(completed, RandomTimerStore.unansweredCompletedSession(context, listOf(completed)))

        val stoppedAgain = completed.copy(endMs = deadline - 10_000L)
        assertEquals(stoppedAgain, RandomTimerStore.resultToPrompt(context, listOf(stoppedAgain)))
    }

    @Test fun randomTimerWithMissingDurationRefusesTheEditInsteadOfLosingItsDeadline() {
        val id = owner.insertSession("Random", 1_000, null, emptySet(), expectedEndMsOverride = 601_000)
        RandomTimerStore.saveRun(context, id, 10)
        sql.execSQL("UPDATE hub_preferences SET json=json_remove(json,?) WHERE namespace='random_timer_runs'", arrayOf("$.target_$id"))
        val original = owner.readSessionById(id)
        val before = counters()
        try { owner.updateSessionMeta(id, "Changed", emptySet()); fail("Unknown duration") }
        catch (error: IllegalArgumentException) { assertEquals("Unknown Random Timer duration", error.message) }
        assertEquals(original, owner.readSessionById(id))
        assertEquals(before, counters())
    }

    @Test fun malformedRandomRunMembershipCannotBeInterpretedAsAnOrdinaryTimer() {
        val id = owner.insertSession("Random", 1_000, null, emptySet(), expectedEndMsOverride = 601_000)
        RandomTimerStore.saveRun(context, id, 10)
        sql.execSQL("UPDATE hub_preferences SET json=json_set(json,'$.ids','invalid') WHERE namespace='random_timer_runs'")
        val original = owner.readSessionById(id)
        val before = counters()
        try { owner.updateSessionTimes(id, 2_000, null); fail("Unknown run membership") }
        catch (_: org.json.JSONException) { }
        assertEquals(original, owner.readSessionById(id))
        assertEquals(before, counters())
    }

    @Test fun ordinarySnapshotSaveDoesNotInvalidateUnchangedChainOwnership() {
        val revisions = com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
        val chain = requireNotNull(revisions.read(sql, "activeChainRun"))
        val rootToken = requireNotNull(revisions.read(sql, "*"))
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        root.put("appUsageMs", root.optLong("appUsageMs") + 10)
        SnapshotSqlite.writeSnapshot(context, root.toString())
        assertEquals(chain, revisions.read(sql, "activeChainRun"))
        assertNotEquals(rootToken, revisions.read(sql, "*"))
        assertEquals(1L, scalar("SELECT count(*) FROM snapshot"))
        assertEquals(0L, scalar("SELECT count(*) FROM hub_local_changes WHERE table_name='hub_snapshot_field_revisions'"))
    }

    @Test fun unchangedMetadataAndTimesDoNotWriteHistoryGenerationOrTimestamps() {
        val id = owner.insertSession("Same", 1000, 5000, setOf(1, 2))
        val before = owner.readSessionById(id)
        val revision = counters()
        val stamp = scalar("SELECT updated_at_ms FROM sessions WHERE id=$id")
        assertFalse(owner.updateSessionMeta(id, "Same", setOf(2, 1)))
        assertFalse(owner.updateSessionTimes(id, 1000, 5000))
        assertEquals(before, owner.readSessionById(id))
        assertEquals(stamp, scalar("SELECT updated_at_ms FROM sessions WHERE id=$id"))
        assertEquals(revision, counters())
    }

    @Test fun renameLeavesExistingTagLinksUntouchedInsteadOfRemovingAndAddingThemAgain() {
        val id = owner.insertSession("Before", 1000, 5000, setOf(1, 2))
        assertTrue(owner.updateSessionMeta(id, "After", setOf(1, 2)))
        val transaction = lastTransaction()
        val changes = LocalHistoryStore.byTransaction(sql, transaction)
        assertEquals(setOf("sessions"), changes.map { it.table }.toSet())
        assertEquals(setOf(1L, 2L), owner.readSessionById(id)?.tagIds)
        val events = MutationEventStore.byTransaction(sql, transaction)
        assertEquals(listOf("timer.session.updated"), events.map { it.eventType })
    }

    @Test fun changingOneTagKeepsTheSharedLinkAndCapturesOnlyTheTwoRealLinkChanges() {
        val id = owner.insertSession("Tags", 1000, 5000, setOf(1, 2))
        assertTrue(owner.updateSessionMeta(id, "Tags", setOf(2, 3)))
        val transaction = lastTransaction()
        val changes = LocalHistoryStore.byTransaction(sql, transaction).filter { it.table == "session_tags" }
        assertEquals(2, changes.size)
        assertEquals(setOf("INSERT", "DELETE"), changes.map { it.operation }.toSet())
        assertEquals(setOf(2L, 3L), owner.readSessionById(id)?.tagIds)
        val events = MutationEventStore.byTransaction(sql, transaction)
        assertEquals(setOf("timer.session.tag_added", "timer.session.tag_removed"), events.map { it.eventType }.toSet())
    }

    @Test fun alreadyClampedTimedSessionDoesNotGainAFakeTimeEdit() {
        val id = owner.insertSession("Timed", 1000, 61_000, setOf(4))
        val before = counters()
        assertFalse(owner.updateSessionTimes(id, 1000, 62_000))
        assertEquals(61_000L, owner.readSessionById(id)?.endMs)
        assertEquals(before, counters())
        assertTrue(owner.updateSessionTimes(id, 2000, 10_123))
        val current = requireNotNull(owner.readSessionById(id))
        assertEquals(2000L, current.startMs); assertEquals(10_123L, current.endMs)
        assertEquals(62_000L, current.expectedEndMs)
    }

    @Test fun missingAndDeletedSessionsDoNotProduceSuccessfulEditsOrNewEvents() {
        val id = owner.insertSession("Deleted", 1000, 5000, emptySet())
        owner.softDeleteSession(id)
        val before = counters()
        assertFalse(owner.updateSessionMeta(id, "Recreated", setOf(1)))
        assertFalse(owner.updateSessionTimes(id, 2000, 6000))
        assertFalse(owner.updateSessionMeta(Long.MAX_VALUE, "Missing", emptySet()))
        assertEquals(before, counters())
        assertNull(owner.readSessionById(id))
    }

    @Test fun editorCommandsSkipNoopAuditButStillRecordRealMetadataAndTimeChanges() {
        val id = owner.insertSession("Original", 1000, 5000, setOf(1))
        val events = mutableListOf<String>()
        val access = object : SessionOwnerCapsuleAccess {
            override fun runtimeScope() = CoroutineScope(Dispatchers.Unconfined)
            override fun tags() = requireNotNull(SnapshotStore.load(context)).tags
            override fun appContextOrNull() = context
            override fun blockWriteIfNeeded() = false
            override fun requireSessionOnlyMode() = Unit
            override fun sessionCore(context: Context): SessionCore = DefaultSessionCore(context)
            override fun launchIo(reason: String, block: suspend () -> Unit) { runBlocking { block() } }
            override suspend fun startSessionAtomically(title: String, startMs: Long, tagIds: Set<Long>, emitStart: Boolean): SessionUi? = error("Unexpected start")
            override suspend fun startRandomSessionAtomically(startMs: Long, targetMinutes: Int): SessionUi? = error("Unexpected Random start")
            override suspend fun stopSessionAtomically(sessionId: Long, endMs: Long): Boolean = error("Unexpected stop")
            override suspend fun deleteRunningSessionAtomically(sessionId: Long, deletedAtMs: Long): Boolean = error("Unexpected running deletion")
            override suspend fun editRunningSessionAtomically(sessionId: Long, title: String, tagIds: Set<Long>, editedAtMs: Long): Boolean = error("Unexpected running edit")
            override fun handleTimeFenceEvents(events: List<TimeFenceEvent>, nowMs: Long) = error("Closed session must not emit a start")
            override suspend fun advanceChainOnSessionStop(stoppedSessionId: Long, nowMs: Long, context: Context) = Unit
            override fun logUserEvent(action: String, entityType: String?, entityId: Long?, summary: String, payload: JSONObject?, undoable: Boolean) { events += action }
            override fun logSystemEvent(action: String, entityType: String?, entityId: Long?, summary: String, payload: JSONObject?) = Unit
            override fun scheduleSessionsRefresh(context: Context, nowMs: Long) = Unit
            override fun scheduleAutoBackup() = Unit
            override fun persist() = Unit
            override fun showSessionWriteFailed(context: Context) = error("Session write failed")
            override fun showSessionDeleteFailed(context: Context) = error("Unexpected delete")
            override fun onCreatedOnMain(created: SessionUi, callback: (SessionUi) -> Unit) = error("Unexpected create")
        }
        val controller = SessionOwnerCapsuleViewModel(access)
        val before = counters()
        controller.updateChronologySession(id, "Original", setOf(1))
        controller.updateChronologySessionTimes(id, 1000, 5000)
        assertTrue(events.isEmpty())
        assertEquals("Unexpected writes: " + LocalHistoryStore.byTransaction(sql, lastTransaction()).map { it.table to it.columns }, before, counters())
        controller.updateChronologySession(id, "Renamed", setOf(1))
        controller.updateChronologySessionTimes(id, 2000, 6000)
        assertEquals(listOf("SESSION_EDIT_META", "SESSION_EDIT_TIME"), events)
        val current = requireNotNull(owner.readSessionById(id))
        assertEquals("Renamed", current.title); assertEquals(2000L, current.startMs); assertEquals(6000L, current.endMs)
    }

    @Test fun closedSessionUndoRestoresTitleAndTagLinksWithoutRewritingTheSnapshot() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Original", 1000, 5000, setOf(1, 2))
        val original = core.readSessionById(id)
        core.updateSessionMeta(id, "Changed", setOf(2, 3), userEdit = true)
        val transaction = lastTransaction()
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        root.put("timeFenceRules", JSONArray().put(JSONObject().put("id", 1).put("delivery", "PREFENCE")))
        val unchangedConfig = root.toString()
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(unchangedConfig))
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
        assertEquals(unchangedConfig, SnapshotSqlite.readSnapshot(context))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy != null })
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
    }

    @Test fun closedTimeUndoRestoresExactRangeAndPreservesAnotherSession() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Timed", 1000, 61_000, setOf(4))
        val other = core.insertSession("Other", 2000, 9000, emptySet())
        val original = core.readSessionById(id)
        val preserved = core.readSessionById(other)
        core.updateSessionTimes(id, 2123, 8000, userEdit = true)
        val transaction = lastTransaction()
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
        assertEquals(preserved, core.readSessionById(other))
    }

    @Test fun changedConfigurationRejectsRestorationAndRollsBackTheInverseAndItsMarkers() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Timed", 1000, 61_000, setOf(4))
        core.updateSessionTimes(id, 2123, 8000, userEdit = true)
        val transaction = lastTransaction()
        val current = core.readSessionById(id)
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        val tags = root.getJSONArray("tags")
        for (index in 0 until tags.length()) if (tags.getJSONObject(index).getLong("id") == 4L)
            tags.getJSONObject(index).put("timedDurationMinutes", 2)
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(current, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun malformedSnapshotRejectsUndoWithoutACommittedPartialInverse() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Original", 1000, 5000, emptySet())
        core.updateSessionMeta(id, "Changed", emptySet(), userEdit = true)
        val transaction = lastTransaction()
        val current = core.readSessionById(id)
        sql.execSQL("UPDATE snapshot SET json='not-json' WHERE id=1")
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(current, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun runningTagEditsStopAndUnclassifiedDerivedWritesDoNotUseTheEditorPolicy() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running", 1000, null, emptySet())
        core.updateSessionMeta(id, "Still running", setOf(1), userEdit = true)
        assertFalse(TimerHistoryUndo.available(sql, lastTransaction()))
        core.updateSessionTimes(id, 1000, 5000, userEdit = true)
        assertFalse(TimerHistoryUndo.available(sql, lastTransaction()))
        core.updateSessionMeta(id, "Derived title", emptySet())
        assertFalse(TimerHistoryUndo.available(sql, lastTransaction()))
    }

    @Test fun runningRenameRestoresTitleWithoutStoppingOrResettingItsClockOrSnapshot() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running original", 1000, null, setOf(1))
        val original = core.readSessionById(id)
        val snapshot = SnapshotSqlite.readSnapshot(context)
        assertFalse(shouldEmitStartForRunningSessionMetaUpdate(original, "Running renamed", setOf(1)))
        core.updateSessionMeta(id, "Running renamed", setOf(1), userEdit = true)
        val transaction = lastTransaction()
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
        assertNull(requireNotNull(core.readSessionById(id)).endMs)
        assertEquals(snapshot, SnapshotSqlite.readSnapshot(context))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy != null })
    }

    @Test fun firstNamingOfBlankRunningSessionCannotUndoPotentialStartEffects() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("", 1000, null, emptySet())
        core.updateSessionMeta(id, "First name", emptySet(), userEdit = true)
        val transaction = lastTransaction()
        val current = core.readSessionById(id)
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(current, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun runningClockUndoRestoresOriginalStartAndTimedDeadlineWithoutStoppingOrRewritingSnapshot() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running timed", 1000, null, setOf(4))
        val original = core.readSessionById(id)
        val snapshot = SnapshotSqlite.readSnapshot(context)
        val another = core.insertSession("Unrelated", 3000, null, emptySet())
        val otherState = core.readSessionById(another)
        core.updateSessionTimes(id, 2000, null, userEdit = true)
        val transaction = lastTransaction()
        assertEquals(62000L, core.readSessionById(id)?.expectedEndMs)
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
        assertNull(core.readSessionById(id)?.endMs)
        assertEquals(61000L, core.readSessionById(id)?.expectedEndMs)
        assertEquals(otherState, core.readSessionById(another))
        assertEquals(snapshot, SnapshotSqlite.readSnapshot(context))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
    }

    @Test fun unnamedRunningClockEditCanBeUndoneWithoutInventingAnInitialNaming() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("", 1000, null, emptySet())
        val original = core.readSessionById(id)
        core.updateSessionTimes(id, 2000, null, userEdit = true)
        val transaction = lastTransaction()
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
    }

    @Test fun changedTimedConfigurationRollsBackARunningClockInverseAndItsMarkers() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running timed", 1000, null, setOf(4))
        core.updateSessionTimes(id, 2000, null, userEdit = true)
        val transaction = lastTransaction()
        val current = core.readSessionById(id)
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        val tags = root.getJSONArray("tags")
        for (index in 0 until tags.length()) if (tags.getJSONObject(index).getLong("id") == 4L)
            tags.getJSONObject(index).put("timedDurationMinutes", 2)
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(current, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun runningClockUndoRejectsALaterStopAndKeepsItsMarkersUntouched() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running", 1000, null, emptySet())
        core.updateSessionTimes(id, 2000, null, userEdit = true)
        val transaction = lastTransaction()
        core.updateSessionTimes(id, 2000, 5000)
        val stopped = core.readSessionById(id)
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(stopped, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun reopeningAClosedSessionCannotMasqueradeAsARunningClockEdit() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Closed", 1000, 5000, emptySet())
        core.updateSessionTimes(id, 2000, null, userEdit = true)
        val transaction = lastTransaction()
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertNull(core.readSessionById(id)?.endMs)
    }

    @Test fun clearedRunningNamesDoNotUseTheRenamePolicy() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running", 1000, null, emptySet())
        core.updateSessionMeta(id, "", emptySet(), userEdit = true)
        assertFalse(TimerHistoryUndo.available(sql, lastTransaction()))
    }

    @Test fun stoppedSessionRejectsEarlierRunningRenameWithoutChangingState() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Running", 1000, null, emptySet())
        core.updateSessionMeta(id, "Renamed", emptySet(), userEdit = true)
        val transaction = lastTransaction()
        core.updateSessionTimes(id, 1000, 5000)
        val stopped = core.readSessionById(id)
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(stopped, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun laterSessionVersionRejectsOldUndoWithoutChangingData() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Original", 1000, 5000, emptySet())
        core.updateSessionMeta(id, "First edit", emptySet(), userEdit = true)
        val transaction = lastTransaction()
        core.updateSessionMeta(id, "Second edit", emptySet(), userEdit = true)
        val current = core.readSessionById(id)
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(current, core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }
    private fun deletionTransaction(): String = sql.query(
        "SELECT transaction_id FROM hub_local_changes WHERE source='timer_session_delete' ORDER BY sequence DESC LIMIT 1"
    ).use { check(it.moveToFirst()); it.getString(0) }

    private fun sessionRef(id: Long) = HubEntityRef("timer", "session", CanonicalIdentityCapsule(context).canonicalId("sessions", id))

    @Test fun closedUserDeletionRestoresTheSameSessionAndTagsWithoutReopeningIt() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Closed", 1000, 5000, setOf(1, 2))
        val original = core.readSessionById(id)
        val identity = sessionRef(id)
        val snapshot = SnapshotSqlite.readSnapshot(context)
        core.softDeleteSession(id, userEdit = true)
        val transaction = deletionTransaction()
        assertNull(core.readSessionById(id))
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
        assertEquals(identity, sessionRef(id))
        assertEquals(snapshot, SnapshotSqlite.readSnapshot(context))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy != null })
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
    }

    @Test fun automaticAndRunningDeletionsCannotUseTheClosedDeletionPolicy() = runBlocking {
        val core = DefaultSessionCore(context)
        val closed = core.insertSession("Automatic", 1000, 5000, emptySet())
        core.softDeleteSession(closed)
        assertFalse(TimerHistoryUndo.available(sql, lastTransaction()))
        val running = core.insertSession("Running", 1000, null, emptySet())
        core.softDeleteSession(running, userEdit = true)
        val transaction = deletionTransaction()
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertNull(core.readSessionById(running))
    }

    @Test fun repeatedAndMissingDeletionDoNotRewriteHistoryOrGeneration() {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Closed", 1000, 5000, emptySet())
        core.softDeleteSession(id, userEdit = true)
        val before = counters()
        core.softDeleteSession(id, userEdit = true)
        core.softDeleteSession(Long.MAX_VALUE, userEdit = true)
        assertEquals(before, counters())
    }

    @Test fun closedDeletionUndoPreservesLinkedContextRolesAndBindingIdentity() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Target", 1000, 5000, emptySet())
        val other = core.insertSession("Other", 6000, 9000, emptySet())
        HubContextRuntime.initialize(context, listOf(TimerSessionHubAdapter(context)))
        val ref = sessionRef(id)
        val contextId = HubContextRuntime.createContext(listOf(ref to "target", sessionRef(other) to "other"), title = "Synthetic Timer pair")
        val dao = PersonalHubDatabase.get(context).hubContextDao()
        val binding = requireNotNull(dao.binding("timer", "session", ref.canonicalId))
        val members = dao.members(contextId)
        core.softDeleteSession(id, userEdit = true)
        val transaction = deletionTransaction()
        assertEquals(HubEntityLifecycle.DELETED, dao.binding(binding.id)?.lifecycle)
        assertEquals(members, dao.members(contextId))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(HubEntityLifecycle.ACTIVE, dao.binding(binding.id)?.lifecycle)
        assertEquals(ref.canonicalId, dao.binding(binding.id)?.canonicalId)
        assertEquals(members, dao.members(contextId))
        assertNotNull(core.readSessionById(id))
    }

    @Test fun closedUserDeletionRetainsEvenAnUnlinkedBindingForUndo() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Unlinked", 1000, 5000, emptySet())
        val adapter = TimerSessionHubAdapter(context)
        HubContextRuntime.initialize(context, listOf(adapter))
        val database = PersonalHubDatabase.get(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter))).bind(sessionRef(id))
        core.softDeleteSession(id, userEdit = true)
        val transaction = deletionTransaction()
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertTrue(TimerHistoryUndo.undo(context, database, transaction))
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
    }

    @Test fun failedBindingReactivationRollsBackRestoredSessionAndUndoMarkersTogether() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Closed", 1000, 5000, emptySet())
        val adapter = TimerSessionHubAdapter(context)
        HubContextRuntime.initialize(context, listOf(adapter))
        val database = PersonalHubDatabase.get(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter))).bind(sessionRef(id))
        core.softDeleteSession(id, userEdit = true)
        val transaction = deletionTransaction()
        val broken = object : HubEntityAdapter by adapter {
            override suspend fun lifecycle(canonicalId: String): String = error("Synthetic reactivation failure")
        }
        HubContextRuntime.initialize(context, listOf(broken))
        val before = counters()
        assertFalse(kotlinx.coroutines.withTimeout(10_000) { TimerHistoryUndo.undo(context, database, transaction) })
        assertNull(core.readSessionById(id))
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
        assertEquals(before, counters())
    }

    @Test fun laterVersionAndChangedTimedConfigurationRejectDeletedSessionRestoration() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Timed", 1000, 61_000, setOf(4))
        core.softDeleteSession(id, userEdit = true)
        val transaction = deletionTransaction()
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        val tags = root.getJSONArray("tags")
        for (index in 0 until tags.length()) if (tags.getJSONObject(index).getLong("id") == 4L)
            tags.getJSONObject(index).put("timedDurationMinutes", 2)
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertNull(core.readSessionById(id))
        assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
        val other = core.insertSession("Plain", 2000, 5000, emptySet())
        core.softDeleteSession(other, userEdit = true)
        val laterTransaction = deletionTransaction()
        sql.execSQL("UPDATE sessions SET title='Changed while deleted' WHERE id=?", arrayOf(other))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), laterTransaction))
        assertNull(core.readSessionById(other))
        assertTrue(LocalHistoryStore.byTransaction(sql, laterTransaction).all { it.revertedBy == null })
    }

    private fun randomRow(start: Long = System.currentTimeMillis(), end: Long? = null, tags: Set<Long> = setOf(4)): Long {
        val id = owner.insertSession("Random", start, end, tags, expectedEndMsOverride = start + 600_000)
        RandomTimerStore.saveRun(context, id, 10)
        return id
    }

    @Test fun randomRunningClockUndoRestoresOverrideWithoutChangingRunState() = runBlocking {
        val core = DefaultSessionCore(context)
        val start = System.currentTimeMillis()
        val id = randomRow(start)
        val original = core.readSessionById(id)
        val runs = RandomTimerStore.namespaceImage(sql).toString()
        core.updateSessionTimes(id, start + 1000, null, userEdit = true)
        val transaction = lastTransaction()
        assertEquals(start + 601_000, core.readSessionById(id)?.expectedEndMs)
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(original, core.readSessionById(id))
        assertEquals(runs, RandomTimerStore.namespaceImage(sql).toString())
        assertFalse(TimerHistoryUndo.available(sql, transaction))
    }

    @Test fun closedRandomTitleTagsClockAndDeletionUndoPreserveAnsweredAndDuration() = runBlocking {
        val core = DefaultSessionCore(context)
        for (mode in listOf("metadata", "clock", "delete")) {
            val id = randomRow(1000, 5000)
            RandomTimerStore.markAnswered(context, id)
            val original = core.readSessionById(id)
            val runs = RandomTimerStore.namespaceImage(sql).toString()
            when (mode) {
                "metadata" -> core.updateSessionMeta(id, "After", setOf(2, 3), userEdit = true)
                "clock" -> core.updateSessionTimes(id, 2000, 6000, userEdit = true)
                else -> core.softDeleteSession(id, userEdit = true)
            }
            val transaction = if (mode == "delete") deletionTransaction() else lastTransaction()
            assertTrue(mode, TimerHistoryUndo.available(sql, transaction))
            assertTrue(mode, TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
            assertEquals(original, core.readSessionById(id))
            assertEquals(runs, RandomTimerStore.namespaceImage(sql).toString())
        }
    }

    @Test fun laterRandomAnswerAbaRejectsEveryLegacyInverseWithoutWritingMarkers() = runBlocking {
        val core = DefaultSessionCore(context)
        for (mode in listOf("running_clock", "rename", "closed_clock", "delete")) {
            val start = System.currentTimeMillis()
            val id = randomRow(start, if (mode == "running_clock") null else start + 1000)
            when (mode) {
                "running_clock" -> core.updateSessionTimes(id, start + 2000, null, userEdit = true)
                "rename" -> core.updateSessionMeta(id, "Changed", setOf(1), userEdit = true)
                "closed_clock" -> core.updateSessionTimes(id, start, start + 2000, userEdit = true)
                else -> core.softDeleteSession(id, userEdit = true)
            }
            val transaction = if (mode == "delete") deletionTransaction() else lastTransaction()
            RandomTimerStore.markAnswered(context, id)
            RandomTimerStore.saveRun(context, id, 10)
            val before = counters()
            val row = core.readSessionById(id)
            val namespace = RandomTimerStore.namespaceImage(sql).toString()
            assertFalse(mode, TimerHistoryUndo.available(sql, transaction))
            assertFalse(mode, TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
            assertEquals(before, counters())
            assertEquals(row, core.readSessionById(id))
            assertEquals(namespace, RandomTimerStore.namespaceImage(sql).toString())
            assertTrue(LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
        }
    }

    @Test fun removedRandomMembershipCannotTurnAnOldEditIntoAnOrdinaryInverse() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = randomRow(1000, 5000, emptySet())
        core.updateSessionMeta(id, "Changed", emptySet(), userEdit = true)
        val transaction = lastTransaction()
        sql.execSQL("UPDATE hub_preferences SET json='{}' WHERE namespace='random_timer_runs'")
        val before = counters()
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        assertEquals(before, counters())
    }

    @Test fun randomLegacyClockAllowsUnrelatedPreferencesButRejectsLaterRowAba() = runBlocking {
        val core = DefaultSessionCore(context)
        val start = System.currentTimeMillis()
        val id = randomRow(start)
        core.updateSessionTimes(id, start + 1000, null, userEdit = true)
        val transaction = lastTransaction()
        sql.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('other','{}')")
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        sql.execSQL("UPDATE sessions SET title='Intervening' WHERE id=?", arrayOf(id))
        sql.execSQL("UPDATE sessions SET title='Random' WHERE id=?", arrayOf(id))
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
    }

    @Test fun randomLegacyUndoCannotReopenAnExpiredDeadlineOrAnUnprovedStop() = runBlocking {
        val core = DefaultSessionCore(context)
        val id = randomRow(System.currentTimeMillis() - 700_000)
        owner.updateSessionTimes(id, System.currentTimeMillis(), null, historySource = "timer_session_edit")
        val transaction = lastTransaction()
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
        val running = randomRow()
        val row = requireNotNull(core.readSessionById(running))
        core.updateSessionTimes(running, row.startMs, row.startMs + 1000, userEdit = true)
        val stopped = lastTransaction()
        assertFalse(TimerHistoryUndo.available(sql, stopped))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), stopped))
    }

    @Test fun randomHistoryWithoutItsOriginalPreferenceProofIsNotOfferedAsVerified() = runBlocking {
        val core = DefaultSessionCore(context)
        val start = System.currentTimeMillis()
        val id = randomRow(start)
        // Simulate a partial legacy history import, not a supported live deletion.
        sql.execSQL("DELETE FROM hub_local_changes WHERE table_name='hub_preferences'")
        core.updateSessionTimes(id, start + 1000, null, userEdit = true)
        val transaction = lastTransaction()
        assertFalse(TimerHistoryUndo.available(sql, transaction))
        assertFalse(TimerHistoryUndo.undo(context, PersonalHubDatabase.get(context), transaction))
    }

}
