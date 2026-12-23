package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.InvalidationTracker
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import androidx.test.core.app.ApplicationProvider
import com.wordpulse.app.data.WordEntry
import com.wordpulse.app.data.WordSession
import com.gernalix.personalhub.core.database.capsules.backup.BackupExportSettings
import com.gernalix.personalhub.core.database.capsules.backup.CompleteBackupExport
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HubAutoExportDurabilityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var scheduler: RecordingScheduler

    @Before
    fun setUp() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
        scheduler = RecordingScheduler()
        HubAutoExport.registerAuxiliary(null)
        HubAutoExport.setSchedulerForTests(scheduler)
        DatabaseVault.setTransferHooksForTests(null)
        DatabaseVault.setExportPublisherFactoryForTests(null)
        DatabaseVault.setDirectorySyncForTests { }
    }

    @After
    fun tearDown() {
        PersonalHubDatabase.resetForTests()
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setTransferHooksForTests(null)
        DatabaseVault.setExportPublisherFactoryForTests(null)
        DatabaseVault.setDirectorySyncForTests(null)
        DatabaseVault.preferences(context).edit().clear().commit()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test
    fun mutationWithConfiguredFolderCreatesDurableWorkAfterGenerationChanges() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase

        db.beginTransaction()
        assertEquals(0, scheduler.autoExportRequests)
        try {
            db.execSQL(
                "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
                arrayOf("durability_test", "{}"),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        assertEquals(1, scheduler.autoExportRequests)
        assertTrue(DatabaseVault.autoExportStatus(context).stale)
    }

    @Test
    fun missingSafFolderDoesNotCreateUnrecoverableWork() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase

        db.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("no_folder_test", "{}"),
        )

        assertEquals(0, scheduler.autoExportRequests)
        assertFalse(DatabaseVault.autoExportStatus(context).folderConfigured)
    }

    @Test
    fun startInstallsPeriodicRecoveryAndDirtyCheckCanQueueOneTimeWork() {
        configureFolderPreference()
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("start_test", "{}"),
        )
        scheduler.autoExportRequests = 0
        scheduler.activeAutoExports = 0

        HubAutoExport.start(context)

        assertEquals(1, scheduler.periodicRecoveryRequests)
        assertEquals(1, scheduler.autoExportRequests)
        assertEquals(1, scheduler.activeAutoExports)
        assertEquals(ExistingWorkPolicy.KEEP, scheduler.lastPolicy)
    }

    @Test
    fun rapidWordPulseWritesCoalesceAndWorkerExportsLatestGeneration() = runBlocking {
        configureFolderPreference()
        val database = PersonalHubDatabase.get(context)
        val dao = database.wordPulseDao()
        val before = DatabaseVault.currentGeneration(context)
        dao.insertSession(WordSession(id = "rapid-session", startedAtUtcMs = 1L))
        repeat(20) { index ->
            dao.insertWord(
                WordEntry(
                    originalWord = "rapid$index",
                    normalizedWord = "rapid$index",
                    createdAtUtcMs = index + 2L,
                    sessionId = "rapid-session",
                )
            )
        }
        val latest = DatabaseVault.currentGeneration(context)
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }

        // Every domain write must dirty the export. Registry/audit trigger writes also
        // count; their internal number is not the coalescing/export contract.
        assertTrue(latest >= before + 21)
        assertEquals(1, scheduler.activeAutoExports)
        assertEquals(ExistingWorkPolicy.KEEP, scheduler.lastPolicy)
        assertTrue(HubAutoExport.exportUntilClean(context) { false })
        assertEquals(latest, DatabaseVault.exportedGeneration(context))
        assertFalse(HubAutoExport.dirty(context))
        val bundleFile = File(context.cacheDir, "rapid-wordpulse-export.zip")
        bundleFile.writeBytes(publisher.files.values.single())
        try {
          DatabaseBackupBundle.open(context, bundleFile, 100_000_000, 20).use { bundle ->
            val exported = bundle.members.getValue("profiles/personal.db")
            assertEquals(latest, DatabaseVault.validate(context, exported))
            android.database.sqlite.SQLiteDatabase.openDatabase(
                exported.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { db ->
                db.rawQuery("SELECT COUNT(*) FROM wordpulse_sessions WHERE id='rapid-session'", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
                db.rawQuery("SELECT COUNT(*) FROM word_entries WHERE session_id='rapid-session'", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(20, it.getInt(0))
                }
            }
          }
        } finally {
            bundleFile.delete()
        }
    }

    @Test
    fun requestIfDirtySkipsCleanStateAndQueuesDirtyState() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val current = DatabaseVault.currentGeneration(context)
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> RecordingExportPublisher() }
        assertTrue(CompleteBackupExport.export(context))
        scheduler.autoExportRequests = 0
        scheduler.activeAutoExports = 0

        HubAutoExport.requestIfDirty(context)
        assertEquals(0, scheduler.autoExportRequests)

        db.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("dirty_request_test", "{}"),
        )

        assertEquals(1, scheduler.autoExportRequests)
    }

    @Test
    fun roomBookkeepingAndReadTransactionsSkipTheCompleteBackupCheck() = runBlocking {
        configureFolderPreference()
        val room = PersonalHubDatabase.get(context)
        val db = room.openHelper.writableDatabase
        val before = DatabaseVault.currentGeneration(context)
        val revisionReads = AtomicInteger()
        HubAutoExport.registerAuxiliary(object : AuxiliaryDatabaseExport {
            override val fileName = "test_archive.sqlite"
            override fun revision(context: Context): Long = revisionReads.incrementAndGet().toLong()
            override fun snapshot(context: Context, target: File): Long = error("not reached")
        })
        val observer = object : InvalidationTracker.Observer("hub_preferences") {
            override fun onInvalidated(tables: Set<String>) = Unit
        }

        room.invalidationTracker.addObserver(observer)
        try {
            room.withTransaction {
                assertEquals(before, DatabaseVault.currentGeneration(context))
            }
            assertEquals(0, revisionReads.get())

            room.withTransaction {
                db.execSQL("INSERT INTO hub_preferences VALUES('room_commit', '{}')")
            }
            assertTrue(DatabaseVault.currentGeneration(context) > before)
            assertEquals(1, revisionReads.get())
        } finally {
            room.invalidationTracker.removeObserver(observer)
        }
    }

    @Test
    fun rolledBackAndEmptyTransactionsDoNotQueueAlreadyDirtyBackup() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.execSQL("INSERT INTO hub_preferences VALUES('already_dirty', '{}')")
        val before = DatabaseVault.currentGeneration(context)
        scheduler.autoExportRequests = 0

        db.beginTransaction()
        try {
            db.execSQL("INSERT INTO hub_preferences VALUES('rolled_back', '{}')")
        } finally {
            db.endTransaction()
        }
        db.beginTransaction()
        try {
            db.execSQL("UPDATE hub_preferences SET json='{}' WHERE namespace='missing'")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        assertEquals(before, DatabaseVault.currentGeneration(context))
        assertEquals(0, scheduler.autoExportRequests)

        db.beginTransaction()
        try {
            db.beginTransaction()
            try {
                db.execSQL("INSERT INTO hub_preferences VALUES('nested_commit', '{}')")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            assertEquals(0, scheduler.autoExportRequests)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        assertTrue(DatabaseVault.currentGeneration(context) > before)
        assertEquals(1, scheduler.autoExportRequests)
    }

    @Test
    fun nestedReadDoesNotHideTheOuterWriteTransaction() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("INSERT INTO hub_preferences VALUES('outer_write', '{}')")
            db.beginTransactionReadOnly()
            try {
                db.query("SELECT 1").use { assertTrue(it.moveToFirst()) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            assertEquals(0, scheduler.autoExportRequests)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        db.query("SELECT 1 FROM hub_git_edit_context").use { assertFalse(it.moveToFirst()) }
        db.query("SELECT 1 FROM hub_preferences WHERE namespace='outer_write'").use { assertTrue(it.moveToFirst()) }
        assertEquals(1, scheduler.autoExportRequests)
    }

    @Test
    fun enqueueFailureIsPersistedForVisibility() {
        configureFolderPreference()
        scheduler.failure = IllegalStateException("provider unavailable")

        val error = runCatching { HubAutoExport.request(context) }.exceptionOrNull()

        assertNotNull(error)
        assertNotNull(CompleteBackupExport.error(context))
        assertEquals(CompleteBackupExport.error(context), DatabaseVault.autoExportStatus(context).lastError)
        assertFalse(requireNotNull(CompleteBackupExport.error(context)).contains("provider unavailable"))
    }

    @Test
    fun failedSchedulingDoesNotTurnCommittedSqlIntoFailureOrSkipObservers() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        scheduler.failure = IllegalStateException("simulated enqueue failure")
        var observed = 0
        val observer: () -> Unit = { observed += 1 }
        DatabaseGate.addMutationObserver(observer)
        try {
            val error = runCatching {
                db.beginTransaction()
                try {
                    db.execSQL("INSERT INTO hub_preferences VALUES('committed', '{}')")
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }.exceptionOrNull()
            db.query("SELECT json FROM hub_preferences WHERE namespace='committed'").use {
                assertTrue(it.moveToFirst())
                assertEquals("{}", it.getString(0))
            }
            assertNotNull(CompleteBackupExport.error(context))
            assertNull(error)
            assertEquals(1, observed)
        } finally {
            DatabaseGate.removeMutationObserver(observer)
        }

        scheduler.failure = null
        val scheduledBefore = scheduler.autoExportRequests
        HubAutoExport.requestIfDirty(context)
        assertEquals(scheduledBefore + 1, scheduler.autoExportRequests)
    }

    @Test
    fun failedDirtyCheckIsVisibleWithoutBreakingAnAutocommit() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        HubAutoExport.registerAuxiliary(object : AuxiliaryDatabaseExport {
            override val fileName = "test_archive.sqlite"
            override fun revision(context: Context): Long = error("simulated revision failure")
            override fun snapshot(context: Context, target: File): Long = error("not reached")
        })

        db.execSQL("INSERT INTO hub_preferences VALUES('autocommit', '{}')")

        db.query("SELECT json FROM hub_preferences WHERE namespace='autocommit'").use {
            assertTrue(it.moveToFirst())
            assertEquals("{}", it.getString(0))
        }
        assertNotNull(CompleteBackupExport.error(context))
    }

    @Test
    fun failureAfterStandaloneImportJournalRetirementDoesNotReportARollback() = withStandaloneImportFixture { incoming, pending ->
        val failure = IllegalStateException("injected sync failure after journal retirement")
        var published = false
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory == context.filesDir) {
                if (pending.isFile) published = true
                else if (published) throw failure
            }
        }

        val error = assertThrows(DatabaseImportRequiresRestart::class.java) {
            DatabaseVault.importDatabaseFile(context, incoming)
        }
        assertTrue(published)
        assertFalse(pending.exists())
        assertTrue(error.committed)
        assertSame(failure, error.cause)
        assertMountedImportFixture("incoming_fixture")
        assertTrue(context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!.listFiles().orEmpty()
            .any { it.name.startsWith("personalhub-pre-import-") && it.name.endsWith(".db") })
        assertImportGateRemainsFrozen()
    }

    @Test
    fun failedStandaloneImportRollsBackBeforeRetiringTheJournal() = withStandaloneImportFixture { incoming, pending ->
        val databaseDirectory = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile
        val writeFailure = IllegalStateException("injected failure while replacing the database")
        var replacementFailed = false
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory == databaseDirectory && pending.isFile && !replacementFailed) {
                replacementFailed = true
                throw writeFailure
            }
        }

        val error = assertThrows(ImportRolledBack::class.java) { DatabaseVault.importDatabaseFile(context, incoming) }
        assertSame(writeFailure, error.cause)
        assertFalse(pending.exists())
        val restored = PersonalHubDatabase.get(context).openHelper.readableDatabase
        restored.query("SELECT namespace FROM hub_preferences WHERE namespace IN ('incoming_fixture', 'old_fixture')").use {
            assertTrue(it.moveToFirst())
            assertEquals("old_fixture", it.getString(0))
            assertFalse(it.moveToNext())
        }
    }

    @Test
    fun interruptedStandaloneImportRollbackKeepsItsJournalAndFreezesTheOldRuntime() = withStandaloneImportFixture { incoming, pending ->
        val databaseDirectory = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile
        val writeFailure = IllegalStateException("injected failure while replacing the database")
        val rollbackFailure = IllegalStateException("injected failure while restoring the previous database")
        var attempts = 0
        DatabaseVault.setDirectorySyncForTests { directory ->
            if (directory == databaseDirectory && pending.isFile) {
                attempts += 1
                throw if (attempts == 1) writeFailure else rollbackFailure
            }
        }

        val error = assertThrows(DatabaseImportRequiresRestart::class.java) {
            DatabaseVault.importDatabaseFile(context, incoming)
        }
        assertFalse(error.committed)
        assertSame(writeFailure, error.cause)
        assertEquals(listOf(rollbackFailure), writeFailure.suppressed.toList())
        assertEquals(2, attempts)
        assertTrue(pending.isFile)
        assertImportGateRemainsFrozen()

        DatabaseVault.setDirectorySyncForTests { }
        PersonalHubDatabase.resetForTests()
        DatabaseVault.recoverInterruptedImport(context)
        assertFalse(pending.exists())
        assertMountedImportFixture("old_fixture")
    }

    private fun withStandaloneImportFixture(test: (incoming: File, pending: File) -> Unit) {
        val database = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val incoming = File.createTempFile("standalone-import-", ".db", context.cacheDir)
        val pending = File(context.filesDir, "personalhub-import.pending")
        try {
            DatabaseVault.snapshot(context, incoming)
            SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("INSERT INTO hub_preferences VALUES('incoming_fixture', '{}')")
            }
            database.execSQL("INSERT INTO hub_preferences VALUES('old_fixture', '{}')")
            test(incoming, pending)
        } finally {
            DatabaseVault.setDirectorySyncForTests { }
            PersonalHubDatabase.resetForTests()
            DatabaseGate.resume()
            if (pending.exists()) DatabaseVault.recoverInterruptedImport(context)
            DatabaseVault.cleanupOrphanedPreImportBackups(context)
            incoming.delete()
        }
    }

    private fun assertMountedImportFixture(expected: String) {
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(PersonalHubDatabase.DB_NAME).path, null, SQLiteDatabase.OPEN_READONLY,
        ).use { mounted ->
            mounted.rawQuery("SELECT namespace FROM hub_preferences WHERE namespace IN ('incoming_fixture', 'old_fixture')", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(expected, it.getString(0))
                assertFalse(it.moveToNext())
            }
        }
    }

    private fun assertImportGateRemainsFrozen() {
        val ready = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val reader = Thread {
            ready.countDown()
            DatabaseGate.access { entered.countDown() }
        }.apply { start() }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertFalse("The old runtime must wait for restart", entered.await(200, TimeUnit.MILLISECONDS))
        } finally {
            DatabaseGate.resume()
            reader.join(5_000)
        }
        assertFalse(reader.isAlive)
    }

    @Test
    fun failedBackupSchedulingDoesNotRollBackAVerifiedDatabaseImport() {
        configureFolderPreference()
        val database = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val incoming = File.createTempFile("verified-import-", ".db", context.cacheDir)
        try {
            DatabaseVault.snapshot(context, incoming)
            SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("INSERT INTO hub_preferences VALUES('incoming_fixture', '{}')")
            }
            database.execSQL("INSERT INTO hub_preferences VALUES('old_fixture', '{}')")
            scheduler.failure = IllegalStateException("simulated enqueue failure after verified import")

            try {
                DatabaseVault.importDatabase(context, Uri.fromFile(incoming))
            } finally {
                DatabaseGate.resume()
            }

            DatabaseVault.recoverInterruptedImport(context)
            val restored = PersonalHubDatabase.get(context).openHelper.readableDatabase
            restored.query("SELECT namespace FROM hub_preferences WHERE namespace IN ('incoming_fixture', 'old_fixture')").use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("incoming_fixture", it.getString(0))
            }
            assertNotNull(CompleteBackupExport.error(context))
        } finally {
            incoming.delete()
        }
    }

    @Test
    fun legacyGenerationMarkerCannotDeclareACompleteBackupHealthy() {
        configureFolderPreference()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("generation_test", "{}"),
        )
        val current = DatabaseVault.currentGeneration(context)

        assertEquals(-1, DatabaseVault.exportedGeneration(context))
        assertTrue(DatabaseVault.autoExportStatus(context).stale)

        DatabaseVault.preferences(context).edit()
            .putLong("exported_generation", current)
            .putLong("exported_at", 1234L)
            .remove("error")
            .commit()

        val status = DatabaseVault.autoExportStatus(context)
        assertEquals(current, status.exportedGeneration)
        assertTrue(status.stale)
        assertEquals(0, status.lastSuccessfulExportAt)
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> RecordingExportPublisher() }
        assertTrue(CompleteBackupExport.export(context))
        assertFalse(DatabaseVault.autoExportStatus(context).stale)
        assertTrue(DatabaseVault.autoExportStatus(context).lastSuccessfulExportAt > 0)
    }

    @Test
    fun validInterruptedImportRollsBackAndRetiresMarker() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)", arrayOf("rollback_test", "{\"value\":\"before\"}"))
        val backup = File(context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile, "personalhub-pre-import-rollback.db")
        assertTrue(DatabaseVault.backupCurrent(context).renameTo(backup))
        db.execSQL("UPDATE hub_preferences SET json=? WHERE namespace=?", arrayOf("{\"value\":\"after\"}", "rollback_test"))
        DatabaseVault.writeImportMarkerForTests(context, backup)
        PersonalHubDatabase.resetForTests()

        DatabaseVault.recoverInterruptedImport(context)

        val restored = PersonalHubDatabase.get(context).openHelper.readableDatabase
            .query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf("rollback_test"))
            .use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getString(0)
            }
        assertEquals("{\"value\":\"before\"}", restored)
        assertFalse(File(context.filesDir, "personalhub-import.pending").exists())
        assertFalse(backup.exists())
    }

    @Test
    fun standaloneLegacyJournalRecoversAnOlderSQLiteVersionWithoutMigratingIt() = withStandaloneImportFixture { incoming, pending ->
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val backup = File(target.parentFile, "personalhub-pre-import-legacy.db")
        incoming.copyTo(backup)
        SQLiteDatabase.openDatabase(backup.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 25 }
        val hash = DatabaseVault.fileHash(backup)
        DatabaseVault.writeImportMarkerForTests(context, backup)
        PersonalHubDatabase.resetForTests()
        DatabaseVault.recoverInterruptedImport(context)
        assertEquals(hash, DatabaseVault.fileHash(target))
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { assertEquals(25, it.version) }
        assertFalse(pending.exists())
    }

    @Test
    fun damagedImportMarkersDoNotCrashOrDeleteRecoveryCopies() {
        val backup = DatabaseVault.backupCurrent(context)
        val marker = File(context.filesDir, "personalhub-import.pending")
        marker.writeText("")

        DatabaseVault.recoverInterruptedImport(context)

        assertTrue(backup.exists())
        assertFalse(marker.exists())
        assertTrue(File(context.filesDir, "personalhub-import.pending.damaged").exists())
        assertEquals(
            "Invalid interrupted import marker was preserved; recovery backups were preserved",
            DatabaseVault.error(context),
        )

        File(context.filesDir, "personalhub-import.pending.damaged").delete()
        marker.writeText("/not/a/valid/backup")

        DatabaseVault.recoverInterruptedImport(context)

        assertTrue(backup.exists())
        assertFalse(marker.exists())
        assertTrue(File(context.filesDir, "personalhub-import.pending.damaged").exists())
    }

    @Test
    fun orphanCleanupLeavesBothPreimagesAfterQuarantine() = withStandaloneImportFixture { incoming, pending ->
        val directory = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!
        val first = File(directory, "personalhub-pre-import-lost-owner-first.db")
        val second = File(directory, "personalhub-pre-import-lost-owner-second.db")
        DatabaseVault.snapshot(context, first)
        incoming.copyTo(second)
        val hashes = listOf(first, second).map(DatabaseVault::fileHash)
        pending.writeText("interrupted marker without owner")
        PersonalHubDatabase.resetForTests()
        DatabaseVault.recoverInterruptedImport(context)
        DatabaseVault.cleanupOrphanedPreImportBackups(context)
        assertTrue(first.isFile && second.isFile)
        assertEquals(hashes, listOf(first, second).map(DatabaseVault::fileHash))
    }

    @Test
    fun standalonePreimageDirectoryIsSyncedBeforeMarkerPublication() = withStandaloneImportFixture { incoming, pending ->
        val directory = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!
        var parentSynced = false
        DatabaseVault.setDirectorySyncForTests { path ->
            if (path == directory && !pending.exists() &&
                directory.listFiles()!!.any { it.name.startsWith("personalhub-pre-import-") }) parentSynced = true
        }
        DatabaseVault.setTransferHooksForTests(object : DatabaseVault.TransferHooks {
            override fun beforeImportMarkerPublish(temp: File, final: File) {
                assertTrue(parentSynced)
            }
        })
        try {
            DatabaseVault.importDatabaseFile(context, incoming)
            assertMountedImportFixture("incoming_fixture")
        } finally {
            DatabaseVault.setTransferHooksForTests(null)
        }
    }

    @Test
    fun ambiguousMarkerPreservesDistinctPreimagesAcrossReopenAndImport() = withStandaloneImportFixture { incoming, pending ->
        val directory = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!
        val first = File(directory, "personalhub-pre-import-first.db")
        val second = File(directory, "personalhub-pre-import-second.db")
        DatabaseVault.snapshot(context, first)
        incoming.copyTo(second)
        val hashes = listOf(first, second).map(DatabaseVault::fileHash)
        val damaged = File(context.filesDir, "${pending.name}.damaged")
        pending.writeText("first interrupted marker")
        PersonalHubDatabase.resetForTests()
        DatabaseVault.recoverInterruptedImport(context)
        assertEquals("first interrupted marker", damaged.readText())
        pending.writeText("second interrupted marker")
        DatabaseVault.recoverInterruptedImport(context)
        DatabaseVault.recoverInterruptedImport(context)
        DatabaseVault.importDatabaseFile(context, incoming)
        assertMountedImportFixture("incoming_fixture")
        assertEquals("first interrupted marker", damaged.readText())
        assertTrue(context.filesDir.listFiles()!!.any { it.name.startsWith(damaged.name) && it.readText() == "second interrupted marker" })
        listOf(first, second).forEachIndexed { i, file ->
            assertTrue(file.isFile)
            assertEquals(hashes[i], DatabaseVault.fileHash(file))
            DatabaseVault.validate(context, file)
        }
    }

    @Test
    fun unreadableProfileJournalKeepsIntentAndBlocksStartupAcrossRecovery() = withStandaloneImportFixture { _, pending ->
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val profiles = context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE)
        val other = DatabaseProfiles.create(context, "Recovery fixture", DatabaseProfileInitMode.CLONE_CURRENT)
        profiles.edit().putString("pending_switch_from", "personal").putString("pending_switch_to", other.id)
            .putString("active_profile", other.id).commit()
        pending.writeText("cannot attribute the mounted image")
        PersonalHubDatabase.resetForTests()
        val hash = DatabaseVault.fileHash(target)
        try {
            repeat(2) {
                runCatching { DatabaseVault.recoverInterruptedImport(context) }
                assertFalse(DatabaseVault.ensureStartupReady(context))
                assertEquals("personal", profiles.getString("pending_switch_from", null))
                assertEquals(other.id, profiles.getString("pending_switch_to", null))
                assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
                assertEquals(hash, DatabaseVault.fileHash(target))
            }
        } finally {
            pending.delete()
            profiles.edit().clear().commit()
        }
    }

    @Test
    fun ordinaryPreimageCannotReplaceMainIfTargetSidecarCannotBeRetired() = withStandaloneImportFixture { incoming, pending ->
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val preimage = File(target.parentFile, "personalhub-pre-import-sidecar.db")
        incoming.copyTo(preimage)
        DatabaseVault.writeImportMarkerForTests(context, preimage)
        PersonalHubDatabase.resetForTests()
        val hash = DatabaseVault.fileHash(target)
        val blocked = File(target.path + "-wal")
        check(blocked.mkdir())
        val obstruction = File(blocked, "fixture-obstruction").apply { writeText("keep") }
        try {
            assertThrows(java.io.IOException::class.java) { DatabaseVault.recoverInterruptedImport(context) }
            assertTrue(pending.isFile)
            assertEquals(hash, DatabaseVault.fileHash(target))
            assertEquals("keep", obstruction.readText())
            assertFalse(DatabaseVault.ensureStartupReady(context))
        } finally {
            obstruction.delete()
            blocked.delete()
            pending.delete()
            preimage.delete()
        }
    }

    @Test
    fun corruptOrdinaryPreimageLeavesMountedDbAndMarkerIntact() = withStandaloneImportFixture { _, pending ->
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val before = File(target.parentFile, "personalhub-pre-import-corrupt.db")
        before.writeText("truncated SQLite fixture")
        DatabaseVault.writeImportMarkerForTests(context, before)
        PersonalHubDatabase.resetForTests()
        val hash = DatabaseVault.fileHash(target)
        try {
            assertThrows(Exception::class.java) { DatabaseVault.recoverInterruptedImport(context) }
            assertTrue(pending.isFile)
            assertEquals(hash, DatabaseVault.fileHash(target))
            assertMountedImportFixture("old_fixture")
            assertFalse(DatabaseVault.ensureStartupReady(context))
        } finally {
            pending.delete()
            before.delete()
        }
    }

    @Test
    fun importMarkerPublicationDoesNotExposePartialFinalMarker() {
        val backup = DatabaseVault.backupCurrent(context)
        DatabaseVault.setTransferHooksForTests(object : DatabaseVault.TransferHooks {
            override fun beforeImportMarkerPublish(temp: File, final: File) {
                throw IllegalStateException("interrupted before marker publish")
            }
        })

        val error = runCatching { DatabaseVault.writeImportMarkerForTests(context, backup) }.exceptionOrNull()

        assertNotNull(error)
        assertFalse(File(context.filesDir, "personalhub-import.pending").exists())
        assertTrue(context.filesDir.listFiles().orEmpty().none { it.name.startsWith("personalhub-import.pending.") && it.name.endsWith(".tmp") })
    }

    @Test
    fun stagedWriteFailureKeepsPreviousCanonicalWithoutMarkingSuccess() {
        configureFolderPreference()
        val oldSnapshot = DatabaseVault.backupCurrent(context)
        val oldBytes = oldSnapshot.readBytes()
        oldSnapshot.delete()
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("failed_publish_test", "{}"),
        )
        val publisher = RecordingExportPublisher(failCanonicalWrite = true)
        publisher.files[PersonalHubDatabase.DB_NAME] = oldBytes
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }

        val error = runCatching { DatabaseVault.exportNow(context) }.exceptionOrNull()

        assertNotNull(error)
        assertEquals(oldBytes.toList(), requireNotNull(publisher.files[PersonalHubDatabase.DB_NAME]).toList())
        assertFalse(publisher.files.containsKey("personalhub.db.tmp"))
        assertFalse(publisher.files.containsKey("personalhub.db.old.tmp"))
        assertFalse(publisher.files.containsKey("personalhub.db.bak"))
        assertEquals(-1, DatabaseVault.exportedGeneration(context))
        assertEquals("simulated canonical write failure", DatabaseVault.error(context))
    }

    @Test
    fun canonicalReadbackFailureCannotAdvanceSuccessMarker() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher(corruptCanonicalReadback = true)
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }

        val error = runCatching { DatabaseVault.exportNow(context) }.exceptionOrNull()

        assertNotNull(error)
        assertEquals("Invalid SQLite file", DatabaseVault.error(context))
        assertEquals(-1, DatabaseVault.exportedGeneration(context))
        assertFalse(publisher.files.containsKey(PersonalHubDatabase.DB_NAME))
        assertFalse(publisher.files.containsKey("personalhub.db.tmp"))
        assertFalse(publisher.files.containsKey("personalhub.db.old.tmp"))
    }

    @Test
    fun promoteRenameFailureRestoresPreviousCanonical() {
        configureFolderPreference()
        val oldSnapshot = DatabaseVault.backupCurrent(context)
        val oldBytes = oldSnapshot.readBytes()
        oldSnapshot.delete()
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("rename_failure_test", "{}"),
        )
        val publisher = RecordingExportPublisher(failPromoteRename = true)
        publisher.files[PersonalHubDatabase.DB_NAME] = oldBytes
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }

        val error = runCatching { DatabaseVault.exportNow(context) }.exceptionOrNull()

        assertNotNull(error)
        assertEquals(oldBytes.toList(), requireNotNull(publisher.files[PersonalHubDatabase.DB_NAME]).toList())
        assertFalse(publisher.files.containsKey("personalhub.db.tmp"))
        assertFalse(publisher.files.containsKey("personalhub.db.old.tmp"))
        assertEquals(-1, DatabaseVault.exportedGeneration(context))
    }

    @Test
    fun providerRenamedStagedExportIsRejected() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher(createdCanonicalName = "personalhub (1).db")
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }

        val error = runCatching { DatabaseVault.exportNow(context) }.exceptionOrNull()

        assertNotNull(error)
        assertEquals(-1, DatabaseVault.exportedGeneration(context))
        assertFalse(publisher.files.containsKey("personalhub (1).db"))
        assertEquals("Provider created personalhub (1).db instead of personalhub.db.tmp", DatabaseVault.error(context))
    }

    @Test
    fun invalidCanonicalIsReplacedAndLegacyBackupIsRetired() {
        configureFolderPreference()
        val oldSnapshot = DatabaseVault.backupCurrent(context)
        val oldBytes = oldSnapshot.readBytes()
        oldSnapshot.delete()
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("recovery_test", "{}"),
        )
        val current = DatabaseVault.currentGeneration(context)
        val publisher = RecordingExportPublisher()
        publisher.files[PersonalHubDatabase.DB_NAME] = byteArrayOf(0)
        publisher.files["personalhub.db.bak"] = oldBytes
        publisher.files["personalhub (1).db"] = oldBytes
        publisher.files["personalhub-legacy.tmp"] = oldBytes
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }

        assertTrue(DatabaseVault.exportNow(context))

        assertEquals(current, DatabaseVault.exportedGeneration(context))
        assertFalse(publisher.files.containsKey("personalhub.db.bak"))
        assertFalse(publisher.files.containsKey("personalhub.db.tmp"))
        assertFalse(publisher.files.containsKey("personalhub.db.old.tmp"))
        assertEquals(setOf(PersonalHubDatabase.DB_NAME), publisher.files.keys)
        val exported = File(context.cacheDir, "recovered-canonical.db")
        exported.writeBytes(requireNotNull(publisher.files[PersonalHubDatabase.DB_NAME]))
        try {
            assertEquals(current, DatabaseVault.validate(context, exported))
        } finally {
            exported.delete()
        }
    }

    @Test
    fun secondExportUsesPersistedDocumentIdentityWithoutDirectoryListing() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        assertTrue(DatabaseVault.exportNow(context))
        assertEquals(PersonalHubDatabase.DB_NAME, DatabaseVault.preferences(context).getString(DatabaseVault.CANONICAL_DOCUMENT_URI, null))

        publisher.listingsVisible = false
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf("second_identity_export", "{}"),
        )
        val latest = DatabaseVault.currentGeneration(context)

        assertTrue(DatabaseVault.exportNow(context))
        assertEquals(latest, DatabaseVault.exportedGeneration(context))
        assertEquals(PersonalHubDatabase.DB_NAME, DatabaseVault.preferences(context).getString(DatabaseVault.CANONICAL_DOCUMENT_URI, null))
    }

    @Test
    fun legacyAuxiliaryExportApiDoesNotRecopyTheMainDatabase() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val fixture = File(context.cacheDir, "backup-notifications-fixture.sqlite")
        fixture.delete()
        val sql = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(fixture, null)
        sql.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY, text TEXT)")
        sql.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY)")
        sql.execSQL("CREATE TABLE people_mappings(id INTEGER PRIMARY KEY)")
        sql.execSQL("CREATE TABLE export_revision(id INTEGER PRIMARY KEY, revision INTEGER)")
        sql.execSQL("INSERT INTO export_revision VALUES(1,0)")
        sql.close()
        val source = object : AuxiliaryDatabaseExport {
            override val fileName = "notifications.sqlite"
            override fun revision(context: Context) =
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    fixture.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                ).use { copy ->
                    copy.rawQuery("SELECT revision FROM export_revision WHERE id=1", null).use {
                        assertTrue(it.moveToFirst()); it.getLong(0)
                    }
                }
            override fun snapshot(context: Context, target: File): Long {
                val value = revision(context)
                fixture.copyTo(target, overwrite = true)
                return value
            }
        }
        try {
            assertTrue(DatabaseVault.exportNow(context))
            val originalMain = publisher.files.getValue(PersonalHubDatabase.DB_NAME).copyOf()
            HubAutoExport.registerAuxiliary(source)
            assertTrue(DatabaseVault.exportAuxiliaryNow(context, source))
            assertEquals(setOf(PersonalHubDatabase.DB_NAME, "notifications.sqlite"), publisher.files.keys)
            assertEquals(0L, DatabaseVault.preferences(context).getLong("exported_auxiliary_revision", -1))
            assertTrue(originalMain.contentEquals(publisher.files.getValue(PersonalHubDatabase.DB_NAME)))

            android.database.sqlite.SQLiteDatabase.openDatabase(
                fixture.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            ).use {
                it.execSQL("INSERT INTO events VALUES(1,'new notification')")
                it.execSQL("UPDATE export_revision SET revision=revision+1 WHERE id=1")
            }
            assertTrue(DatabaseVault.exportAuxiliaryNow(context, source))
            assertEquals(1L, DatabaseVault.preferences(context).getLong("exported_auxiliary_revision", -1))
            assertTrue(originalMain.contentEquals(publisher.files.getValue(PersonalHubDatabase.DB_NAME)))
            val copy = File(context.cacheDir, "readback-notifications.sqlite")
            try {
                copy.writeBytes(publisher.files.getValue("notifications.sqlite"))
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    copy.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                ).use {
                    it.rawQuery("SELECT COUNT(*) FROM events", null).use { rows ->
                        assertTrue(rows.moveToFirst()); assertEquals(1, rows.getInt(0))
                    }
                }
            } finally { copy.delete() }
        } finally { fixture.delete() }
    }

    @Test
    fun inactiveProfileExportsAndRestoresWithOriginalIdentityAndRows() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val active = PersonalHubDatabase.get(context).openHelper.writableDatabase
        active.execSQL("INSERT INTO sessions(id,title,start_ms,created_at_ms,updated_at_ms) VALUES(101,'Profile session',1,1,1)")
        assertTrue(DatabaseVault.exportNow(context))
        val activeBytes = publisher.files.getValue(PersonalHubDatabase.DB_NAME).copyOf()
        val profile = DatabaseProfiles.create(context, "Work", DatabaseProfileInitMode.CLONE_CURRENT)
        val name = DatabaseProfiles.exportFileName(profile.id)
        assertTrue(DatabaseVault.inactiveProfilesDirty(context))
        assertTrue(DatabaseVault.exportInactiveProfiles(context))
        assertTrue(activeBytes.contentEquals(publisher.files.getValue(PersonalHubDatabase.DB_NAME)))

        DatabaseProfiles.rename(context, profile.id, "Renamed work")
        assertTrue(DatabaseVault.inactiveProfilesDirty(context))
        assertTrue(DatabaseVault.exportInactiveProfiles(context))
        val exported = File(context.cacheDir, name)
        try {
            exported.writeBytes(publisher.files.getValue(name))
            val uri = android.net.Uri.fromFile(exported)
            assertTrue(runCatching { DatabaseVault.restoreInactiveProfile(context, uri) }.isFailure)
            DatabaseProfiles.delete(context, profile.id)
            val restored = DatabaseVault.restoreInactiveProfile(context, uri)
            assertEquals(DatabaseProfile(profile.id, "Renamed work"), restored)
            assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, DatabaseProfiles.activeProfileId(context))
            android.database.sqlite.SQLiteDatabase.openDatabase(
                DatabaseProfiles.databaseFile(context, profile.id).path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { db ->
                db.rawQuery("SELECT title FROM sessions WHERE id=101", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("Profile session", rows.getString(0))
                    assertFalse(rows.moveToNext())
                }
            }
        } finally {
            DatabaseProfiles.list(context).firstOrNull { it.id == profile.id }?.let {
                DatabaseProfiles.delete(context, it.id)
            }
            exported.delete()
        }
    }

    @Test
    fun emptyLegacySettingsRemainEmptyAfterRestoreDespiteNewDeviceValues() {
        verifyEmptyLegacySettingsRestore(includeExcludedValue = false)
    }

    @Test
    fun profileCopyAndRawImportKeepBackupHistoryPayloadIndexStatisticsAndUndoMarkersTogether() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val tracking = com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
        tracking.install(db, enqueueAll = false)
        tracking.uninstall(db)
        db.execSQL("""INSERT INTO hub_git_events(id,occurred_at,author,source,group_id,table_name,operation,row_key,columns,before_payload,after_payload)
            VALUES('unsent-backup-event',1234,'synthetic','editor','old-group','contacts','UPDATE','31','name',hex(quote('Before')),hex(quote('After')))""")
        val archived = com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
        fun seed(id: String, title: String) {
            archived.preserveEvent(db, org.json.JSONObject().put("format_version", 1).put("event_id", id)
                .put("timestamp_ms", 1234).put("table", "contacts").put("operation", "update")
                .put("row_key", "31").put("group_id", "saved-group")
                .put("before", org.json.JSONObject().put("title", title)).put("after", org.json.JSONObject().put("title", "After")))
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha,reverted_by)
                VALUES(?,1234,'synthetic','editor','saved-group','contacts','UPDATE','31','title','offline','offline','saved-undo')""", arrayOf(id))
        }
        seed("backup-event", "Backup value")
        db.execSQL("""INSERT INTO hub_git_history_field_stats(table_name,row_key,column_name,last_occurred_at,interval_sum_ms,interval_count)
            VALUES('contacts','31','title',1234,20,1)""")
        db.execSQL("INSERT INTO hub_git_applied_patches(id,applied_at,metadata_json) VALUES('backup-patch',1234,'{}')")
        val saved = File.createTempFile("raw-history-restore-", ".db", context.cacheDir)
        try {
            DatabaseVault.snapshotProfileCopy(context, saved)
            db.execSQL("DELETE FROM hub_git_history_index")
            db.execSQL("DELETE FROM hub_git_history_field_stats")
            db.execSQL("DELETE FROM hub_history_archived_events")
            db.execSQL("DELETE FROM hub_git_applied_patches")
            db.execSQL("DELETE FROM hub_git_events")
            db.execSQL("INSERT INTO hub_git_applied_patches(id,applied_at,metadata_json) VALUES('device-only-patch',2345,'{}')")
            seed("device-only-event", "New device value")
            DatabaseVault.importDatabaseFile(context, saved)
            PersonalHubDatabase.resetForTests()
            DatabaseGate.resume() // Host readback only; production callers still restart after import.
            val restored = PersonalHubDatabase.get(context).openHelper.writableDatabase
            assertEquals("Backup value", archived.event(restored, "backup-event")!!.getJSONObject("before").getString("title"))
            assertFalse(archived.contains(restored, "device-only-event"))
            restored.query("SELECT id,reverted_by FROM hub_git_history_index").use {
                assertTrue(it.moveToFirst()); assertEquals("backup-event", it.getString(0)); assertEquals("saved-undo", it.getString(1)); assertFalse(it.moveToNext())
            }
            restored.query("SELECT interval_sum_ms,interval_count FROM hub_git_history_field_stats").use {
                assertTrue(it.moveToFirst()); assertEquals(20L, it.getLong(0)); assertEquals(1L, it.getLong(1))
            }
            restored.query("SELECT id FROM hub_git_applied_patches").use {
                assertTrue(it.moveToFirst()); assertEquals("backup-patch", it.getString(0)); assertFalse(it.moveToNext())
            }
            restored.query("SELECT id FROM hub_git_events").use {
                assertTrue(it.moveToFirst()); assertEquals("unsent-backup-event", it.getString(0)); assertFalse(it.moveToNext())
            }
        } finally { saved.delete(); DatabaseGate.resume() }
    }

    @Test
    fun filteredLegacySettingsRemainEmptyAfterRestoreDespiteNewDeviceValues() {
        verifyEmptyLegacySettingsRestore(includeExcludedValue = true)
    }

    private fun verifyEmptyLegacySettingsRestore(includeExcludedValue: Boolean) {
        configureFolderPreference()
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val name = "empty_legacy_backup_test"
        val legacy = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        legacy.edit().clear().commit()
        if (includeExcludedValue) legacy.edit().putString("excluded", "device only").commit()
        val read = { DatabasePreferences.fromLegacy(context, name) { key, _ -> key == "portable" } }
        val backup = File(context.cacheDir, "empty-legacy-settings-restore.db")
        try {
            assertTrue(read().all.isEmpty())
            assertTrue(DatabaseVault.exportNow(context))
            backup.writeBytes(publisher.files.getValue(PersonalHubDatabase.DB_NAME))
            read().edit().putString("portable", "newer database value").commit()
            legacy.edit().putString("portable", "stale device value").commit()
            DatabaseVault.importDatabaseFile(context, backup)
            PersonalHubDatabase.resetForTests()
            DatabaseGate.resume()
            repeat(2) { assertTrue(read().all.isEmpty()) }
        } finally {
            backup.delete()
            legacy.edit().clear().commit()
        }
    }

    @Test
    fun selectedLegacySettingsSurviveExportAndRestoreWithoutOverwritingRestoredValues() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val name = "legacy_backup_test"
        val legacy = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        legacy.edit().putString("portable", "before").putString("excluded", "ignored").commit()
        val read = { DatabasePreferences.fromLegacy(context, name) { key, _ -> key == "portable" } }
        try {
            assertEquals("before", read().getString("portable", null))
            assertFalse(read().contains("excluded"))
            assertTrue(DatabaseVault.exportNow(context))
            val backup = File(context.cacheDir, "legacy-settings-restore.db")
            try {
                backup.writeBytes(publisher.files.getValue(PersonalHubDatabase.DB_NAME))
                assertTrue(read().edit().putString("portable", "after").commit())
                legacy.edit().putString("portable", "legacy newer").commit()
                DatabaseVault.importDatabaseFile(context, backup)
                PersonalHubDatabase.resetForTests()
                DatabaseGate.resume()
                assertEquals("before", read().getString("portable", null))
                assertFalse(read().contains("excluded"))
            } finally { backup.delete() }
        } finally { legacy.edit().clear().commit() }
    }

    @Test
    fun widgetTargetsRestoreForTheOriginalInstallationOnly() {
        configureFolderPreference()
        val publisher = RecordingExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val installation = context.getSharedPreferences("widget_installation_identity", Context.MODE_PRIVATE)
        installation.edit().clear().commit()
        val saved = File(context.cacheDir, "widget-binding-restore.db")
        try {
            val bindings = WidgetBackupBindings(context, "qa")
            bindings.migrate { mapOf(100 to "template:71", 200 to "macro:35") }
            assertTrue(DatabaseVault.exportNow(context))
            saved.writeBytes(publisher.files.getValue("personalhub.db"))
            bindings.remap(intArrayOf(100, 200), intArrayOf(200, 100))
            assertEquals("macro:35", bindings.read(100))
            assertEquals("template:71", bindings.read(200))
            bindings.save(100, "template:999")
            DatabaseVault.importDatabaseFile(context, saved)
            PersonalHubDatabase.resetForTests()
            DatabaseGate.resume()
            assertEquals("macro:35", WidgetBackupBindings(context, "qa").read(100))
            assertEquals("template:71", WidgetBackupBindings(context, "qa").read(200))
            installation.edit().clear().commit()
            val fresh = WidgetBackupBindings(context, "qa")
            fresh.migrate { emptyMap() }
            assertEquals(null, fresh.read(100))
            assertEquals(null, fresh.read(200))
        } finally {
            installation.edit().clear().commit()
            saved.delete()
        }
    }

    private fun configureFolderPreference() {
        BackupExportSettings.setEncryptionEnabled(context, false) // Explicit plaintext fixture policy.
        DatabaseVault.preferences(context).edit()
            .putString("tree_uri", "content://personalhub-test/tree")
            .putLong("exported_generation", -1)
            .commit()
    }

    private class RecordingScheduler : HubAutoExport.Scheduler {
        var periodicRecoveryRequests = 0
        var autoExportRequests = 0
        var activeAutoExports = 0
        var lastPolicy: ExistingWorkPolicy? = null
        var failure: RuntimeException? = null

        override fun cancelLegacyWork(context: Context) = Unit

        override fun enqueuePeriodicRecovery(context: Context) {
            periodicRecoveryRequests += 1
        }

        override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) {
            failure?.let { throw it }
            autoExportRequests += 1
            lastPolicy = policy
            if (policy == ExistingWorkPolicy.REPLACE || activeAutoExports == 0) activeAutoExports = 1
        }
    }

    private class RecordingExportPublisher(
        private val failCanonicalWrite: Boolean = false,
        private val corruptCanonicalReadback: Boolean = false,
        private val createdCanonicalName: String? = null,
        private val failPromoteRename: Boolean = false,
    ) : DatabaseVault.ExportPublisher {
        val files = linkedMapOf<String, ByteArray>()
        var listingsVisible = true

        override fun create(name: String): DatabaseVault.ExportFile {
            val actualName = if (name == "${PersonalHubDatabase.DB_NAME}.tmp") createdCanonicalName ?: name else name
            files[actualName] = ByteArray(0)
            return RecordingExportFile(this, actualName)
        }

        override fun open(identity: String): DatabaseVault.ExportFile? =
            if (files.containsKey(identity)) RecordingExportFile(this, identity) else null

        override fun find(name: String): DatabaseVault.ExportFile? =
            if (listingsVisible && files.containsKey(name)) RecordingExportFile(this, name) else null

        override fun list(): List<DatabaseVault.ExportFile> = files.keys.map { RecordingExportFile(this, it) }

        override fun rename(source: DatabaseVault.ExportFile, newName: String): DatabaseVault.ExportFile {
            val oldName = requireNotNull(source.name)
            if (failPromoteRename && oldName == "${PersonalHubDatabase.DB_NAME}.tmp" && newName == PersonalHubDatabase.DB_NAME) {
                error("simulated canonical promote failure")
            }
            val bytes = requireNotNull(files.remove(oldName))
            files[newName] = bytes
            return RecordingExportFile(this, newName)
        }

        override fun writeFrom(source: File, target: DatabaseVault.ExportFile) {
            if (target.name == "${PersonalHubDatabase.DB_NAME}.tmp" && failCanonicalWrite) {
                files[requireNotNull(target.name)] = byteArrayOf(0)
                error("simulated canonical write failure")
            }
            files[requireNotNull(target.name)] = source.readBytes()
        }

        override fun openRead(source: DatabaseVault.ExportFile) =
            if (source.name == PersonalHubDatabase.DB_NAME && corruptCanonicalReadback) {
                byteArrayOf(0).inputStream()
            } else {
                files.getValue(requireNotNull(source.name)).inputStream()
            }

        private class RecordingExportFile(
            private val publisher: RecordingExportPublisher,
            private var currentName: String,
        ) : DatabaseVault.ExportFile {
            override val identity: String get() = currentName
            override val name: String? get() = currentName

            override fun delete(): Boolean {
                publisher.files.remove(currentName)
                return true
            }
        }
    }
}
