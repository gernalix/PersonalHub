package com.gernalix.personalhub

import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfileInitMode
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.capsules.backup.BundleRestoreCoordinator
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Run each phase in a separate instrumented process; never resume the old writer gate. */
class BundleApplicationStartupDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val marker get() = context.getSharedPreferences("bundle_application_qa", 0)
    private val home get() = DatabasePreferences(context, "home_layout")

    @Before fun isolatedRealApplicationOnly() {
        check(context.packageName == "com.gernalix.personalhub.qa14")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertTrue(context.applicationContext is PersonalHubApplication)
    }

    @Test fun phaseACommitRestoreAndLeaveRestartRequired() {
        check(!marker.contains("pid")) { "Fresh isolated QA installation required" }
        assertTrue(DatabaseStartupGate.status(context).ready)
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertTrue(HubContextRuntime.adapters().isNotEmpty())
        val original = DatabaseProfiles.activeProfileId(context)
        val other = DatabaseProfiles.create(context, "Startup fixture", DatabaseProfileInitMode.EMPTY)
        home.edit().putBoolean("compact", true).commit()
        context.getSharedPreferences("notification_status", 0).edit()
            .putBoolean("continuity_enabled", false).putBoolean("connected", false).commit()
        context.getSharedPreferences("soldi_receipt_import", 0).edit()
            .putBoolean("chatgpt_enrichment_enabled", false).commit()
        val zip = DatabaseVault.prepareDatabaseBundle(context) // Uses actual Application registrations.
        try {
            home.edit().putBoolean("compact", false).commit()
            check(marker.edit().putInt("pid", Process.myPid()).putString("profile", original)
                .putString("other", other.id).commit())
            DatabaseBackupBundle.open(context, zip, 100_000_000, 100).use { bundle ->
                assertEquals(setOf(original, other.id), bundle.metadata.profiles.map { it.id }.toSet())
                assertTrue(bundle.members.containsKey("archives/notifications.sqlite"))
                BundleRestoreCoordinator.restore(context, bundle, NotificationsArchiveBackup)
            }
            assertTrue(BundleRestoreCoordinator.hasPending(context))
            val journal = JSONObject(File(context.noBackupFilesDir, "bundle-restore/pending.json").readText())
            assertEquals("committed", journal.getString("phase"))
            instrumentation.addResults(android.os.Bundle().apply { putInt("commit_pid", Process.myPid()) })
            // No Room read, manual gate resume or test-only Application recovery after commit.
        } finally { zip.delete() }
    }

    @Test fun phaseBActualApplicationRecoversBeforeModulesAndRebackup() {
        check(marker.contains("pid")) { "Run phaseA in a prior process first" }
        assertNotEquals(marker.getInt("pid", -1), Process.myPid())
        // Application.onCreate schedules preparation asynchronously. Join it before inspecting the journal.
        assertTrue(DatabaseStartupGate.status(context).ready)
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals(marker.getString("profile", null), DatabaseProfiles.activeProfileId(context))
        assertEquals(setOf(marker.getString("profile", null), marker.getString("other", null)),
            DatabaseProfiles.list(context).map { it.id }.toSet())
        assertTrue(home.getBoolean("compact", false))
        assertTrue(HubContextRuntime.adapters().isNotEmpty())
        assertFalse(context.getSharedPreferences("notification_status", 0).getBoolean("continuity_enabled", true))
        assertFalse(context.getSharedPreferences("soldi_receipt_import", 0).getBoolean("chatgpt_enrichment_enabled", true))
        val zip = DatabaseVault.prepareDatabaseBundle(context)
        try {
            DatabaseBackupBundle.open(context, zip, 100_000_000, 100).use {
                assertEquals(2, it.metadata.profiles.size)
                assertEquals(listOf("notifications.sqlite"), it.metadata.archives.map { archive -> archive.name })
            }
        } finally { zip.delete() }
        instrumentation.addResults(android.os.Bundle().apply { putInt("recovered_pid", Process.myPid()) })
    }
}
