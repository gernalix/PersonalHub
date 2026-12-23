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
class ProfileBackupSnapshotTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var snapshotFile: File

    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setDirectorySyncForTests { }
        snapshotFile = DatabaseVault.backupCurrent(context)
    }

    @After fun cleanup() {
        snapshotFile.delete()
        context.getSharedPreferences("snapshot_selected", 0).edit().clear().commit()
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setDirectorySyncForTests(null)
    }

    private fun <T> read(block: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openDatabase(snapshotFile.path, null, SQLiteDatabase.OPEN_READONLY).use(block)

    @Test fun selectionIsLazyPreservesEmptyNamespacesAndDoesNotWriteLiveData() {
        SQLiteDatabase.openDatabase(snapshotFile.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO hub_preferences VALUES('keep_empty','{}')")
        }
        context.getSharedPreferences("snapshot_selected", 0).edit()
            .putBoolean("portable", true).putStringSet("labels", setOf("b", "a"))
            .putString("excluded", "device-only").commit()
        val generation = DatabaseVault.currentGeneration(context)
        var expired: ProfileBackupSnapshot? = null
        ProfileBackupSnapshot.prepare("personal", snapshotFile) { snapshot ->
            expired = snapshot
            assertFalse(snapshot.seedPreferences("keep_empty") { error("Must not read legacy data") })
            assertTrue(snapshot.seedLegacyPreferences(context, "snapshot_selected") { key, _ -> key != "excluded" })
        }
        assertThrows(IllegalStateException::class.java) {
            expired!!.seedPreferences("too_late") { emptyMap<String, String>() }
        }
        assertThrows(IllegalStateException::class.java) {
            expired!!.updatePreferences("too_late") { it }
        }
        read { db ->
            db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='snapshot_selected'", null).use {
                assertTrue(it.moveToFirst())
                val json = JSONObject(it.getString(0))
                assertTrue(json.getBoolean("portable"))
                assertEquals("[\"a\",\"b\"]", json.getJSONArray("labels").toString())
                assertFalse(json.has("excluded"))
            }
            db.rawQuery("SELECT COUNT(*) FROM hub_local_changes WHERE source='backup_preparation' AND actor='system'", null).use {
                assertTrue(it.moveToFirst()); assertTrue(it.getInt(0) > 0)
            }
            db.rawQuery("SELECT COUNT(*) FROM hub_git_edit_context", null).use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
            }
        }
        assertEquals(generation, DatabaseVault.currentGeneration(context))
        assertTrue(DatabasePreferences(context, "snapshot_selected").all.isEmpty())
    }

    @Test fun failureRollsBackPreparedNamespacesAndPreservesPriorContext() {
        SQLiteDatabase.openDatabase(snapshotFile.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,'prior','prior_source','prior_reason','prior_group')")
            it.execSQL("INSERT INTO hub_preferences VALUES('update_rollback','{\"value\":\"before\"}')")
        }
        assertThrows(IllegalStateException::class.java) {
            ProfileBackupSnapshot.prepare("personal", snapshotFile) {
                it.seedPreferences("rollback") { mapOf("value" to "not committed") }
                it.updatePreferences("update_rollback") { before -> before + ("value" to "not committed") }
                error("Synthetic preparation failure")
            }
        }
        read { db ->
            db.rawQuery("SELECT COUNT(*) FROM hub_preferences WHERE namespace='rollback'", null).use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
            }
            db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='update_rollback'", null).use {
                assertTrue(it.moveToFirst()); assertEquals("before", JSONObject(it.getString(0)).getString("value"))
            }
        }
        ProfileBackupSnapshot.prepare("personal", snapshotFile) {
            it.seedPreferences("committed") { mapOf("value" to true) }
        }
        read { db ->
            db.rawQuery("SELECT actor,source,reason,group_id FROM hub_git_edit_context", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(listOf("prior", "prior_source", "prior_reason", "prior_group"), (0..3).map(it::getString))
                assertFalse(it.moveToNext())
            }
        }
    }
}
