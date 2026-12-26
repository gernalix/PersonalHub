package com.gernalix.personalhub

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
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
import com.gernalix.personalhub.core.ui.HubFeedback
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh owned QA20 emulator only; actual Now commands and foreground Undo buttons. */
@OptIn(CapsuleWriteApi::class)
class TimerSessionMetadataUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun namingAndRetagUndoRestoreTheSameSessionAndDeadlineWhileRealEffectsStayIrreversible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        check(alarm.canScheduleExactAlarms())
        val tags = listOf(10, 20, 1, 1).mapIndexed { index, minutes -> Tag((index + 1).toLong(), "Synthetic $minutes minutes $index",
            timedDurationMinutes = minutes, notificationType = when (index) { 2 -> TimedTagNotificationType.NORMAL; 3 -> TimedTagNotificationType.NONE; else -> TimedTagNotificationType.ALARM },
            activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null) }
        fun seed(rules: List<TimeFenceRule> = emptyList()) = SnapshotStore.save(context, tasks = emptyList(), tags = tags,
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = 1, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(), timeFenceRules = rules)
        seed()
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        // Each edit commits once. A repeated notice for the same edit could
        // replace an Undo action between locating its button and clicking it.
        val offers = CopyOnWriteArrayList<String>()
        val outcomes = CopyOnWriteArrayList<String>()
        val observer = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            HubFeedback.events.collect { event ->
                if (event.undo != null) offers.add(event.message) else outcomes.add(event.message)
            }
        }
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            fun button(title: String) = hasTestTag("hub-feedback-undo") and
                hasAnyAncestor(hasTestTag("hub-feedback-toast") and hasAnyDescendant(hasText(title)))
            fun waitUndo(title: String) = compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                ready() && compose.onAllNodes(button(title)).fetchSemanticsNodes().size == 1
            }
            fun singleOffer(title: String) {
                check(offers.count { it == title } == 1) { "Repeated Timer Undo offer" }
            }
            fun clickUndo(title: String) {
                singleOffer(title)
                compose.onNode(button(title)).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
                compose.mainClock.autoAdvance = true
            }
            // Both the edit and reconciliation can replace the same alarm. Require
            // repeated matching Android observations, even with the Compose clock paused.
            fun awaitAlarm(deadline: Long?, timeoutMs: Long = 10_000) {
                var matchingSince: Long? = null
                var observed: Long? = null
                compose.waitUntil(timeoutMs) {
                    observed = alarm.nextAlarmClock?.triggerTime
                    val now = SystemClock.elapsedRealtime()
                    if (observed != deadline) matchingSince = null
                    else if (matchingSince == null) matchingSince = now
                    matchingSince?.let { now - it >= 250L } == true
                }
                assertEquals(deadline, observed)
            }
            fun verifyUndo(expected: SessionUi) {
                compose.waitUntil(30_000) { core.readSessionById(expected.id) == expected }
                compose.waitUntil(15_000) {
                    ready() && vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.singleOrNull() == expected
                }
                awaitAlarm(expected.expectedEndMs)
                assertEquals(expected, core.readSessionById(expected.id))
                assertEquals(expected, vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.single())
                compose.mainClock.autoAdvance = false
            }
            fun editedTransaction() = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_session_transition' AND event_type='timer.session.edited' ORDER BY rowid DESC LIMIT 1")
                .use { check(it.moveToFirst()); it.getString(0) }
            compose.waitUntil(20_000) { ready() }
            compose.mainClock.autoAdvance = false
            val firstId = AtomicLong(-1)
            scenario.onActivity { vm.nowCapsule.createNewSession("", System.currentTimeMillis(), emptySet()) { firstId.set(it.id) } }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && firstId.get() > 0 }
            val original = requireNotNull(core.readSessionById(firstId.get()))
            scenario.onActivity { vm.nowCapsule.updateSession(original.id, "Named", setOf(1)) }
            waitUndo("Updated session “Named”")
            assertEquals("", original.title)
            assertNull(original.expectedEndMs)
            awaitAlarm(original.startMs + 600_000)
            clickUndo("Updated session “Named”")
            verifyUndo(original)
            singleOffer("Updated session “Named”")
            scenario.onActivity { vm.nowCapsule.updateSession(original.id, "Renamed", setOf(1)) }
            waitUndo("Updated session “Renamed”")
            val beforeRetag = requireNotNull(core.readSessionById(original.id))
            assertEquals("Renamed", beforeRetag.title)
            assertEquals(original.startMs + 600_000, beforeRetag.expectedEndMs)
            awaitAlarm(beforeRetag.expectedEndMs)
            scenario.onActivity { vm.nowCapsule.updateSession(original.id, "Final", setOf(2)) }
            waitUndo("Updated session “Final”")
            awaitAlarm(original.startMs + 1_200_000)
            clickUndo("Updated session “Final”")
            verifyUndo(beforeRetag)
            singleOffer("Updated session “Renamed”")
            singleOffer("Updated session “Final”")
            seed(listOf(TimeFenceRule(10, "First naming alert", TimeFenceTrigger.ON_START,
                scope = TimeFenceScope.ONE_TIME, matchMode = TimeFenceMatchMode.OR, tagIds = emptySet())))
            scenario.onActivity { vm.reloadFromSnapshot(context) }
            val secondId = AtomicLong(-1)
            scenario.onActivity { vm.nowCapsule.createNewSession("", System.currentTimeMillis(), emptySet()) { secondId.set(it.id) } }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && secondId.get() > 0 }
            scenario.onActivity { vm.nowCapsule.updateSession(secondId.get(), "Alerted", emptySet()) }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                ready() && vm.alertsCapsule.uiState.value.preFencePrompts.singleOrNull()?.sessionId == secondId.get()
            }
            compose.onNodeWithText("First naming alert").assertIsDisplayed()
            assertFalse(TimerHistoryUndo.available(sql, editedTransaction()))
            scenario.onActivity { vm.alertsCapsule.dismissPreFencePrompt() }
            val past = System.currentTimeMillis() - 120_000
            scenario.onActivity { vm.nowCapsule.updateSessionTimes(original.id, past, null) }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); core.readSessionById(original.id)?.startMs == past }
            scenario.onActivity { vm.nowCapsule.updateSession(original.id, "Expired", setOf(3)) }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                ready() && core.readSessionById(original.id)?.endMs == past + 60_000 &&
                    sql.query("SELECT count(*) FROM mutation_events WHERE event_type='timer.native.requested'").use { it.moveToFirst(); it.getInt(0) == 1 }
            }
            val notifications = context.getSystemService(NotificationManager::class.java)
            compose.waitUntil(10_000) { notifications.activeNotifications.any { it.id == original.id.toInt() && it.notification.extras.getString(Notification.EXTRA_TITLE) == "Expired" } }
            assertFalse(TimerHistoryUndo.available(sql, editedTransaction()))
            sql.query("SELECT context_json FROM mutation_events WHERE event_type='timer.transition.completed' ORDER BY rowid DESC LIMIT 1").use {
                assertTrue(it.moveToFirst()); assertEquals("unconfirmed", JSONObject(it.getString(0)).getString("external_effects"))
            }
            val silentId = AtomicLong(-1)
            scenario.onActivity { vm.nowCapsule.createNewSession("Long silent", System.currentTimeMillis() - 120_000, setOf(1)) { silentId.set(it.id) } }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && silentId.get() > 0 }
            val beforeSilent = requireNotNull(core.readSessionById(silentId.get()))
            scenario.onActivity { vm.nowCapsule.updateSession(silentId.get(), "Silent expired", setOf(4)) }
            waitUndo("Completed timed session “Silent expired”")
            assertNotNull(core.readSessionById(silentId.get())?.endMs)
            assertTrue(notifications.activeNotifications.none { it.id == silentId.get().toInt() })
            val silentTransaction = editedTransaction()
            check(TimerHistoryUndo.available(sql, silentTransaction)) { "Silent inverse already unavailable" }
            val failed = context.getString(com.gernalix.personalhub.core.ui.R.string.feedback_undo_failed)
            clickUndo("Completed timed session “Silent expired”")
            compose.waitUntil(45_000) {
                singleOffer("Completed timed session “Silent expired”")
                check(failed !in outcomes) { "Timer inverse rejected" }
                core.readSessionById(silentId.get()) == beforeSilent
            }
            assertFalse(TimerHistoryUndo.available(sql, silentTransaction))
            awaitAlarm(beforeSilent.expectedEndMs, timeoutMs = 30_000)
            assertEquals(beforeSilent, core.readSessionById(silentId.get()))
            File(context.filesDir, "timer-session-metadata-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("foreground_metadata_undo_clicks", 3).put("first_naming_restored_blank_same_session", true)
                .put("retag_restored_original_tag_and_deadline", true).put("matched_start_prompt_visible_and_not_reversible", true)
                .put("expired_retag_closed_at_deadline", true).put("native_notification_observed", true)
                .put("notification_api_acknowledgement_still_unconfirmed", true).put("silent_expiry_undo_restored_longer_running_timer", true).toString())
        } finally {
            observer.cancel()
            compose.mainClock.autoAdvance = true
            scenario.close()
        }
    }
}
