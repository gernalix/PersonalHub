package com.gernalix.personalhub

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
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
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh, owned QA20 emulator only. Actual session controller, prompts and native alarms. */
@OptIn(CapsuleWriteApi::class)
class TimerSessionCommandDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun startAndChainAdvancingStopCommitBeforeNativeAlarmsAndKeepTheirPromptsVisible() {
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
        val rules = listOf(TimeFenceRule(10, "Synthetic start alert", TimeFenceTrigger.ON_START,
            scope = TimeFenceScope.ALWAYS, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet()),
            TimeFenceRule(11, "Synthetic stop alert", TimeFenceTrigger.ON_STOP,
                scope = TimeFenceScope.ALWAYS, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet()))
        val now = System.currentTimeMillis()
        fun seed(run: ActiveChainRun?) = SnapshotStore.save(context, tasks = emptyList(),
            tags = listOf(Tag(1, "Synthetic timed tag", timedDurationMinutes = 10,
                notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = now, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
            chains = listOf(chain), activeChainRun = run,
            timeFenceRules = SnapshotStore.load(context)?.timeFenceRules?.takeIf { it.isNotEmpty() } ?: rules)
        seed(null)
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(
            Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator")
                .apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            fun completions() = sql.query("SELECT count(*) FROM mutation_events WHERE event_type='timer.transition.completed'")
                .use { check(it.moveToFirst()); it.getInt(0) }
            compose.waitUntil(20_000) { ready() }
            var callbackId: Long? = null
            scenario.onActivity { vm.nowCapsule.createNewSession("First", now, setOf(1)) { callbackId = it.id } }
            compose.waitUntil(15_000) { ready() && completions() == 1 && callbackId != null && vm.alertsCapsule.uiState.value.preFencePrompts.size == 1 }
            val first = core.readAllSessions().single()
            assertEquals(first.id, callbackId)
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == first.startMs + 600_000 }
            assertEquals(first.startMs + 600_000, alarm.nextAlarmClock?.triggerTime)
            compose.onNodeWithText("Synthetic start alert").assertIsDisplayed()
            scenario.onActivity { vm.alertsCapsule.dismissPreFencePrompt() }
            seed(ActiveChainRun(7, 0, first.id))
            scenario.onActivity { vm.reloadFromSnapshot(context) }
            compose.waitUntil(15_000) { ready() && vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId == first.id }
            scenario.onActivity { vm.nowCapsule.updateSessionTimes(first.id, first.startMs, System.currentTimeMillis()) }
            compose.waitUntil(15_000) { ready() && completions() == 2 && vm.alertsCapsule.uiState.value.preFencePrompts.size == 2 }
            val closed = requireNotNull(core.readSessionById(first.id))
            val next = core.readRunningSessions().single()
            assertNotNull(closed.endMs)
            assertEquals(1, vm.chainsCapsule.snapshot().activeChainRun?.stepIndex)
            assertEquals(next.id, vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId)
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == next.startMs + 600_000 }
            assertEquals(next.startMs + 600_000, alarm.nextAlarmClock?.triggerTime)
            assertEquals(setOf("Synthetic start alert", "Synthetic stop alert"), vm.alertsCapsule.uiState.value.preFencePrompts.map { it.message }.toSet())
            val transaction = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_session_transition' AND event_type='timer.session.stopped'")
                .use { check(it.moveToFirst()); it.getString(0) }
            val events = MutationEventStore.byTransaction(sql, transaction)
            assertEquals(1, events.count { it.eventType == "timer.session.stopped" && it.actorType == "user" })
            assertEquals(2, events.count { it.eventType == "timer.effect.dispatched" })
            assertEquals(1, events.count { it.eventType == "timer.transition.completed" })
            assertFalse(TimerHistoryUndo.available(sql, transaction))
            File(context.filesDir, "timer-session-command-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("actual_session_controller", true).put("actual_now_boundary", true).put("native_timed_alarm_reconciled", true)
                .put("chain_advanced_in_owner_group", true).put("prompts_survive_ready", true)
                .put("dispatch_receipts", 3).put("start_stop_undo_not_claimed", true).toString())
        } finally { scenario.close() }
    }
}
