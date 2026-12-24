package com.gernalix.personalhub

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.*
import com.gernalix.personalhub.core.database.capsules.backup.BundleRestoreCoordinator
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val QA_APP = "com.gernalix.personalhub.qa17"
private const val QA_TEST = "$QA_APP.test"
private const val QA_PREFS = "complete_restore_ui_fixture"
private val fixtureUri = Uri.parse("content://$QA_TEST.restorefixture/backup")


class CompleteRestoreUiDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<DatabaseActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val prefs get() = context.getSharedPreferences(QA_PREFS, 0)

    @Before fun fixture() {
        check(context.packageName == QA_APP && Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertTrue(context.applicationContext is PersonalHubApplication)
        check(DatabaseStartupGate.status(context).ready)
        context.getSharedPreferences("personalhub_transfer", 0).edit().remove("tree_uri").commit()
        if (!prefs.contains("source")) {
            val other = DatabaseProfiles.list(context).firstOrNull { it.id == prefs.getString("other", null) }
                ?: DatabaseProfiles.create(context, "Restore UI fixture", DatabaseProfileInitMode.EMPTY)
            DatabasePreferences(context, "qa_restore_ui_data").edit().putString("value", "before").commit()
            DatabasePreferences(context, "home_layout").edit().putBoolean("compact", true).commit()
            val source = DatabaseVault.prepareDatabaseBundle(context)
            val uri = requireNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "PersonalHubRestoreQA-${UUID.randomUUID()}.zip")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/PersonalHubRestoreQA")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            try {
                requireNotNull(context.contentResolver.openOutputStream(uri)).use { output -> source.inputStream().use { it.copyTo(output) } }
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                check(prefs.edit().putString("source", uri.toString()).putString("other", other.id).commit())
            } finally { source.delete() }
        }
        DatabasePreferences(context, "qa_restore_ui_data").edit().putString("value", "after").commit()
        DatabasePreferences(context, "home_layout").edit().putBoolean("compact", false).commit()
        val uri = Uri.parse(requireNotNull(prefs.getString("source", null)))
        context.grantUriPermission(QA_TEST, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.contentResolver.call(fixtureUri, "configure", uri.toString(), null)
    }

    private fun selectCompleteBackup() {
        val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("*/*") }
        val monitor = instrumentation.addMonitor(filter,
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(fixtureUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)), true)
        try {
            val entry = context.getString(R.string.backup_restore_complete)
            val summary = context.getString(R.string.backup_restore_confirm)
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText(entry).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithText(entry).performScrollTo().performClick()
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText(summary).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithText(summary).assertIsDisplayed()
            assertTrue(monitor.hits > 0)
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun cancelSelectedBackupDoesNotReplaceDataOrRetireTheCurrentGraph() {
        selectCompleteBackup()
        compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
        assertEquals("after", DatabasePreferences(context, "qa_restore_ui_data").getString("value", null))
        assertFalse(DatabasePreferences(context, "home_layout").getBoolean("compact", true))
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals(1, requireNotNull(context.contentResolver.call(fixtureUri, "state", null, null)).getInt("opens"))
    }

    @Test fun prepareUninstrumentedForegroundRestore() {
        val source = Uri.parse(requireNotNull(prefs.getString("source", null)))
        val name = requireNotNull(context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)).use {
            check(it.moveToFirst()); it.getString(0)
        }
        check(name.startsWith("PersonalHubRestoreQA-"))
        assertEquals("after", DatabasePreferences(context, "qa_restore_ui_data").getString("value", null))
        assertFalse(DatabasePreferences(context, "home_layout").getBoolean("compact", true))
        check(prefs.edit().putBoolean("external_restore_prepared", true).commit())
        instrumentation.addResults(Bundle().apply { putString("qa_source_name", name) })
    }

    /** Expected termination by the production restart; the next process verifies committed data. */
    @Test fun leaveActivityDuringAcceptedRestoreStillReachesProductionRestart() {
        selectCompleteBackup()
        compose.onNodeWithText(context.getString(R.string.backup_restore_action)).performClick()
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (requireNotNull(context.contentResolver.call(fixtureUri, "state", null, null)).getInt("opens") < 2 && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50)
        }
        assertEquals(2, requireNotNull(context.contentResolver.call(fixtureUri, "state", null, null)).getInt("opens"))
        compose.activityRule.scenario.close()
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals("after", DatabasePreferences(context, "qa_restore_ui_data").getString("value", null))
        check(prefs.edit().putBoolean("left_before_replacement", true).putInt("old_pid", Process.myPid()).commit())
        instrumentation.sendStatus(2, Bundle().apply { putBoolean("qa_left_before_replacement", true); putInt("qa_old_pid", Process.myPid()) })
        checkNotNull(context.contentResolver.call(fixtureUri, "release", null, null))
        // Database validation and recovery-image creation run on the app's
        // worker after the Activity is gone. Keep this old PID alive until
        // production ends it. These progress reports never count as a pass.
        val waiting = CountDownLatch(1)
        repeat(3) { step ->
            waiting.await(30, TimeUnit.SECONDS)
            instrumentation.sendStatus(2, Bundle().apply {
                putInt("qa_restore_wait_seconds", 30 * (step + 1))
                putBoolean("qa_restore_journal", BundleRestoreCoordinator.hasPending(context))
            })
        }
        fail("Production restart did not terminate the old process")
    }
}

