package com.gernalix.personalhub

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.TimedTagNotificationType
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh owned emulator QA20 only; real controller, foreground Undo, runtime and alarm. */
@OptIn(CapsuleWriteApi::class)
class TimerRunningClockUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun actualClockEditUndoRestoresOpenRuntimeAndTheOriginalAlarmDeadline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.applicationContext is PersonalHubApplication)
        val database = PersonalHubDatabase.get(context)
        val sql = database.openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        check(alarm.canScheduleExactAlarms()) { "Grant exact alarms only to this fresh QA20 installation first" }
        val now = System.currentTimeMillis()
        val start = now - 60_000
        val movedStart = start + 30_000
        val title = "Synthetic running clock"
        SnapshotStore.save(context, tasks = emptyList(),
            tags = listOf(Tag(1, "Synthetic timed tag", timedDurationMinutes = 10,
                notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0,
                totalMs = 0, lastStartedAtMs = null)),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = now,
            appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())
        val core = DefaultSessionCore(context)
        val id = core.insertSession(title, start, null, setOf(1))
        val feedback = CopyOnWriteArrayList<String>()
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        instrumentation.runOnMainSync {
            observerScope.launch { com.gernalix.personalhub.core.ui.HubFeedback.events.collect { feedback += it.message } }
        }
        val expected = start + 600_000
        val movedExpected = movedStart + 600_000
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(
            Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var viewModel: MainViewModel
            scenario.onActivity { viewModel = ViewModelProvider(it)[MainViewModel::class.java] }
            fun runtime() = viewModel.sessionOwnerCapsule.runtimeStateValue().runningSessions.firstOrNull { it.id == id }
            compose.waitUntil(20_000) { runtime()?.startMs == start }
            // The session-only fast frame precedes authoritative snapshot readiness.
            // Observe the real command gate; do not bypass it or add a production test API.
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator")
                .apply { isAccessible = true }.invoke(viewModel)
            compose.waitUntil(20_000) {
                coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            }
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == expected }
            // Control only Compose animation time, not Android's real clock or AlarmManager.
            // Auto-idling otherwise advances the transient Snackbar past its lifetime.
            compose.mainClock.autoAdvance = false
            scenario.onActivity { viewModel.sessionOwnerCapsule.updateChronologySessionTimes(id, movedStart, null) }
            compose.waitUntil(15_000) { runtime()?.startMs == movedStart && runtime()?.expectedEndMs == movedExpected }
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == movedExpected }
            val transaction = sql.query("SELECT transaction_id FROM hub_local_changes WHERE table_name='sessions' AND source='timer_session_edit' ORDER BY sequence DESC LIMIT 1").use {
                check(it.moveToFirst()); it.getString(0)
            }
            assertTrue(TimerHistoryUndo.available(sql, transaction))
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(hasTestTag("hub-feedback-undo")).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasText("Updated session “$title”") and hasAnyAncestor(hasTestTag("hub-feedback-toast")))
                        .fetchSemanticsNodes().isNotEmpty()
            }
            val snapshot = sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) }
            val chainRevision = requireNotNull(SnapshotFieldRevisions.read(sql, "activeChainRun"))
            val rulesRevision = requireNotNull(SnapshotFieldRevisions.read(sql, "timeFenceRules"))
            // Invoke the foreground button's accessibility action. Its animated bounds
            // can otherwise move between locating the Snackbar and injecting a touch.
            compose.onNodeWithTag("hub-feedback-undo").performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                runtime()?.startMs == start && runtime()?.expectedEndMs == expected
            }
            compose.waitUntil(10_000) { alarm.nextAlarmClock?.triggerTime == expected }
            val restored = requireNotNull(core.readSessionById(id))
            assertEquals(start, restored.startMs)
            assertEquals(expected, restored.expectedEndMs)
            assertNull(restored.endMs)
            assertNull(runtime()?.endMs)
            assertEquals(snapshot, sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) })
            assertEquals(chainRevision, SnapshotFieldRevisions.read(sql, "activeChainRun"))
            assertEquals(rulesRevision, SnapshotFieldRevisions.read(sql, "timeFenceRules"))
            assertTrue(sql.query("SELECT 1 FROM hub_local_changes WHERE transaction_id=? AND reverted_by IS NULL", arrayOf(transaction))
                .use { !it.moveToFirst() })
            assertFalse(runBlocking { TimerHistoryUndo.undo(context, database, transaction) })
            File(context.filesDir, "timer-running-clock-proof.json").writeText(JSONObject()
                .put("status", "PASS").put("controller_edit", true).put("foreground_undo", true)
                .put("same_open_view_model_restored", true).put("database_running", true)
                .put("original_alarm_deadline_restored", true).put("snapshot_unchanged_during_undo", true)
                .put("snapshot_field_revisions_preserved_during_undo", true)
                .put("repeat_undo_rejected", true).toString())
        } finally {
            compose.mainClock.autoAdvance = true
            File(context.filesDir, "timer-running-clock-feedback.json").writeText(
                org.json.JSONArray(feedback.toList()).toString())
            observerScope.cancel()
            core.softDeleteSession(id) // Only the synthetic QA20 timer; cancels its future alarm.
            scenario.close()
        }
    }
}
