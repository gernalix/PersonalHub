package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.*
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BundleRestoreCoordinatorTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var zip: File
    private lateinit var bundle: VerifiedDatabaseBundle
    private lateinit var archive: File
    private lateinit var other: DatabaseProfile
    private val recovery get() = File(context.noBackupFilesDir, "bundle-restore")
    private val mainFile get() = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
    private val standaloneJournal get() = File(context.filesDir, "personalhub-import.pending")
    private class ProcessDeath : Error()
    private val owner = object : AuxiliaryDatabaseRestore {
        override val fileName = "notifications.sqlite"
        override fun revision(context: Context) = 1L
        override fun snapshot(context: Context, target: File): Long { archive.copyTo(target); return 1 }
        override fun validateRestore(context: Context, snapshot: File) {
            SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use {
                it.rawQuery("SELECT payload FROM events WHERE id=1", null).use { c -> require(c.moveToFirst()) }
            }
        }
        override fun restoreSnapshot(context: Context, snapshot: File) { assertTrue(Thread.holdsLock(this)); validateRestore(context, snapshot); snapshot.copyTo(archive, overwrite = true) }
        override fun <T> withRestoreLock(context: Context, block: () -> T) = synchronized(this) { block() }
    }
    @Before fun setup() {
        DatabaseGate.resume(); PersonalHubDatabase.closeInstance(); context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "database-profiles").deleteRecursively(); recovery.deleteRecursively()
        File(context.noBackupFilesDir, "profile-restore-recovery").deleteRecursively()
        standaloneJournal.delete()
        RestoredBackupFiles.root(context).deleteRecursively()
        HubAutoExport.resetSchedulerForTests(); DatabaseVault.setDirectorySyncForTests { }
        archive = File(context.noBackupFilesDir, "coordinator-fixture.sqlite").also { it.delete() }
        SQLiteDatabase.openOrCreateDatabase(archive, null).use { db ->
            listOf("events", "messages", "people_mappings").forEach { db.execSQL("CREATE TABLE $it(id INTEGER PRIMARY KEY,payload TEXT)") }
            db.execSQL("INSERT INTO events VALUES(1,'backup notifications')")
        }
        HubAutoExport.registerAuxiliary(owner)
        setMain("backup main")
        other = DatabaseProfiles.create(context, "Backup other", DatabaseProfileInitMode.CLONE_CURRENT)
        zip = DatabaseVault.prepareDatabaseBundle(context)
        bundle = DatabaseBackupBundle.open(context, zip, 100_000_000, 20)
        setMain("current main")
        update(DatabaseProfiles.databaseFile(context, other.id), "current other")
        DatabaseProfiles.rename(context, other.id, "Current other")
        SQLiteDatabase.openDatabase(archive.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("UPDATE events SET payload='current notifications'") }
    }
    @After fun cleanup() {
        DatabaseGate.resume(); PersonalHubDatabase.closeInstance()
        if (::bundle.isInitialized) bundle.close()
        if (::zip.isInitialized) zip.delete()
        if (::archive.isInitialized) archive.delete()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "database-profiles").deleteRecursively(); recovery.deleteRecursively()
        File(context.noBackupFilesDir, "profile-restore-recovery").deleteRecursively()
        standaloneJournal.delete()
        File(mainFile.parentFile, "personalhub-pre-import-fixture.db").delete()
        RestoredBackupFiles.root(context).deleteRecursively()
        HubAutoExport.resetSchedulerForTests(); DatabaseVault.setDirectorySyncForTests(null)
    }
    private fun setMain(value: String) = PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
        "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES('restore_fixture',?)", arrayOf(value))
    private fun update(file: File, value: String) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
        it.execSQL("UPDATE hub_preferences SET json=? WHERE namespace='restore_fixture'", arrayOf(value))
    }
    private fun value(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
        it.rawQuery("SELECT json FROM hub_preferences WHERE namespace='restore_fixture'", null).use { c -> c.moveToFirst(); c.getString(0) }
    }
    private fun archiveValue() = SQLiteDatabase.openDatabase(archive.path, null, SQLiteDatabase.OPEN_READONLY).use {
        it.rawQuery("SELECT payload FROM events WHERE id=1", null).use { c -> c.moveToFirst(); c.getString(0) }
    }
    private fun assertOld() {
        assertEquals("current main", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
        assertEquals("current other", value(DatabaseProfiles.databaseFile(context, other.id)))
        assertEquals("current notifications", archiveValue())
        assertEquals("Current other", DatabaseProfiles.list(context).first { it.id == other.id }.name)
        assertFalse(BundleRestoreCoordinator.hasPending(context))
    }
    private fun assertNew() {
        assertEquals("backup main", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
        assertEquals("backup main", value(DatabaseProfiles.databaseFile(context, other.id)))
        assertEquals("backup notifications", archiveValue())
        assertEquals("Backup other", DatabaseProfiles.list(context).first { it.id == other.id }.name)
    }

    @Test fun interruptionBeforeJournalPublicationPreservesOriginalsAndUnpublishedPreimages() {
        val expectedArchiveHash = DatabaseVault.fileHash(archive)
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory.parentFile == recovery && File(directory, "before-archive.sqlite").isFile) throw ProcessDeath()
        }
        assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) }
        val operation = recovery.listFiles()!!.single()
        assertEquals(expectedArchiveHash, DatabaseVault.fileHash(File(operation, "before-archive.sqlite")))
        DatabaseVault.validate(context, File(operation, "before-main.db"))
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertFalse(operation.listFiles()!!.any { it.name.startsWith("receipt-") })
        PersonalHubDatabase.closeInstance()
        DatabaseGate.resume()
        DatabaseVault.setDirectorySyncForTests { }
        BundleRestoreCoordinator.recover(context, owner)
        assertOld()
        assertTrue(DatabaseVault.ensureStartupReady(context))
    }

    @Test fun sameDocumentUriInTwoProfilesSurvivesInterruptedRestoreAndRetry() {
        val source = "content://fixture.documents/shared"
        val ids = listOf(DatabaseProfiles.DEFAULT_PROFILE_ID, other.id)
        val contents = mapOf(ids[0] to "%PDF-1.4\nfixture\n%%EOF", ids[1] to "other profile document")
        val mime = mapOf(ids[0] to "application/pdf", ids[1] to "text/plain")
        val files = bundle.members.toMutableMap()
        val capture = File(context.cacheDir, "portable-profile-capture").also { check(it.mkdir()) }
        try {
            val profiles = bundle.metadata.profiles.map { profile ->
                val file = files.getValue(DatabaseBackupBundle.profilePath(profile.id))
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    db.execSQL("INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('shared','saf_document','Fixture',?,1,1,2)", arrayOf(source))
                }
                profile.copy(generation = DatabaseVault.validate(context, file))
            }
            val reads = mutableListOf<String>()
            val attachments = profiles.flatMap { profile ->
                ExternalFileSnapshot.capture(files.getValue(DatabaseBackupBundle.profilePath(profile.id)), profile.id, capture, files,
                    mimeType = { mime.getValue(profile.id) }) { uri ->
                    assertEquals(source, uri.toString())
                    reads += profile.id
                    contents.getValue(profile.id).byteInputStream()
                }
            }
            assertEquals(ids.toSet(), reads.toSet())
            assertEquals(2, reads.size)
            assertEquals(2, attachments.map { it.path }.distinct().size)
            val portableZip = DatabaseBackupBundle.create(context, bundle.metadata.copy(profiles = profiles, attachments = attachments), files)
            bundle.close()
            zip.delete()
            zip = portableZip
            bundle = DatabaseBackupBundle.open(context, zip, 100_000_000, 20)
        } finally { capture.deleteRecursively() }

        val previous = File(RestoredBackupFiles.newDirectory(context), RestoredBackupFiles.fileName("text/plain"))
        previous.writeText("previous document")
        val previousUri = RestoredBackupFiles.uri(context, previous)
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('shared','saf_document','Previous',?,0,1,2)",
            arrayOf(previousUri.toString()))
        val hashes = bundle.members.mapValues { DatabaseVault.fileHash(it.value) }
        val mounted = mapOf(ids[0] to mainFile, ids[1] to DatabaseProfiles.databaseFile(context, other.id))
        fun assertFiles() {
            assertEquals(hashes, bundle.members.mapValues { DatabaseVault.fileHash(it.value) })
            RestoredBackupFiles.open(context, previousUri)!!.use {
                assertEquals("previous document", it.readBytes().decodeToString())
            }
            mounted.values.forEach { file ->
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
                }
            }
        }

        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory.parentFile == recovery && File(directory, "before-archive.sqlite").isFile) throw ProcessDeath()
        }
        assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) }
        assertOld()
        assertEquals(listOf(previous.parentFile), RestoredBackupFiles.root(context).listFiles()!!.toList())
        assertFiles()
        PersonalHubDatabase.closeInstance()
        DatabaseGate.resume()
        DatabaseVault.setDirectorySyncForTests { }

        assertThrows(ProcessDeath::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "main") throw ProcessDeath() }
        }
        assertTrue(BundleRestoreCoordinator.hasPending(context))
        BundleRestoreCoordinator.recover(context, owner)
        assertOld()
        assertEquals(listOf(previous.parentFile), RestoredBackupFiles.root(context).listFiles()!!.toList())
        assertFiles()

        BundleRestoreCoordinator.restore(context, bundle, owner)
        BundleRestoreCoordinator.recover(context, owner)
        assertNew()
        assertFiles()
        val uris = mounted.map { (profile, file) ->
            val uri = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT value,persistedPermission FROM hub_resources WHERE id='shared'", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(1))
                    Uri.parse(it.getString(0))
                }
            }
            assertEquals(mime.getValue(profile), RestoredBackupFiles.mimeType(context, uri))
            RestoredBackupFiles.open(context, uri)!!.use {
                assertEquals(contents.getValue(profile), it.readBytes().decodeToString())
            }
            uri
        }
        assertEquals(2, uris.toSet().size)
        val database = PersonalHubDatabase.get(context)
        val db = database.openHelper.writableDatabase
        val group = db.query("SELECT transaction_id FROM hub_local_changes WHERE source='backup_restore' AND table_name='hub_resources'").use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }
        val undo = com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
        assertFalse(undo.available(db, group))
        assertEquals(HubActivityUndoResult.Conflict(HubActivityUndoConflict.NOT_REVERSIBLE),
            kotlinx.coroutines.runBlocking { undo.undo(database, group) })
        db.query("SELECT value FROM hub_resources WHERE id='shared'").use {
            assertTrue(it.moveToFirst())
            assertEquals(uris.first().toString(), it.getString(0))
        }
        assertFiles()
        val recaptured = DatabaseVault.prepareDatabaseBundle(context)
        try {
            DatabaseBackupBundle.open(context, recaptured, 100_000_000, 20).use { backup ->
                assertEquals(2, backup.metadata.attachments.size)
                backup.metadata.attachments.forEach { attachment ->
                    assertEquals("shared", attachment.rowId)
                    assertEquals(mime.getValue(attachment.profileId), attachment.mimeType)
                    assertEquals(contents.getValue(attachment.profileId), backup.members.getValue(attachment.path).readText())
                }
            }
        } finally { recaptured.delete() }
    }

    @Test fun failedJournalRenameLeavesOriginalsAndBlocksFurtherReplacement() {
        val pending = File(recovery, "pending.json")
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory.parentFile == recovery && File(directory, "before-archive.sqlite").isFile) {
                check(pending.mkdir())
                File(pending, "fixture-obstruction").writeText("keep")
            }
        }
        assertThrows(DatabaseImportRequiresRestart::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner)
        }
        assertTrue(pending.isDirectory)
        assertTrue(File(recovery, "pending.tmp").isFile)
        assertEquals("current main", value(mainFile))
        assertEquals("current notifications", archiveValue())
        assertEquals("Current other", DatabaseProfiles.list(context).first { it.id == other.id }.name)
        assertFalse(DatabaseVault.ensureStartupReady(context))
    }

    @Test fun completeReplacementRestoresAllParticipantsAndKeepsRecoverablePreimages() {
        BundleRestoreCoordinator.restore(context, bundle, owner)
        assertNew(); assertTrue(BundleRestoreCoordinator.hasPending(context))
        assertFalse(DatabaseStartupGate.status(context).ready)
        BundleRestoreCoordinator.recover(context, owner)
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertTrue(recovery.listFiles()!!.any { File(it, "receipt-committed.json").isFile && File(it, "before-main.db").isFile })
    }

    @Test fun completeBackupCanReplaceAnIncompatibleMainDatabase() {
        PersonalHubDatabase.closeInstance()
        val main = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        SQLiteDatabase.openDatabase(main.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 999 }
        val original = main.readBytes()

        BundleRestoreCoordinator.restore(context, bundle, owner)
        BundleRestoreCoordinator.recover(context, owner)

        assertNew()
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        val operation = recovery.listFiles()!!.single { File(it, "receipt-committed.json").isFile }
        assertArrayEquals(original, File(operation, "before-main-files/${main.name}").readBytes())
    }

    @Test fun interruptedBundleImportRestoresUnreadableMainAndItsSidecarsByteForByte() {
        PersonalHubDatabase.closeInstance()
        val main = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val original = "unreadable current database".toByteArray()
        val journal = "unreadable journal bytes".toByteArray()
        main.writeBytes(original)
        val sidecar = File(main.path + "-journal").apply { writeBytes(journal) }

        assertThrows(ProcessDeath::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "main") throw ProcessDeath() }
        }
        assertTrue(BundleRestoreCoordinator.hasPending(context))
        BundleRestoreCoordinator.recover(context, owner)

        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertArrayEquals(original, main.readBytes())
        assertArrayEquals(journal, sidecar.readBytes())
        assertEquals("current other", value(DatabaseProfiles.databaseFile(context, other.id)))
        assertEquals("current notifications", archiveValue())
        assertEquals("Current other", DatabaseProfiles.list(context).first { it.id == other.id }.name)
    }

    @Test fun pendingRecoveryKeepsCommittedWalDataFromTheClosedProfile() {
        PersonalHubDatabase.closeInstance()
        val main = mainFile
        val before = main.readBytes()
        val wal = File(main.path + "-wal")
        val walBytes = SQLiteDatabase.openDatabase(main.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            assertTrue(db.enableWriteAheadLogging())
            db.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { it.moveToFirst() }
            db.execSQL("UPDATE hub_preferences SET json='committed in WAL' WHERE namespace='restore_fixture'")
            wal.readBytes().also { assertTrue(it.size > 32) }
        }
        main.writeBytes(before)
        wal.writeBytes(walBytes)

        assertThrows(ProcessDeath::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "main") throw ProcessDeath() }
        }
        assertTrue(BundleRestoreCoordinator.hasPending(context))
        BundleRestoreCoordinator.recover(context, owner)
        assertArrayEquals(before, main.readBytes())
        assertArrayEquals(walBytes, wal.readBytes())
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertTrue(DatabaseVault.ensureStartupReady(context))
        assertEquals("committed in WAL", value(main))
        assertEquals("current other", value(DatabaseProfiles.databaseFile(context, other.id)))
        assertEquals("current notifications", archiveValue())
        assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, DatabaseProfiles.activeProfileId(context))
        SQLiteDatabase.openDatabase(main.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("PRAGMA integrity_check", null).use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
            db.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun changedRawRecoveryFileLeavesTheBundleJournalAndMountedDataInPlace() {
        PersonalHubDatabase.closeInstance()
        val main = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        main.writeText("unreadable current database")

        assertThrows(ProcessDeath::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "main") throw ProcessDeath() }
        }
        val operation = recovery.listFiles()!!.single { it.isDirectory }
        File(operation, "before-main-files/${main.name}").writeText("changed recovery image")
        val mounted = main.readBytes()

        assertThrows(IllegalArgumentException::class.java) { BundleRestoreCoordinator.recover(context, owner) }
        assertTrue(BundleRestoreCoordinator.hasPending(context))
        assertArrayEquals(mounted, main.readBytes())
        assertEquals("current notifications", archiveValue())
    }

    @Test fun legacyLongProfileNamesSurviveFullRestoreRollbackAndDetachedRestore() {
        fun savedName() = DatabaseProfiles.list(context).single { it.id == other.id }.name
        fun setLegacyName(name: String) {
            val prefs = context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE)
            val registry = JSONArray(requireNotNull(prefs.getString("profiles_json", null)))
            val profile = (0 until registry.length()).map(registry::getJSONObject).single { it.getString("id") == other.id }
            profile.put("name", name)
            check(prefs.edit().putString("profiles_json", registry.toString()).commit())
        }

        val incomingName = "Archivio ${"è".repeat(270)}"
        val currentName = "Attivo ${"è".repeat(280)}"
        setLegacyName(incomingName)
        setMain("legacy backup")
        val legacyZip = DatabaseVault.prepareDatabaseBundle(context)
        try {
            setLegacyName(currentName)
            setMain("legacy current")
            DatabaseBackupBundle.open(context, legacyZip, 100_000_000, 20).use { verified ->
                assertEquals(incomingName, verified.metadata.profiles.single { it.id == other.id }.name)
                assertThrows(IOException::class.java) {
                    BundleRestoreCoordinator.restore(context, verified, owner) {
                        if (it == "registry") throw IOException("fixture abort")
                    }
                }
                assertEquals(currentName, savedName())
                assertEquals("legacy current", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))

                BundleRestoreCoordinator.restore(context, verified, owner)
                BundleRestoreCoordinator.recover(context, owner)
                assertEquals(incomingName, savedName())
                assertEquals("legacy backup", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))

                val detached = verified.members.getValue(DatabaseBackupBundle.profilePath(other.id))
                DatabaseProfiles.delete(context, other.id)
                assertEquals(DatabaseProfile(other.id, incomingName), DatabaseVault.restoreInactiveProfile(context, Uri.fromFile(detached)))
                assertEquals(incomingName, savedName())
                assertEquals("current other", value(DatabaseProfiles.databaseFile(context, other.id)))
            }
        } finally {
            legacyZip.delete()
        }
    }

    @Test fun committedRecoveryPreservesAndReleasesTheSlotsOfRemovedProfiles() {
        val inactive = DatabaseProfiles.create(context, "Created later", DatabaseProfileInitMode.CLONE_CURRENT)
        val inactiveFile = DatabaseProfiles.databaseFile(context, inactive.id)
        update(inactiveFile, "removed inactive")
        val oldActiveFile = DatabaseProfiles.databaseFile(context, other.id)
        assertTrue(DatabaseProfiles.switch(context, other.id))
        PersonalHubDatabase.closeInstance()
        DatabaseGate.resume()
        setMain("removed active")
        assertEquals("current other", value(oldActiveFile))

        val retained = bundle.metadata.profiles.single { it.id == DatabaseProfiles.DEFAULT_PROFILE_ID }
        val removedPath = DatabaseBackupBundle.profilePath(other.id)
        val reduced = DatabaseBackupBundle.create(context, bundle.metadata.copy(profiles = listOf(retained)),
            bundle.members - removedPath)
        try {
            DatabaseBackupBundle.open(context, reduced, 100_000_000, 20).use { verified ->
                assertThrows(IOException::class.java) {
                    BundleRestoreCoordinator.restore(context, verified, owner) {
                        if (it == "registry") throw IOException("fixture abort")
                    }
                }
                assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
                assertEquals("removed active", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
                assertEquals("removed inactive", value(inactiveFile))

                assertThrows(ProcessDeath::class.java) {
                    BundleRestoreCoordinator.restore(context, verified, owner) {
                        if (it == "committed") throw ProcessDeath()
                    }
                }
                assertTrue(BundleRestoreCoordinator.hasPending(context))
                assertThrows(IllegalStateException::class.java) {
                    DatabaseVault.restoreInactiveProfile(context, Uri.fromFile(bundle.members.getValue(removedPath)))
                }
                val pending = JSONObject(File(recovery, "pending.json").readText())
                val operation = File(recovery, pending.getString("operation"))
                DatabaseVault.setDirectorySyncForTests { directory ->
                    if (directory == operation && File(operation, "detached-${other.id}").exists()) throw ProcessDeath()
                }
                try {
                    assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.recover(context, owner) }
                } finally {
                    DatabaseVault.setDirectorySyncForTests { }
                }
                assertTrue(BundleRestoreCoordinator.hasPending(context))
                assertFalse(oldActiveFile.exists())
                assertTrue(inactiveFile.exists())
                BundleRestoreCoordinator.recover(context, owner)
                BundleRestoreCoordinator.recover(context, owner)
                assertFalse(BundleRestoreCoordinator.hasPending(context))
                assertEquals(listOf(retained.id), DatabaseProfiles.list(context).map { it.id })
                assertFalse(inactiveFile.exists())
                assertFalse(oldActiveFile.exists())

                assertTrue(File(operation, "receipt-committed.json").isFile)
                assertEquals("removed active", value(File(operation, "before-main.db")))
                assertEquals("removed inactive", value(File(operation, "detached-${inactive.id}/${inactiveFile.name}")))
                assertEquals("current other", value(File(operation, "detached-${other.id}/${oldActiveFile.name}")))

                val imported = DatabaseVault.restoreInactiveProfile(context, Uri.fromFile(bundle.members.getValue(removedPath)))
                assertEquals(other.id, imported.id)
                assertEquals("backup main", value(oldActiveFile))
                assertEquals("backup main", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
            }
        } finally {
            reduced.delete()
        }
    }

    @Test fun detachedRestorePreservesStorageLeftByEarlierFullRestores() {
        val original = DatabaseProfiles.databaseFile(context, other.id)
        File(original.parentFile, "fixture-extra").writeText("preserve this storage too")
        val incoming = Uri.fromFile(bundle.members.getValue(DatabaseBackupBundle.profilePath(other.id)))
        assertThrows(IllegalArgumentException::class.java) { DatabaseVault.restoreInactiveProfile(context, incoming) }
        assertEquals("current other", value(original))

        val personal = DatabaseProfiles.active(context)
        DatabaseProfiles.replaceFromBundle(context, listOf(personal), personal.id)
        val restored = DatabaseVault.restoreInactiveProfile(context, incoming)
        assertEquals(DatabaseProfile(other.id, "Backup other"), restored)
        assertEquals("backup main", value(original))
        assertEquals(personal.id, DatabaseProfiles.activeProfileId(context))

        val preserved = File(context.noBackupFilesDir, "profile-restore-recovery").listFiles()!!.single()
        assertEquals("current other", value(File(preserved, original.name)))
        assertEquals("preserve this storage too", File(preserved, "fixture-extra").readText())
    }

    @Test fun completeRestoreCanBeFollowedByReimportOfTheRemovedPersonalProfile() {
        val personalId = DatabaseProfiles.DEFAULT_PROFILE_ID
        val personalPath = DatabaseBackupBundle.profilePath(personalId)
        val incomingPersonal = Uri.fromFile(bundle.members.getValue(personalPath))
        val metadata = bundle.metadata.copy(activeProfileId = other.id, profiles = bundle.metadata.profiles.filterNot { it.id == personalId })
        val reduced = DatabaseBackupBundle.create(context, metadata, bundle.members - personalPath)
        try {
            DatabaseBackupBundle.open(context, reduced, 100_000_000, 20).use { verified ->
                BundleRestoreCoordinator.restore(context, verified, owner)
                BundleRestoreCoordinator.recover(context, owner)
            }
            assertEquals(listOf(other.id), DatabaseProfiles.list(context).map { it.id })
            assertEquals(DatabaseProfile(personalId, "Personal"), DatabaseVault.restoreInactiveProfile(context, incomingPersonal))
            assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
            assertEquals("backup main", value(DatabaseProfiles.databaseFile(context, personalId)))
            assertThrows(IllegalArgumentException::class.java) { DatabaseVault.restoreInactiveProfile(context, incomingPersonal) }
        } finally {
            reduced.delete()
        }
    }

    @Test fun detachedImportWaitsForAnEarlierDeletionOfTheSameSlot() {
        val path = DatabaseBackupBundle.profilePath(other.id)
        val uri = Uri.fromFile(bundle.members.getValue(path))
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory.name == "database-profiles") throw IOException("fixture cleanup sync failure")
        }
        try {
            DatabaseProfiles.delete(context, other.id)
            assertFalse(DatabaseProfiles.list(context).any { it.id == other.id })
            assertTrue(DatabaseProfiles.hasPendingDeletions(context))
            assertThrows(IOException::class.java) { DatabaseVault.restoreInactiveProfile(context, uri) }
            assertFalse(DatabaseProfiles.list(context).any { it.id == other.id })
        } finally {
            DatabaseVault.setDirectorySyncForTests { }
        }

        assertEquals(other.id, DatabaseVault.restoreInactiveProfile(context, uri).id)
        assertFalse(DatabaseProfiles.hasPendingDeletions(context))
        assertTrue(DatabaseVault.ensureStartupReady(context))
        assertEquals("backup main", value(DatabaseProfiles.databaseFile(context, other.id)))
    }
    @Test fun ordinaryFailuresAtEveryMutationBoundaryRollBackAllParticipants() {
        for (point in listOf("pending", "profile:${other.id}", "main", "archive", "registry")) {
            assertThrows(IOException::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == point) throw IOException("fixture abort") } }
            assertOld()
        }
    }
    @Test fun pendingCrashCanBeRecoveredAfterClosingConnectionsAndRecoveryIsIdempotent() {
        assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "archive") throw ProcessDeath() } }
        assertTrue(BundleRestoreCoordinator.hasPending(context))
        PersonalHubDatabase.closeInstance()
        BundleRestoreCoordinator.recover(context, owner); assertOld()
        BundleRestoreCoordinator.recover(context, owner); assertOld()
    }
    @Test fun crashAfterDurableCommitKeepsNewDataAndStartupRecoveryRetiresOnlyTheMarker() {
        assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "committed") throw ProcessDeath() } }
        assertTrue(BundleRestoreCoordinator.hasPending(context)); assertNew()
        BundleRestoreCoordinator.recover(context, owner)
        assertFalse(BundleRestoreCoordinator.hasPending(context)); assertNew()
        // Public recovery is a startup operation and releases the fresh-process writer gate.
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query("SELECT 1").close()
    }

    @Test fun pendingStandaloneImportRejectsAnotherStandaloneImportAndProfileSwitch() {
        val before = pendingStandaloneImport()
        val journal = standaloneJournal.readText()
        val original = before.readBytes()
        val mounted = mainFile.readBytes()

        assertThrows(IllegalStateException::class.java) { DatabaseVault.importDatabaseFile(context, bundledMain()) }
        assertThrows(IllegalStateException::class.java) { DatabaseProfiles.switch(context, other.id) }
        assertEquals(journal, standaloneJournal.readText())
        assertArrayEquals(original, before.readBytes())
        assertArrayEquals(mounted, mainFile.readBytes())
        assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, DatabaseProfiles.activeProfileId(context))
        assertEquals("current other", value(DatabaseProfiles.databaseFile(context, other.id)))

        DatabaseVault.recoverInterruptedImport(context)
        assertFalse(standaloneJournal.exists())
        assertOld()
    }

    @Test fun pendingStandaloneImportRejectsCompleteRestoreAndBlocksStartupValidation() {
        val before = pendingStandaloneImport()
        val journal = standaloneJournal.readText()
        val original = before.readBytes()

        assertThrows(IllegalStateException::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) }
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertEquals(journal, standaloneJournal.readText())
        assertArrayEquals(original, before.readBytes())
        assertEquals("interrupted main", value(mainFile))
        assertEquals("current notifications", archiveValue())

        DatabaseVault.recoverInterruptedImport(context)
        assertTrue(DatabaseVault.ensureStartupReady(context))
        assertOld()
    }

    @Test fun pendingBundleRejectsStandaloneImportAndProfileChangesWithoutChangingRecoveryData() {
        assertThrows(ProcessDeath::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "archive") throw ProcessDeath() }
        }
        val journal = File(recovery, "pending.json")
        val journalBytes = journal.readBytes()
        val mounted = mainFile.readBytes()
        val profiles = DatabaseProfiles.list(context)

        assertThrows(IllegalStateException::class.java) { DatabaseVault.importDatabaseFile(context, bundledMain()) }
        assertThrows(IllegalStateException::class.java) { DatabaseProfiles.switch(context, other.id) }
        assertThrows(IllegalStateException::class.java) {
            DatabaseProfiles.create(context, "Too late", DatabaseProfileInitMode.EMPTY)
        }
        assertThrows(IllegalStateException::class.java) { DatabaseProfiles.rename(context, other.id, "Too late") }
        assertThrows(IllegalStateException::class.java) { DatabaseProfiles.delete(context, other.id) }
        assertThrows(IllegalStateException::class.java) { DatabaseVault.backupCurrent(context) }
        assertFalse(standaloneJournal.exists())
        assertArrayEquals(journalBytes, journal.readBytes())
        assertArrayEquals(mounted, mainFile.readBytes())
        assertEquals(profiles, DatabaseProfiles.list(context))

        BundleRestoreCoordinator.recover(context, owner)
        assertOld()
    }

    @Test fun competingLegacyJournalsAreKeptWithoutChoosingARecoveryOrder() {
        val before = File(mainFile.parentFile, "personalhub-pre-import-fixture.db")
        DatabaseVault.snapshot(context, before)
        BundleRestoreCoordinator.restore(context, bundle, owner)
        // Older builds could leave both markers on disk. Simulate that state directly.
        DatabaseVault.writeImportMarkerForTests(context, before)
        val journal = File(recovery, "pending.json")
        val bundleBytes = journal.readBytes()
        val standaloneBytes = standaloneJournal.readBytes()
        val mounted = mainFile.readBytes()

        assertThrows(IllegalStateException::class.java) { BundleRestoreCoordinator.recover(context, owner) }
        assertThrows(IllegalStateException::class.java) { DatabaseVault.recoverInterruptedImport(context) }
        assertArrayEquals(bundleBytes, journal.readBytes())
        assertArrayEquals(standaloneBytes, standaloneJournal.readBytes())
        assertArrayEquals(mounted, mainFile.readBytes())
        assertNew()
        assertFalse(DatabaseVault.ensureStartupReady(context))
    }

    @Test fun standaloneCommitRejectsMoreReplacementsAndSnapshotsUntilRestart() {
        DatabaseVault.importDatabaseFile(context, bundledMain())
        assertFalse(standaloneJournal.exists())

        assertThrows(IllegalStateException::class.java) { DatabaseVault.importDatabaseFile(context, bundledMain()) }
        assertThrows(IllegalStateException::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) }
        assertThrows(IllegalStateException::class.java) { DatabaseProfiles.switch(context, other.id) }
        assertThrows(IllegalStateException::class.java) { DatabaseVault.prepareDatabaseBundle(context) }
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals("backup main", value(mainFile))
        assertEquals("current notifications", archiveValue())

        DatabaseGate.resume()
        assertTrue(DatabaseProfiles.switch(context, other.id))
        assertEquals("current other", value(mainFile))
    }

    private fun pendingStandaloneImport(): File {
        val before = File(mainFile.parentFile, "personalhub-pre-import-fixture.db")
        DatabaseVault.snapshot(context, before)
        PersonalHubDatabase.closeInstance()
        DatabaseVault.writeImportMarkerForTests(context, before)
        update(mainFile, "interrupted main")
        return before
    }

    private fun bundledMain() = bundle.members.getValue(DatabaseBackupBundle.profilePath(DatabaseProfiles.DEFAULT_PROFILE_ID))

    @Test fun differentActiveProfileAndNewStorageCanRollBackThenCommitCorrectly() {
        val changed = bundle.members.getValue(DatabaseBackupBundle.profilePath(other.id))
        update(changed, "backup other universe")
        val metadata = bundle.metadata.copy(activeProfileId = other.id, profiles = bundle.metadata.profiles.map {
            if (it.id == other.id) it.copy(generation = DatabaseVault.validate(context, changed)) else it
        })
        val updated = DatabaseBackupBundle.create(context, metadata, bundle.members)
        bundle.close(); zip.delete(); zip = updated
        bundle = DatabaseBackupBundle.open(context, zip, 100_000_000, 20)
        val personalStorage = DatabaseProfiles.databaseFile(context, "personal")
        val personalDirectory = personalStorage.parentFile!!
        assertFalse(personalStorage.exists())
        assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "registry") throw ProcessDeath() } }
        val pending = File(recovery, "pending.json")
        val journal = JSONObject(pending.readText())
        val ownedRoot = RestoredBackupFiles.root(context)
        val owned = File(ownedRoot, journal.getString("ownedDirectory"))
        val operation = File(recovery, journal.getString("operation"))
        val beforeMain = File(operation, "before-main.db")
        val beforeArchive = File(operation, "before-archive.sqlite")
        val hashes = listOf(beforeMain, beforeArchive).map(DatabaseVault::fileHash)
        val synced = mutableSetOf<File>()
        assertTrue(personalStorage.isFile)
        assertTrue(owned.isDirectory)
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (pending.isFile && directory == personalDirectory && !personalStorage.exists()) synced += directory
            if (pending.isFile && directory == ownedRoot && !owned.exists()) {
                throw IOException("fixture portable directory sync failure")
            }
        }
        assertThrows(IOException::class.java) { BundleRestoreCoordinator.recover(context, owner) }
        assertTrue(personalDirectory in synced)
        assertTrue(pending.isFile)
        assertFalse(File(operation, "receipt-rolled_back.json").exists())
        assertFalse(DatabaseVault.ensureStartupReady(context))
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (pending.isFile && directory == ownedRoot && !owned.exists()) synced += directory
        }
        BundleRestoreCoordinator.recover(context, owner); assertOld()
        assertTrue(ownedRoot in synced)
        assertTrue(File(operation, "receipt-rolled_back.json").isFile)
        assertEquals(hashes, listOf(beforeMain, beforeArchive).map(DatabaseVault::fileHash))
        assertFalse(personalStorage.exists())
        BundleRestoreCoordinator.restore(context, bundle, owner)
        assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
        assertEquals("backup other universe", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
        assertEquals("backup main", value(personalStorage))
    }

    @Test fun postCommitFailureRequiresRestartAndDoesNotRollBackCommittedData() {
        assertThrows(BundleRestoreRequiresRestart::class.java) {
            BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "committed") throw IOException("fixture post-commit failure") }
        }
        assertNew(); assertTrue(BundleRestoreCoordinator.hasPending(context))
        assertFalse(DatabaseStartupGate.status(context).ready)
        BundleRestoreCoordinator.recover(context, owner)
        assertFalse(BundleRestoreCoordinator.hasPending(context)); assertNew()
    }

    @Test fun committedReceiptSyncFailureKeepsNewDataAndTheOldProcessGated() {
        BundleRestoreCoordinator.restore(context, bundle, owner)
        val pending = File(recovery, "pending.json")
        val operation = File(recovery, JSONObject(pending.readText()).getString("operation"))
        val receipt = File(operation, "receipt-committed.json")
        val preimage = File(operation, "before-archive.sqlite")
        val hash = DatabaseVault.fileHash(preimage)
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory == operation && receipt.exists()) throw IOException("fixture receipt sync failure")
        }
        assertThrows(IOException::class.java) { BundleRestoreCoordinator.recover(context, owner) }
        assertTrue(DatabaseGate.isReplacementFrozen())
        assertTrue(receipt.isFile)
        assertEquals(hash, DatabaseVault.fileHash(preimage))
        assertNew()
        PersonalHubDatabase.closeInstance()
        DatabaseGate.resume()
        DatabaseVault.setDirectorySyncForTests { }
        BundleRestoreCoordinator.recover(context, owner)
        assertTrue(DatabaseVault.ensureStartupReady(context))
        assertNew()
    }

    @Test fun corruptPreimageBlocksRecoveryBeforeAnyFurtherReplacementAndPreservesTheJournal() {
        assertThrows(ProcessDeath::class.java) { BundleRestoreCoordinator.restore(context, bundle, owner) { if (it == "main") throw ProcessDeath() } }
        val marker = File(recovery, "pending.json")
        val journal = JSONObject(marker.readText())
        val before = File(File(recovery, journal.getString("operation")), "before-main.db")
        before.appendBytes(byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) { BundleRestoreCoordinator.recover(context, owner) }
        assertTrue(marker.exists()); assertTrue(before.exists())
        assertEquals("backup main", value(context.getDatabasePath(PersonalHubDatabase.DB_NAME)))
        assertFalse(DatabaseVault.ensureStartupReady(context))
    }
}
