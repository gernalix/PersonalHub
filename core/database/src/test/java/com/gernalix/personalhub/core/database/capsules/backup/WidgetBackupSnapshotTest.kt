package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.*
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
class WidgetBackupSnapshotTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val installation get() = context.getSharedPreferences("widget_installation_identity", 0)
    private lateinit var stage: File

    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", 0).edit().clear().commit()
        installation.edit().clear().putString("id", "fixture-installation").commit()
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setDirectorySyncForTests { }
        stage = DatabaseVault.backupCurrent(context)
    }

    @After fun cleanup() {
        stage.delete()
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        installation.edit().clear().commit()
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setDirectorySyncForTests(null)
    }

    private fun namespace(profile: String = "personal", id: String = "fixture-installation") = "widget_bindings.qa.$profile.$id"
    private fun row(name: String): JSONObject = SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(name)).use {
            assertTrue(it.moveToFirst()); JSONObject(it.getString(0))
        }
    }

    @Test fun snapshotMergesPartialMigrationAndReplaysOverlappingRemapsAndDeletionOnce() {
        SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO hub_preferences VALUES(?,?)", arrayOf(namespace(), "{\"id_1\":\"keep\"}"))
        }
        installation.edit().putString("changes.qa.fixture-installation",
            "[{\"old\":[1,2],\"new\":[2,3]},{\"old\":[3],\"new\":[]},{\"old\":[2],\"new\":[4]}]").commit()
        val original = installation.all.toMap()
        val liveGeneration = DatabaseVault.currentGeneration(context)
        ProfileBackupSnapshot.prepare("personal", stage) { snapshot ->
            WidgetBackupBindings.prepareSnapshot(context, "qa", snapshot) { mapOf(1 to "overwrite", 2 to "second") }
        }
        val prepared = row(namespace())
        assertEquals("keep", prepared.getString("id_4"))
        assertTrue(prepared.getBoolean("migrated"))
        assertEquals(3, prepared.getInt("launcher_cursor"))
        for (id in listOf(1, 2, 3)) assertFalse(prepared.has("id_$id"))
        ProfileBackupSnapshot.prepare("personal", stage) { snapshot ->
            WidgetBackupBindings.prepareSnapshot(context, "qa", snapshot) { error("Already migrated") }
        }
        assertEquals(prepared.toString(), row(namespace()).toString())
        assertEquals(original, installation.all)
        assertEquals(liveGeneration, DatabaseVault.currentGeneration(context))
        assertTrue(DatabasePreferences(context, namespace()).all.isEmpty())
    }

    @Test fun newInstallationCannotAdoptOriginalInstallationTargets() {
        ProfileBackupSnapshot.prepare("personal", stage) {
            WidgetBackupBindings.prepareSnapshot(context, "qa", it) { mapOf(7 to "original") }
        }
        installation.edit().putString("id", "different-installation").commit()
        ProfileBackupSnapshot.prepare("personal", stage) {
            WidgetBackupBindings.prepareSnapshot(context, "qa", it) { emptyMap() }
        }
        assertEquals("original", row(namespace()).getString("id_7"))
        assertFalse(row(namespace(id = "different-installation")).has("id_7"))
    }

    @Test fun initialIdentityIsAllocatedOnceWithoutChangingActiveProfile() {
        installation.edit().clear().commit()
        val active = DatabaseProfiles.activeProfileId(context)
        ProfileBackupSnapshot.prepare("personal", stage) {
            WidgetBackupBindings.prepareSnapshot(context, "qa", it) { mapOf(7 to "personal") }
        }
        val id = requireNotNull(installation.getString("id", null))
        assertTrue(id.isNotBlank())
        ProfileBackupSnapshot.prepare("other", stage) {
            WidgetBackupBindings.prepareSnapshot(context, "qa", it) { mapOf(7 to "other") }
        }
        assertEquals(id, installation.getString("id", null))
        assertEquals(active, DatabaseProfiles.activeProfileId(context))
        assertEquals("personal", row(namespace(id = id)).getString("id_7"))
        assertEquals("other", row(namespace(profile = "other", id = id)).getString("id_7"))
    }
}
