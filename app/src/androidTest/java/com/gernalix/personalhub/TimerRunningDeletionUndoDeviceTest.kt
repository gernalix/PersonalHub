package com.gernalix.personalhub

import android.app.AlarmManager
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
import com.example.multitimetracker.model.*
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.UiPrefsStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh owned QA20 emulator only. No physical data or external alert consumer. */
@OptIn(CapsuleWriteApi::class)
class TimerRunningDeletionUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun actualNowDeletionAndForegroundUndoRestoreSameTimerChainAndNativeAlarm() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val alarm = context.getSystemService(AlarmManager::class.java)
        check(alarm.canScheduleExactAlarms())
        SnapshotStore.save(context, tasks = emptyList(), tags = listOf(Tag(1, "Synthetic ten minutes", timedDurationMinutes = 10,
            notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
            chains = listOf(TaskChain(7, "Synthetic chain", listOf(TaskChainStep("First"), TaskChainStep("Next")))),
            timeFenceRules = listOf(TimeFenceRule(10, "Must not appear", TimeFenceTrigger.ON_STOP,
                scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            compose.waitUntil(20_000) { ready() }
            compose.mainClock.autoAdvance = false
            val created = AtomicLong(-1)
            scenario.onActivity { vm.nowCapsule.createNewSession("Delete me", System.currentTimeMillis(), setOf(1)) { created.set(it.id) } }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && created.get() > 0 }
            val original = requireNotNull(core.readSessionById(created.get()))
            val deadline = requireNotNull(original.expectedEndMs)
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == deadline }
            assertEquals(deadline, requireNotNull(alarm.nextAlarmClock).triggerTime)
            val run = JSONObject().put("chainId", 7).put("stepIndex", 0).put("currentSessionId", original.id)
            sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.activeChainRun',json(?)) WHERE id=1", arrayOf(run.toString()))
            scenario.onActivity { vm.reloadFromSnapshot(context) }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId == original.id }
            scenario.onActivity { vm.nowCapsule.deleteSession(original.id) }
            val undo = hasTestTag("hub-feedback-undo") and hasAnyAncestor(hasTestTag("hub-feedback-toast") and
                hasAnyDescendant(hasText("Deleted session “Delete me”")))
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && compose.onAllNodes(undo).fetchSemanticsNodes().size == 1 }
            assertNull(core.readSessionById(original.id))
            assertNull(SnapshotStore.load(context)?.activeChainRun)
            assertNull(vm.chainsCapsule.snapshot().activeChainRun)
            compose.waitUntil(10_000) { alarm.nextAlarmClock == null }
            assertNull(alarm.nextAlarmClock)
            sql.query("SELECT count(*) FROM sessions").use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
            assertTrue(vm.alertsCapsule.uiState.value.preFencePrompts.isEmpty())
            compose.onNode(undo).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
            compose.mainClock.autoAdvance = true
            compose.waitUntil(30_000) { core.readSessionById(original.id) == original }
            compose.waitUntil(15_000) {
                ready() && vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull() == original &&
                    vm.chainsCapsule.snapshot().activeChainRun == ActiveChainRun(7, 0, original.id)
            }
            compose.waitUntil(15_000) { alarm.nextAlarmClock?.triggerTime == deadline }
            assertEquals(original, core.readSessionById(original.id))
            assertEquals(original, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single())
            assertEquals(ActiveChainRun(7, 0, original.id), vm.chainsCapsule.snapshot().activeChainRun)
            assertEquals(ActiveChainRun(7, 0, original.id), SnapshotStore.load(context)?.activeChainRun)
            assertEquals(deadline, requireNotNull(alarm.nextAlarmClock).triggerTime)
            sql.query("SELECT count(*) FROM mutation_events WHERE event_type='timer.effect.attempted'").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            assertTrue(SnapshotStore.load(context)!!.timeFenceRules.single().isEnabled)
            File(context.filesDir, "timer-running-deletion-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("actual_now_deletion_cancelled_native_alarm", true).put("chain_detached_without_next_session", true)
                .put("foreground_undo_restored_same_row_chain_deadline", true).put("no_stop_alert_or_rule_consumption", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
