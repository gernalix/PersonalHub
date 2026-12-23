package com.gernalix.personalhub

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.multitimetracker.MainViewModel
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** No fake persistence callback: real Activity lifecycle, loaded ViewModel and SQL writer.
 * The external chain commit is deliberately synthetic, not proof of chain-stop Undo. */
@OptIn(CapsuleWriteApi::class)
class SnapshotStaleWriterDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun aStaleBackgroundSavePreservesTheNewerChainAndReloadsBeforeSavingAgain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa20")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.applicationContext is PersonalHubApplication)
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("sessions", "contacts", "places", "substances", "finance_accounts", "hub_resources")) {
            sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        val now = System.currentTimeMillis()
        SnapshotStore.save(context, tasks = emptyList(), tags = emptyList(), closedSessions = emptyList(),
            tagSessions = emptyList(), installAtMs = now, appUsageMs = 0,
            activeSessionStart = emptyMap(), activeTagStart = emptyList(), tagParents = emptyList(),
            chains = listOf(TaskChain(7, "Synthetic chain", listOf(TaskChainStep("Synthetic step")))))
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Synthetic chain session", now - 60_000, null, emptySet())
        val scenario = ActivityScenario.launch<com.example.multitimetracker.MainActivity>(
            Intent(context, com.example.multitimetracker.MainActivity::class.java))
        try {
            lateinit var viewModel: MainViewModel
            scenario.onActivity { viewModel = ViewModelProvider(it)[MainViewModel::class.java] }
            compose.waitUntil(20_000) {
                viewModel.chainsCapsule.snapshot().chains.any { it.id == 7L } &&
                    viewModel.sessionOwnerCapsule.runtimeStateValue().runningSessions.any { it.id == id }
            }
            assertNull(viewModel.chainsCapsule.snapshot().activeChainRun)
            // Initial snapshot application clears the visible usage-running marker.
            // Exercise a real pause/resume after loading before timing the next pause.
            scenario.moveToState(Lifecycle.State.STARTED)
            compose.waitUntil(15_000) {
                sql.query("SELECT json FROM snapshot WHERE id=1").use {
                    it.moveToFirst(); JSONObject(it.getString(0)).getLong("appUsageMs") > 0
                }
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) {
                viewModel.state.value.appUsageRunningSinceMs?.let { System.currentTimeMillis() > it + 1 } == true
            }
            val root = sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); JSONObject(it.getString(0)) }
            root.put("activeChainRun", JSONObject().put("chainId", 7).put("stepIndex", 0).put("currentSessionId", id))
            // Models another committed owner without broadcasting: this ViewModel stays old.
            sql.execSQL("UPDATE snapshot SET json=? WHERE id=1", arrayOf(root.toString()))
            val committedRoot = root.toString()
            val committedVersion = requireNotNull(SnapshotFieldRevisions.read(sql, "*"))
            val chainVersion = requireNotNull(SnapshotFieldRevisions.read(sql, "activeChainRun"))
            assertNull(viewModel.chainsCapsule.snapshot().activeChainRun)
            compose.waitUntil(5_000) {
                viewModel.state.value.appUsageRunningSinceMs?.let { System.currentTimeMillis() > it + 1 } == true
            }
            scenario.moveToState(Lifecycle.State.STARTED) // Actual onPause → background snapshot save.
            compose.waitUntil(20_000) { viewModel.chainsCapsule.snapshot().activeChainRun?.currentSessionId == id }
            assertEquals(committedRoot, sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) })
            assertEquals(committedVersion, SnapshotFieldRevisions.read(sql, "*"))
            assertNull(viewModel.persistenceFailureReport.value)

            // Positive control: the refreshed model can still save; persistence was not disabled.
            val usage = JSONObject(committedRoot).getLong("appUsageMs")
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) {
                viewModel.state.value.appUsageRunningSinceMs?.let { System.currentTimeMillis() > it + 1 } == true
            }
            scenario.moveToState(Lifecycle.State.STARTED)
            compose.waitUntil(15_000) {
                sql.query("SELECT json FROM snapshot WHERE id=1").use {
                    it.moveToFirst(); JSONObject(it.getString(0)).getLong("appUsageMs") > usage
                }
            }
            val after = sql.query("SELECT json FROM snapshot WHERE id=1").use { it.moveToFirst(); JSONObject(it.getString(0)) }
            assertEquals(id, after.getJSONObject("activeChainRun").getLong("currentSessionId"))
            assertEquals(chainVersion, SnapshotFieldRevisions.read(sql, "activeChainRun"))
            assertNotEquals(committedVersion, SnapshotFieldRevisions.read(sql, "*"))
            assertNull(core.readSessionById(id)?.endMs)
            File(context.filesDir, "snapshot-stale-writer-proof.json").writeText(JSONObject()
                .put("status", "PASS").put("simulated_external_chain_commit", true)
                .put("real_pause_background_save", true).put("newer_snapshot_preserved", true)
                .put("same_view_model_reloaded", true).put("fresh_save_after_reload", true)
                .put("chain_revision_preserved_on_fresh_save", true).toString())
        } finally {
            core.softDeleteSession(id)
            scenario.close()
        }
    }
}
