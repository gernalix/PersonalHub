package com.gernalix.personalhub

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.TimedTagNotificationType
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.UiPrefsStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh owned QA20 emulator only; real Undo, normal alarms and Cancel/Stop interaction. */
@OptIn(CapsuleWriteApi::class)
class RandomTimerLiveUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun metadataDeletionAndStopUndoRetainTheRandomRunAndCancelledResultCanReturn() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        check((context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms())
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val tag = Tag(1, "Synthetic ten minutes", timedDurationMinutes = 10,
            notificationType = TimedTagNotificationType.ALARM, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
        SnapshotStore.save(context, tasks = emptyList(), tags = listOf(tag), closedSessions = emptyList(), tagSessions = emptyList(),
            installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        fun pendingAlarm(deadline: Long? = null): Boolean {
            val lines = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys alarm"))
                .bufferedReader().use { it.readLines() }
            return lines.indices.any { i -> lines[i].trimStart().startsWith("RTC_WAKEUP #") && lines[i].contains(context.packageName) &&
                (deadline == null || lines[i].contains("origWhen $deadline ")) &&
                lines.getOrNull(i + 1)?.contains("com.example.multitimetracker.ACTION_TIMED_SESSION") == true }
        }
        fun runJson() = sql.query("SELECT json FROM hub_preferences WHERE namespace='random_timer_runs'")
            .use { check(it.moveToFirst()); it.getString(0) }
        fun runSequence() = sql.query("SELECT max(sequence) FROM hub_local_changes WHERE table_name='hub_preferences' AND (before_key='t72616E646F6D5F74696D65725F72756E73' OR after_key='t72616E646F6D5F74696D65725F72756E73')")
            .use { check(it.moveToFirst()); it.getLong(0) }
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            fun button(title: String) = hasTestTag("hub-feedback-undo") and
                hasAnyAncestor(hasTestTag("hub-feedback-toast") and hasAnyDescendant(hasText(title)))
            fun waitFor(condition: () -> Boolean) = compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && condition() }
            fun undo(title: String, expected: SessionUi) {
                waitFor { compose.onAllNodes(button(title)).fetchSemanticsNodes().size == 1 }
                compose.onNode(button(title)).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
                // Freeze time only while locating the transient button. The committed
                // inverse, the VM broadcast and AlarmManager arrive separately.
                compose.mainClock.autoAdvance = true
                try {
                    compose.waitUntil(20_000) { core.readSessionById(expected.id) == expected }
                    compose.waitUntil(15_000) {
                        ready() && vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull() == expected
                    }
                    compose.waitUntil(10_000) { pendingAlarm(requireNotNull(expected.expectedEndMs)) }
                    assertEquals(expected, core.readSessionById(expected.id))
                    assertEquals(expected, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single())
                } finally {
                    compose.mainClock.autoAdvance = false
                }
            }
            compose.waitUntil(20_000) { ready() }
            compose.mainClock.autoAdvance = false
            val created = AtomicReference<SessionUi?>()
            scenario.onActivity { vm.nowCapsule.createRandomTimer(1, System.currentTimeMillis()) { created.set(it) } }
            waitFor { created.get() != null }
            val original = requireNotNull(created.get())
            val deadline = requireNotNull(original.expectedEndMs)
            val namespace = runJson()
            val sequence = runSequence()
            assertTrue(pendingAlarm(deadline))
            fun unchangedRun() {
                assertEquals(namespace, runJson())
                assertEquals(sequence, runSequence())
                assertEquals(1, RandomTimerStore.targetMinutes(context, original.id))
            }
            scenario.onActivity { vm.nowCapsule.updateSession(original.id, "Random named", setOf(1)) }
            waitFor { vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull()?.title == "Random named" }
            undo("Updated session “Random named”", original)
            unchangedRun()
            scenario.onActivity { vm.nowCapsule.updateSession(original.id, "Random named", setOf(1)) }
            waitFor { core.readSessionById(original.id)?.title == "Random named" && compose.onAllNodes(button("Updated session “Random named”")).fetchSemanticsNodes().size == 1 }
            val named = requireNotNull(core.readSessionById(original.id))
            assertEquals(deadline, named.expectedEndMs)
            assertEquals(setOf(1L), named.tagIds)
            unchangedRun()
            scenario.onActivity { vm.nowCapsule.deleteSession(original.id) }
            waitFor { core.readSessionById(original.id) == null && !pendingAlarm() }
            unchangedRun()
            undo("Deleted session “Random named”", named)
            unchangedRun()
            val movedStart = original.startMs - 1000
            scenario.onActivity { vm.nowCapsule.updateSessionTimes(original.id, movedStart, null) }
            waitFor { vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull()?.startMs == movedStart && pendingAlarm(deadline - 1000) }
            assertNull((context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock)
            unchangedRun()
            val clockTransaction = sql.query("SELECT transaction_id FROM hub_local_changes WHERE table_name='sessions' AND source='timer_session_edit' ORDER BY sequence DESC LIMIT 1")
                .use { check(it.moveToFirst()); it.getString(0) }
            assertTrue(TimerHistoryUndo.available(sql, clockTransaction))
            val snapshotBeforeUndo = sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) }
            undo("Updated session “Random named”", named)
            assertNull((context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock)
            assertEquals(snapshotBeforeUndo, sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) })
            assertTrue(LocalHistoryStore.byTransaction(sql, clockTransaction).all { it.revertedBy != null })
            assertFalse(TimerHistoryUndo.available(sql, clockTransaction))
            unchangedRun()
            val prompt = context.getString(com.example.multitimetracker.R.string.random_timer_prompt_title)
            fun stopAndCancel(): SessionUi {
                scenario.onActivity { vm.nowCapsule.updateSessionTimes(original.id, original.startMs, System.currentTimeMillis()) }
                waitFor { core.readSessionById(original.id)?.endMs != null && compose.onAllNodesWithText(prompt).fetchSemanticsNodes().size == 1 }
                val ended = requireNotNull(core.readSessionById(original.id))
                compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.annulla)).performClick()
                waitFor { compose.onAllNodesWithText(prompt).fetchSemanticsNodes().isEmpty() }
                unchangedRun()
                assertFalse(pendingAlarm())
                return ended
            }
            val firstStop = stopAndCancel()
            undo("Stopped session “Random named”", named)
            unchangedRun()
            val secondStop = stopAndCancel()
            assertNotEquals(firstStop.endMs, secondStop.endMs)
            assertTrue(System.currentTimeMillis() < deadline)
            File(context.filesDir, "random-timer-live-undo-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("metadata_undo_restored_same_row_and_normal_alarm", true)
                .put("deletion_undo_restored_same_row_and_normal_alarm", true)
                .put("stop_undo_reopened_same_random_with_original_deadline", true)
                .put("clock_edit_and_undo_rescheduled_normal_alarm_despite_alarm_tag", true)
                .put("clock_undo_preserved_snapshot_and_marked_original_history", true)
                .put("tag_duration_did_not_replace_random_override", true)
                .put("namespace_and_journal_unchanged_by_commands_undo_and_cancel", true)
                .put("cancelled_result_returned_after_undo_and_second_stop", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
