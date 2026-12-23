package com.gernalix.personalhub

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Process
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import androidx.work.*
import com.gernalix.personalhub.capsules.settings.HubSettings
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataRecoveryWorker
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataSyncWorker
import com.gernalix.personalhub.core.database.capsules.history.RetiredGitDataWork
import com.gernalix.personalhub.ui.theme.PersonalHubTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Three explicit invocations with fresh processes; dedicated emulator-only QA19 installation. */
class RetiredGitDataStartupDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val prefs get() = context.getSharedPreferences("qa_retired_git_startup", 0)
    private val opaque get() = File(context.noBackupFilesDir, "git-data.enc")
    private val opaqueBytes = byteArrayOf(1, 3, 5, 7)
    private fun guard() {
        check(context.packageName == "com.gernalix.personalhub.qa19")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.applicationContext is PersonalHubApplication)
    }
    private fun noResumedActivity() {
        var count = -1
        instrumentation.runOnMainSync {
            count = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).size
        }
        check(count == 0)
    }
    private fun proof(name: String, value: JSONObject) {
        File(context.filesDir, name).writeText(value.put("pid", Process.myPid()).toString())
    }
    private fun captureCompose(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(context.filesDir, name).outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun seedDelayedLegacyJobsAndOwnedBlockedDatabase() {
        guard(); noResumedActivity()
        check(!prefs.contains("seed_pid"))
        check(DatabaseStartupGate.status(context).ready)
        val manager = WorkManager.getInstance(context)
        RetiredGitDataWork.cancel(context).forEach { it.result.get(10, TimeUnit.SECONDS) }
        val sync = OneTimeWorkRequestBuilder<GitDataSyncWorker>().setInitialDelay(1, TimeUnit.DAYS).build()
        val recovery = PeriodicWorkRequestBuilder<GitDataRecoveryWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(1, TimeUnit.DAYS).build()
        val control = OneTimeWorkRequestBuilder<GitDataSyncWorker>().setInitialDelay(1, TimeUnit.DAYS).build()
        manager.enqueueUniqueWork("personalhub-git-data-sync", ExistingWorkPolicy.KEEP, sync).result.get(10, TimeUnit.SECONDS)
        manager.enqueueUniquePeriodicWork("personalhub-git-data-recovery", ExistingPeriodicWorkPolicy.KEEP, recovery).result.get(10, TimeUnit.SECONDS)
        manager.enqueueUniqueWork("qa-retired-git-control", ExistingWorkPolicy.KEEP, control).result.get(10, TimeUnit.SECONDS)
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (table in listOf("contacts", "sessions", "places", "substances", "finance_accounts", "hub_resources")) {
            db.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); check(it.getLong(0) == 0L) }
        }
        PersonalHubDatabase.closeInstance()
        check(prefs.edit().putInt("seed_pid", Process.myPid()).putString("sync", sync.id.toString())
            .putString("recovery", recovery.id.toString()).putString("control", control.id.toString())
            .putBoolean("owned_blocked_database", true).commit())
        check(!opaque.exists()); opaque.writeBytes(opaqueBytes)
        SQLiteDatabase.openDatabase(context.getDatabasePath(PersonalHubDatabase.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            check(it.version == PersonalHubDatabase.SCHEMA_VERSION)
            it.version = 999
        }
        proof("retired-git-seed.json", JSONObject().put("status", "PASS").put("seeded_jobs", 3).put("owned_schema", 999).put("resumed_activities", 0))
    }

    @Test fun actualColdApplicationCancelsJobsEvenWhileDatabaseIsBlocked() {
        guard(); noResumedActivity()
        check(prefs.getInt("seed_pid", -1) > 0 && prefs.getInt("seed_pid", -1) != Process.myPid())
        check(prefs.getBoolean("owned_blocked_database", false))
        val startup = DatabaseStartupGate.status(context)
        check(!startup.ready && startup.currentVersion == 999)
        val manager = WorkManager.getInstance(context)
        fun state(key: String): WorkInfo.State = manager.getWorkInfoById(UUID.fromString(prefs.getString(key, null)))
            .get(10, TimeUnit.SECONDS)!!.state
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
        while ((state("sync") != WorkInfo.State.CANCELLED || state("recovery") != WorkInfo.State.CANCELLED) &&
            android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
        assertEquals(WorkInfo.State.CANCELLED, state("sync"))
        assertEquals(WorkInfo.State.CANCELLED, state("recovery"))
        assertEquals(WorkInfo.State.ENQUEUED, state("control"))
        assertArrayEquals(opaqueBytes, opaque.readBytes())
        proof("retired-git-readback.json", JSONObject().put("status", "PASS").put("seed_pid", prefs.getInt("seed_pid", -1))
            .put("legacy_jobs_cancelled", true).put("unrelated_job_preserved", true).put("database_blocked", true)
            .put("opaque_credential_preserved", true).put("resumed_activities", 0))
        manager.cancelUniqueWork("qa-retired-git-control").result.get(10, TimeUnit.SECONDS)
        // Keep the fixture intact until this process and its boot receivers have exited.
        // The owner removes only these QA-created bytes after force-stop, before phase three.
        check(prefs.edit().putBoolean("blocked_fixture_verified", true).commit())
    }

    @Test fun guideOpensLocalHistoryWithoutRemoteControls() {
        guard()
        check(prefs.getBoolean("blocked_fixture_verified", false))
        check(!opaque.exists())
        check(DatabaseStartupGate.status(context).ready)
        UiDevice.getInstance(instrumentation).wakeUp()
        check(UiDevice.getInstance(instrumentation).isScreenOn)
        val scenario = ActivityScenario.launch<DatabaseActivity>(Intent(context, DatabaseActivity::class.java))
        try {
            scenario.onActivity { activity -> activity.setContent {
                PersonalHubTheme { HubSettings(onBack = { activity.finish() }) }
            } }
            compose.onAllNodesWithText("Git data sync").assertCountEquals(0)
            compose.onNodeWithText(context.getString(R.string.settings_guided_data_setup)).performScrollTo().performClick()
            compose.onNodeWithText(context.getString(R.string.activity_title)).performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("GitHub access token").assertCountEquals(0)
            captureCompose("retired-guide.png")
            compose.onNodeWithText(context.getString(R.string.activity_title)).performClick()
            compose.onNodeWithTag("history-query").assertIsDisplayed()
            captureCompose("retired-history.png")
            proof("retired-git-guide.json", JSONObject().put("status", "PASS").put("local_history_opened", true)
                .put("remote_controls_absent", true))
        } finally { scenario.close() }
    }
}
