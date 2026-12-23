package com.gernalix.personalhub

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.multitimetracker.MainActivity
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.R
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.UiPrefsStore
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.Rule
import org.junit.Test

class TimerInteractionLatencyPixelTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun oneTapStartsEditsAndStopsWithSmallAndLargeHistory() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName in setOf("com.gernalix.personalhub.qa9526", "com.gernalix.personalhub.qa9626"))
        check(Build.MANUFACTURER.equals("Google", true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")

        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        fun singleLong(sql: String, vararg args: Any): Long =
            db.query(sql, args).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        check(singleLong("SELECT count(*) FROM sessions") == 0L)
        val now = System.currentTimeMillis()
        val tags = listOf(
            Tag(1, "QA history A", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null),
            Tag(2, "QA history B", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null),
        )
        SnapshotStore.save(
            context, tasks = emptyList(), tags = tags, closedSessions = emptyList(),
            tagSessions = emptyList(), installAtMs = now, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
        )
        UiPrefsStore.setIgnoreShortSessions(context, false)

        fun seed(from: Int, through: Int) {
            val epoch = now - 30L * 86_400_000
            db.beginTransaction()
            try {
                db.execSQL(
                    """WITH RECURSIVE ids(n) AS (SELECT ? UNION ALL SELECT n+1 FROM ids WHERE n<?)
                       INSERT INTO sessions (id,title,start_ms,end_ms,created_at_ms,updated_at_ms,canonical_id)
                       SELECT n,'QA archive',?+n*60000,?+n*60000+30000,?,?,printf('f0000000-0000-4000-8000-%012x',n) FROM ids""",
                    arrayOf(from.toLong(), through.toLong(), epoch, epoch, epoch, epoch),
                )
                db.execSQL("INSERT INTO session_tags(session_id,tag_id) SELECT id,1+id%2 FROM sessions WHERE id BETWEEN ? AND ?", arrayOf(from, through))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        fun found(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        fun tap(matcher: SemanticsMatcher) = compose.onNode(matcher).performTouchInput { click() }
        fun waitFor(matcher: SemanticsMatcher) = compose.waitUntil(30_000) { found(matcher) }
        val saveLabel = context.getString(R.string.salva)
        val save = hasContentDescription(saveLabel)
        val device = UiDevice.getInstance(instrumentation)
        fun tapSave() {
            // The editor is a separate full-screen dialog window. Let UIAutomator
            // resolve the actual display bounds instead of using the Compose root offset.
            val button = device.wait(Until.findObject(By.desc(saveLabel)), 5_000L)
                ?: error("Save icon is not visible to Android")
            check(button.isEnabled) { "Save icon is disabled before the tap" }
            button.click()
        }
        val add = hasTestTag("new-session-action")
        val editor = hasTestTag("timer-session-editor")
        val titleField = hasSetTextAction() and hasText(context.getString(R.string.titolo_opzionale))
        fun measure(history: Int, trial: Int, action: String, run: () -> Unit) {
            val start = SystemClock.elapsedRealtimeNanos()
            try {
                run()
                val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "\nPH_TIMER_METRIC $history $trial $action $ms\n")
                })
            } catch (error: Throwable) {
                val diagnostics = runCatching {
                    "runningRows=${singleLong("SELECT count(*) FROM sessions WHERE end_ms IS NULL")}, " +
                        "editorVisible=${found(editor)}, saveVisible=${found(save)}"
                }.getOrDefault("semantic diagnostics unavailable")
                throw AssertionError("Timer $action after one tap (history=$history, trial=$trial, $diagnostics)", error)
            }
        }

        fun exercise(history: Int) {
            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
                lateinit var vm: MainViewModel
                scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
                val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator")
                    .apply { isAccessible = true }.invoke(vm)
                val isReady = coordinator.javaClass.getDeclaredMethod("isWriteReady")
                fun waitForWrites() = compose.waitUntil(30_000) { isReady.invoke(coordinator) == true }

                waitForWrites()
                waitFor(add)
                repeat(4) { trial ->
                    val title = "QA interaction $history/$trial"
                    val changed = "$title edited"
                    tap(add)
                    waitFor(editor)
                    compose.onNode(titleField).performTextReplacement(title)
                    measure(history, trial, "start") {
                        tapSave()
                        compose.waitUntil(30_000) { !found(editor) && found(hasText(title)) }
                    }
                    waitForWrites()
                    val id = singleLong("SELECT id FROM sessions WHERE title=? AND end_ms IS NULL", title)
                    check(id > 0L)
                    measure(history, trial, "open_editor") {
                        tap(hasTestTag("edit_session_$id"))
                        waitFor(editor)
                    }
                    compose.onNode(hasSetTextAction() and hasText(title)).performTextReplacement(changed)
                    measure(history, trial, "save_edit") {
                        tapSave()
                        compose.waitUntil(30_000) { !found(editor) && found(hasText(changed)) }
                    }
                    waitForWrites()
                    measure(history, trial, "stop") {
                        tap(hasText(changed))
                        compose.waitUntil(30_000) { !found(hasTestTag("stop_session_$id")) }
                    }
                    waitForWrites()
                    check(singleLong("SELECT count(*) FROM sessions WHERE id=? AND title=? AND end_ms>=start_ms", id, changed) == 1L)
                }
            }
        }

        seed(1, 32)
        exercise(32)
        // New sessions allocate IDs just above the first 32. Seed past those IDs.
        seed(32 + 4 + 1, 4096 + 4)
        exercise(4096)
        check(singleLong("SELECT count(*) FROM sessions WHERE title='QA archive'") == 4096L)
        check(singleLong("SELECT count(*) FROM sessions WHERE end_ms IS NULL") == 0L)
    }
}
