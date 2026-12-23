package com.gernalix.personalhub

import android.content.Intent
import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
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
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        fun click(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) { it() }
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
                    awaitTag("timer-chain-editor")
                    compose.onNodeWithTag("timer-chain-name").assertTextContains(expectedName)
                    compose.onNodeWithText("Keep this step", substring = true).assertExists()
                }
                openFromBody(chain.name)
                compose.onNodeWithTag("timer-chain-name").performTextReplacement("Unsaved draft")
                click("timer-chain-cancel")
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("timer-chain-editor").fetchSemanticsNodes().isEmpty() }
                assertEquals(original, currentChain().toString())
                assertEquals(originalRevision, SnapshotFieldRevisions.read(sql, "chains"))
                Espresso.pressBack()
                openFromBody(chain.name)
                val saved = "Saved chain editor"
                compose.onNodeWithTag("timer-chain-name").performTextReplacement(saved)
                click("timer-chain-save")
                compose.waitUntil(10_000) { currentChain().getString("name") == saved }
                assertNotEquals(originalRevision, SnapshotFieldRevisions.read(sql, "chains"))
                assertEquals(JSONObject(original).getJSONArray("steps").toString(), currentChain().getJSONArray("steps").toString())
                Espresso.pressBack()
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
