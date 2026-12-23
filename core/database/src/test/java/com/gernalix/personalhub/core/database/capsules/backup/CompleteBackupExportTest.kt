package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import com.gernalix.personalhub.core.database.*
import java.io.File
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CompleteBackupExportTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("personalhub_transfer", 0)
    private lateinit var publisher: MemoryPublisher
    private lateinit var archive: FixtureArchive
    private val temporary = mutableListOf<File>()
    private fun file(suffix: String): File = File.createTempFile("complete-test-", suffix, context.cacheDir).also { temporary += it }

    @Before fun setup() {
        DatabaseGate.resume(); PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", 0).edit().clear().commit()
        prefs.edit().clear().putString("tree_uri", "content://fixture/tree/root").commit()
        File(context.filesDir, "database-profiles").deleteRecursively()
        File(context.noBackupFilesDir, "bundle-restore").deleteRecursively()
        HubAutoExport.resetSchedulerForTests()
        HubAutoExport.setSchedulerForTests(object : HubAutoExport.Scheduler {
            override fun cancelLegacyWork(context: Context) = Unit
            override fun enqueuePeriodicRecovery(context: Context) = Unit
            override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) = Unit
        })
        DatabaseVault.setDirectorySyncForTests { }
        publisher = MemoryPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        archive = FixtureArchive(file(".sqlite"))
        HubAutoExport.registerAuxiliary(archive)
        DatabasePreferences(context, "fixture").edit().putString("value", "before").commit()
    }
    @After fun cleanup() {
        DatabaseGate.resume(); PersonalHubDatabase.resetForTests()
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setExportPublisherFactoryForTests(null)
        DatabaseVault.setDirectorySyncForTests(null)
        temporary.forEach { it.delete() }
        File(context.noBackupFilesDir, "bundle-restore").deleteRecursively()
        prefs.edit().clear().commit()
    }
    private fun recipient(identity: MlKem768X25519Identity) = BackupExportSettings.setRecipient(context, identity.recipient().encodeToString())
    private fun unpack(bytes: ByteArray, identity: MlKem768X25519Identity? = null, block: (VerifiedDatabaseBundle) -> Unit) {
        val source = file(if (identity == null) ".zip" else ".age").also { it.writeBytes(bytes) }
        if (identity == null) DatabaseBackupBundle.open(context, source, 100_000_000, 30).use(block)
        else source.inputStream().use { BackupFileProtection.decrypt(context, it, identity.encodeToString(), 100_000_000) }.use {
            DatabaseBackupBundle.open(context, it.file, 100_000_000, 30).use(block)
        }
    }

    @Test fun encryptedDefaultWithoutRecipientNeverPublishesPlaintextOrSuccess() {
        assertEquals(BackupProtectionMode.ENCRYPTED, BackupExportSettings.capture(context).mode)
        assertFalse(CompleteBackupExport.export(context))
        assertTrue(publisher.files.isEmpty())
        assertEquals(0, CompleteBackupExport.lastExport(context))
        assertTrue(CompleteBackupExport.dirty(context))
    }

    @Test fun encryptedCompleteBackupContainsProfilesAndArchiveAndRetainsEarlierCopies() {
        val identity = MlKem768X25519Identity.new(); recipient(identity)
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.CLONE_CURRENT)
        assertTrue(CompleteBackupExport.export(context))
        assertFalse(CompleteBackupExport.dirty(context))
        val first = publisher.files.toMap()
        assertTrue(first.keys.single().endsWith(".phbackup.age"))
        unpack(first.values.single(), identity) {
            assertEquals(setOf("personal", other.id), it.metadata.profiles.map { p -> p.id }.toSet())
            assertEquals(listOf("notifications.sqlite"), it.metadata.archives.map { a -> a.name })
        }
        assertTrue(CompleteBackupExport.export(context))
        assertEquals(2, publisher.files.size)
        assertArrayEquals(first.values.single(), publisher.files.getValue(first.keys.single()))
        assertFalse(prefs.all.values.any { it == identity.encodeToString() })
    }

    @Test fun toggleDuringPublicationChangesFutureJobsWithoutChangingTheCapturedFormat() {
        val identity = MlKem768X25519Identity.new(); recipient(identity)
        BackupExportSettings.setEncryptionEnabled(context, false)
        val captured = BackupExportSettings.capture(context)
        publisher.onWrite = { BackupExportSettings.setEncryptionEnabled(context, true) }
        assertTrue(CompleteBackupExport.export(context, captured))
        assertTrue(publisher.files.keys.single().endsWith(".zip"))
        val plaintextSource = requireNotNull(publisher.lastWriteSource)
        assertTrue(plaintextSource.name.startsWith("personalhub-bundle-"))
        assertFalse(plaintextSource.exists())
        unpack(publisher.files.values.single()) { assertEquals(1, it.metadata.profiles.size) }
        assertTrue(CompleteBackupExport.dirty(context))
        assertTrue(CompleteBackupExport.export(context))
        val encryptedSource = requireNotNull(publisher.lastWriteSource)
        assertTrue(encryptedSource.name.endsWith(".age"))
        assertFalse(encryptedSource.exists())
        unpack(publisher.files.filterKeys { it.endsWith(".age") }.values.single(), identity) { assertEquals(1, it.metadata.profiles.size) }
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertEquals(identity.recipient().encodeToString(), BackupExportSettings.capture(context).recipient)
        assertEquals(2, publisher.files.size)
    }

    @Test fun rotationDuringPublicationDoesNotChangeTheCapturedRecipient() {
        val old = MlKem768X25519Identity.new(); val next = MlKem768X25519Identity.new(); recipient(old)
        publisher.onWrite = { recipient(next) }
        assertTrue(CompleteBackupExport.export(context))
        unpack(publisher.files.values.single(), old) { assertEquals(1, it.metadata.profiles.size) }
        assertTrue(CompleteBackupExport.dirty(context))
        assertTrue(CompleteBackupExport.export(context))
        unpack(publisher.files.values.last(), next) { assertEquals(1, it.metadata.profiles.size) }
    }

    @Test fun providerFailuresPreserveEveryPreviousBackupAndDoNotAcknowledgeNewState() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        val previous = publisher.files.toMap()
        val stamp = CompleteBackupExport.lastExport(context)
        DatabasePreferences(context, "fixture").edit().putString("value", "changed").commit()
        for (fault in listOf("write", "partial-read", "partial-tail", "rename-after", "final-read", "final-hash")) {
            publisher.fault = fault
            val lastSource = publisher.lastWriteSource
            assertFalse(fault, CompleteBackupExport.export(context))
            val source = requireNotNull(publisher.lastWriteSource)
            assertNotEquals(lastSource, source)
            assertTrue(source.name.startsWith("personalhub-bundle-"))
            assertFalse("Private bundle must be removed after $fault", source.exists())
            assertEquals(previous.keys, publisher.files.keys)
            assertArrayEquals(previous.values.single(), publisher.files.values.single())
            assertEquals(stamp, CompleteBackupExport.lastExport(context))
            assertTrue(CompleteBackupExport.dirty(context))
        }
    }

    @Test fun mutationDuringPublicationRemainsDirtyAndAutomaticRetriesDoNotRecopyImmediately() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        publisher.onWrite = { DatabasePreferences(context, "fixture").edit().putString("value", "during").commit() }
        assertFalse(HubAutoExport.exportUntilClean(context) { false })
        assertTrue(CompleteBackupExport.dirty(context))
        assertEquals(1, publisher.files.size)
        assertFalse(HubAutoExport.exportUntilClean(context) { false })
        assertEquals(1, publisher.files.size)
        assertTrue(CompleteBackupExport.nextAutoDelay(context) > 0)
        assertTrue(CompleteBackupExport.export(context)) // Manual command bypasses the automatic interval.
        assertFalse(CompleteBackupExport.dirty(context))
        assertEquals(2, publisher.files.size)
    }

    @Test fun inactiveRegistryAndAuxiliaryChangesRemainDirtyUntilANewCompleteCapture() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.EMPTY)
        assertTrue(CompleteBackupExport.dirty(context))
        assertTrue(CompleteBackupExport.export(context))
        DatabaseProfiles.rename(context, other.id, "Renamed")
        archive.revision++
        assertTrue(CompleteBackupExport.dirty(context))
        assertFalse(HubAutoExport.exportUntilClean(context) { false })
        prefs.edit().putLong("bundle_exported_at", 0).commit() // Simulated elapsed automatic interval.
        assertTrue(HubAutoExport.exportUntilClean(context) { false })
        unpack(publisher.files.values.last()) {
            assertEquals("Renamed", it.metadata.profiles.single { p -> p.id == other.id }.name)
            assertEquals(archive.revision, it.metadata.archives.single().revision)
        }
    }

    @Test fun encryptedImportUsesFileFormatDespitePlaintextSwitchAndRecoversThroughStartup() {
        val identity = MlKem768X25519Identity.new(); recipient(identity)
        assertTrue(CompleteBackupExport.export(context))
        val source = file(".age").also { it.writeBytes(publisher.files.values.single()) }
        BackupExportSettings.setEncryptionEnabled(context, false)
        DatabasePreferences(context, "fixture").edit().putString("value", "after").commit()
        assertTrue(CompleteBackupImport.requiresRecoveryKey(context, Uri.fromFile(source)))
        assertThrows(Exception::class.java) { CompleteBackupImport.restore(context, Uri.fromFile(source), MlKem768X25519Identity.new().encodeToString(), archive) }
        assertEquals("after", DatabasePreferences(context, "fixture").getString("value", null))
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        CompleteBackupImport.restore(context, Uri.fromFile(source), identity.encodeToString(), archive)
        assertTrue(BundleRestoreCoordinator.hasPending(context))
        PersonalHubDatabase.resetForTests()
        BundleRestoreCoordinator.recover(context, archive)
        assertEquals("before", DatabasePreferences(context, "fixture").getString("value", null))
        assertFalse(BundleRestoreCoordinator.hasPending(context))
        assertEquals(BackupProtectionMode.PLAINTEXT, BackupExportSettings.capture(context).mode)
    }

    @Test fun plaintextImportWhileEncryptionIsOnInvalidatesThePreviousExportAcknowledgement() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        val source = file(".zip").also { it.writeBytes(publisher.files.values.single()) }
        BackupExportSettings.setEncryptionEnabled(context, true)
        assertFalse(CompleteBackupImport.requiresRecoveryKey(context, Uri.fromFile(source)))
        CompleteBackupImport.restore(context, Uri.fromFile(source), null, archive)
        assertNull(prefs.getString("bundle_export_fingerprint", null))
        assertFalse(CompleteBackupExport.export(context)) // Old graph must not wait on its frozen writer gate.
        PersonalHubDatabase.resetForTests()
        BundleRestoreCoordinator.recover(context, archive)
        assertEquals("before", DatabasePreferences(context, "fixture").getString("value", null))
        assertTrue(CompleteBackupExport.dirty(context))
        assertEquals(BackupProtectionMode.ENCRYPTED, BackupExportSettings.capture(context).mode)
    }

    @Test fun monitorUsesOnlyFreshVerifiedReceiptsForTheCurrentDestination() {
        assertNull(CompleteBackupExport.monitorReceipt(context))
        assertFalse(CompleteBackupExport.export(context)) // Encryption starts enabled without a key.
        assertEquals(BackupFailure.RECOVERY_KEY.name, CompleteBackupExport.error(context))
        assertNull(CompleteBackupExport.monitorReceipt(context))
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        assertEquals(CompleteBackupExport.status(context).lastName, CompleteBackupExport.monitorReceipt(context))
        CompleteBackupExport.recordFailure(context)
        assertNull(CompleteBackupExport.monitorReceipt(context))
        assertTrue(CompleteBackupExport.export(context))
        prefs.edit().putLong("bundle_exported_at", System.currentTimeMillis() - BackupRetentionPolicy.DAY_MS).commit()
        assertNull(CompleteBackupExport.monitorReceipt(context))
        assertFalse(CompleteBackupExport.automaticBackupNeeded(context))
        BackupMonitoring.configure(context, "https://kuma.example/api/push/synthetic-token")
        try {
            assertTrue(CompleteBackupExport.automaticBackupNeeded(context))
            assertTrue(HubAutoExport.exportUntilClean(context) { false })
            assertNotNull(CompleteBackupExport.monitorReceipt(context))
            prefs.edit().putString("tree_uri", "content://fixture/tree/other").commit()
            assertNull(CompleteBackupExport.monitorReceipt(context))
        } finally {
            BackupMonitoring.configure(context, "")
        }
    }

    @Test fun clockCorrectionCannotSuspendAutomaticBackupsIndefinitely() {
        prefs.edit().putString("bundle_export_folder", DatabaseVault.folder(context))
            .putLong("bundle_exported_at", Long.MAX_VALUE).commit()
        assertEquals(0, CompleteBackupExport.nextAutoDelay(context))
    }

    @Test fun statusAndFailureFollowTheGlobalBackupAcrossProfileChanges() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        val stamp = CompleteBackupExport.lastExport(context)
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.EMPTY)
        assertTrue(DatabaseProfiles.switch(context, other.id))
        PersonalHubDatabase.resetForTests(); DatabaseGate.resume() // Simulated host process restart.
        CompleteBackupExport.recordFailure(context)
        assertEquals(stamp, DatabaseVault.autoExportStatus(context).lastSuccessfulExportAt)
        assertNotNull(DatabaseVault.autoExportStatus(context).lastError)
        assertTrue(CompleteBackupExport.export(context))
        assertNull(DatabaseVault.autoExportStatus(context).lastError)
        assertTrue(DatabaseProfiles.switch(context, "personal"))
        PersonalHubDatabase.resetForTests(); DatabaseGate.resume()
        assertNull(DatabaseVault.autoExportStatus(context).lastError)
        assertEquals(CompleteBackupExport.lastExport(context), DatabaseVault.autoExportStatus(context).lastSuccessfulExportAt)
    }

    @Test fun changingDestinationDoesNotDelayItsFirstBackupOrDeletePreviousFolderInventory() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        val original = requireNotNull(DatabaseVault.folder(context))
        prefs.edit().putString("tree_uri", "content://fixture/tree/new").commit()
        assertEquals(0, CompleteBackupExport.lastExport(context))
        assertEquals(0, CompleteBackupExport.nextAutoDelay(context))
        assertEquals(0, CompleteBackupExport.status(context).savedCopies)
        assertEquals(1, BackupVersionInventory.load(context, original).size)
        assertTrue(CompleteBackupExport.dirty(context))
        val oldCopy = BackupVersionInventory.load(context, original).single()
        prefs.edit().putString("bundle_export_folder", "content://fixture/tree/new").putString("tree_uri", original).commit()
        assertEquals(oldCopy.createdAtMs, CompleteBackupExport.lastExport(context))
        assertEquals(oldCopy.name, CompleteBackupExport.status(context).lastName)
    }

    @Test fun corruptInventoryStopsPublicationWithoutAdoptingOrRemovingUnknownFiles() {
        BackupExportSettings.setEncryptionEnabled(context, false)
        assertTrue(CompleteBackupExport.export(context))
        val previous = publisher.files.toMap()
        val key = prefs.all.keys.single { it.startsWith("bundle_versions_") && !it.endsWith("_pending") }
        prefs.edit().putString(key, "invalid inventory").commit()
        assertFalse(CompleteBackupExport.export(context))
        assertEquals(previous.keys, publisher.files.keys)
        assertArrayEquals(previous.values.single(), publisher.files.values.single())
        assertTrue(CompleteBackupExport.status(context).retentionWarning)
        assertNotNull(CompleteBackupExport.status(context).error)
    }

    private class MemoryPublisher : DatabaseVault.ExportPublisher {
        val files = linkedMapOf<String, ByteArray>()
        var onWrite: (() -> Unit)? = null
        var fault: String? = null
        var lastWriteSource: File? = null
            private set
        private inner class Document(override val name: String) : DatabaseVault.ExportFile {
            override val identity get() = name
            override fun delete(): Boolean = files.remove(name) != null
        }
        override fun create(name: String): DatabaseVault.ExportFile = Document(name).also { files[name] = byteArrayOf() }
        override fun open(identity: String): DatabaseVault.ExportFile? = if (identity in files) Document(identity) else null
        override fun find(name: String) = open(name)
        override fun list() = files.keys.map { Document(it) }
        override fun rename(source: DatabaseVault.ExportFile, newName: String): DatabaseVault.ExportFile {
            files[newName] = files.remove(source.identity)!!
            if (fault == "rename-after") error("fixture rename reply lost")
            return Document(newName)
        }
        override fun writeFrom(source: File, target: DatabaseVault.ExportFile) {
            lastWriteSource = source
            if (fault == "write") error("fixture provider failure")
            files[target.identity] = source.readBytes()
            onWrite?.also { onWrite = null }?.invoke()
        }
        override fun readTo(source: DatabaseVault.ExportFile, target: File) {
            error("Complete backup verification must read through a stream")
        }

        override fun openRead(source: DatabaseVault.ExportFile): java.io.InputStream {
            val bytes = files.getValue(source.identity)
            val partial = source.identity.endsWith(".partial")
            return when {
                fault == "partial-read" && partial -> byteArrayOf(0)
                fault == "partial-tail" && partial -> bytes + 0.toByte()
                fault == "final-read" && !partial -> byteArrayOf(0)
                fault == "final-hash" && !partial -> bytes.copyOf().also {
                    it[0] = (it[0].toInt() xor 1).toByte()
                }
                else -> bytes
            }.inputStream()
        }
    }

    private class FixtureArchive(private val file: File) : AuxiliaryDatabaseRestore {
        var revision = 1L
        init { file.delete(); SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            listOf("events", "messages", "people_mappings").forEach { db.execSQL("CREATE TABLE $it(id INTEGER PRIMARY KEY)") }
        } }
        override val fileName = "notifications.sqlite"
        override fun revision(context: Context) = revision
        override fun snapshot(context: Context, target: File): Long { file.copyTo(target); return revision }
        override fun validateRestore(context: Context, snapshot: File) { SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("PRAGMA quick_check", null).use { check(it.moveToFirst() && it.getString(0) == "ok") }
        } }
        override fun restoreSnapshot(context: Context, snapshot: File) { snapshot.copyTo(file, overwrite = true); revision++ }
        override fun <T> withRestoreLock(context: Context, block: () -> T): T = synchronized(this) { block() }
    }
}
