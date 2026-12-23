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
import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.model.TimedTagNotificationType
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Owned fresh QA20 emulator only. Actual chain controller, foreground Undo and loaded VM. */
@OptIn(CapsuleWriteApi::class)
class TimerChainStopUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun chainStopAndForegroundUndoPreserveTheRunningTimerAlarmAndUnrelatedData() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.applicationContext is PersonalHubApplication)
        val database = PersonalHubDatabase.get(context)
        val sql = database.openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        check(alarm.canScheduleExactAlarms())
        val now = System.currentTimeMillis()
        val start = now - 60_000
        val deadline = start + 600_000
        val chain = TaskChain(7, "Synthetic chain", listOf(TaskChainStep("Synthetic step", tagIds = setOf(1))))
        fun seed(run: ActiveChainRun?) = SnapshotStore.save(context, tasks = emptyList(),
            tags = listOf(Tag(1, "Synthetic timed tag", timedDurationMinutes = 10,
                notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = now, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
            chains = listOf(chain), activeChainRun = run)
        seed(null)
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Synthetic chain timer", start, null, setOf(1))
        val run = ActiveChainRun(7, 0, id)
        seed(run)
        val originalSession = requireNotNull(core.readSessionById(id))
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(
            Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator")
                .apply { isAccessible = true }.invoke(vm)
            compose.waitUntil(20_000) {
                coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true &&
                    vm.chainsCapsule.snapshot().activeChainRun == run && alarm.nextAlarmClock?.triggerTime == deadline
            }
            compose.mainClock.autoAdvance = false
            scenario.onActivity { vm.chainsCapsule.stopChainRun() }
            compose.waitUntil(15_000) { vm.chainsCapsule.snapshot().activeChainRun == null }
            assertEquals(originalSession, core.readSessionById(id))
            assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
            val transaction = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_chain_stop' ORDER BY rowid DESC LIMIT 1").use {
                check(it.moveToFirst()); it.getString(0)
            }
            assertTrue(TimerHistoryUndo.available(sql, transaction))
            // A separate committed owner change must survive the field-specific inverse.
            sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(hasText("Stopped chain “Synthetic chain”") and hasAnyAncestor(hasTestTag("hub-feedback-toast")))
                    .fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasTestTag("hub-feedback-undo")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("hub-feedback-undo").performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                vm.chainsCapsule.snapshot().activeChainRun == run && vm.state.value.appUsageMs == 123456L
            }
            assertEquals(originalSession, core.readSessionById(id))
            assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
            assertEquals(run, SnapshotStore.load(context)?.activeChainRun)
            assertEquals(123456L, SnapshotStore.load(context)?.appUsageMs)
            assertFalse(TimerHistoryUndo.available(sql, transaction))
            File(context.filesDir, "timer-chain-stop-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("real_chain_stop_controller", true).put("foreground_undo", true)
                .put("same_open_view_model_restored", true).put("running_session_unchanged", true)
                .put("original_alarm_unchanged", true).put("unrelated_committed_usage_preserved", true)
                .put("repeat_undo_not_offered", true).toString())
        } finally {
            compose.mainClock.autoAdvance = true
            core.softDeleteSession(id)
            scenario.close()
        }
    }
}
