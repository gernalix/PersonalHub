package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.backup.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabaseBundleSnapshotTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var archive: File
    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "database-profiles").deleteRecursively()
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setDirectorySyncForTests { }
        archive = File.createTempFile("synthetic-notifications-", ".sqlite", context.cacheDir)
        archive.delete()
        SQLiteDatabase.openOrCreateDatabase(archive, null).use {
            for (table in listOf("events", "messages", "people_mappings")) {
                it.execSQL("CREATE TABLE $table(id INTEGER PRIMARY KEY, payload BLOB)")
                it.execSQL("INSERT INTO $table VALUES(1,?)", arrayOf(ByteArray(8193) { i -> i.toByte() }))
            }
        }
        HubAutoExport.registerAuxiliary(object : AuxiliaryDatabaseExport {
            override val fileName = "notifications.sqlite"
            override fun revision(context: Context) = 22L
            override fun snapshot(context: Context, target: File): Long { archive.copyTo(target, overwrite = true); return 22 }
        })
    }
    @After fun cleanup() {
        PersonalHubDatabase.resetForTests(); HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setDirectorySyncForTests(null)
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "database-profiles").deleteRecursively(); archive.delete()
    }
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
    private fun setValue(value: String) = PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
        "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES('bundle_fixture',?)", arrayOf(value))
    private fun value(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='bundle_fixture'", null).use { it.moveToFirst(); it.getString(0) }
    }

    @Test fun activeAndInactiveProfilesAndNotificationArchiveSurviveProtectionTogetherWithoutChangingSource() {
        setValue("{\"value\":\"inactive original\"}")
        val other = DatabaseProfiles.create(context, "Archivio", DatabaseProfileInitMode.CLONE_CURRENT)
        val inactive = DatabaseProfiles.databaseFile(context, other.id)
        val before = hash(inactive)
        setValue("{\"value\":\"active current\"}")
        val zip = DatabaseVault.prepareDatabaseBundle(context)
        try {
            val identity = MlKem768X25519Identity.new()
            zip.inputStream().use { input ->
                BackupFileProtection.prepare(context, input, BackupProtectionMode.ENCRYPTED, identity.recipient().encodeToString()).use { protected ->
                    protected.file.inputStream().use { encrypted ->
                        BackupFileProtection.decrypt(context, encrypted, identity.encodeToString(), 100_000_000).use { plain ->
                            DatabaseBackupBundle.open(context, plain.file, 100_000_000, 20).use { bundle ->
                                assertEquals("personal", bundle.metadata.activeProfileId)
                                assertEquals(setOf("personal", other.id), bundle.metadata.profiles.map { it.id }.toSet())
                                assertEquals(listOf(BundleArchive("notifications.sqlite", 22)), bundle.metadata.archives)
                                assertEquals("{\"value\":\"active current\"}", value(bundle.members.getValue("profiles/personal.db")))
                                assertEquals("{\"value\":\"inactive original\"}", value(bundle.members.getValue("profiles/${other.id}.db")))
                                assertEquals(hash(archive), hash(bundle.members.getValue("archives/notifications.sqlite")))
                                bundle.metadata.profiles.forEach { profile ->
                                    assertEquals(profile.generation, DatabaseVault.validate(context, bundle.members.getValue("profiles/${profile.id}.db")))
                                }
                            }
                        }
                    }
                }
            }
            assertEquals(before, hash(inactive))
        } finally { zip.delete() }
    }

    @Test fun concurrentProfileSwitchWaitsForTheBundleAndKeepsBothProfilesIsolated() {
        setValue("inactive contents")
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.CLONE_CURRENT)
        setValue("active contents")
        val snapshotEntered = CountDownLatch(1)
        val releaseSnapshot = CountDownLatch(1)
        val switchEntered = CountDownLatch(1)
        HubAutoExport.registerSnapshotPreparation { _, snapshot ->
            if (snapshot.profileId == DatabaseProfiles.DEFAULT_PROFILE_ID) {
                snapshotEntered.countDown()
                check(releaseSnapshot.await(15, TimeUnit.SECONDS))
            }
        }
        val workers = Executors.newFixedThreadPool(2)
        val backup = workers.submit<File> { DatabaseVault.prepareDatabaseBundle(context) }
        try {
            assertTrue(snapshotEntered.await(10, TimeUnit.SECONDS))
            val switch = workers.submit<Boolean> {
                switchEntered.countDown()
                DatabaseProfiles.switch(context, other.id)
            }
            assertTrue(switchEntered.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { switch.get(200, TimeUnit.MILLISECONDS) }
            releaseSnapshot.countDown()
            val zip = backup.get(15, TimeUnit.SECONDS)
            try {
                assertTrue(switch.get(15, TimeUnit.SECONDS))
                assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
                assertEquals("inactive contents", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
                DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use { bundle ->
                    assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, bundle.metadata.activeProfileId)
                    assertEquals("active contents", value(bundle.members.getValue("profiles/personal.db")))
                    assertEquals("inactive contents", value(bundle.members.getValue("profiles/${other.id}.db")))
                }
            } finally {
                zip.delete()
            }
        } finally {
            releaseSnapshot.countDown()
            workers.shutdownNow()
            DatabaseGate.resume()
        }
    }

    @Test fun detachedPreparationUpdatesBundleCopiesAndLeavesProfilesUntouched() {
        HubAutoExport.registerPreparation { error("Bundle must not run live migrations") }
        setValue("{\"value\":\"keep\"}")
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.CLONE_CURRENT)
        val inactive = DatabaseProfiles.databaseFile(context, other.id)
        val sourceHash = hash(inactive)
        val generation = DatabaseVault.currentGeneration(context)
        val seen = mutableListOf<String>()
        HubAutoExport.registerSnapshotPreparation { _, snapshot ->
            seen += snapshot.profileId
            assertEquals("personal", DatabaseProfiles.activeProfileId(context))
            snapshot.seedPreferences("detached") { mapOf("profile" to snapshot.profileId) }
        }
        val zip = DatabaseVault.prepareDatabaseBundle(context)
        try {
            DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use { bundle ->
                assertEquals(setOf("personal", other.id), seen.toSet())
                bundle.metadata.profiles.forEach { profile ->
                    val file = bundle.members.getValue("profiles/${profile.id}.db")
                    assertEquals(profile.generation, DatabaseVault.validate(context, file))
                    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='detached'", null).use {
                            assertTrue(it.moveToFirst())
                            assertEquals(profile.id, org.json.JSONObject(it.getString(0)).getString("profile"))
                        }
                    }
                }
            }
            assertEquals(sourceHash, hash(inactive))
            assertEquals(generation, DatabaseVault.currentGeneration(context))
            assertTrue(DatabasePreferences(context, "detached").all.isEmpty())
        } finally { zip.delete() }
    }

    @Test fun failingDetachedPreparationDoesNotPublishOrChangeSourceProfiles() {
        setValue("{\"value\":\"keep\"}")
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.CLONE_CURRENT)
        val inactive = DatabaseProfiles.databaseFile(context, other.id)
        val sourceHash = hash(inactive)
        val generation = DatabaseVault.currentGeneration(context)
        val directories = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("database-bundle-") }.map { it.name }.toSet()
        HubAutoExport.registerSnapshotPreparation { _, snapshot ->
            snapshot.seedPreferences("detached") { mapOf("value" to true) }
            if (snapshot.profileId == other.id) error("Synthetic second-profile failure")
        }
        assertThrows(IllegalStateException::class.java) { DatabaseVault.prepareDatabaseBundle(context) }
        assertEquals(sourceHash, hash(inactive))
        assertEquals(generation, DatabaseVault.currentGeneration(context))
        assertEquals("personal", DatabaseProfiles.activeProfileId(context))
        assertTrue(DatabasePreferences(context, "detached").all.isEmpty())
        assertEquals(directories, context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("database-bundle-") }.map { it.name }.toSet())
    }

    @Test fun missingInactiveProfileRefusesAnApparentlyCompleteBundleAndKeepsLiveData() {
        setValue("{\"value\":\"keep\"}")
        val other = DatabaseProfiles.create(context, "Archivio", DatabaseProfileInitMode.EMPTY)
        DatabaseProfiles.databaseFile(context, other.id).delete()
        assertThrows(IllegalArgumentException::class.java) { DatabaseVault.prepareDatabaseBundle(context) }
        assertTrue(PersonalHubDatabase.get(context).openHelper.writableDatabase.isOpen)
        assertFalse(context.cacheDir.listFiles()!!.any { it.name.startsWith("database-bundle-") })
    }
}
