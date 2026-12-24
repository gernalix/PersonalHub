package com.gernalix.personalhub

import android.Manifest
import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.TimeFenceTimerReceiver
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.soldi.SoldiActivity
import kotlinx.coroutines.runBlocking
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.example.multitimetracker.model.SessionUi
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

/** Fresh owned QA20 emulator only; normal-alarm evidence, real Undo and result UI. */
@OptIn(CapsuleWriteApi::class)
class RandomTimerCreationUndoDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun tapQuestion(context: android.content.Context, notice: Notification, useAction: Boolean) {
        val click = if (useAction) notice.actions.single().actionIntent else notice.contentIntent
        assertTrue(click.isActivity)
        val options = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            .toBundle() else null
        click.send(context, 0, null, null, null, null, options)
    }

    @Test fun notificationAndAnswerActionOpenOnlyTheSelectedTimerOverAnUnsavedDraft() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        val core = DefaultSessionCore(context)
        check(core.readAllSessions().isEmpty())
        val notices = context.getSystemService(NotificationManager::class.java)
        val profile = DatabaseProfiles.activeProfileId(context)
        val now = System.currentTimeMillis()
        runBlocking {
            FinanceCapsule(PersonalHubDatabase.get(context)).saveAccount(
                FinanceAccount(id = "timer-draft", name = "QA timer draft", currency = "DKK"))
        }
        fun await(matcher: SemanticsMatcher): SemanticsNodeInteraction {
            compose.waitUntil(20_000) {
                compose.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            return compose.onNode(matcher)
        }
        fun posted(id: Long) = notices.activeNotifications.singleOrNull { it.id == id.toInt() &&
            it.notification.extras.getString(Notification.EXTRA_TITLE) ==
                context.getString(com.example.multitimetracker.R.string.random_timer_notification_title) }
        fun expire(minutes: Int, deadline: Long): Long {
            val id = core.insertSession("", deadline - minutes * 60_000L, null, emptySet(), deadline)
            RandomTimerStore.saveRun(context, id, minutes)
            context.sendBroadcast(Intent(context, TimeFenceTimerReceiver::class.java).apply {
                action = TimeFenceTimerReceiver.ACTION_FIRE_TIMED_SESSION
                putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profile)
                putExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, id)
            })
            compose.waitUntil(20_000) { posted(id) != null }
            assertEquals(deadline, core.readSessionById(id)?.endMs)
            return id
        }
        val minutes = hasSetTextAction() and hasText(context.getString(com.example.multitimetracker.R.string.random_timer_guess_minutes))
        val draft = hasSetTextAction() and hasText("Draft under Timer")
        val actual = context.getString(com.example.multitimetracker.R.string.random_timer_result, 1, "1.00")
        ActivityScenario.launch(SoldiActivity::class.java).use {
            await(hasClickAction() and hasText("+")).performClick()
            val title = hasSetTextAction() and hasText("Titolo")
            await(hasScrollToIndexAction()).performScrollToNode(title)
            await(title).performTextReplacement("Draft under Timer")
            val older = expire(1, now - 240_000)
            val newer = expire(2, now - 60_000)
            tapQuestion(context, requireNotNull(posted(older)).notification, useAction = false)
            await(minutes).assertIsDisplayed()
            compose.onNodeWithText(actual).assertDoesNotExist()
            compose.waitUntil(10_000) { compose.onAllNodes(minutes and isFocused()).fetchSemanticsNodes().size == 1 }
            compose.onNode(minutes).performTextInput("1")
            await(hasText(context.getString(com.example.multitimetracker.R.string.salva)) and isEnabled()).performClick()
            await(hasText(actual)).assertIsDisplayed()
            await(hasText(context.getString(com.example.multitimetracker.R.string.ok))).performClick()
            compose.waitUntil(15_000) { posted(older) == null }
            assertNull(RandomTimerStore.unansweredCompletedSession(context, listOf(requireNotNull(core.readSessionById(older)))))
            await(draft).assertIsDisplayed()
            tapQuestion(context, requireNotNull(posted(newer)).notification, useAction = true)
            await(minutes).assertIsDisplayed().performTextInput("8")
            await(hasText(context.getString(com.example.multitimetracker.R.string.annulla))).performClick()
            compose.waitUntil(15_000) { posted(newer) == null }
            assertEquals(newer, RandomTimerStore.unansweredCompletedSession(context, core.readAllSessions())?.id)
            await(draft).assertIsDisplayed()
            val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
            db.query("SELECT COUNT(*) FROM finance_transactions").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(0, rows.getInt(0))
            }
        }
    }

    @Test fun creationUndoCancelsActualAlarmAndExpiredCreationUsesTheRealGuessResultPrompt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        SnapshotStore.save(context, tasks = emptyList(), tags = emptyList(), closedSessions = emptyList(), tagSessions = emptyList(),
            installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList())
        UiPrefsStore.setIgnoreShortSessions(context, false)
        val core = DefaultSessionCore(context)
        fun pendingTimedAlarm(deadline: Long? = null): Boolean {
            val lines = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys alarm"))
                .bufferedReader().use { it.readLines() }
            return lines.indices.any { i -> lines[i].trimStart().startsWith("RTC_WAKEUP #") && lines[i].contains(context.packageName) &&
                (deadline == null || lines[i].contains("origWhen $deadline ")) &&
                lines.getOrNull(i + 1)?.contains("com.example.multitimetracker.ACTION_TIMED_SESSION") == true }
        }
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
            val first = AtomicReference<SessionUi?>()
            scenario.onActivity { vm.nowCapsule.createRandomTimer(1, System.currentTimeMillis()) { first.set(it) } }
            val title = "Started session “${context.getString(com.example.multitimetracker.R.string.random_timer_start)}”"
            val undo = hasTestTag("hub-feedback-undo") and hasAnyAncestor(hasTestTag("hub-feedback-toast") and hasAnyDescendant(hasText(title)))
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && first.get() != null && compose.onAllNodes(undo).fetchSemanticsNodes().size == 1 }
            val row = requireNotNull(first.get())
            assertEquals(1, RandomTimerStore.targetMinutes(context, row.id))
            assertTrue(pendingTimedAlarm(requireNotNull(row.expectedEndMs)))
            compose.onNode(undo).performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                core.readSessionById(row.id) == null && !RandomTimerStore.isRandomSession(context, row.id) &&
                    vm.sessionOwnerCapsule.runtimeStateValue().runningSessions.isEmpty()
            }
            assertFalse(pendingTimedAlarm())
            val expired = AtomicReference<SessionUi?>()
            val start = System.currentTimeMillis() - 180_000
            scenario.onActivity { vm.nowCapsule.createRandomTimer(1, start) { expired.set(it) } }
            compose.waitUntil(15_000) { compose.mainClock.advanceTimeByFrame(); ready() && expired.get() != null }
            val ended = requireNotNull(expired.get())
            assertEquals(start + 60_000, ended.endMs)
            val notifications = context.getSystemService(NotificationManager::class.java)
            compose.waitUntil(10_000) { notifications.activeNotifications.any { it.id == ended.id.toInt() &&
                it.notification.extras.getString(Notification.EXTRA_TITLE) == context.getString(com.example.multitimetracker.R.string.random_timer_notification_title) } }
            assertFalse(TimerHistoryUndo.available(sql, transaction()))
            val actual = context.getString(com.example.multitimetracker.R.string.random_timer_result, 1, "1.00")
            compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.random_timer_prompt_title)).assertIsDisplayed()
            compose.onNodeWithText(actual).assertDoesNotExist()
            val preferenceKey = LocalHistoryStore.byTransaction(sql, transaction()).single { it.table == "hub_preferences" }.afterKey!!
            fun latestRunChange() = sql.query("SELECT max(sequence) FROM hub_local_changes WHERE table_name='hub_preferences' AND (before_key=? OR after_key=?)", arrayOf(preferenceKey, preferenceKey))
                .use { it.moveToFirst(); it.getLong(0) }
            fun runJson() = sql.query("SELECT json FROM hub_preferences WHERE namespace='random_timer_runs'")
                .use { check(it.moveToFirst()); it.getString(0) }
            val beforeCancel = runJson()
            val beforeCancelSequence = latestRunChange()
            val guessField = hasSetTextAction() and hasText(context.getString(com.example.multitimetracker.R.string.random_timer_guess_minutes))
            compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.random_timer_prompt_title)).performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNode(guessField).assertIsFocused().performTextInput("9")
            compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.annulla)).performClick()
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText(context.getString(com.example.multitimetracker.R.string.random_timer_prompt_title)).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(beforeCancel, runJson())
            assertEquals(beforeCancelSequence, latestRunChange())
            assertEquals(ended, core.readSessionById(ended.id))
            assertEquals(ended, RandomTimerStore.unansweredCompletedSession(context, core.readAllSessions()))
            scenario.recreate()
            scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText(context.getString(com.example.multitimetracker.R.string.random_timer_start)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(guessField).assertDoesNotExist()
            assertEquals(beforeCancel, runJson())
            // Timer is already open and has remembered Cancel. An explicit tap must
            // still reach the exact question, without persisting a partial answer.
            compose.mainClock.autoAdvance = true
            val pending = notifications.activeNotifications.single { it.id == ended.id.toInt() }
            tapQuestion(context, pending.notification, useAction = false)
            compose.waitUntil(15_000) {
                compose.onAllNodes(guessField and isFocused()).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            compose.onNode(guessField).assertIsDisplayed()
            assertEquals("", compose.onNode(guessField).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            compose.onNode(guessField).performTextInput("3")
            compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.annulla)).performClick()
            compose.waitUntil(15_000) {
                notifications.activeNotifications.none { it.tag == pending.tag && it.id == pending.id } &&
                    compose.onAllNodesWithText(context.getString(com.example.multitimetracker.R.string.random_timer_start))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNode(guessField).assertDoesNotExist()
            assertEquals(beforeCancel, runJson())
            assertEquals(beforeCancelSequence, latestRunChange())
            assertEquals(ended, RandomTimerStore.unansweredCompletedSession(context, core.readAllSessions()))
            compose.mainClock.autoAdvance = false
            val another = AtomicReference<SessionUi?>()
            scenario.onActivity { vm.nowCapsule.createRandomTimer(1, start + 61_000) { another.set(it) } }
            compose.waitUntil(15_000) {
                compose.mainClock.advanceTimeByFrame()
                another.get() != null && compose.onAllNodes(guessField).fetchSemanticsNodes().size == 1
            }
            assertEquals("", compose.onNode(guessField).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            compose.onNode(hasSetTextAction() and hasText(context.getString(com.example.multitimetracker.R.string.random_timer_guess_minutes))).performTextInput("1")
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(hasText(context.getString(com.example.multitimetracker.R.string.salva)) and isEnabled()).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.salva)).performClick()
            compose.waitUntil(10_000) { compose.mainClock.advanceTimeByFrame(); compose.onAllNodesWithText(actual).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(actual).assertIsDisplayed()
            val beforeAnswer = latestRunChange()
            compose.onNodeWithText(context.getString(com.example.multitimetracker.R.string.ok)).performClick()
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                RandomTimerStore.unansweredCompletedSession(context, listOf(requireNotNull(another.get()))) == null &&
                    compose.onAllNodesWithText(context.getString(com.example.multitimetracker.R.string.random_timer_prompt_title)).fetchSemanticsNodes().isEmpty()
            }
            assertTrue(latestRunChange() > beforeAnswer)
            File(context.filesDir, "random-timer-create-proof.json").writeText(JSONObject().put("status", "PASS")
                .put("atomic_callback_has_row_and_target", true).put("actual_normal_alarm_observed_then_cancelled_by_foreground_undo", true)
                .put("undo_removed_only_created_run_and_tombstoned_session", true).put("overdue_callback_closed_and_notification_observed", true)
                .put("actual_guess_save_result_ok_flow", true).put("target_hidden_until_submission", true)
                .put("cancel_discarded_draft_without_namespace_or_journal_write", true)
                .put("recreated_screen_kept_dismissed_result_closed_and_new_run_opened_a_fresh_draft", true)
                .put("answer_recorded_in_existing_journal", true).toString())
        } finally { compose.mainClock.autoAdvance = true; scenario.close() }
    }
}
