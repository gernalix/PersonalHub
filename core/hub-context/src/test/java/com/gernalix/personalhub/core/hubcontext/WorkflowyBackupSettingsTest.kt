package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseProfileInitMode
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyBackupSettingsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val legacy get() = context.getSharedPreferences("workflowy_integration", Context.MODE_PRIVATE)
    private val portable get() = DatabasePreferences(context, "workflowy_integration")

    @Before fun setup() {
        directorySyncForHostTests { }
        DatabaseGate.resume()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        legacy.edit().clear().commit()
        HubAutoExport.resetSchedulerForTests()
    }

    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        legacy.edit().clear().commit()
        HubAutoExport.resetSchedulerForTests()
        directorySyncForHostTests(null)
    }

    // Reuse the existing internal core test seam without making it a public API.
    // Robolectric cannot Os.open a directory; real Android fsync acceptance is separate.
    private fun directorySyncForHostTests(sync: ((File) -> Unit)?) {
        DatabaseVault::class.java.getDeclaredMethod(
            "setDirectorySyncForTests\$database", kotlin.jvm.functions.Function1::class.java,
        ).invoke(DatabaseVault, sync)
    }

    @Test fun backupRestorePreservesChoicesButNotCredentialPresence() {
        legacy.edit().putBoolean("enabled", true).putString("target", "backup-target")
            .putBoolean("has_api_key", true).putString("unexpected", "device-only").commit()
        WorkflowyIntegrationSettings.prepareBackup(context)
        assertEquals(setOf("enabled", "target"), portable.all.keys)
        val backup = DatabaseVault.backupCurrent(context)
        try {
            portable.edit().putBoolean("enabled", false).putString("target", "newer-target").commit()
            legacy.edit().putBoolean("enabled", false).putString("target", "stale-target")
                .putBoolean("has_api_key", false).commit()
            DatabaseVault.importDatabaseFile(context, backup)
            DatabaseGate.resume()
            val restored = WorkflowyIntegrationSettings.configuration(context)
            assertTrue(restored.enabled)
            assertEquals("backup-target", restored.target)
            assertFalse(restored.hasApiKey)
            assertEquals(setOf("enabled", "target"), portable.all.keys)
        } finally { backup.delete() }
    }

    @Test fun emptyBackupDoesNotResurrectLaterDeviceChoices() {
        WorkflowyIntegrationSettings.prepareBackup(context)
        val backup = DatabaseVault.backupCurrent(context)
        try {
            legacy.edit().putBoolean("enabled", true).putString("target", "stale-target").commit()
            DatabaseVault.importDatabaseFile(context, backup)
            DatabaseGate.resume()
            val restored = WorkflowyIntegrationSettings.configuration(context)
            assertFalse(restored.enabled)
            assertEquals(WorkflowyIntegrationSettings.DEFAULT_TARGET, restored.target)
            assertTrue(portable.all.isEmpty())
        } finally { backup.delete() }
    }

    @Test fun observersFollowEditsAndRestoredDatabaseUntilDisposed() {
        val values = mutableListOf<Boolean>()
        val dispose = WorkflowyIntegrationSettings.observeEnabled(context) { values += it }
        val backup = DatabaseVault.backupCurrent(context)
        try {
            WorkflowyIntegrationSettings.setEnabled(context, true)
            WorkflowyIntegrationSettings.setEnabled(context, true)
            assertEquals(listOf(false, true), values)
            DatabaseVault.importDatabaseFile(context, backup)
            DatabaseGate.resume()
            WorkflowyIntegrationSettings.refreshEnabled(context)
            assertEquals(listOf(false, true, false), values)
            dispose()
            WorkflowyIntegrationSettings.setEnabled(context, true)
            assertEquals(listOf(false, true, false), values)
        } finally { dispose(); backup.delete() }
    }

    @Test fun credentialRemovalDoesNotDeletePortableChoices() {
        legacy.edit().putBoolean("enabled", true).putString("target", "chosen-target")
            .putBoolean("has_api_key", true).commit()
        WorkflowyIntegrationSettings.clearApiKey(context)
        assertFalse(WorkflowyIntegrationSettings.configuration(context).hasApiKey)
        assertTrue(WorkflowyIntegrationSettings.isEnabled(context))
        assertEquals("chosen-target", WorkflowyIntegrationSettings.target(context))
        val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
        db.query("SELECT json FROM hub_preferences WHERE namespace='workflowy_integration'").use {
            assertTrue(it.moveToFirst())
            assertFalse(JSONObject(it.getString(0)).has("has_api_key"))
        }
    }

    @Test fun profileSwitchKeepsDistinctChoicesAndRefreshesExistingObservers() {
        WorkflowyIntegrationSettings.prepareBackup(context)
        portable.edit().putString("target", "personal-target").commit()
        val original = DatabaseProfiles.activeProfileId(context)
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.CLONE_CURRENT)
        val values = mutableListOf<Boolean>()
        val dispose = WorkflowyIntegrationSettings.observeEnabled(context) { values += it }
        try {
            assertTrue(DatabaseProfiles.switch(context, other.id))
            simulateRestartBoundary()
            WorkflowyIntegrationSettings.refreshEnabled(context)
            WorkflowyIntegrationSettings.setEnabled(context, true)
            portable.edit().putString("target", "other-target").commit()
            assertTrue(DatabaseProfiles.switch(context, original))
            simulateRestartBoundary()
            WorkflowyIntegrationSettings.refreshEnabled(context)
            assertEquals("personal-target", WorkflowyIntegrationSettings.target(context))
            assertFalse(WorkflowyIntegrationSettings.isEnabled(context))
            assertTrue(DatabaseProfiles.switch(context, other.id))
            simulateRestartBoundary()
            WorkflowyIntegrationSettings.refreshEnabled(context)
            assertEquals("other-target", WorkflowyIntegrationSettings.target(context))
            assertEquals(listOf(false, false, true, false, true), values)
        } finally {
            dispose()
            DatabaseProfiles.switch(context, original)
            simulateRestartBoundary()
            DatabaseProfiles.delete(context, other.id)
        }
    }

    private fun simulateRestartBoundary() {
        // Same backend convention as DatabaseProfilesTest. Production must restart;
        // retaining test callbacks only exercises the settings refresh entrypoint.
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
    }
}
