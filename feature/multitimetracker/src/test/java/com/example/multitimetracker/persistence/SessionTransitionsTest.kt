package com.example.multitimetracker.persistence

import android.app.Application
import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.hub.TimerSessionHubAdapter
import com.example.multitimetracker.model.*
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.alerts.AlertTaskerBridge
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.hubcontext.HubAdapterRegistry
import com.gernalix.personalhub.core.hubcontext.HubContextRepository
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionTransitionsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val database get() = PersonalHubDatabase.get(context)
    private val sql get() = database.openHelper.writableDatabase
    private val repository get() = SessionRepository(context)
    private val chain = TaskChain(7, "Synthetic chain", listOf(TaskChainStep("First"), TaskChainStep("Next")))

    @Before fun setup() {
        DatabaseGate.resume()
        HubContextRuntime.initialize(context, listOf(TimerSessionHubAdapter(context)))
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        save()
        UiPrefsStore.setIgnoreShortSessions(context, false)
    }

    @After fun cleanup() {
        HubContextRuntime.initialize(context, emptyList())
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        DatabaseGate.resume()
    }

    private fun save(run: ActiveChainRun? = null, rules: List<TimeFenceRule> = emptyList(),
                     chains: List<TaskChain> = listOf(chain), tags: List<Tag> = emptyList()) = SnapshotStore.save(
        context, tasks = emptyList(), tags = tags, closedSessions = emptyList(), tagSessions = emptyList(),
        installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(),
        tagParents = emptyList(), chains = chains, activeChainRun = run, timeFenceRules = rules)

    private fun rule(id: Long, trigger: TimeFenceTrigger) = TimeFenceRule(id, "Synthetic alert", trigger,
        scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())
    private fun root() = sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) }
    private suspend fun commit(command: SessionTransitionCommand) = SessionTransitions.commit(context, SnapshotStore.loadForUpdate(context), command)
    private fun outcome(transaction: String) = MutationEventStore.byTransaction(sql, transaction)
        .single { it.actorSource == SessionTransitions.SOURCE && it.actorType == "user" }
    private fun effectsDispatched() = shadowOf(ApplicationProvider.getApplicationContext<Application>()).broadcastIntents
        .count { it.action == AlertTaskerBridge.ACTION_ALERT_FIRED }

    private fun state(): String = JSONObject().put("snapshot", root()).also { state ->
        for (table in listOf("sessions", "session_tags", "mutation_events", "hub_local_changes", "hub_entities", "hub_entity_bindings", "hub_git_edit_context")) {
            state.put(table, sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); it.getLong(0) })
        }
        state.put("generation", sql.query("SELECT generation FROM hub_generation WHERE id=1").use {
            check(it.moveToFirst()); it.getLong(0)
        })
        state.put("session_values", JSONArray().also { rows ->
            sql.query("SELECT id,title,start_ms,end_ms,expected_end_ms,deleted_at_ms FROM sessions ORDER BY id").use { c ->
                while (c.moveToNext()) rows.put(JSONArray().also { row -> for (i in 0 until c.columnCount) {
                    row.put(if (c.isNull(i)) JSONObject.NULL else c.getString(i))
                } })
            }
        })
        state.put("revisions", JSONArray().also { rows ->
            sql.query("SELECT field,epoch,revision FROM hub_snapshot_field_revisions ORDER BY field").use {
                while (it.moveToNext()) rows.put(JSONArray().put(it.getString(0)).put(it.getString(1)).put(it.getLong(2)))
            }
        })
    }.put("random_runs", com.example.multitimetracker.RandomTimerStore.namespaceImage(sql)).toString()

    @Test fun startCommitsCompleteCanonicalOutcomeAndInvalidatesOldCachedGraphWithoutChangingJson() = runBlocking {
        val source = SnapshotStore.loadForUpdate(context)
        val before = root()
        val result = requireNotNull(SessionTransitions.commit(context, source, SessionTransitionCommand.Start("Started", 1_000, emptySet())))
        assertEquals(before, root())
        assertNotEquals(source.version.revision, result.version.revision)
        assertEquals(SnapshotFieldRevisions.read(sql, "*"), result.version.revision)
        assertEquals("Started", repository.readSessionById(result.sessionId)?.title)
        val event = outcome(result.transactionId)
        assertEquals("timer.session.started", event.eventType)
        assertEquals("timer/session", event.entityKind)
        assertNotNull(event.canonicalId)
        val proof = JSONObject(event.contextJson)
        assertEquals("pending", proof.getString("runtime_state"))
        assertEquals("none", proof.getString("external_effects"))
        assertEquals(0, proof.getJSONArray("session_rows_before").length())
        assertEquals(1, proof.getJSONArray("session_rows_after").length())
        assertEquals(0, proof.getJSONObject("snapshot_fields_before").length())
        assertEquals(0, proof.getJSONObject("snapshot_fields_after").length())
        val rows = LocalHistoryStore.byTransaction(sql, result.transactionId)
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.actor == "system" && it.source == SessionTransitions.SOURCE })
        var called = false
        try { SnapshotWriteFence.save(context, source.version) { called = true; save() }; fail("Old graph must be rejected") }
        catch (_: StaleSnapshotWrite) { }
        assertFalse(called)
        assertEquals(0, effectsDispatched())
    }

    @Test fun startReservesOneTimeAlertAndPreservesUnknownRuleFieldsWithoutDispatching() = runBlocking {
        save(rules = listOf(rule(1, TimeFenceTrigger.ON_START)))
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.timeFenceRules[0].future_hint','keep') WHERE id=1")
        val result = requireNotNull(commit(SessionTransitionCommand.Start("Started", 1_000, emptySet())))
        assertEquals(1, result.effects.size)
        assertFalse(requireNotNull(SnapshotStore.load(context)).timeFenceRules.single().isEnabled)
        assertEquals("keep", JSONObject(root()).getJSONArray("timeFenceRules").getJSONObject(0).getString("future_hint"))
        val proof = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals("pending", proof.getString("external_effects"))
        assertTrue(proof.getJSONObject("snapshot_fields_before").getJSONObject("timeFenceRules").getJSONArray("value").getJSONObject(0).getBoolean("isEnabled"))
        assertFalse(proof.getJSONObject("snapshot_fields_after").getJSONObject("timeFenceRules").getJSONArray("value").getJSONObject(0).getBoolean("isEnabled"))
        assertEquals("pending", proof.getJSONArray("planned_effects").getJSONObject(0).getString("state"))
        assertEquals(0, effectsDispatched())
    }

    @Test fun stopAndAdvanceCommitBothSessionsChainAndStopStartRulesInTheSameGroup() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 0, id), listOf(rule(1, TimeFenceTrigger.ON_STOP), rule(2, TimeFenceTrigger.ON_START)))
        val result = requireNotNull(commit(SessionTransitionCommand.Stop(id, 6_000)))
        val run = requireNotNull(SnapshotStore.load(context)?.activeChainRun)
        assertEquals(1, run.stepIndex)
        assertNotEquals(id, run.currentSessionId)
        assertEquals(6_000L, repository.readSessionById(id)?.endMs)
        assertEquals(6_000L, repository.readSessionById(run.currentSessionId)?.startMs)
        assertNull(repository.readSessionById(run.currentSessionId)?.endMs)
        assertEquals(setOf(id, run.currentSessionId), result.affectedSessionIds)
        assertEquals(listOf(TimeFenceTrigger.ON_STOP, TimeFenceTrigger.ON_START), result.effects.map { it.event.trigger })
        assertTrue(requireNotNull(SnapshotStore.load(context)).timeFenceRules.all { !it.isEnabled })
        val proof = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals(1, proof.getJSONArray("session_rows_before").length())
        assertEquals(2, proof.getJSONArray("session_rows_after").length())
        assertEquals(0, proof.getJSONObject("snapshot_fields_before").getJSONObject("activeChainRun").getJSONObject("value").getInt("stepIndex"))
        assertEquals(1, proof.getJSONObject("snapshot_fields_after").getJSONObject("activeChainRun").getJSONObject("value").getInt("stepIndex"))
        assertTrue(LocalHistoryStore.byTransaction(sql, result.transactionId).any { it.operation == "INSERT" && it.table == "sessions" })
        assertEquals(0, effectsDispatched())
    }

    @Test fun lastStepCompletesWithoutCreatingAnotherTimer() = runBlocking {
        val id = repository.insertSession("Last", 100, null, emptySet())
        save(ActiveChainRun(7, 1, id))
        val result = requireNotNull(commit(SessionTransitionCommand.Stop(id, 6_000)))
        assertEquals(setOf(id), result.affectedSessionIds)
        assertFalse(JSONObject(root()).has("activeChainRun"))
        assertEquals(1, repository.readAllSessions().size)
        assertEquals(6_000L, repository.readSessionById(id)?.endMs)
    }

    @Test fun timedStopUsesExistingDeadlineClampingWithoutTouchingAlarmManager() = runBlocking {
        val tag = Tag(1, "Timed", timedDurationMinutes = 10, notificationType = TimedTagNotificationType.ALARM,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
        save(tags = listOf(tag))
        val id = repository.insertSession("Timed", 100, null, setOf(1))
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertNull(alarm.nextAlarmClock)
        requireNotNull(commit(SessionTransitionCommand.Stop(id, 1_000_000)))
        assertEquals(600_100L, repository.readSessionById(id)?.endMs)
        assertEquals(600_100L, repository.readSessionById(id)?.expectedEndMs)
        assertNull(alarm.nextAlarmClock)
    }

    @Test fun shortDiscardPreservesBindingIdentitySkipsStopAlertsAndCanStillAdvance() = runBlocking {
        val id = repository.insertSession("Short", 1_000, null, emptySet())
        save(ActiveChainRun(7, 0, id), listOf(rule(1, TimeFenceTrigger.ON_STOP), rule(2, TimeFenceTrigger.ON_START)))
        UiPrefsStore.setIgnoreShortSessions(context, true)
        UiPrefsStore.setIgnoreShortSessionsThresholdSecs(context, 10)
        val adapter = TimerSessionHubAdapter(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter)))
            .bind(HubEntityRef("timer", "session", id.toString()))
        val result = requireNotNull(commit(SessionTransitionCommand.Stop(id, 2_000)))
        assertTrue(result.ignoredShort)
        assertNull(repository.readSessionById(id))
        assertEquals(binding.id, database.hubContextDao().binding(binding.id)?.id)
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertEquals(listOf(TimeFenceTrigger.ON_START), result.effects.map { it.event.trigger })
        val rules = requireNotNull(SnapshotStore.load(context)).timeFenceRules
        assertTrue(rules.single { it.id == 1L }.isEnabled)
        assertFalse(rules.single { it.id == 2L }.isEnabled)
        assertNotNull(repository.readSessionById(requireNotNull(SnapshotStore.load(context)?.activeChainRun).currentSessionId))
    }

    @Test fun failedOutcomeRollsBackEverySessionRuleChainAndRevisionThenAllowsRetry() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 0, id), listOf(rule(1, TimeFenceTrigger.ON_STOP), rule(2, TimeFenceTrigger.ON_START)))
        val before = state()
        sql.execSQL("CREATE TRIGGER qa_session_outcome_failure BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.session.stopped' BEGIN SELECT RAISE(ABORT,'synthetic session outcome failure'); END")
        try {
            try { commit(SessionTransitionCommand.Stop(id, 6_000)); fail("Outcome failure must abort the whole command") }
            catch (error: Exception) { assertTrue(error.toString().contains("synthetic session outcome failure")) }
            assertEquals(before, state())
            assertEquals(0, effectsDispatched())
        } finally { sql.execSQL("DROP TRIGGER qa_session_outcome_failure") }
        assertNotNull(commit(SessionTransitionCommand.Stop(id, 6_000)))
    }

    @Test fun failedBindingLifecycleRollsBackDiscardAndRetainsTheOriginalActiveBinding() = runBlocking {
        val id = repository.insertSession("Short", 1_000, null, emptySet())
        UiPrefsStore.setIgnoreShortSessions(context, true)
        val adapter = TimerSessionHubAdapter(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter))).bind(HubEntityRef("timer", "session", id.toString()))
        val broken = object : com.gernalix.personalhub.contracts.database.HubEntityAdapter by adapter {
            override suspend fun lifecycle(canonicalId: String): String = error("synthetic lifecycle failure")
        }
        HubContextRuntime.initialize(context, listOf(broken))
        val before = state()
        try { commit(SessionTransitionCommand.Stop(id, 2_000)); fail("Lifecycle failure must abort discard") }
        catch (error: IllegalStateException) { assertEquals("synthetic lifecycle failure", error.message) }
        assertEquals(before, state())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
    }

    @Test fun staleSourceCannotWriteAnyTransition() = runBlocking {
        val source = SnapshotStore.loadForUpdate(context)
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',99) WHERE id=1")
        val before = state()
        try { SessionTransitions.commit(context, source, SessionTransitionCommand.Start("Stale", 1_000, emptySet())); fail("Stale graph") }
        catch (_: StaleSnapshotWrite) { }
        assertEquals(before, state())
    }

    @Test fun reopenedDatabaseRejectsTheOldInstanceDespiteMatchingCopiedTokens() = runBlocking {
        val source = SnapshotStore.loadForUpdate(context)
        PersonalHubDatabase.closeInstance()
        val before = state()
        try { SessionTransitions.commit(context, source, SessionTransitionCommand.Start("Stale", 1_000, emptySet())); fail("Old instance") }
        catch (_: StaleSnapshotWrite) { }
        assertEquals(before, state())
    }

    @Test fun closedOrMissingStopIsAnHonestNoOp() = runBlocking {
        val id = repository.insertSession("Closed", 100, 200, emptySet())
        val before = state()
        assertNull(commit(SessionTransitionCommand.Stop(id, 6_000)))
        assertNull(commit(SessionTransitionCommand.Stop(999, 6_000)))
        assertEquals(before, state())
    }

    @Test fun invalidChainIndexIsRejectedBeforeClosingTheSession() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 99, id))
        val before = state()
        try { commit(SessionTransitionCommand.Stop(id, 6_000)); fail("Invalid chain") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, state())
    }

    @Test fun invalidStartTagsCannotCreateAnIncompleteSession() = runBlocking {
        val before = state()
        try { commit(SessionTransitionCommand.Start("Invalid", 1_000, setOf(999))); fail("Missing tag") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, state())
    }

    @Test fun anOuterUncommittedTransactionCannotObtainACommittedReceipt() = runBlocking {
        val source = SnapshotStore.loadForUpdate(context)
        val before = state()
        sql.beginTransaction()
        try {
            try { SessionTransitions.commit(context, source, SessionTransitionCommand.Start("Nested", 1_000, emptySet())); fail("Nested commit") }
            catch (error: IllegalStateException) { assertTrue(error.message.orEmpty().contains("commit boundary")) }
        } finally { sql.endTransaction() }
        assertEquals(before, state())
    }

    @Test fun cancellationDuringLifecycleReconciliationRollsBackTheEntirePendingCommand() = runBlocking {
        val id = repository.insertSession("Short", 1_000, null, emptySet())
        UiPrefsStore.setIgnoreShortSessions(context, true)
        val adapter = TimerSessionHubAdapter(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter)))
            .bind(HubEntityRef("timer", "session", id.toString()))
        val reached = CompletableDeferred<Unit>()
        val waiting = object : com.gernalix.personalhub.contracts.database.HubEntityAdapter by adapter {
            override suspend fun lifecycle(canonicalId: String): String {
                reached.complete(Unit)
                awaitCancellation()
            }
        }
        HubContextRuntime.initialize(context, listOf(waiting))
        val before = state()
        val job = launch { commit(SessionTransitionCommand.Stop(id, 2_000)) }
        try {
            withTimeout(10_000) { reached.await() }
            job.cancelAndJoin()
        } finally { job.cancelAndJoin() }
        assertEquals(before, state())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertNotNull(repository.readSessionById(id))
    }

    private fun runtimeEvents(transaction: String) = MutationEventStore.byTransaction(sql, transaction)
        .filter { it.actorSource == SessionTransitionRuntime.SOURCE }

    @Test fun postcommitReconciliationAndDeliveryHaveDurableReceiptsBeforeAnyCallback() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        assertTrue(SessionTransitionRuntime.complete(context, committed, reconcile = {
            assertFalse(sql.inTransaction())
            assertNotNull(repository.readSessionById(committed.sessionId))
            assertEquals(listOf("timer.runtime.attempted"), runtimeEvents(committed.transactionId).map { it.eventType })
        }, deliver = { effect ->
            assertFalse(sql.inTransaction())
            assertEquals(committed.effects.single(), effect)
            assertEquals("timer.effect.attempted", runtimeEvents(committed.transactionId).last().eventType)
            true
        }))
        assertEquals(listOf("timer.runtime.attempted", "timer.runtime.completed", "timer.effect.attempted",
            "timer.effect.dispatched", "timer.transition.completed"), runtimeEvents(committed.transactionId).map { it.eventType })
        assertEquals("dispatched", JSONObject(runtimeEvents(committed.transactionId).last().contextJson).getString("external_effects"))
        assertFalse(com.example.multitimetracker.hub.TimerHistoryUndo.available(sql, committed.transactionId))
        assertFalse(SessionTransitionRuntime.complete(context, committed, { error("Repeated reconcile") }, { error("Repeated delivery") }))
    }

    @Test fun noAlertCompletionProvesNoneOnlyAfterActualReconciliation() = runBlocking {
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        val generation = sql.query("SELECT generation FROM hub_generation WHERE id=1").use { check(it.moveToFirst()); it.getLong(0) }
        assertTrue(SessionTransitionRuntime.complete(context, committed, {}, { error("No effect planned") }))
        assertEquals(listOf("timer.runtime.attempted", "timer.runtime.completed", "timer.transition.completed"),
            runtimeEvents(committed.transactionId).map { it.eventType })
        assertEquals("none", JSONObject(runtimeEvents(committed.transactionId).last().contextJson).getString("external_effects"))
        assertEquals(committed.version.revision, SnapshotFieldRevisions.read(sql, "*"))
        assertTrue(sql.query("SELECT generation FROM hub_generation WHERE id=1").use { check(it.moveToFirst()); it.getLong(0) } > generation)
        assertTrue(com.example.multitimetracker.hub.TimerHistoryUndo.available(sql, committed.transactionId))
    }

    @Test fun declinedDeliveryIsExplicitAndIsNeverReportedAsDispatched() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        assertTrue(SessionTransitionRuntime.complete(context, committed, {}, { false }))
        val events = runtimeEvents(committed.transactionId)
        assertTrue(events.any { it.eventType == "timer.effect.declined" })
        assertFalse(events.any { it.eventType == "timer.effect.dispatched" })
        assertEquals("declined", JSONObject(events.last().contextJson).getString("external_effects"))
    }

    @Test fun exceptionAfterDeliveryAttemptPreservesUnknownOutcomeAndNeverReplaysIt() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START), rule(11, TimeFenceTrigger.ON_START)))
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        var deliveries = 0
        try {
            SessionTransitionRuntime.complete(context, committed, {}, { deliveries++; error("Unknown delivery result") })
            fail("Delivery should fail")
        } catch (_: IllegalStateException) { }
        assertEquals(1, deliveries)
        assertEquals("timer.effect.attempted", runtimeEvents(committed.transactionId).last().eventType)
        assertFalse(SessionTransitionRuntime.complete(context, committed, { error("Repeat") }, { deliveries++; true }))
        assertEquals(1, deliveries)
        assertFalse(com.example.multitimetracker.hub.TimerHistoryUndo.available(sql, committed.transactionId))
    }

    @Test fun cancelledReconciliationLeavesPendingEvidenceWithoutDeliveryOrReplay() = runBlocking {
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        val reached = CompletableDeferred<Unit>()
        val job = launch { SessionTransitionRuntime.complete(context, committed, {
            reached.complete(Unit); awaitCancellation()
        }, { error("Premature delivery") }) }
        try { withTimeout(10_000) { reached.await() }; job.cancelAndJoin() }
        finally { job.cancelAndJoin() }
        assertEquals(listOf("timer.runtime.attempted"), runtimeEvents(committed.transactionId).map { it.eventType })
        assertFalse(SessionTransitionRuntime.complete(context, committed, { error("Replay") }, { error("Delivery") }))
    }

    @Test fun changedGraphCannotUseAnOldRuntimeReceipt() = runBlocking {
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        save(tags = listOf(Tag(99, "Later", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        try {
            SessionTransitionRuntime.complete(context, committed, { error("Stale reconcile") }, { error("Stale delivery") })
            fail("Stale graph")
        } catch (_: StaleSnapshotWrite) { }
        assertTrue(runtimeEvents(committed.transactionId).isEmpty())
    }

    @Test fun copiedDatabaseTokensCannotResumeAnOldDatabaseRuntimeReceipt() = runBlocking {
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        PersonalHubDatabase.closeInstance()
        try {
            SessionTransitionRuntime.complete(context, committed, { error("Old database") }, { error("Old delivery") })
            fail("Old database")
        } catch (_: StaleSnapshotWrite) { }
        assertTrue(runtimeEvents(committed.transactionId).isEmpty())
    }

    @Test fun omittedPlannedEffectsCannotBeCertifiedAsNoExternalEffects() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        try {
            SessionTransitionRuntime.complete(context, committed.copy(effects = emptyList()), { error("Wrong plan") }, { error("Wrong effect") })
            fail("Wrong effect plan")
        } catch (_: IllegalStateException) { }
        assertTrue(runtimeEvents(committed.transactionId).isEmpty())
    }

    @Test fun concurrentContinuationCannotRunTheSameReminderOrEffectTwice() = runBlocking {
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        val reached = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val first = launch {
            assertTrue(SessionTransitionRuntime.complete(context, committed, { reached.complete(Unit); resume.await() }, { error("No effects") }))
        }
        try {
            withTimeout(10_000) { reached.await() }
            assertFalse(SessionTransitionRuntime.complete(context, committed, { error("Duplicate reconcile") }, { error("Duplicate effect") }))
            resume.complete(Unit)
            withTimeout(10_000) { first.join() }
        } finally { first.cancelAndJoin() }
        assertEquals(1, runtimeEvents(committed.transactionId).count { it.eventType == "timer.transition.completed" })
    }

    @Test fun failureToRecordAcceptedDeliveryCannotTurnAnAttemptIntoSafeReplay() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val committed = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        sql.execSQL("CREATE TRIGGER reject_delivery_receipt BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.effect.dispatched' BEGIN SELECT RAISE(ABORT,'synthetic receipt failure'); END")
        var deliveries = 0
        try {
            try {
                SessionTransitionRuntime.complete(context, committed, {}, { deliveries++; true })
                fail("Receipt should fail")
            } catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_delivery_receipt") }
        assertEquals(1, deliveries)
        assertEquals("timer.effect.attempted", runtimeEvents(committed.transactionId).last().eventType)
        assertFalse(SessionTransitionRuntime.complete(context, committed, { error("Repeated runtime") }, { deliveries++; true }))
        assertEquals(1, deliveries)
    }

    private suspend fun completed(command: SessionTransitionCommand, accepted: Boolean = false): CommittedSessionTransition {
        val result = requireNotNull(commit(command))
        check(SessionTransitionRuntime.complete(context, result, {}, { accepted }))
        return result
    }

    @Test fun ownerUndoStartKeepsAnIdentifiableTombstoneAndDoesNotDeleteTagLinks() = runBlocking {
        save(tags = listOf(Tag(1, "Tag", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, setOf(1)))
        val canonical = outcome(result.transactionId).canonicalId
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(TimerSessionHubAdapter(context))))
            .bind(HubEntityRef("timer", "session", result.sessionId.toString()))
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        val undone = requireNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(setOf(result.sessionId), undone.affectedSessionIds)
        assertNull(repository.readSessionById(result.sessionId))
        assertTrue(repository.hasSessionHistory())
        sql.query("SELECT canonical_id,deleted_at_ms FROM sessions WHERE id=?", arrayOf(result.sessionId)).use {
            assertTrue(it.moveToFirst()); assertEquals(canonical, it.getString(0)); assertFalse(it.isNull(1))
        }
        sql.query("SELECT tag_id FROM session_tags WHERE session_id=?", arrayOf(result.sessionId)).use {
            assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0))
        }
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun ownerUndoStopRestoresTheOriginalOpenRowAndPreservesUnrelatedWrites() = runBlocking {
        val id = repository.insertSession("Before", 100, null, emptySet())
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.Stop(id, 6_000))
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
        val other = repository.insertSession("Other", 200, null, emptySet())
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertEquals("Other", repository.readSessionById(other)?.title)
        assertEquals(123456L, JSONObject(root()).getLong("appUsageMs"))
    }

    @Test fun seededStartStopAndUndoPreserveSessionIdentityAndUnrelatedRows() = runBlocking {
        val expected = mutableMapOf<Long, Pair<String, Long?>>()
        for ((seedIndex, seed) in listOf(7, 112, 20261210).withIndex()) {
            val random = Random(seed)
            repeat(10) { step ->
                val at = 10_000L + (seedIndex * 10 + step) * 20_000L
                val title = "Synthetic $seed-$step"
                val label = "seed=$seed step=$step"
                val start = completed(SessionTransitionCommand.Start(title, at, emptySet()))
                val id = start.sessionId
                val canonicalId = requireNotNull(outcome(start.transactionId).canonicalId)
                expected[id] = title to null
                val end = at + random.nextLong(6_000L, 18_000L)
                val stop = completed(SessionTransitionCommand.Stop(id, end))
                expected[id] = title to end
                assertEquals(label, end, repository.readSessionById(id)?.endMs)

                if (random.nextBoolean()) {
                    assertNotNull(label, SessionTransitionUndo.commit(context, database, stop.transactionId))
                    expected[id] = title to null
                    assertNull(label, SessionTransitionUndo.commit(context, database, stop.transactionId))
                }

                for ((sessionId, model) in expected) {
                    val row = requireNotNull(repository.readSessionById(sessionId))
                    assertEquals(label, model, row.title to row.endMs)
                }
                sql.query("SELECT canonical_id FROM sessions WHERE id=?", arrayOf(id)).use {
                    assertTrue(label, it.moveToFirst())
                    assertEquals(label, canonicalId, it.getString(0))
                }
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

    @Test fun ownerUndoChainAdvanceRestoresAssociationAndOriginalRowAndTombstonesNextStep() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 0, id))
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.Stop(id, 6_000))
        val next = (result.affectedSessionIds - id).single()
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(ActiveChainRun(7, 0, id), SnapshotStore.load(context)?.activeChainRun)
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertNull(repository.readSessionById(next))
        assertEquals(setOf(id), repository.readRunningSessions().map { it.id }.toSet())
    }

    @Test fun ownerUndoShortDiscardReactivatesTheSameUnlinkedBinding() = runBlocking {
        val id = repository.insertSession("Short", 1_000, null, emptySet())
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(TimerSessionHubAdapter(context))))
            .bind(HubEntityRef("timer", "session", id.toString()))
        UiPrefsStore.setIgnoreShortSessions(context, true)
        val result = completed(SessionTransitionCommand.Stop(id, 2_000))
        assertTrue(result.ignoredShort)
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertNotNull(repository.readSessionById(id))
    }

    @Test fun ownerUndoDeclinedAlertRestoresReservationAndUnknownRuleFields() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.timeFenceRules[0].future_hint','keep') WHERE id=1")
        val original = JSONObject(root()).getJSONArray("timeFenceRules").toString()
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',777) WHERE id=1")
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, JSONObject(root()).getJSONArray("timeFenceRules").toString())
        assertEquals(777L, JSONObject(root()).getLong("appUsageMs"))
    }

    @Test fun ownerUndoRefusesPendingUnknownAndAcceptedExternalEffects() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val pending = requireNotNull(commit(SessionTransitionCommand.Start("Pending", 1_000, emptySet())))
        assertFalse(SessionTransitionUndo.available(sql, pending.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, pending.transactionId))
        try { SessionTransitionRuntime.complete(context, pending, {}, { error("Unknown") }); fail("Should fail") }
        catch (_: IllegalStateException) { }
        assertFalse(SessionTransitionUndo.available(sql, pending.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, pending.transactionId))
        save(rules = listOf(rule(11, TimeFenceTrigger.ON_START)))
        val accepted = completed(SessionTransitionCommand.Start("Accepted", 2_000, emptySet()), accepted = true)
        assertFalse(SessionTransitionUndo.available(sql, accepted.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, accepted.transactionId))
    }

    @Test fun ownerUndoRefusesSessionChangeThenChangeBack() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        repository.updateSessionMeta(result.sessionId, "Changed", emptySet())
        repository.updateSessionMeta(result.sessionId, "Started", emptySet())
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun ownerUndoRefusesChainAssociationChangeThenChangeBack() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 0, id))
        val result = completed(SessionTransitionCommand.Stop(id, 6_000))
        val after = JSONObject(root()).getJSONObject("activeChainRun").toString()
        sql.execSQL("UPDATE snapshot SET json=json_remove(json,'$.activeChainRun') WHERE id=1")
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.activeChainRun',json(?)) WHERE id=1", arrayOf(after))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun ownerUndoOutcomeFailureRollsBackRowsFieldsMarkersAndGeneration() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 0, id))
        val result = completed(SessionTransitionCommand.Stop(id, 6_000))
        val before = state()
        sql.execSQL("CREATE TRIGGER reject_session_inverse BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.session.restored' BEGIN SELECT RAISE(ABORT,'synthetic undo failure'); END")
        try {
            try { SessionTransitionUndo.commit(context, database, result.transactionId); fail("Should fail") }
            catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_session_inverse") }
        assertEquals(before, state())
        assertTrue(LocalHistoryStore.byTransaction(sql, result.transactionId).all { it.revertedBy == null })
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun ownerUndoDetectsAnIgnoredWriteInsteadOfMarkingTheActionReverted() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        val before = state()
        sql.execSQL("CREATE TRIGGER ignore_session_inverse BEFORE UPDATE OF deleted_at_ms ON sessions BEGIN SELECT RAISE(IGNORE); END")
        try {
            try { SessionTransitionUndo.commit(context, database, result.transactionId); fail("Ignored write") }
            catch (_: IllegalStateException) { }
        } finally { sql.execSQL("DROP TRIGGER ignore_session_inverse") }
        assertEquals(before, state())
        assertTrue(LocalHistoryStore.byTransaction(sql, result.transactionId).all { it.revertedBy == null })
    }

    @Test fun ownerUndoLifecycleFailureRollsBackTheTombstoneAndMarkers() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        val adapter = TimerSessionHubAdapter(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter)))
            .bind(HubEntityRef("timer", "session", result.sessionId.toString()))
        val failing = object : com.gernalix.personalhub.contracts.database.HubEntityAdapter by adapter {
            override suspend fun lifecycle(canonicalId: String): String = error("Synthetic undo lifecycle failure")
        }
        HubContextRuntime.initialize(context, listOf(failing))
        val before = state()
        try { SessionTransitionUndo.commit(context, database, result.transactionId); fail("Lifecycle failure") }
        catch (_: IllegalStateException) { }
        assertEquals(before, state())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
    }

    @Test fun ownerUndoRejectsAnOuterUncommittedBoundaryAndOldDatabaseInstance() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        sql.beginTransaction()
        try {
            try { SessionTransitionUndo.commit(context, database, result.transactionId); fail("Nested boundary") }
            catch (_: IllegalStateException) { }
        } finally { sql.endTransaction() }
        val old = database
        PersonalHubDatabase.closeInstance()
        assertNull(SessionTransitionUndo.commit(context, old, result.transactionId))
        assertNotNull(repository.readSessionById(result.sessionId))
    }

    @Test fun ownerUndoRejectsTamperedBeforeImagesDespiteMatchingCausalTokens() = runBlocking {
        val id = repository.insertSession("Before", 100, null, emptySet())
        val result = completed(SessionTransitionCommand.Stop(id, 6_000))
        val event = outcome(result.transactionId)
        val contextJson = JSONObject(event.contextJson)
        contextJson.getJSONArray("session_rows_before").getJSONObject(0).put("end_ms", 999)
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(contextJson.toString(), event.eventId))
        val before = state()
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(before, state())
    }

    @Test fun ownerUndoRefusesRuleStateChangeThenChangeBack() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        val rules = JSONObject(root()).getJSONArray("timeFenceRules").toString()
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.timeFenceRules',json('[]')) WHERE id=1")
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.timeFenceRules',json(?)) WHERE id=1", arrayOf(rules))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun cancellingAnUndoDuringLifecycleRefreshRollsBackItsEntireInverse() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("Started", 1_000, emptySet()))
        val adapter = TimerSessionHubAdapter(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter)))
            .bind(HubEntityRef("timer", "session", result.sessionId.toString()))
        val reached = CompletableDeferred<Unit>()
        val waiting = object : com.gernalix.personalhub.contracts.database.HubEntityAdapter by adapter {
            override suspend fun lifecycle(canonicalId: String): String { reached.complete(Unit); awaitCancellation() }
        }
        HubContextRuntime.initialize(context, listOf(waiting))
        val before = state()
        val job = launch { SessionTransitionUndo.commit(context, database, result.transactionId) }
        try { withTimeout(10_000) { reached.await() }; job.cancelAndJoin() }
        finally { job.cancelAndJoin() }
        assertEquals(before, state())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
    }

    @Test fun ownerUndoCannotAssumeAnElapsedNativeDeadlineHadNoExternalEffect() = runBlocking {
        save(tags = listOf(Tag(1, "Timed", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.ALARM,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val result = completed(SessionTransitionCommand.Start("Old timed start", System.currentTimeMillis() - 120_000, setOf(1)))
        val before = state()
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(before, state())
    }

    @Test fun runningMetadataNoopMissingAndClosedTargetsWriteNothing() = runBlocking {
        val open = repository.insertSession("Same", 100, null, emptySet())
        val closed = repository.insertSession("Closed", 100, 200, emptySet())
        val before = state()
        assertNull(commit(SessionTransitionCommand.EditRunningMeta(open, "Same", emptySet(), 6_000)))
        assertNull(commit(SessionTransitionCommand.EditRunningMeta(closed, "Changed", emptySet(), 6_000)))
        assertNull(commit(SessionTransitionCommand.EditRunningMeta(999, "Missing", emptySet(), 6_000)))
        assertEquals(before, state())
    }

    @Test fun firstNamingAndTagsReserveStartRuleAtomicallyWithoutEarlyDelivery() = runBlocking {
        save(tags = listOf(Tag(1, "Focus", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val id = repository.insertSession("", 100, null, emptySet())
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "Study", setOf(1), 6_000)))
        assertEquals("Study", repository.readSessionById(id)?.title)
        assertEquals(setOf(1L), repository.readSessionById(id)?.tagIds)
        assertEquals(id, result.effects.single().event.sessionId)
        assertEquals("Study", result.effects.single().event.sessionTitle)
        assertNull(result.nativeCompletion)
        assertFalse(requireNotNull(SnapshotStore.load(context)).timeFenceRules.single().isEnabled)
        val contextJson = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals(2, contextJson.getInt("owner_version"))
        assertTrue(contextJson.getBoolean("start_event_requested"))
        assertTrue(contextJson.has("native_completion") && contextJson.isNull("native_completion"))
        assertEquals(0, effectsDispatched())
        assertTrue(LocalHistoryStore.byTransaction(sql, result.transactionId).all { it.source == SessionTransitions.SOURCE && it.actor == "system" })
        assertTrue(SessionTransitionRuntime.complete(context, result, {}, { true }))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun tagOnlyFirstNamingDeclinedAlertUndoRestoresBlankSessionAndReservation() = runBlocking {
        save(tags = listOf(Tag(1, "Focus", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val id = repository.insertSession("", 100, null, emptySet())
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.EditRunningMeta(id, "", setOf(1), 6_000))
        assertEquals("Focus", result.effects.single().event.sessionTitle)
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertTrue(requireNotNull(SnapshotStore.load(context)).timeFenceRules.single().isEnabled)
        assertNotNull(repository.readSessionById(id))
    }

    @Test fun namedRunningRetagAndRenameDoNotEmitAnotherStartAndUndoRestoresClockAndLinks() = runBlocking {
        val tags = listOf(10, 20).mapIndexed { i, minutes -> Tag((i + 1).toLong(), "Timed $minutes", timedDurationMinutes = minutes,
            notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null) }
        save(tags = tags, rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val start = System.currentTimeMillis()
        val id = repository.insertSession("Before", start, null, setOf(1))
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.EditRunningMeta(id, "After", setOf(2), start + 1))
        assertTrue(result.effects.isEmpty())
        assertNull(result.nativeCompletion)
        assertEquals(start + 1_200_000, repository.readSessionById(id)?.expectedEndMs)
        assertTrue(requireNotNull(SnapshotStore.load(context)).timeFenceRules.single().isEnabled)
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
    }

    @Test fun metadataOutcomeFailureRollsBackTagReplacementRuleAndAllMarkers() = runBlocking {
        save(tags = listOf(Tag(1, "Focus", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val id = repository.insertSession("", 100, null, emptySet())
        val before = state()
        val rows = SessionTransitions.rows(sql, setOf(id)).toString()
        sql.execSQL("CREATE TRIGGER reject_metadata_owner BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.session.edited' BEGIN SELECT RAISE(ABORT,'synthetic metadata failure'); END")
        try {
            try { commit(SessionTransitionCommand.EditRunningMeta(id, "Study", setOf(1), 6_000)); fail("Should roll back") }
            catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_metadata_owner") }
        assertEquals(before, state())
        assertEquals(rows, SessionTransitions.rows(sql, setOf(id)).toString())
        assertEquals(0, effectsDispatched())
    }

    @Test fun expiredMetadataEditClosesAtDeadlineWithoutChainAdvanceAndRequestsNativeEffectAfterCommit() = runBlocking {
        val tag = Tag(1, "One minute", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.ALARM,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
        save(tags = listOf(tag), rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val now = System.currentTimeMillis()
        val id = repository.insertSession("", now - 120_000, null, emptySet())
        val run = ActiveChainRun(7, 0, id)
        save(run, rules = listOf(rule(10, TimeFenceTrigger.ON_START)), tags = listOf(tag))
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "Expired", setOf(1), now)))
        assertEquals(now - 60_000, repository.readSessionById(id)?.endMs)
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
        assertEquals(setOf(id), result.affectedSessionIds)
        assertNotNull(result.nativeCompletion)
        val order = mutableListOf<String>()
        assertTrue(SessionTransitionRuntime.complete(context, result,
            reconcile = { order += "reconcile" }, deliver = { order += "start"; true },
            deliverNativeCompletion = {
                assertFalse(sql.inTransaction())
                assertEquals("timer.native.attempted", runtimeEvents(result.transactionId).last().eventType)
                assertEquals(now - 60_000, repository.readSessionById(id)?.endMs)
                order += "native"
            }))
        assertEquals(listOf("reconcile", "start", "native"), order)
        assertEquals("unconfirmed", JSONObject(runtimeEvents(result.transactionId).last().contextJson).getString("external_effects"))
        assertTrue(runtimeEvents(result.transactionId).any { it.eventType == "timer.native.requested" })
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun uncertainNativeCompletionCannotBeReplayedOrOmittedFromTheReceipt() = runBlocking {
        save(tags = listOf(Tag(1, "One minute", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.ALARM,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val now = System.currentTimeMillis()
        val id = repository.insertSession("Before", now - 120_000, null, emptySet())
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "Expired", setOf(1), now)))
        try {
            SessionTransitionRuntime.complete(context, result.copy(nativeCompletion = null), { error("Forged") }, { error("Forged") })
            fail("Omitted native effect")
        } catch (_: IllegalStateException) { }
        assertTrue(runtimeEvents(result.transactionId).isEmpty())
        var requests = 0
        try {
            SessionTransitionRuntime.complete(context, result, {}, { error("No start") }, deliverNativeCompletion = { requests++; error("Unknown native result") })
            fail("Native request failure")
        } catch (_: IllegalStateException) { }
        assertEquals(1, requests)
        assertEquals("timer.native.attempted", runtimeEvents(result.transactionId).last().eventType)
        assertFalse(SessionTransitionRuntime.complete(context, result, { error("Replay") }, { error("Replay") }, deliverNativeCompletion = { requests++ }))
        assertEquals(1, requests)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun metadataMissingNativeDeclarationIsUnknownRatherThanNone() = runBlocking {
        val id = repository.insertSession("Before", 100, null, emptySet())
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "After", emptySet(), 6_000)))
        val event = outcome(result.transactionId)
        val contextJson = JSONObject(event.contextJson).also { it.remove("native_completion") }
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(contextJson.toString(), event.eventId))
        try { SessionTransitionRuntime.complete(context, result, { error("Unknown plan") }, { error("Unknown plan") }); fail("Missing declaration") }
        catch (_: IllegalStateException) { }
        assertTrue(runtimeEvents(result.transactionId).isEmpty())
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun unchangedMetadataStillHonorsAnAlreadyElapsedTimedDeadline() = runBlocking {
        save(tags = listOf(Tag(1, "One minute", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.NORMAL,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val now = System.currentTimeMillis()
        val id = repository.insertSession("Same", now - 120_000, null, setOf(1))
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "Same", setOf(1), now)))
        assertEquals("Same", repository.readSessionById(id)?.title)
        assertEquals(setOf(1L), repository.readSessionById(id)?.tagIds)
        assertEquals(now - 60_000, repository.readSessionById(id)?.endMs)
        assertTrue(result.effects.isEmpty())
        assertNotNull(result.nativeCompletion)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun silentNestedRollbackCannotReturnACommittedOwnerReceipt() = runBlocking {
        val id = repository.insertSession("Short", 1_000, null, emptySet())
        val adapter = TimerSessionHubAdapter(context)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(adapter)))
            .bind(HubEntityRef("timer", "session", id.toString()))
        val poisoning = object : com.gernalix.personalhub.contracts.database.HubEntityAdapter by adapter {
            override suspend fun lifecycle(canonicalId: String): String {
                // A legacy child can poison its parent without throwing on return.
                sql.beginTransaction()
                sql.endTransaction()
                return HubEntityLifecycle.DELETED
            }
        }
        HubContextRuntime.initialize(context, listOf(poisoning))
        UiPrefsStore.setIgnoreShortSessions(context, true)
        val before = state()
        try { commit(SessionTransitionCommand.Stop(id, 2_000)); fail("False committed receipt") }
        catch (error: IllegalStateException) { assertTrue(error.message.orEmpty().contains("did not commit")) }
        assertEquals(before, state())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
    }

    @Test fun silentPastDeadlineRetagCanUndoTheWholeEditWithoutInventingANativeRequest() = runBlocking {
        save(tags = listOf(Tag(1, "Long", timedDurationMinutes = 10, notificationType = TimedTagNotificationType.ALARM,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null),
            Tag(2, "Short silent", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.NONE,
                activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val now = System.currentTimeMillis()
        val id = repository.insertSession("Before", now - 120_000, null, setOf(1))
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.EditRunningMeta(id, "Silent expired", setOf(2), now))
        assertEquals(now - 60_000, repository.readSessionById(id)?.endMs)
        assertNull(result.nativeCompletion)
        assertEquals("NONE", JSONObject(outcome(result.transactionId).contextJson).getJSONObject("metadata_expiry").getString("notification_type"))
        assertFalse(runtimeEvents(result.transactionId).any { it.eventType.startsWith("timer.native.") })
        assertEquals("none", JSONObject(runtimeEvents(result.transactionId).last().contextJson).getString("external_effects"))
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
    }

    @Test fun backdatedStartReservesAtCommandTimeAndClosesItsElapsedDeadlineAtomically() = runBlocking {
        save(tags = listOf(Tag(1, "Minute", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.NORMAL,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)), rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val now = System.currentTimeMillis()
        val result = requireNotNull(commit(SessionTransitionCommand.Start("Elapsed", now - 120_000, setOf(1), issuedAtMs = now)))
        assertEquals(now - 60_000, repository.readSessionById(result.sessionId)?.endMs)
        assertEquals(now, result.effects.single().firedAtMs)
        assertEquals(now, SnapshotStore.load(context)?.timeFenceRules?.single()?.lastFiredAtMs)
        val proof = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals(3, proof.getInt("owner_version"))
        assertEquals("NORMAL", proof.getJSONObject("start_expiry").getString("notification_type"))
        var native = 0
        assertTrue(SessionTransitionRuntime.complete(context, result, {}, { false }, deliverNativeCompletion = {
            assertFalse(sql.inTransaction()); native++
        }))
        assertEquals(1, native)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun silentElapsedCreationUndoLeavesTheCompletedRowAsATombstone() = runBlocking {
        save(tags = listOf(Tag(1, "Silent", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.NONE,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val now = System.currentTimeMillis()
        val result = completed(SessionTransitionCommand.Start("Silent elapsed", now - 120_000, setOf(1), issuedAtMs = now))
        assertNull(result.nativeCompletion)
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        sql.query("SELECT end_ms,deleted_at_ms FROM sessions WHERE id=?", arrayOf(result.sessionId)).use {
            assertTrue(it.moveToFirst()); assertEquals(now - 60_000, it.getLong(0)); assertFalse(it.isNull(1))
        }
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun startMissingExpiryDeclarationCannotMeanNoNativeEffects() = runBlocking {
        val result = requireNotNull(commit(SessionTransitionCommand.Start("Study", 1_000, emptySet())))
        val event = outcome(result.transactionId)
        val proof = JSONObject(event.contextJson).also { it.remove("start_expiry") }
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(proof.toString(), event.eventId))
        try { SessionTransitionRuntime.complete(context, result, { error("Unknown plan") }, { error("Unknown plan") }); fail("Missing expiry plan") }
        catch (_: IllegalStateException) { }
        assertTrue(runtimeEvents(result.transactionId).isEmpty())
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun expiredCreationOwnerFailureRollsBackItsInsertedAndClosedRowAndRule() = runBlocking {
        save(tags = listOf(Tag(1, "Minute", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.NORMAL,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)), rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val before = state()
        sql.execSQL("CREATE TRIGGER reject_elapsed_start BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.session.started' BEGIN SELECT RAISE(ABORT,'synthetic start failure'); END")
        try {
            try { commit(SessionTransitionCommand.Start("Elapsed", System.currentTimeMillis() - 120_000, setOf(1))); fail("Should roll back") }
            catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_elapsed_start") }
        assertEquals(before, state())
        assertTrue(repository.readAllSessions().isEmpty())
    }

    @Test fun priorVersionOneStartWithoutExpiryStillSupportsItsOriginalSafeUndo() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("Earlier entry", 1_000, emptySet()))
        val event = outcome(result.transactionId)
        val proof = JSONObject(event.contextJson).put("owner_version", 1).also {
            it.remove("native_completion"); it.remove("start_expiry")
        }
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(proof.toString(), event.eventId))
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertTrue(repository.readAllSessions().isEmpty())
    }

    @Test fun runningDeletionDetachesWithoutAdvancingAndUndoRestoresSameRowLinksAndBinding() = runBlocking {
        save(tags = listOf(Tag(1, "Tag", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            rules = listOf(rule(10, TimeFenceTrigger.ON_STOP)))
        val id = repository.insertSession("First", 100, null, setOf(1))
        save(ActiveChainRun(7, 0, id), tags = SnapshotStore.load(context)!!.tags, rules = SnapshotStore.load(context)!!.timeFenceRules)
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(TimerSessionHubAdapter(context))))
            .bind(HubEntityRef("timer", "session", id.toString()))
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.DeleteRunning(id, 6_000))
        assertNull(repository.readSessionById(id))
        assertNull(SnapshotStore.load(context)?.activeChainRun)
        assertTrue(result.effects.isEmpty())
        assertNull(result.nativeCompletion)
        assertTrue(SnapshotStore.load(context)!!.timeFenceRules.single().isEnabled)
        assertEquals(1, sql.query("SELECT count(*) FROM sessions").use { it.moveToFirst(); it.getInt(0) })
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertEquals(ActiveChainRun(7, 0, id), SnapshotStore.load(context)?.activeChainRun)
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun closedMissingAndRepeatedRunningDeletionWriteNothing() = runBlocking {
        val closed = repository.insertSession("Closed", 100, 200, emptySet())
        val original = state()
        assertNull(commit(SessionTransitionCommand.DeleteRunning(closed, 6_000)))
        assertNull(commit(SessionTransitionCommand.DeleteRunning(999, 6_000)))
        assertEquals(original, state())
        val id = repository.insertSession("Open", 100, null, emptySet())
        completed(SessionTransitionCommand.DeleteRunning(id, 6_000))
        val removed = state()
        assertNull(commit(SessionTransitionCommand.DeleteRunning(id, 6_001)))
        assertEquals(removed, state())
    }

    @Test fun deletingAnotherRunningSessionKeepsTheUnrelatedChainAndUnrelatedSnapshotWrites() = runBlocking {
        val current = repository.insertSession("Chain", 100, null, emptySet())
        val other = repository.insertSession("Other", 100, null, emptySet())
        val run = ActiveChainRun(7, 0, current)
        save(run)
        val result = completed(SessionTransitionCommand.DeleteRunning(other, 6_000))
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
        assertEquals(123456L, JSONObject(root()).getLong("appUsageMs"))
    }

    @Test fun runningDeletionOutcomeFailureRollsBackRowBindingChainAndMarkers() = runBlocking {
        val id = repository.insertSession("First", 100, null, emptySet())
        save(ActiveChainRun(7, 0, id))
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(TimerSessionHubAdapter(context))))
            .bind(HubEntityRef("timer", "session", id.toString()))
        val before = state()
        sql.execSQL("CREATE TRIGGER reject_running_deletion BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.session.deleted' AND NEW.actor_source='timer_session_transition' BEGIN SELECT RAISE(ABORT,'synthetic deletion failure'); END")
        try {
            try { commit(SessionTransitionCommand.DeleteRunning(id, 6_000)); fail("Should roll back") }
            catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_running_deletion") }
        assertEquals(before, state())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertNotNull(repository.readSessionById(id))
    }

    @Test fun runningDeletionCannotUndoAfterAnotherChainAssociationOrDefinitionEvenIfRestored() = runBlocking {
        for (field in listOf("activeChainRun", "chains")) {
            val id = repository.insertSession("First", 100, null, emptySet())
            save(ActiveChainRun(7, 0, id))
            val result = completed(SessionTransitionCommand.DeleteRunning(id, 6_000))
            val json = root()
            sql.execSQL("UPDATE snapshot SET json=json_set(json,?,json('[]')) WHERE id=1", arrayOf("$.$field"))
            sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(json))
            val before = state()
            assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
            assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
            assertEquals(before, state())
        }
    }

    @Test fun runningDeletionCannotRestoreAnElapsedDeadlineOrAnUnknownDeletionPolicy() = runBlocking {
        save(tags = listOf(Tag(1, "Minute", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.ALARM,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val id = repository.insertSession("Elapsed", System.currentTimeMillis() - 120_000, null, setOf(1))
        val result = completed(SessionTransitionCommand.DeleteRunning(id, System.currentTimeMillis()))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        val other = repository.insertSession("Unknown", 100, null, emptySet())
        val pending = requireNotNull(commit(SessionTransitionCommand.DeleteRunning(other, 6_000)))
        val event = outcome(pending.transactionId)
        val proof = JSONObject(event.contextJson).also { it.remove("deletion_policy") }
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(proof.toString(), event.eventId))
        try { SessionTransitionRuntime.complete(context, pending, { error("Unknown") }, { error("No effects") }); fail("Unknown policy") }
        catch (_: org.json.JSONException) { }
        assertTrue(runtimeEvents(pending.transactionId).isEmpty())
        assertFalse(SessionTransitionUndo.available(sql, pending.transactionId))
    }

    @Test fun runningDeletionCannotReportSuccessWhenATriggerRestoresTheDeletedRow() = runBlocking {
        val id = repository.insertSession("Keep", 100, null, emptySet())
        val before = state()
        sql.execSQL("CREATE TRIGGER undo_delete_write AFTER UPDATE OF deleted_at_ms ON sessions WHEN NEW.deleted_at_ms IS NOT NULL BEGIN UPDATE sessions SET deleted_at_ms=OLD.deleted_at_ms,updated_at_ms=OLD.updated_at_ms WHERE id=NEW.id; END")
        try {
            try { commit(SessionTransitionCommand.DeleteRunning(id, 6_000)); fail("False deletion receipt") }
            catch (error: IllegalStateException) { assertEquals("Session deletion did not persist", error.message) }
        } finally { sql.execSQL("DROP TRIGGER undo_delete_write") }
        assertEquals(before, state())
        assertNotNull(repository.readSessionById(id))
    }

    @Test fun randomMetadataPastItsOverrideClosesWithANormalCompletionRequestWithoutATimedTag() = runBlocking {
        val now = System.currentTimeMillis()
        val id = repository.insertSession("", now - 120_000, null, emptySet(), expectedEndMsOverride = now - 60_000)
        com.example.multitimetracker.RandomTimerStore.saveRun(context, id, 1)
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "Expired random", emptySet(), now)))
        assertEquals(now - 60_000, repository.readSessionById(id)?.endMs)
        assertEquals(now - 60_000, repository.readSessionById(id)?.expectedEndMs)
        assertEquals("NORMAL", JSONObject(outcome(result.transactionId).contextJson).getJSONObject("metadata_expiry").getString("notification_type"))
        var native = 0
        assertTrue(SessionTransitionRuntime.complete(context, result, {}, { false }, deliverNativeCompletion = { native++ }))
        assertEquals(1, native)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun randomCreationCommitsItsRowDurationAndCausalNamespaceTogetherWithoutStartAlerts() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        com.example.multitimetracker.RandomTimerStore.saveRun(context, 999, 3)
        val original = root()
        val start = System.currentTimeMillis()
        val result = requireNotNull(commit(SessionTransitionCommand.StartRandom(start, 10)))
        assertEquals(start + 600_000, repository.readSessionById(result.sessionId)?.expectedEndMs)
        assertEquals(10, com.example.multitimetracker.RandomTimerStore.targetMinutes(context, result.sessionId))
        assertEquals(setOf(999L, result.sessionId), com.example.multitimetracker.RandomTimerStore.randomSessionIds(context))
        assertTrue(result.effects.isEmpty())
        assertNull(result.nativeCompletion)
        assertEquals(original, root())
        assertTrue(SnapshotStore.load(context)!!.timeFenceRules.single().isEnabled)
        val proof = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals(5, proof.getInt("owner_version"))
        assertEquals(1, LocalHistoryStore.byTransaction(sql, result.transactionId).count { it.table == "hub_preferences" })
    }

    @Test fun randomCreationOutcomeFailureRollsBackNamespaceRowRevisionAndHistory() = runBlocking {
        com.example.multitimetracker.RandomTimerStore.migrateForBackup(context)
        val original = state()
        sql.execSQL("CREATE TRIGGER reject_random_owner BEFORE INSERT ON mutation_events WHEN NEW.event_type='timer.session.started' BEGIN SELECT RAISE(ABORT,'synthetic random owner failure'); END")
        try {
            try { commit(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10)); fail("Should roll back") }
            catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_random_owner") }
        assertEquals(original, state())
        assertTrue(repository.readAllSessions().isEmpty())
    }

    @Test fun randomCreationUndoTombstonesTheRowAndRestoresPriorRunsWithoutTouchingAnotherNamespace() = runBlocking {
        com.example.multitimetracker.RandomTimerStore.saveRun(context, 999, 3)
        val before = com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).toString()
        val result = completed(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10))
        sql.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('unrelated','{\"keep\":true}')")
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertNull(repository.readSessionById(result.sessionId))
        assertEquals(before, com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).toString())
        assertEquals("{\"keep\":true}", sql.query("SELECT json FROM hub_preferences WHERE namespace='unrelated'").use { it.moveToFirst(); it.getString(0) })
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun changedThenRestoredRandomAnswerStateCannotReviveCreationUndo() = runBlocking {
        val result = completed(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10))
        com.example.multitimetracker.RandomTimerStore.markAnswered(context, result.sessionId)
        com.example.multitimetracker.RandomTimerStore.saveRun(context, result.sessionId, 10)
        val before = state()
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(before, state())
    }

    @Test fun directSqlRandomNamespaceAbaInvalidatesTheOwnerEvenWhenJsonIsIdenticalAgain() = runBlocking {
        val result = completed(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10))
        val json = com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).getJSONObject("value").toString()
        sql.execSQL("UPDATE hub_preferences SET json='{}' WHERE namespace='random_timer_runs'")
        sql.execSQL("UPDATE hub_preferences SET json=? WHERE namespace='random_timer_runs'", arrayOf(json))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun overdueRandomCreationClosesAndRequestsNormalCompletionAfterItsAtomicCommit() = runBlocking {
        val now = System.currentTimeMillis()
        val result = requireNotNull(commit(SessionTransitionCommand.StartRandom(now - 120_000, 1, issuedAtMs = now)))
        assertEquals(now - 60_000, repository.readSessionById(result.sessionId)?.endMs)
        assertEquals(now - 60_000, repository.readSessionById(result.sessionId)?.expectedEndMs)
        var native = 0
        assertTrue(SessionTransitionRuntime.complete(context, result, {}, { error("No start alert") }, deliverNativeCompletion = {
            assertFalse(sql.inTransaction()); native++
        }))
        assertEquals(1, native)
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun aSecondRunningRandomCreationIsRejectedWithoutPartialWrites() = runBlocking {
        completed(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10))
        val original = state()
        assertNull(commit(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 5)))
        assertEquals(original, state())
    }

    @Test fun missingRandomHistoryTrackerCannotProduceAFalseCommittedCreation() = runBlocking {
        com.example.multitimetracker.RandomTimerStore.migrateForBackup(context)
        sql.execSQL("DROP TRIGGER hub_local_change_hub_preferences_UPDATE")
        val original = state()
        try { commit(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10)); fail("Unknown causal state") }
        catch (error: IllegalStateException) { assertEquals("Random run history is incomplete", error.message) }
        assertEquals(original, state())
    }

    @Test fun ignoredRandomNamespaceRestoreRollsBackTheEntireCreationInverse() = runBlocking {
        com.example.multitimetracker.RandomTimerStore.migrateForBackup(context)
        val result = completed(SessionTransitionCommand.StartRandom(System.currentTimeMillis(), 10))
        val original = state()
        sql.execSQL("CREATE TRIGGER ignore_random_restore BEFORE UPDATE ON hub_preferences WHEN NEW.namespace='random_timer_runs' BEGIN SELECT RAISE(IGNORE); END")
        try {
            try { SessionTransitionUndo.commit(context, database, result.transactionId); fail("False restored namespace") }
            catch (error: IllegalStateException) { assertEquals("Random run state did not persist", error.message) }
        } finally { sql.execSQL("DROP TRIGGER ignore_random_restore") }
        assertEquals(original, state())
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
    }

    private fun seedRandom(title: String = "", start: Long = System.currentTimeMillis(), minutes: Int = 10): Long {
        val id = repository.insertSession(title, start, null, emptySet(), expectedEndMsOverride = start + minutes * 60_000L)
        com.example.multitimetracker.RandomTimerStore.saveRun(context, id, minutes)
        return id
    }

    @Test fun randomMetadataUndoRestoresSameRowAndTagsWithoutWritingRunMetadata() = runBlocking {
        save(tags = listOf(Tag(1, "Long tag", timedDurationMinutes = 20, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        val id = seedRandom()
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val runState = com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).toString()
        val result = completed(SessionTransitionCommand.EditRunningMeta(id, "Named", setOf(1), System.currentTimeMillis()))
        val proof = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals(6, proof.getInt("owner_version"))
        assertEquals(2, proof.getInt("random_base_version"))
        assertTrue(LocalHistoryStore.byTransaction(sql, result.transactionId).none { it.table == "hub_preferences" })
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertEquals(runState, com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).toString())
    }

    @Test fun randomDeletionUndoRetainsTargetAnswerAndSameBinding() = runBlocking {
        val id = seedRandom("Random")
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val binding = HubContextRepository(database, HubAdapterRegistry(listOf(TimerSessionHubAdapter(context))))
            .bind(HubEntityRef("timer", "session", id.toString()))
        val runState = com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).toString()
        val result = completed(SessionTransitionCommand.DeleteRunning(id, System.currentTimeMillis()))
        assertNull(repository.readSessionById(id))
        assertEquals(HubEntityLifecycle.DELETED, database.hubContextDao().binding(binding.id)?.lifecycle)
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertEquals(runState, com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).toString())
        assertEquals(HubEntityLifecycle.ACTIVE, database.hubContextDao().binding(binding.id)?.lifecycle)
    }

    @Test fun randomStopAndOrdinaryChainNextUndoRestoreTheOriginalOverrideAndChain() = runBlocking {
        val id = seedRandom("Random")
        val run = ActiveChainRun(7, 0, id)
        save(run)
        val original = SessionTransitions.rows(sql, setOf(id)).toString()
        val result = completed(SessionTransitionCommand.Stop(id, System.currentTimeMillis()))
        assertEquals(2, result.affectedSessionIds.size)
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(original, SessionTransitions.rows(sql, setOf(id)).toString())
        assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
        assertEquals(setOf(id), repository.readRunningSessions().map { it.id }.toSet())
    }

    @Test fun randomAnswerAbaInvalidatesMetadataDeletionAndStopWithoutChangingTheirRows() = runBlocking {
        for (mode in listOf("meta", "delete", "stop")) {
            val id = seedRandom("Before")
            val result = completed(when (mode) {
                "meta" -> SessionTransitionCommand.EditRunningMeta(id, "After", emptySet(), System.currentTimeMillis())
                "delete" -> SessionTransitionCommand.DeleteRunning(id, System.currentTimeMillis())
                else -> SessionTransitionCommand.Stop(id, System.currentTimeMillis())
            })
            com.example.multitimetracker.RandomTimerStore.markAnswered(context, id)
            com.example.multitimetracker.RandomTimerStore.saveRun(context, id, 10)
            val original = state()
            assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
            assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
            assertEquals(original, state())
        }
    }

    @Test fun randomMetadataAnchorAllowsUnrelatedNamespaceWritesButRejectsItsOwnSqlAba() = runBlocking {
        val id = seedRandom("Before")
        val result = completed(SessionTransitionCommand.EditRunningMeta(id, "After", emptySet(), System.currentTimeMillis()))
        sql.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('other','{\"keep\":true}')")
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        val json = com.example.multitimetracker.RandomTimerStore.namespaceImage(sql).getJSONObject("value").toString()
        sql.execSQL("UPDATE hub_preferences SET json='{}' WHERE namespace='random_timer_runs'")
        sql.execSQL("UPDATE hub_preferences SET json=? WHERE namespace='random_timer_runs'", arrayOf(json))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals("{\"keep\":true}", sql.query("SELECT json FROM hub_preferences WHERE namespace='other'").use { it.moveToFirst(); it.getString(0) })
    }

    @Test fun randomAnchorRejectsNoncanonicalKeysAndFutureSequenceInsteadOfHidingLaterWrites() = runBlocking {
        val id = seedRandom("Before")
        val result = completed(SessionTransitionCommand.EditRunningMeta(id, "After", emptySet(), System.currentTimeMillis()))
        val event = outcome(result.transactionId)
        val proof = JSONObject(event.contextJson)
        val anchor = proof.getJSONObject("random_namespace_anchor")
        anchor.put("key", anchor.getString("key").lowercase())
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(proof.toString(), event.eventId))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        val future = JSONObject(event.contextJson)
        future.getJSONObject("random_namespace_anchor").put("sequence", Long.MAX_VALUE)
        sql.execSQL("UPDATE mutation_events SET context_json=? WHERE event_id=?", arrayOf(future.toString(), event.eventId))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun expiredRandomDeletionCannotReopenAnElapsedOverride() = runBlocking {
        val id = seedRandom(start = System.currentTimeMillis() - 120_000, minutes = 1)
        val result = completed(SessionTransitionCommand.DeleteRunning(id, System.currentTimeMillis()))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun unchangedRandomMetadataDoesNotWriteMerelyToAcquireNamespaceOwnership() = runBlocking {
        val id = seedRandom("Same")
        val original = state()
        assertNull(commit(SessionTransitionCommand.EditRunningMeta(id, "Same", emptySet(), System.currentTimeMillis())))
        assertEquals(original, state())
    }

    @Test fun changedRandomRunBetweenCommitAndRuntimeCannotBecomeACompletedNoEffectReceipt() = runBlocking {
        val id = seedRandom("Before")
        val result = requireNotNull(commit(SessionTransitionCommand.EditRunningMeta(id, "After", emptySet(), System.currentTimeMillis())))
        com.example.multitimetracker.RandomTimerStore.markAnswered(context, id)
        try { SessionTransitionRuntime.complete(context, result, { error("Stale runtime") }, { error("Stale effect") }); fail("Changed run") }
        catch (_: IllegalArgumentException) { }
        assertTrue(runtimeEvents(result.transactionId).isEmpty())
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }
    @Test fun chainStartCommitsFirstStepAndAssociationTogetherUsingChainOwnedTitleAndTags() = runBlocking {
        val tag = Tag(1, "Derived", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
        save(chains = listOf(chain.copy(steps = listOf(TaskChainStep(tagIds = setOf(1))))), tags = listOf(tag))
        val result = requireNotNull(commit(SessionTransitionCommand.Start("Ignored caller name", System.currentTimeMillis(), setOf(999), emitStart = false, chainId = 7)))
        val row = requireNotNull(repository.readSessionById(result.sessionId))
        assertEquals("Derived", row.title)
        assertEquals(setOf(1L), row.tagIds)
        assertEquals(ActiveChainRun(7, 0, row.id), SnapshotStore.load(context)?.activeChainRun)
        val proof = JSONObject(outcome(result.transactionId).contextJson)
        assertEquals(7, proof.getInt("owner_version"))
        assertEquals("start_chain", proof.getString("command"))
        assertTrue(proof.getBoolean("start_event_requested"))
    }

    @Test fun chainStartUndoRemovesCreatedStepAndRestoresAnAbsentAssociation() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7))
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertNull(repository.readSessionById(result.sessionId))
        assertNull(SnapshotStore.load(context)?.activeChainRun)
        assertFalse(JSONObject(root()).has("activeChainRun"))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
    }

    @Test fun chainStartUndoRestoresPreviousAssociationWithoutStoppingItsTimer() = runBlocking {
        val previous = repository.insertSession("Previous", System.currentTimeMillis(), null, emptySet())
        val oldRun = ActiveChainRun(7, 1, previous)
        save(oldRun)
        val original = repository.readSessionById(previous)
        val result = completed(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7))
        assertEquals(original, repository.readSessionById(previous))
        assertTrue(SessionTransitionUndo.available(sql, result.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(oldRun, SnapshotStore.load(context)?.activeChainRun)
        assertEquals(original, repository.readSessionById(previous))
        assertEquals(setOf(previous), repository.readRunningSessions().map { it.id }.toSet())
    }

    @Test fun changedThenRestoredPreviousTimerInvalidatesChainStartUndo() = runBlocking {
        val previous = repository.insertSession("Previous", System.currentTimeMillis(), null, emptySet())
        save(ActiveChainRun(7, 0, previous))
        val result = completed(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7))
        sql.execSQL("UPDATE sessions SET title='Changed' WHERE id=?", arrayOf(previous))
        sql.execSQL("UPDATE sessions SET title='Previous' WHERE id=?", arrayOf(previous))
        val before = state()
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
        assertEquals(before, state())
    }

    @Test fun changedThenRestoredChainDefinitionInvalidatesStartUndo() = runBlocking {
        val result = completed(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7))
        val original = root()
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[0].name','Changed') WHERE id=1")
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(original))
        assertFalse(SessionTransitionUndo.available(sql, result.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, result.transactionId))
    }

    @Test fun chainStartWithDeclinedAlertUndoesRuleStateButDeliveredAlertCannotBeUndone() = runBlocking {
        save(rules = listOf(rule(10, TimeFenceTrigger.ON_START)))
        val declined = requireNotNull(commit(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7)))
        assertEquals(1, declined.effects.size)
        assertTrue(SessionTransitionRuntime.complete(context, declined, {}, { false }))
        assertTrue(SessionTransitionUndo.available(sql, declined.transactionId))
        assertNotNull(SessionTransitionUndo.commit(context, database, declined.transactionId))
        assertTrue(SnapshotStore.load(context)!!.timeFenceRules.single().isEnabled)
        val delivered = requireNotNull(commit(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7)))
        assertTrue(SessionTransitionRuntime.complete(context, delivered, {}, { true }))
        assertFalse(SessionTransitionUndo.available(sql, delivered.transactionId))
        assertNull(SessionTransitionUndo.commit(context, database, delivered.transactionId))
    }

    @Test fun chainStartRejectsMissingDeletedEmptyAndInvalidStepsBeforeAnyPartialWrite() = runBlocking {
        val unchanged = state()
        assertNull(commit(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 999)))
        assertEquals(unchanged, state())
        val original = root()
        for (expression in listOf("json_set(json,'$.chains[0].isDeleted',json('true'))", "json_set(json,'$.chains[0].steps',json('[]'))")) {
            sql.execSQL("UPDATE snapshot SET json=$expression WHERE id=1")
            val before = state()
            assertNull(commit(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7)))
            assertEquals(before, state())
            sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(original))
        }
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[0].steps[0].tagIds',json('[999]')) WHERE id=1")
        val before = state()
        try { commit(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7)); fail("Invalid tags") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, state())
    }

    @Test fun failedChainStartOwnerAppendRollsBackSessionAssociationAndJournal() = runBlocking {
        val before = state()
        sql.execSQL("CREATE TRIGGER reject_chain_start BEFORE INSERT ON mutation_events WHEN NEW.actor_source='timer_session_transition' BEGIN SELECT RAISE(ABORT,'Synthetic owner failure'); END")
        try {
            try { commit(SessionTransitionCommand.Start("", System.currentTimeMillis(), emptySet(), chainId = 7)); fail("Missing outcome") }
            catch (_: android.database.sqlite.SQLiteException) { }
        } finally { sql.execSQL("DROP TRIGGER reject_chain_start") }
        assertEquals(before, state())
    }

}
