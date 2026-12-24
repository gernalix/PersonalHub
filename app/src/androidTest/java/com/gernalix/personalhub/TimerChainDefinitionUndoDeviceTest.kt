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
class TimerChainDefinitionUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun definitionCommandsAndForegroundUndoPreserveTheActiveTimerAndItsAlarm() {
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
        val previousId = core.insertSession("Previous", System.currentTimeMillis(), null, setOf(1))
        val previous = requireNotNull(core.readSessionById(previousId))
        val oldRun = ActiveChainRun(7, 1, previousId)
        seed(oldRun)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            val deadline = requireNotNull(previous.expectedEndMs)
            // Startup can publish the loaded chain before reconciling its running
            // tag and reloading the snapshot. Do not send an edit against that
            // intermediate revision or freeze the UI clock during this work.
            val sync = coordinator.javaClass.getDeclaredField("postLoadSyncJob").apply { isAccessible = true }
            val refresh = coordinator.javaClass.getDeclaredField("sessionsRefreshJob").apply { isAccessible = true }
            compose.waitUntil(20_000) {
                (sync.get(coordinator) as? kotlinx.coroutines.Job)?.isCompleted == true &&
                    (refresh.get(coordinator) as? kotlinx.coroutines.Job)?.isCompleted == true &&
                    ready() && vm.chainsCapsule.snapshot().activeChainRun == oldRun &&
                    alarm.nextAlarmClock?.triggerTime == deadline
            }
            compose.mainClock.autoAdvance = false
            fun waitFor(condition: () -> Boolean) = compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                ready() && condition() && alarm.nextAlarmClock?.triggerTime == deadline
            }
            fun button(title: String) = hasTestTag("hub-feedback-undo") and hasAnyAncestor(hasTestTag("hub-feedback-toast") and hasAnyDescendant(hasText(title)))
            fun undo(title: String) {
                waitFor { compose.onAllNodes(button(title)).fetchSemanticsNodes().size == 1 }
                compose.onNode(button(title)).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
            }
            scenario.onActivity {
                check(ready())
                vm.chainsCapsule.updateChain(7, "Renamed", chain.steps)
            }
            waitFor { vm.chainsCapsule.snapshot().chains.single().name == "Renamed" }
            undo("Updated chain “Renamed”")
            waitFor { vm.chainsCapsule.snapshot().chains.single().name == chain.name }
            assertEquals(previous, core.readSessionById(previousId))
            scenario.onActivity { vm.chainsCapsule.deleteChain(7) }
            waitFor { vm.chainsCapsule.snapshot().activeChainRun == null && vm.chainsCapsule.snapshot().chains.single().isDeleted }
            assertEquals(previous, core.readSessionById(previousId))
            assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
            sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.appUsageMs',123456) WHERE id=1")
            undo("Deleted chain “Synthetic chain”")
            waitFor { vm.chainsCapsule.snapshot().activeChainRun == oldRun && !vm.chainsCapsule.snapshot().chains.single().isDeleted }
            assertEquals(previous, core.readSessionById(previousId))
            assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
            assertEquals(123456L, SnapshotStore.load(context)?.appUsageMs)
            scenario.onActivity { vm.chainsCapsule.addChain("Draft") }
            waitFor { vm.chainsCapsule.snapshot().chains.size == 2 }
            val draftId = vm.chainsCapsule.snapshot().chains.single { it.name == "Draft" }.id
            undo("Created chain “Draft”")
            waitFor { vm.chainsCapsule.snapshot().chains.single { it.id == draftId }.isDeleted }
            scenario.onActivity { vm.chainsCapsule.restoreChain(draftId) }
            waitFor { !vm.chainsCapsule.snapshot().chains.single { it.id == draftId }.isDeleted }
            undo("Restored chain “Draft”")
            waitFor { vm.chainsCapsule.snapshot().chains.single { it.id == draftId }.isDeleted }
            scenario.onActivity { vm.chainsCapsule.purgeChain(draftId) }
            waitFor { vm.chainsCapsule.snapshot().chains.none { it.id == draftId } }
            val transaction = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_chain_definition' ORDER BY rowid DESC LIMIT 1")
                .use { check(it.moveToFirst()); it.getString(0) }
            assertFalse(TimerHistoryUndo.available(sql, transaction))
            assertEquals(oldRun, vm.chainsCapsule.snapshot().activeChainRun)
            assertEquals(previous, core.readSessionById(previousId))
            assertEquals(deadline, alarm.nextAlarmClock?.triggerTime)
            File(context.filesDir, "timer-chain-definition-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("actual_controller_create_update_delete_restore_and_foreground_undo", true)
                .put("deletion_undo_restored_active_association_without_touching_timer_or_alarm", true)
                .put("creation_undo_kept_deleted_identity", true).put("permanent_purge_has_no_undo", true)
                .put("unrelated_committed_usage_preserved", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
