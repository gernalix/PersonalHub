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

/** Fresh owned QA20 emulator only; clicks the real foreground Undo action. */
@OptIn(CapsuleWriteApi::class)
class TimerSessionUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun foregroundUndoCancelsStartAndRestoresStoppedChainSessionAndOriginalAlarm() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        check(alarm.canScheduleExactAlarms())
        val chain = TaskChain(7, "Synthetic chain", listOf(TaskChainStep("First", tagIds = setOf(1)), TaskChainStep("Next", tagIds = setOf(1))))
        fun seed(run: ActiveChainRun?) = SnapshotStore.save(context, tasks = emptyList(),
            tags = listOf(Tag(1, "Synthetic timed tag", timedDurationMinutes = 10,
                notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(), chains = listOf(chain), activeChainRun = run)
        seed(null)
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            fun undoButton(title: String) = hasTestTag("hub-feedback-undo") and
                hasAnyAncestor(hasTestTag("hub-feedback-toast") and hasAnyDescendant(hasText(title)))
            fun waitUndo(title: String) = compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(hasText(title) and hasAnyAncestor(hasTestTag("hub-feedback-toast"))).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(undoButton(title)).fetchSemanticsNodes().size == 1
            }
            fun clickUndo(title: String) {
                compose.onNode(undoButton(title)).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
                // Only freeze the clock to keep the transient action available. After
                // the click the transaction, runtime and system alarm settle separately.
                compose.mainClock.autoAdvance = true
            }
            compose.waitUntil(20_000) { ready() }
            compose.mainClock.autoAdvance = false
            scenario.onActivity { vm.nowCapsule.createNewSession("Temporary", System.currentTimeMillis(), setOf(1)) }
            waitUndo("Started session “Temporary”")
            val temporary = core.readRunningSessions().single()
            val initialDeadline = requireNotNull(temporary.expectedEndMs)
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == initialDeadline }
            assertEquals(initialDeadline, requireNotNull(alarm.nextAlarmClock).triggerTime)
            clickUndo("Started session “Temporary”")
            compose.waitUntil(30_000) { core.readSessionById(temporary.id) == null }
            compose.waitUntil(15_000) { ready() && vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty() }
            compose.waitUntil(15_000) { alarm.nextAlarmClock == null }
            assertTrue(core.readRunningSessions().isEmpty())
            assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
            assertNull(alarm.nextAlarmClock)
            sql.query("SELECT deleted_at_ms FROM sessions WHERE id=?", arrayOf(temporary.id)).use { assertTrue(it.moveToFirst()); assertFalse(it.isNull(0)) }
            compose.mainClock.autoAdvance = false
            scenario.onActivity { vm.nowCapsule.createNewSession("First", System.currentTimeMillis(), setOf(1)) }
            waitUndo("Started session “First”")
            val original = core.readRunningSessions().single()
            val deadline = requireNotNull(original.expectedEndMs)
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == deadline }
            assertEquals(deadline, requireNotNull(alarm.nextAlarmClock).triggerTime)
            seed(ActiveChainRun(7, 0, original.id))
            scenario.onActivity { vm.reloadFromSnapshot(context) }
            compose.waitUntil(15_000) { ready() && vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId == original.id }
            scenario.onActivity { vm.nowCapsule.updateSessionTimes(original.id, original.startMs, System.currentTimeMillis()) }
            waitUndo("Stopped session “First”")
            val next = core.readRunningSessions().single()
            assertNotEquals(original.id, next.id)
            assertEquals(next.id, vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId)
            clickUndo("Stopped session “First”")
            compose.waitUntil(30_000) { core.readSessionById(next.id) == null && core.readSessionById(original.id) == original }
            compose.waitUntil(15_000) {
                ready() && vm.chainsCapsule.snapshot().activeChainRun == ActiveChainRun(7, 0, original.id) &&
                    vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull()?.id == original.id
            }
            compose.waitUntil(15_000) { alarm.nextAlarmClock?.triggerTime == deadline }
            assertEquals(ActiveChainRun(7, 0, original.id), vm.chainsCapsule.snapshot().activeChainRun)
            assertEquals(original.id, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single().id)
            assertEquals(deadline, requireNotNull(alarm.nextAlarmClock).triggerTime)
            assertEquals(original, core.readSessionById(original.id))
            assertNull(core.readSessionById(next.id))
            val transaction = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_session_transition' AND event_type='timer.session.stopped'").use { check(it.moveToFirst()); it.getString(0) }
            assertFalse(TimerHistoryUndo.available(sql, transaction))
            sql.query("SELECT count(*) FROM mutation_events WHERE event_type='timer.undo.completed'").use { assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0)) }
            File(context.filesDir, "timer-session-undo-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("foreground_undo_clicks", 2).put("start_alarm_cancelled", true).put("start_tombstone_preserved", true)
                .put("chain_and_same_viewmodel_restored", true).put("original_alarm_restored", true)
                .put("next_session_tombstoned", true).put("repeat_undo_not_available", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
