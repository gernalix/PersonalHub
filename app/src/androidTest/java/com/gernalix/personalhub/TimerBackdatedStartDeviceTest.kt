package com.gernalix.personalhub

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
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
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh owned QA20 emulator only; no physical data or external alert consumer. */
@OptIn(CapsuleWriteApi::class)
class TimerBackdatedStartDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun elapsedCreationClosesBeforeCallbackAndOnlyKnownSilentCreationOffersUndo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val tags = listOf(TimedTagNotificationType.NORMAL, TimedTagNotificationType.NONE).mapIndexed { i, type ->
            Tag((i + 1).toLong(), "Synthetic minute $i", timedDurationMinutes = 1, notificationType = type,
                activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null)
        }
        SnapshotStore.save(context, tasks = emptyList(), tags = tags, closedSessions = emptyList(), tagSessions = emptyList(),
            installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var vm: MainViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
            fun ready() = coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true
            fun transaction() = sql.query("SELECT transaction_id FROM mutation_events WHERE actor_source='timer_session_transition' AND event_type='timer.session.started' ORDER BY rowid DESC LIMIT 1")
                .use { check(it.moveToFirst()); it.getString(0) }
            compose.waitUntil(20_000) { ready() }
            compose.mainClock.autoAdvance = false
            val normal = AtomicReference<SessionUi?>()
            val firstStart = System.currentTimeMillis() - 120_000
            scenario.onActivity { vm.nowCapsule.createNewSession("Elapsed normal", firstStart, setOf(1)) { normal.set(it) } }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && normal.get() != null }
            val first = requireNotNull(normal.get())
            assertEquals(firstStart + 60_000, first.endMs)
            assertEquals(first, core.readSessionById(first.id))
            assertTrue(vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty())
            val notifications = context.getSystemService(NotificationManager::class.java)
            compose.waitUntil(10_000) { notifications.activeNotifications.any { it.id == first.id.toInt() && it.notification.extras.getString(Notification.EXTRA_TITLE) == "Elapsed normal" } }
            assertFalse(TimerHistoryUndo.available(sql, transaction()))
            val silent = AtomicReference<SessionUi?>()
            val secondStart = System.currentTimeMillis() - 120_000
            scenario.onActivity { vm.nowCapsule.createNewSession("Elapsed silent", secondStart, setOf(2)) { silent.set(it) } }
            val undo = hasTestTag("hub-feedback-undo") and hasAnyAncestor(hasTestTag("hub-feedback-toast") and
                hasAnyDescendant(hasText("Completed timed session “Elapsed silent”")))
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                ready() && silent.get() != null && compose.onAllNodes(undo).fetchSemanticsNodes().size == 1
            }
            val second = requireNotNull(silent.get())
            assertEquals(secondStart + 60_000, second.endMs)
            assertTrue(notifications.activeNotifications.none { it.id == second.id.toInt() })
            compose.onNode(undo).performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                sql.query("SELECT deleted_at_ms FROM sessions WHERE id=?", arrayOf(second.id)).use { it.moveToFirst() && !it.isNull(0) } &&
                    vm.sessionOwnerCapsule.runtimeStateValue().chronologySessions.none { it.id == second.id } &&
                    vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty()
            }
            assertNull(context.getSystemService(AlarmManager::class.java).nextAlarmClock)
            sql.query("SELECT count(*) FROM mutation_events WHERE event_type='timer.native.requested'").use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
            File(context.filesDir, "timer-backdated-start-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("both_callbacks_received_already_closed_rows", true).put("normal_notification_observed_not_reversible", true)
                .put("silent_creation_foreground_undo_click", true).put("silent_creation_tombstone_without_reopen", true)
                .put("no_pending_alarm", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
