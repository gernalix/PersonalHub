package com.example.multitimetracker

import android.app.AlarmManager
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.capsules.alerts.state.TimerAlertRestoreResult
import com.example.multitimetracker.model.*
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.example.multitimetracker.persistence.*
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import kotlinx.coroutines.*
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
import org.robolectric.annotation.LooperMode

/** Actual MainViewModel/controller/coordinator and Room, with a host Android runtime. */
@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class SessionCommandIntegrationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val database get() = PersonalHubDatabase.get(context)
    private val sql get() = database.openHelper.writableDatabase
    private val store = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var vm: MainViewModel
    private val coordinator get() = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator")
        .apply { isAccessible = true }.invoke(vm) as MainViewModelSnapshotCoordinator
    private fun count(where: String) = sql.query("SELECT count(*) FROM mutation_events WHERE $where").use { check(it.moveToFirst()); it.getInt(0) }
    private fun sessions() = SessionRepository(context).readAllSessions()
    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for the session command" }
            Thread.sleep(10)
        }
    }
    private fun <T> await(block: suspend () -> T): T {
        val job = scope.async { block() }
        waitFor { job.isCompleted }
        return runBlocking { job.await() }
    }
    private fun save(rules: List<TimeFenceRule> = emptyList(), tags: List<Tag> = listOf(Tag(1, "Timed", timedDurationMinutes = 10,
            notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)), chains: List<TaskChain> = emptyList()) = SnapshotStore.save(context,
        tasks = emptyList(), tags = tags,
        closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0,
        activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(), timeFenceRules = rules, chains = chains)

    @Before fun setup() {
        DatabaseGate.resume()
        HubContextRuntime.initialize(context, emptyList())
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        save()
        RandomTimerStore.migrateForBackup(context)
        UiPrefsStore.setIgnoreShortSessions(context, false)
        vm = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[MainViewModel::class.java]
        vm.bindContext(context)
        vm.reloadFromSnapshot(context)
        assertTrue(coordinator.isWriteReady())
    }

    @After fun cleanup() {
        scope.cancel()
        store.clear()
        shadowOf(Looper.getMainLooper()).idle()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        DatabaseGate.resume()
    }

    @Test fun actualControllerStartStopAndRestartUseOneCompletedOwnerPerCommand() {
        var callbackId: Long? = null
        vm.nowCapsule.createNewSession("Study", System.currentTimeMillis(), emptySet()) { callbackId = it.id }
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() && callbackId != null }
        val first = sessions().single()
        assertEquals(first.id, callbackId)
        assertNull(first.endMs)
        assertEquals(first.id, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single().id)
        vm.nowCapsule.updateSessionTimes(first.id, first.startMs, System.currentTimeMillis())
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertNotNull(sessions().single().endMs)
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        vm.sessionOwnerCapsule.toggleSession(first.id)
        waitFor { count("event_type='timer.transition.completed'") == 3 && coordinator.isWriteReady() }
        assertEquals(2, sessions().size)
        assertEquals(2, count("actor_source='timer_session_transition' AND event_type='timer.session.started'"))
        assertEquals(1, count("actor_source='timer_session_transition' AND event_type='timer.session.stopped'"))
        assertEquals(1, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.size)
    }

    @Test fun rapidStopsQueueInOrderAndDuplicateStopDoesNotEditTheEndTime() {
        val now = System.currentTimeMillis()
        vm.nowCapsule.createNewSession("First", now - 2_000, emptySet())
        vm.nowCapsule.createNewSession("Second", now - 1_000, emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        val first = sessions().single { it.title == "First" }
        val second = sessions().single { it.title == "Second" }

        vm.nowCapsule.stopRunningSession(first, now)
        vm.nowCapsule.stopRunningSession(first, now + 100)
        vm.nowCapsule.stopRunningSession(second, now + 200)
        waitFor { count("event_type='timer.transition.completed'") == 4 && coordinator.isWriteReady() }

        assertEquals(now, sessions().single { it.id == first.id }.endMs)
        assertEquals(now + 200, sessions().single { it.id == second.id }.endMs)
        assertEquals(2, count("actor_source='timer_session_transition' AND event_type='timer.session.stopped'"))
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
    }

    @Test fun timerTrashPermanentlyPurgesTheLastRule() {
        val rule = trashedTimerRule(91)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)

        val before = requireNotNull(SnapshotStore.load(context))
        val identities = CanonicalIdentityCapsule(context)
        val canonicalId = identities.canonicalId("snapshot.timeFenceRules", rule.id)
        assertTrue(await { vm.alertsCapsule.purgeTrashedRules(listOf(rule)) })
        assertEquals(emptyList<TimeFenceRule>(), SnapshotStore.load(context)?.timeFenceRules)
        assertEquals(before.copy(timeFenceRules = emptyList()), SnapshotStore.load(context))
        assertTrue(vm.alertsCapsule.rules().isEmpty())
        assertEquals(1, count("event_type='timer.alert.trash_purged'"))
        assertEquals(canonicalId, identities.canonicalId("snapshot.timeFenceRules", rule.id))
        assertNull(identities.localKey("timer/alert", canonicalId))
        assertEquals(1L, CriticalDataGuard.lastGood(context)?.timeFenceRules)
        PersonalHubDatabase.closeInstance()
        assertTrue(DataIntegrityGate.runCriticalChecks(context).ok)
        vm.reloadFromSnapshot(context)
        assertTrue(vm.alertsCapsule.rules().isEmpty())
    }

    @Test fun timerEmptyTrashPermanentlyPurgesAllRemainingRules() {
        val original = listOf(trashedTimerRule(91), trashedTimerRule(92))
        save(rules = original)
        vm.reloadFromSnapshot(context)

        assertTrue(await { vm.alertsCapsule.purgeTrashedRules(original) })
        assertEquals(emptyList<TimeFenceRule>(), SnapshotStore.load(context)?.timeFenceRules)
        assertTrue(DataIntegrityGate.runCriticalChecks(context).ok)
    }

    @Test fun timerTrashPurgesOnlyTheConfirmedRowsAndRejectsAStaleSelection() {
        val confirmed = listOf(trashedTimerRule(91), trashedTimerRule(92))
        val newlyTrashed = trashedTimerRule(93)
        save(rules = confirmed)
        vm.reloadFromSnapshot(context)
        save(rules = confirmed + newlyTrashed)

        assertFalse(await { vm.alertsCapsule.purgeTrashedRules(confirmed) })
        assertEquals(confirmed + newlyTrashed, SnapshotStore.load(context)?.timeFenceRules)
        assertTrue(await { vm.alertsCapsule.purgeTrashedRules(confirmed) })
        assertEquals(listOf(newlyTrashed), SnapshotStore.load(context)?.timeFenceRules)

        val restored = newlyTrashed.copy(isDeleted = false, deletedAtMs = null)
        save(rules = listOf(restored))
        assertFalse(await { vm.alertsCapsule.purgeTrashedRules(listOf(newlyTrashed)) })
        assertEquals(listOf(restored), vm.alertsCapsule.rules())
        assertEquals(1, count("event_type='timer.alert.trash_purged'"))
    }

    @Test fun failedTimerTrashAuditRollsBackThePurgeAndKeepsTheRuleAvailableForRetry() {
        val rule = trashedTimerRule(91)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)
        sql.execSQL(
            """
            CREATE TRIGGER reject_timer_trash_event BEFORE INSERT ON mutation_events
            WHEN NEW.event_type='timer.alert.trash_purged'
            BEGIN SELECT RAISE(ABORT,'synthetic Timer trash failure'); END
            """.trimIndent(),
        )
        try {
            assertFalse(await { vm.alertsCapsule.purgeTrashedRules(listOf(rule)) })
            assertEquals(listOf(rule), vm.alertsCapsule.rules())
            assertEquals(listOf(rule), SnapshotStore.load(context)?.timeFenceRules)
            assertEquals(0, count("event_type='timer.alert.trash_purged'"))
        } finally {
            sql.execSQL("DROP TRIGGER reject_timer_trash_event")
        }
        assertTrue(await { vm.alertsCapsule.purgeTrashedRules(listOf(rule)) })
        assertTrue(vm.alertsCapsule.rules().isEmpty())
    }

    @Test fun timerTrashProofDoesNotAllowALaterAccidentalEmptySnapshot() {
        val rule = trashedTimerRule(91)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)
        assertTrue(await { vm.alertsCapsule.purgeTrashedRules(listOf(rule)) })
        assertTrue(TimerAlertTrash.hasCommittedEmptyPurge(context))

        save(rules = listOf(trashedTimerRule(92)))
        val failure = runCatching { save(rules = emptyList()) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("timeFenceRules: 1 -> 0"))
        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        root.put("timeFenceRules", JSONArray())
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
        assertFalse(TimerAlertTrash.hasCommittedEmptyPurge(context))
        assertFalse(DataIntegrityGate.runCriticalChecks(context).ok)
    }

    @Test fun timerTrashAuthorizationLeavesOtherStartupDataLossChecksInForce() {
        val rule = trashedTimerRule(91)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)
        assertTrue(await { vm.alertsCapsule.purgeTrashedRules(listOf(rule)) })

        val root = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context))).put("tags", JSONArray())
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
        assertTrue(TimerAlertTrash.hasCommittedEmptyPurge(context))
        val gate = DataIntegrityGate.runCriticalChecks(context)
        assertFalse(gate.ok)
        assertTrue(gate.technicalReport.orEmpty().contains("tags: 1 -> 0"))
    }

    private fun trashedTimerRule(id: Long) = TimeFenceRule(
        id = id,
        message = "Timer alert $id",
        trigger = TimeFenceTrigger.ON_START,
        scope = TimeFenceScope.ALWAYS,
        tagIds = setOf(1),
        isDeleted = true,
        deletedAtMs = 1_000 + id,
    )

    @Test fun timerRestoreReplansAnEnabledRandomAlert() {
        val rule = trashedTimerRule(91).copy(
            randomAlertsEnabled = true, randomAlertsCount = 2,
            randomAlertsWindow = "HOUR", randomAlertIdentity = "retired-plan",
        )
        save(rules = listOf(rule))
        val originalRoot = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        originalRoot.getJSONArray("timeFenceRules").getJSONObject(0).put("future_field", "keep")
        sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(originalRoot.toString()))
        vm.reloadFromSnapshot(context)

        val identities = CanonicalIdentityCapsule(context)
        val canonicalId = identities.canonicalId("snapshot.timeFenceRules", rule.id)
        assertEquals(TimerAlertRestoreResult.RESTORED, await { vm.alertsCapsule.restoreTimeFenceRule(rule) })
        val restored = requireNotNull(SnapshotStore.load(context)).timeFenceRules.single()
        assertFalse(restored.isDeleted)
        assertNull(restored.deletedAtMs)
        assertEquals(restored, vm.alertsCapsule.rules().single())
        assertEquals(rule.id.toString(), identities.localKey("timer/alert", canonicalId))
        assertEquals(2, restored.randomAlertScheduledAtMs.size)
        assertNotEquals(rule.randomAlertIdentity, restored.randomAlertIdentity)
        val committedRoot = JSONObject(requireNotNull(SnapshotSqlite.readSnapshot(context)))
        assertEquals("keep", committedRoot.getJSONArray("timeFenceRules").getJSONObject(0).getString("future_field"))
        val manager = shadowOf(context.getSystemService(AlarmManager::class.java))
        val alarmData = manager.scheduledAlarms.map { shadowOf(it.operation).savedIntent.data!!.pathSegments }
        assertTrue(alarmData.all { it[1] == restored.randomAlertIdentity })
        assertEquals(restored.randomAlertScheduledAtMs.sorted(), alarmData.map { it.last().toLong() }.sorted())
    }

    @Test fun timerRestoreLeavesAnEquivalentAlertInTheTrash() {
        val rule = trashedTimerRule(91)
        val replacement = rule.copy(id = 92, isEnabled = false, isDeleted = false, deletedAtMs = null)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)
        save(rules = listOf(rule, replacement)) // The replacement arrived while this trash was open.

        assertEquals(TimerAlertRestoreResult.FAILED, await { vm.alertsCapsule.restoreTimeFenceRule(rule) })
        assertEquals(TimerAlertRestoreResult.DUPLICATE, await { vm.alertsCapsule.restoreTimeFenceRule(rule) })
        assertEquals(listOf(rule, replacement), vm.alertsCapsule.rules())
        assertEquals(listOf(rule, replacement), SnapshotStore.load(context)?.timeFenceRules)
    }

    @Test fun timerRestoreKeepsADisabledRuleDisabled() {
        val rule = trashedTimerRule(91).copy(isEnabled = false, randomAlertsEnabled = true, randomAlertsCount = 2)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)

        assertEquals(TimerAlertRestoreResult.RESTORED, await { vm.alertsCapsule.restoreTimeFenceRule(rule) })
        val restored = requireNotNull(SnapshotStore.load(context)).timeFenceRules.single()
        assertEquals(rule.copy(isDeleted = false, deletedAtMs = null), restored)
        assertTrue(shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.isEmpty())
    }

    @Test fun timerRestoreDoesNotScheduleUntilTheDatabaseWriteSucceeds() {
        val rule = trashedTimerRule(91).copy(randomAlertsEnabled = true, randomAlertsCount = 1)
        save(rules = listOf(rule))
        vm.reloadFromSnapshot(context)
        val manager = shadowOf(context.getSystemService(AlarmManager::class.java))
        sql.execSQL("CREATE TRIGGER reject_timer_restore BEFORE UPDATE ON snapshot BEGIN SELECT RAISE(ABORT,'synthetic restore failure'); END")
        try {
            assertEquals(TimerAlertRestoreResult.FAILED, await { vm.alertsCapsule.restoreTimeFenceRule(rule) })
            assertEquals(listOf(rule), vm.alertsCapsule.rules())
            assertEquals(listOf(rule), SnapshotStore.load(context)?.timeFenceRules)
            assertTrue(manager.scheduledAlarms.isEmpty())
        } finally {
            sql.execSQL("DROP TRIGGER reject_timer_restore")
        }

        assertEquals(TimerAlertRestoreResult.RESTORED, await { vm.alertsCapsule.restoreTimeFenceRule(rule) })
        assertEquals(1, manager.scheduledAlarms.size)
    }

    @Test fun timedAlarmIsActuallyReconciledBeforeDeliveryWhileCommandsRemainBlocked() {
        save(listOf(TimeFenceRule(10, "Synthetic", TimeFenceTrigger.ON_START, scope = TimeFenceScope.ONE_TIME,
            matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        val now = System.currentTimeMillis()
        var delivered = 0
        assertTrue(await { coordinator.transitionSession(SessionTransitionCommand.Start("Timed study", now, setOf(1))) {
            assertFalse(sql.inTransaction())
            assertFalse(coordinator.isWriteReady())
            assertEquals(PersistentSnapshotLoadState.Loading, vm.snapshotLoadStates.value)
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            assertEquals(now + 600_000, alarm.nextAlarmClock?.triggerTime)
            assertEquals("Timed study", vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single().title)
            // A History/profile observer can request a reload during the command.
            // It must not make stale/background writes eligible before delivery ends.
            vm.reloadFromSnapshot(context)
            coordinator.markPersistenceReady()
            assertFalse(coordinator.isWriteReady())
            assertEquals(PersistentSnapshotLoadState.Loading, vm.snapshotLoadStates.value)
            assertFalse(runBlocking { coordinator.transitionSession(SessionTransitionCommand.Start("Duplicate", now, emptySet())) {
                error("Concurrent effect")
            } })
            delivered++; true
        } })
        assertEquals(1, delivered)
        assertTrue(coordinator.isWriteReady())
        assertEquals(1, count("event_type='timer.effect.dispatched'"))
    }

    @Test fun actualControllerKeepsTheDeliveredPromptVisibleAfterPublishingReady() {
        save(listOf(TimeFenceRule(10, "Synthetic visible alert", TimeFenceTrigger.ON_START,
            scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("Study", System.currentTimeMillis(), emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        waitFor { vm.alertsCapsule.uiState.value.preFencePrompts.size == 1 }
        assertEquals(10L, vm.alertsCapsule.uiState.value.preFencePrompts.single().ruleId)
        assertEquals(sessions().single().id, vm.alertsCapsule.uiState.value.preFencePrompts.single().sessionId)
        assertEquals(1, count("event_type='timer.effect.dispatched'"))
        assertFalse(requireNotNull(SnapshotStore.load(context)).timeFenceRules.single().isEnabled)
    }

    @Test fun unnamedUntaggedCreationDefersStartAlertsUntilFirstNaming() {
        save(listOf(TimeFenceRule(10, "Synthetic deferred alert", TimeFenceTrigger.ON_START,
            scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        var created: SessionUi? = null
        vm.nowCapsule.createNewSession("", System.currentTimeMillis(), emptySet()) { created = it }
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() && created != null }
        assertEquals("", created?.title)
        assertTrue(vm.alertsCapsule.uiState.value.preFencePrompts.isEmpty())
        assertEquals(0, count("event_type='timer.effect.attempted'"))
        assertTrue(requireNotNull(SnapshotStore.load(context)).timeFenceRules.single().isEnabled)
    }

    @Test fun staleLoadedViewCannotBeBlessedByReadingANewerVersion() {
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
        assertFalse(await { coordinator.transitionSession(SessionTransitionCommand.Start("Stale", System.currentTimeMillis(), emptySet())) {
            error("Stale effect")
        } })
        assertTrue(coordinator.isWriteReady())
        assertTrue(sessions().isEmpty())
        assertEquals(123456L, vm.state.value.appUsageMs)
        assertEquals(0, count("actor_source='timer_session_transition'"))
    }

    @Test fun failedDeliveryKeepsCommittedSessionAndReloadsWithoutReplayingEffects() {
        save(listOf(TimeFenceRule(10, "Synthetic", TimeFenceTrigger.ON_START, scope = TimeFenceScope.ONE_TIME,
            matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        var delivered = 0
        assertFalse(await { coordinator.transitionSession(SessionTransitionCommand.Start("Saved", System.currentTimeMillis(), emptySet())) {
            delivered++; error("Synthetic uncertain dispatch")
        } })
        assertEquals(1, delivered)
        assertTrue(coordinator.isWriteReady())
        assertEquals("Saved", sessions().single().title)
        assertEquals("Saved", vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single().title)
        assertEquals(1, count("event_type='timer.effect.attempted'"))
        assertEquals(0, count("event_type='timer.effect.dispatched'"))
        assertEquals(0, count("event_type='timer.transition.completed'"))
    }

    @Test fun laterDispatchFailureDoesNotDismissTheEarlierAcceptedPrompt() {
        save(listOf(10L, 11L).map { TimeFenceRule(it, "Synthetic $it", TimeFenceTrigger.ON_START,
            scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet()) })
        vm.reloadFromSnapshot(context)
        var deliveries = 0
        assertFalse(await { coordinator.transitionSession(SessionTransitionCommand.Start("Saved", System.currentTimeMillis(), emptySet())) { effect ->
            deliveries++
            if (deliveries == 1) vm.alertsCapsule.deliverTimeFenceEffect(effect)
            else error("Second delivery uncertain")
        } })
        waitFor { vm.alertsCapsule.uiState.value.preFencePrompts.size == 1 }
        assertTrue(coordinator.isWriteReady())
        assertEquals(10L, vm.alertsCapsule.uiState.value.preFencePrompts.single().ruleId)
        assertEquals(2, deliveries)
        assertEquals(2, count("event_type='timer.effect.attempted'"))
        assertEquals(1, count("event_type='timer.effect.dispatched'"))
        assertEquals(0, count("event_type='timer.transition.completed'"))
    }

    @Test fun cancellationAfterCommitRestoresReadinessWithoutRetryingTheUncertainAlert() {
        save(listOf(TimeFenceRule(10, "Synthetic", TimeFenceTrigger.ON_START, scope = TimeFenceScope.ONE_TIME,
            matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        var deliveries = 0
        try {
            await { coordinator.transitionSession(SessionTransitionCommand.Start("Saved", System.currentTimeMillis(), emptySet())) {
                deliveries++
                scope.cancel()
                true
            } }
            fail("Command should be cancelled")
        } catch (_: CancellationException) { }
        assertTrue(coordinator.isWriteReady())
        assertEquals("Saved", sessions().single().title)
        assertEquals(1, deliveries)
        assertEquals(1, count("event_type='timer.effect.attempted'"))
        assertEquals(0, count("event_type='timer.effect.dispatched'"))
        assertEquals(0, count("event_type='timer.transition.completed'"))
    }

    private fun ownerTransaction(type: String) = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_session_transition' AND event_type=? ORDER BY rowid DESC LIMIT 1", arrayOf(type))
        .use { check(it.moveToFirst()); it.getString(0) }

    @Test fun startUndoCancelsTheTimedAlarmAndSnapshotReloadCannotResurrectTheSession() {
        vm.nowCapsule.createNewSession("Timed", System.currentTimeMillis(), setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val transaction = ownerTransaction("timer.session.started")
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertNotNull(alarm.nextAlarmClock)
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(await { TimerHistoryUndo.undo(context, database, transaction) })
        assertNull(alarm.nextAlarmClock)
        vm.refreshAfterSessionTransitionUndo(context)
        assertTrue(sessions().isEmpty())
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertTrue(SessionRepository(context).hasSessionHistory())
        assertEquals(1, count("event_type='timer.undo.completed'"))
        assertFalse(await { TimerHistoryUndo.undo(context, database, transaction) })
    }

    @Test fun stopUndoRestoresTheOriginalDeadlineWithoutEmittingStartAlerts() {
        vm.nowCapsule.createNewSession("Timed", System.currentTimeMillis(), setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val original = sessions().single()
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val deadline = alarm.nextAlarmClock?.triggerTime
        vm.nowCapsule.updateSessionTimes(original.id, original.startMs, System.currentTimeMillis())
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertNull(alarm.nextAlarmClock)
        val transaction = ownerTransaction("timer.session.stopped")
        assertTrue(await { TimerHistoryUndo.undo(context, database, transaction) })
        assertEquals(original, sessions().single())
        assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
        assertEquals(0, count("event_type='timer.effect.attempted'"))
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals(original.id, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single().id)
    }

    @Test fun laterSessionAndItsUndoPreserveAnEarlierUnrelatedAlertPrompt() {
        save(listOf(TimeFenceRule(10, "Keep this alert", TimeFenceTrigger.ON_START,
            scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("First", System.currentTimeMillis(), emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() && vm.alertsCapsule.uiState.value.preFencePrompts.size == 1 }
        val prompt = vm.alertsCapsule.uiState.value.preFencePrompts.single()
        vm.nowCapsule.createNewSession("Second", System.currentTimeMillis(), emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertEquals(listOf(prompt), vm.alertsCapsule.uiState.value.preFencePrompts)
        val transaction = ownerTransaction("timer.session.started")
        assertTrue(await { TimerHistoryUndo.undo(context, database, transaction) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals(listOf(prompt), vm.alertsCapsule.uiState.value.preFencePrompts)
        assertEquals("First", sessions().single().title)
    }

    @Test fun actualNowFirstNamingEmitsOnceAndLaterRenamePreservesThatPrompt() {
        save(listOf(TimeFenceRule(10, "First naming alert", TimeFenceTrigger.ON_START,
            scope = TimeFenceScope.ALWAYS, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("", System.currentTimeMillis(), emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val id = sessions().single().id
        vm.nowCapsule.updateSession(id, "Named", setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() && vm.alertsCapsule.uiState.value.preFencePrompts.size == 1 }
        val firstEdit = ownerTransaction("timer.session.edited")
        val prompt = vm.alertsCapsule.uiState.value.preFencePrompts.single()
        assertEquals(id, prompt.sessionId)
        assertEquals(1, count("event_type='timer.effect.dispatched'"))
        assertFalse(TimerHistoryUndo.available(sql, firstEdit))
        vm.nowCapsule.updateSession(id, "Renamed", setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 3 && coordinator.isWriteReady() }
        assertEquals(1, count("event_type='timer.effect.dispatched'"))
        assertEquals(listOf(prompt), vm.alertsCapsule.uiState.value.preFencePrompts)
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.edited")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals("Named", sessions().single().title)
        assertEquals(listOf(prompt), vm.alertsCapsule.uiState.value.preFencePrompts)
    }

    @Test fun actualNowFirstNamingWithoutAlertCanRestoreTheSameBlankRunningSession() {
        vm.nowCapsule.createNewSession("", System.currentTimeMillis(), emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val original = sessions().single()
        vm.nowCapsule.updateSession(original.id, "Named", setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertEquals(original.startMs + 600_000, alarm.nextAlarmClock?.triggerTime)
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.edited")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals(original, sessions().single())
        assertNull(alarm.nextAlarmClock)
        assertEquals(original.id, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single().id)
    }

    @Test fun actualNowRetagUndoRestoresOriginalTimedTagAndNativeDeadline() {
        save(tags = requireNotNull(SnapshotStore.load(context)).tags + Tag(2, "Longer", timedDurationMinutes = 20,
            notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("Before", System.currentTimeMillis(), setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val original = sessions().single()
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val deadline = alarm.nextAlarmClock?.triggerTime
        vm.nowCapsule.updateSession(original.id, "After", setOf(2))
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertEquals(original.startMs + 1_200_000, alarm.nextAlarmClock?.triggerTime)
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.edited")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals(original, sessions().single())
        assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
    }

    @Test fun actualNowPastDeadlineRetagClosesAtItsDeadlineAndRecordsUnconfirmedRequest() {
        save(tags = requireNotNull(SnapshotStore.load(context)).tags + Tag(2, "One minute", timedDurationMinutes = 1,
            notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null))
        vm.reloadFromSnapshot(context)
        val start = System.currentTimeMillis() - 120_000
        vm.nowCapsule.createNewSession("Before", start, setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val id = sessions().single().id
        vm.nowCapsule.updateSession(id, "Expired", setOf(2))
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertEquals(start + 60_000, sessions().single().endMs)
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertEquals(1, count("event_type='timer.native.requested'"))
        assertFalse(TimerHistoryUndo.available(sql, ownerTransaction("timer.session.edited")))
    }

    @Test fun actualNowBackdatedCreationAlreadyPastDeadlineCompletesBeforePublishingReady() {
        val start = System.currentTimeMillis() - 1_200_000
        var callback: SessionUi? = null
        vm.nowCapsule.createNewSession("Already elapsed", start, setOf(1)) { callback = it }
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() && callback != null }
        assertEquals(start + 600_000, sessions().single().endMs)
        assertEquals(sessions().single(), callback)
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertEquals(1, count("event_type='timer.native.requested'"))
        assertFalse(TimerHistoryUndo.available(sql, ownerTransaction("timer.session.started")))
    }

    @Test fun actualNowBackdatedCreationEvaluatesCooldownAtTheCurrentCommandTime() {
        val recent = System.currentTimeMillis() - 30_000
        save(listOf(TimeFenceRule(10, "Cooldown", TimeFenceTrigger.ON_START, scope = TimeFenceScope.ALWAYS,
            matchMode = TimeFenceMatchMode.OR, tagIds = emptySet(), cooldownMs = 60_000, lastFiredAtMs = recent)))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("Backdated", System.currentTimeMillis() - 120_000, emptySet())
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        assertEquals(0, count("event_type='timer.effect.attempted'"))
        assertEquals(recent, SnapshotStore.load(context)?.timeFenceRules?.single()?.lastFiredAtMs)
        assertTrue(vm.alertsCapsule.uiState.value.preFencePrompts.isEmpty())
    }

    @Test fun actualNowSilentElapsedCreationUndoCancelsCreationWithoutReopeningIt() {
        save(tags = listOf(Tag(1, "Silent", timedDurationMinutes = 1, notificationType = TimedTagNotificationType.NONE,
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("Silent elapsed", System.currentTimeMillis() - 120_000, setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val row = sessions().single()
        assertNotNull(row.endMs)
        assertEquals(0, count("event_type='timer.native.attempted'"))
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.started")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertTrue(sessions().isEmpty())
        assertEquals(1, sql.query("SELECT count(*) FROM sessions WHERE id=? AND deleted_at_ms IS NOT NULL", arrayOf(row.id)).use { it.moveToFirst(); it.getInt(0) })
    }

    @Test fun actualRunningDeletionCancelsAlarmAndUndoRestoresSameTimerWithoutStopAlerts() {
        save(listOf(TimeFenceRule(10, "Stop only", TimeFenceTrigger.ON_STOP, scope = TimeFenceScope.ONE_TIME,
            matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.createNewSession("Delete me", System.currentTimeMillis(), setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val original = sessions().single()
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val deadline = alarm.nextAlarmClock?.triggerTime
        assertNotNull(deadline)
        vm.sessionOwnerCapsule.deleteChronologySession(original.id)
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertTrue(sessions().isEmpty())
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertNull(alarm.nextAlarmClock)
        assertEquals(0, count("event_type='timer.effect.attempted'"))
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.deleted")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals(original, sessions().single())
        assertEquals(original, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single())
        assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
        assertTrue(vm.alertsCapsule.uiState.value.preFencePrompts.isEmpty())
        assertTrue(SnapshotStore.load(context)!!.timeFenceRules.single().isEnabled)
    }

    @Test fun actualRandomMetadataAndDeletionUndoKeepTheirOverrideAndRunState() {
        val start = System.currentTimeMillis()
        val id = SessionRepository(context).insertSession("", start, null, emptySet(), expectedEndMsOverride = start + 1_200_000)
        RandomTimerStore.saveRun(context, id, 20)
        vm.reloadFromSnapshot(context)
        vm.nowCapsule.updateSession(id, "Random named", setOf(1))
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        assertEquals(start + 1_200_000, sessions().single().expectedEndMs)
        assertEquals(setOf(1L), sessions().single().tagIds)
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // This host fixture lacks exact-alarm permission: the existing platform
        // fallback uses AlarmClock, but must still retain the random deadline.
        assertEquals(start + 1_200_000, alarm.nextAlarmClock?.triggerTime)
        assertTrue(TimerHistoryUndo.available(sql, ownerTransaction("timer.session.edited")))
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.edited")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals("", sessions().single().title)
        assertTrue(sessions().single().tagIds.isEmpty())
        vm.nowCapsule.deleteSession(id)
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() }
        assertTrue(TimerHistoryUndo.available(sql, ownerTransaction("timer.session.deleted")))
        assertTrue(await { TimerHistoryUndo.undo(context, database, ownerTransaction("timer.session.deleted")) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertEquals(id, sessions().single().id)
        assertEquals(start + 1_200_000, sessions().single().expectedEndMs)
        assertEquals(20, RandomTimerStore.targetMinutes(context, id))
    }

    @Test fun actualNowRandomCreationCallbackAndUndoUseTheCommittedRunAndSameOpenViewModel() {
        var created: SessionUi? = null
        vm.nowCapsule.createRandomTimer(1, System.currentTimeMillis()) { created = it }
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() && created != null }
        val original = requireNotNull(created)
        assertEquals(original, sessions().single())
        assertEquals(original.startMs + 60_000, original.expectedEndMs)
        assertEquals(1, RandomTimerStore.targetMinutes(context, original.id))
        assertEquals(original, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single())
        val transaction = ownerTransaction("timer.session.started")
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(await { TimerHistoryUndo.undo(context, database, transaction) })
        vm.refreshAfterSessionTransitionUndo(context)
        assertTrue(sessions().isEmpty())
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertFalse(RandomTimerStore.isRandomSession(context, original.id))
        var next: SessionUi? = null
        vm.nowCapsule.createRandomTimer(1, original.startMs + 1) { next = it }
        waitFor { count("event_type='timer.transition.completed'") == 2 && coordinator.isWriteReady() && next != null }
        assertNotEquals(original.id, next?.id)
    }

    @Test fun actualNowOverdueRandomCreationReturnsClosedRowAndUnansweredResultWithNoFalseUndo() {
        var created: SessionUi? = null
        val start = System.currentTimeMillis() - 120_000
        vm.nowCapsule.createRandomTimer(1, start) { created = it }
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() && created != null }
        val row = requireNotNull(created)
        assertEquals(start + 60_000, row.endMs)
        assertEquals(row, RandomTimerStore.unansweredCompletedSession(context, sessions()))
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
        assertEquals(1, count("event_type='timer.native.requested'"))
        assertFalse(TimerHistoryUndo.available(sql, ownerTransaction("timer.session.started")))
    }
    @Test fun actualChainControllerStartAndUndoUseOneOwnerAndReloadTheSameViewModel() {
        save(chains = listOf(TaskChain(7, "Chain", listOf(TaskChainStep("First", tagIds = setOf(1))))))
        vm.reloadFromSnapshot(context)
        vm.chainsCapsule.startChain(7)
        waitFor { count("event_type='timer.transition.completed'") == 1 && coordinator.isWriteReady() }
        val first = sessions().single()
        assertEquals("First", first.title)
        assertEquals(setOf(1L), first.tagIds)
        assertEquals(first.startMs + 600_000, first.expectedEndMs)
        assertEquals(ActiveChainRun(7, 0, first.id), vm.chainsCapsule.snapshot().activeChainRun)
        val transaction = ownerTransaction("timer.session.started")
        assertTrue(TimerHistoryUndo.available(sql, transaction))
        assertTrue(await { TimerHistoryUndo.undo(context, database, transaction) })
        vm.refreshAfterSessionTransitionUndo(context)
        waitFor { coordinator.isWriteReady() && vm.chainsCapsule.snapshot().activeChainRun == null }
        assertTrue(sessions().isEmpty())
        assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
    }

}
