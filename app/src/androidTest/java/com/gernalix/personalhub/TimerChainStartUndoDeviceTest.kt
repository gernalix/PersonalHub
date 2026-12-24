package com.gernalix.personalhub

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.example.multitimetracker.model.*
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.UiPrefsStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh owned QA20 emulator only. Real chain start, timed alarm and foreground Undo. */
@OptIn(CapsuleWriteApi::class)
class TimerChainStartUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun chainStartAndUndoRestorePreviousAssociationWithoutStoppingItsTimer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        check(alarm.canScheduleExactAlarms())
        val chain = TaskChain(7, "Synthetic chain", listOf(TaskChainStep("First", tagIds = setOf(1)), TaskChainStep("Previous")))
        fun seed(run: ActiveChainRun?) = SnapshotStore.save(context, tasks = emptyList(),
            tags = listOf(Tag(1, "Synthetic ten minutes", timedDurationMinutes = 10,
                notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(), chains = listOf(chain), activeChainRun = run)
        seed(null)
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        val previousId = core.insertSession("Previous", System.currentTimeMillis(), null, emptySet())
        val previous = requireNotNull(core.readSessionById(previousId))
        val oldRun = ActiveChainRun(7, 1, previousId)
        seed(oldRun)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            compose.waitUntil(20_000) { ready() && vm.chainsCapsule.snapshot().activeChainRun == oldRun }
            compose.mainClock.autoAdvance = false
            scenario.onActivity { vm.chainsCapsule.startChain(7) }
            val undo = hasTestTag("hub-feedback-undo") and hasAnyAncestor(hasTestTag("hub-feedback-toast") and hasAnyDescendant(hasText("Started session “First”")))
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                ready() && vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId != previousId &&
                    compose.onAllNodes(undo).fetchSemanticsNodes().size == 1
            }
            val newRun = requireNotNull(vm.chainsCapsule.snapshot().activeChainRun)
            val first = requireNotNull(core.readSessionById(newRun.currentSessionId))
            assertEquals(ActiveChainRun(7, 0, first.id), newRun)
            assertEquals("First", first.title)
            assertEquals(setOf(1L), first.tagIds)
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == requireNotNull(first.expectedEndMs) }
            assertEquals(first.expectedEndMs, alarm.nextAlarmClock?.triggerTime)
            assertNotNull(alarm.nextAlarmClock)
            assertEquals(previous, core.readSessionById(previousId))
            val transaction = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_session_transition' AND event_type='timer.session.started' ORDER BY rowid DESC LIMIT 1")
                .use { check(it.moveToFirst()); it.getString(0) }
            assertTrue(TimerHistoryUndo.available(sql, transaction))
            sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
            compose.onNode(undo).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
            compose.mainClock.autoAdvance = true
            compose.waitUntil(30_000) { core.readSessionById(first.id) == null }
            compose.waitUntil(15_000) {
                ready() && vm.chainsCapsule.snapshot().activeChainRun == oldRun &&
                    vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull() == previous
            }
            compose.waitUntil(15_000) { alarm.nextAlarmClock == null }
            assertEquals(oldRun, vm.chainsCapsule.snapshot().activeChainRun)
            assertEquals(previous, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single())
            assertEquals(previous, core.readSessionById(previousId))
            assertNull(core.readSessionById(first.id))
            assertEquals(oldRun, SnapshotStore.load(context)?.activeChainRun)
            assertEquals(123456L, SnapshotStore.load(context)?.appUsageMs)
            assertFalse(TimerHistoryUndo.available(sql, transaction))
            sql.query("SELECT count(*) FROM mutation_events WHERE event_type='timer.effect.attempted'").use { check(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            File(context.filesDir, "timer-chain-start-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("actual_chain_controller_started_first_step_and_association", true)
                .put("native_first_step_alarm_observed_and_cancelled_by_foreground_undo", true)
                .put("previous_running_timer_and_association_restored_in_same_view_model", true)
                .put("unrelated_committed_usage_preserved", true).put("repeat_undo_not_offered", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
