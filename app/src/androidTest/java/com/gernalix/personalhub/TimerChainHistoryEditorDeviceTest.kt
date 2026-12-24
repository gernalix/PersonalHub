package com.gernalix.personalhub

import android.content.Intent
import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Actual chain-stop History row body → ordinary editor; fresh emulator QA20 only. */
@OptIn(CapsuleWriteApi::class)
class TimerChainHistoryEditorDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun historyBodyOpensTheChainEditorCancelIsLocalAndReopeningLoadsTheSavedChain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.applicationContext is PersonalHubApplication)
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val chain = TaskChain(7, "Synthetic chain editor", listOf(TaskChainStep("Keep this step", "https://example.invalid/step")))
        val now = System.currentTimeMillis()
        fun seed(active: ActiveChainRun?) = SnapshotStore.save(context, tasks = emptyList(), tags = emptyList(),
            closedSessions = emptyList(), tagSessions = emptyList(), installAtMs = now, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
            chains = listOf(chain), activeChainRun = active)
        seed(null)
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Synthetic editor timer", now - 60_000, null, emptySet())
        seed(ActiveChainRun(7, 0, id))
        fun currentChain(): JSONObject = sql.query("SELECT json FROM snapshot WHERE id=1").use {
            check(it.moveToFirst()); JSONObject(it.getString(0)).getJSONArray("chains").getJSONObject(0)
        }
        fun awaitTag(tag: String) = compose.waitUntil(20_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        fun click(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
        fun editName(value: String) {
            val field = compose.onNodeWithTag("timer-chain-name")
            // Exercise the real field's SetText handler. A separate focus request
            // would start an asynchronous keyboard session just before the dialog
            // closes, racing Android's transfer of focus back to Timer.
            field.performSemanticsAction(SemanticsActions.SetText) {
                check(it(androidx.compose.ui.text.AnnotatedString(value)))
            }
            field.assertTextContains(value)
        }
        fun windowFailure(state: String, timeout: ComposeTimeoutException): Nothing {
            val device = androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
            // Expose only categories. Never print window titles or the Android dump.
            val focus = device.executeShellCommand("dumpsys window displays")
                .lineSequence().firstOrNull { "mCurrentFocus=" in it }.orEmpty()
            val owner = when {
                "Application Not Responding" in focus || "Not Responding" in focus -> "stall"
                "App Error" in focus -> "crash"
                "permissioncontroller" in focus -> "permission"
                "systemui" in focus || "NotificationShade" in focus -> "system"
                "launcher" in focus -> "launcher"
                context.packageName in focus -> "app"
                focus.isBlank() || "mCurrentFocus=null" in focus -> "none"
                else -> "other"
            }
            val dialogs = compose.onAllNodes(isDialog()).fetchSemanticsNodes(atLeastOneRootRequired = false).size
            throw AssertionError("Chain window wait=$state owner=$owner dialogs=$dialogs", timeout)
        }
        // Compose publishes semantics before Android grants focus to a newly
        // attached dialog. Wait for the actual editor before editing or closing it.
        fun awaitEditorWindow() {
            var state = "missing"
            try {
                compose.waitUntil(20_000) {
                    val node = compose.onAllNodesWithTag("timer-chain-editor")
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).singleOrNull() ?: return@waitUntil false
                    instrumentation.runOnMainSync {
                        val view = (node.root as? ViewRootForTest)?.view
                        state = when {
                            view == null || !view.isShown -> "detached"
                            !view.hasWindowFocus() -> "dialog"
                            else -> "ready"
                        }
                    }
                    state == "ready"
                }
            } catch (timeout: ComposeTimeoutException) {
                windowFailure(state, timeout)
            }
        }
        fun returnToHistory() {
            var state = "editor"
            var hidingIme = false
            try {
                compose.waitUntil(15_000) {
                    if (compose.onAllNodesWithTag("timer-chain-editor")
                            .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()) return@waitUntil false
                    instrumentation.runOnMainSync {
                        val timer = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                            .filterIsInstance<com.example.multitimetracker.MainActivity>().singleOrNull()
                        val view = timer?.window?.decorView
                        val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                        state = when {
                            timer == null || view == null -> "activity"
                            !view.hasWindowFocus() -> "focus"
                            androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(ime) == true -> {
                                if (!hidingIme) androidx.core.view.WindowCompat.getInsetsController(timer.window, view).hide(ime)
                                hidingIme = true
                                "ime"
                            }
                            else -> "ready"
                        }
                    }
                    state == "ready"
                }
            } catch (timeout: ComposeTimeoutException) {
                windowFailure(state, timeout)
            }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        }
        try {
            ActivityScenario.launch<com.example.multitimetracker.MainActivity>(Intent(context, com.example.multitimetracker.MainActivity::class.java)).use { scenario ->
                lateinit var vm: MainViewModel
                scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
                val coordinator = MainViewModel::class.java.getDeclaredMethod("getSnapshotCoordinator").apply { isAccessible = true }.invoke(vm)
                compose.waitUntil(20_000) {
                    coordinator.javaClass.getDeclaredMethod("isWriteReady").invoke(coordinator) == true &&
                        vm.chainsCapsule.snapshot().activeChainRun?.currentSessionId == id
                }
                scenario.onActivity { vm.chainsCapsule.stopChainRun() }
                compose.waitUntil(15_000) { vm.chainsCapsule.snapshot().activeChainRun == null }
            }
            val event = sql.query("SELECT event_id,transaction_id FROM mutation_events WHERE actor_source='timer_chain_stop' ORDER BY rowid DESC LIMIT 1").use {
                check(it.moveToFirst()); it.getString(0) to it.getString(1)
            }
            val original = currentChain().toString()
            val originalRevision = SnapshotFieldRevisions.read(sql, "chains")
            val row = "history-row-semantic:${event.second}:timer"
            ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
                .setData(HubDeepLinkContract.eventUri(event.first))).use {
                fun openFromBody(expectedName: String) {
                    awaitTag(row)
                    // Exercise the row body, not the separate Open/Undo/Details buttons.
                    compose.onNodeWithTag(row).performTouchInput { click(Offset(24f, center.y)) }
                    awaitEditorWindow()
                    compose.onNodeWithTag("timer-chain-editor").assertIsDisplayed()
                    compose.onNodeWithTag("timer-chain-name").assertTextContains(expectedName)
                    compose.onNodeWithText("Keep this step", substring = true).assertExists()
                }
                openFromBody(chain.name)
                editName("Unsaved draft")
                click("timer-chain-cancel")
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("timer-chain-editor").fetchSemanticsNodes().isEmpty() }
                assertEquals(original, currentChain().toString())
                assertEquals(originalRevision, SnapshotFieldRevisions.read(sql, "chains"))
                returnToHistory()
                openFromBody(chain.name)
                val saved = "Saved chain editor"
                editName(saved)
                click("timer-chain-save")
                compose.waitUntil(10_000) { currentChain().getString("name") == saved }
                assertNotEquals(originalRevision, SnapshotFieldRevisions.read(sql, "chains"))
                assertEquals(JSONObject(original).getJSONArray("steps").toString(), currentChain().getJSONArray("steps").toString())
                returnToHistory()
                openFromBody(saved)
                click("timer-chain-cancel")
                assertEquals(saved, currentChain().getString("name"))
                assertNull(requireNotNull(core.readSessionById(id)).endMs)
                File(context.filesDir, "timer-chain-history-editor-proof.json").writeText(JSONObject()
                    .put("status", "PASS").put("real_chain_stop_event", true).put("actual_history_body_tap", true)
                    .put("ordinary_editor", true).put("cancel_preserves_chain_and_revision", true)
                    .put("same_history_entry_reopened", true).put("saved_name_reloaded", true)
                    .put("step_configuration_preserved", true).put("underlying_timer_running", true).toString())
            }
        } finally {
            instrumentation.runOnMainSync {
                Stage.values().filter { it != Stage.DESTROYED }.flatMap {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it).toList()
                }.distinct().filter { it.packageName == context.packageName }.forEach { it.finish() }
            }
            core.softDeleteSession(id)
        }
    }
}