class CompleteRestoreUiReadbackDeviceTest {
    private fun cleanupSource(context: android.content.Context) {
        val prefs = context.getSharedPreferences(QA_PREFS, 0)
        val source = Uri.parse(requireNotNull(prefs.getString("source", null)))
        requireNotNull(context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)).use {
            check(it.moveToFirst() && it.getString(0).startsWith("PersonalHubRestoreQA-"))
        }
        assertEquals(1, context.contentResolver.delete(source, null, null))
        prefs.edit().remove("source").commit()
    }
    @Test fun newActualApplicationReadsCommittedDataAfterTheScreenWasDestroyed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == QA_APP && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val prefs = context.getSharedPreferences(QA_PREFS, 0)
        assertTrue(context.applicationContext is PersonalHubApplication)
        assertTrue(prefs.getBoolean("left_before_replacement", false))
        assertNotEquals(prefs.getInt("old_pid", -1), Process.myPid())
        assertTrue(DatabaseStartupGate.status(context).ready)
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals("before", DatabasePreferences(context, "qa_restore_ui_data").getString("value", null))
        assertTrue(DatabasePreferences(context, "home_layout").getBoolean("compact", false))
        assertEquals(setOf("personal", prefs.getString("other", null)), DatabaseProfiles.list(context).map { it.id }.toSet())
        cleanupSource(context)
        InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply { putInt("recovered_pid", Process.myPid()) })
    }

    @Test fun readsCommittedDataAfterTheUninstrumentedUiRestart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == QA_APP && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val prefs = context.getSharedPreferences(QA_PREFS, 0)
        assertTrue(context.applicationContext is PersonalHubApplication)
        assertTrue(prefs.getBoolean("external_restore_prepared", false))
        val oldPid = requireNotNull(InstrumentationRegistry.getArguments().getString("expected_old_pid")).toInt()
        assertNotEquals(oldPid, Process.myPid())
        assertTrue(DatabaseStartupGate.status(context).ready)
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals("before", DatabasePreferences(context, "qa_restore_ui_data").getString("value", null))
        assertTrue(DatabasePreferences(context, "home_layout").getBoolean("compact", false))
        assertEquals(setOf("personal", prefs.getString("other", null)), DatabaseProfiles.list(context).map { it.id }.toSet())
        cleanupSource(context)
        InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply { putInt("verified_pid", Process.myPid()) })
    }
}
