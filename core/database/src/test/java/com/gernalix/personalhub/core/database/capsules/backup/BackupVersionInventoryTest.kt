package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseVault
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupVersionInventoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("personalhub_transfer", 0)
    private val folder = "content://fixture/tree/root"
    private val now = 100 * BackupRetentionPolicy.DAY_MS + 12 * BackupRetentionPolicy.HOUR_MS + 100_000
    private lateinit var publisher: Publisher
    private lateinit var records: List<BackupVersion>
    @Before fun setup() {
        prefs.edit().clear().putString("tree_uri", folder).commit()
        publisher = Publisher()
        records = (0..4).map { index ->
            val bytes = "verified fixture $index".toByteArray()
            val time = now - 50_000 + index * 10_000
            val name = "personalhub-backup-$time-${UUID.randomUUID()}.phbackup.zip"
            publisher.files[name] = bytes
            BackupVersion(name, name, time, bytes.size.toLong(), MessageDigest.getInstance("SHA-256")
                .digest(bytes).joinToString("") { "%02x".format(it) }, "plaintext")
        }
        check(BackupVersionInventory.store(prefs.edit(), folder, records, pending = true).commit())
    }
    @After fun cleanup() { prefs.edit().clear().commit() }
    private fun prune() = BackupVersionInventory.prune(context, folder, publisher, records, now)

    @Test fun verifiedOldCopiesAreRemovedButUntrackedAndLegacyFilesAreUntouched() {
        publisher.files["personalhub.db"] = byteArrayOf(1)
        val unknown = "personalhub-backup-$now-${UUID.randomUUID()}.phbackup.zip"
        publisher.files[unknown] = byteArrayOf(2)
        prune()
        assertEquals(records.takeLast(2), BackupVersionInventory.load(context, folder))
        assertEquals(records.takeLast(2).map { it.identity }.toSet() + setOf("personalhub.db", unknown), publisher.files.keys)
        assertFalse(BackupVersionInventory.warning(context, folder))
    }

    @Test fun missingRequiredCopyDefersAllDeletionAndKeepsPendingWarning() {
        publisher.files.remove(records.last().identity)
        val before = publisher.files.keys.toSet()
        prune()
        assertEquals(before, publisher.files.keys)
        assertEquals(records, BackupVersionInventory.load(context, folder))
        assertTrue(BackupVersionInventory.warning(context, folder))
    }

    @Test fun corruptRequiredCopyCannotAuthorizeDeletingTheOlderFallback() {
        publisher.files[records[3].identity] = byteArrayOf(0)
        prune()
        assertEquals(5, publisher.files.size)
        assertTrue(BackupVersionInventory.warning(context, folder))
    }

    @Test fun candidateWithReusedIdentityOrChangedBytesIsNotDeleted() {
        publisher.renamed = records.first().identity
        prune()
        assertEquals(5, publisher.files.size)
        assertTrue(BackupVersionInventory.warning(context, folder))
        publisher.renamed = null
        publisher.files[records.first().identity] = byteArrayOf(7)
        prune()
        assertEquals(5, publisher.files.size)
    }

    @Test fun deletionFailureRetainsReceiptAndCanBeRetriedWithoutLosingRecoveryCopies() {
        publisher.denyDelete = true
        prune()
        assertEquals(records, BackupVersionInventory.load(context, folder))
        assertTrue(BackupVersionInventory.warning(context, folder))
        publisher.denyDelete = false
        prune()
        assertEquals(records.takeLast(2), BackupVersionInventory.load(context, folder))
        assertFalse(BackupVersionInventory.warning(context, folder))
    }

    @Test fun candidateAlreadyDeletedBeforeACommitIsReconciledWithoutNameDiscovery() {
        publisher.files.remove(records.first().identity)
        prune()
        assertEquals(records.takeLast(2), BackupVersionInventory.load(context, folder))
        assertFalse(BackupVersionInventory.warning(context, folder))
    }

    @Test fun destinationInventoriesRemainIndependent() {
        assertTrue(BackupVersionInventory.load(context, "content://fixture/tree/other").isEmpty())
        assertEquals(records, BackupVersionInventory.load(context, folder))
    }

    private class Publisher : DatabaseVault.ExportPublisher {
        val files = linkedMapOf<String, ByteArray>()
        var denyDelete = false
        var renamed: String? = null
        private inner class Document(override val identity: String) : DatabaseVault.ExportFile {
            override val name get() = if (identity == renamed) "unrelated-document" else identity
            override fun delete() = if (denyDelete) false else files.remove(identity) != null
        }
        override fun open(identity: String): DatabaseVault.ExportFile? = if (identity in files) Document(identity) else null
        override fun create(name: String): DatabaseVault.ExportFile = error("Retention must not create documents")
        override fun find(name: String): DatabaseVault.ExportFile? = error("Retention must not discover ownership by name")
        override fun list(): List<DatabaseVault.ExportFile> = error("Retention must not inventory unrelated files")
        override fun rename(source: DatabaseVault.ExportFile, newName: String): DatabaseVault.ExportFile = error("Retention must not rename documents")
        override fun writeFrom(source: File, target: DatabaseVault.ExportFile) = error("Retention must not modify backup bytes")
        override fun openRead(source: DatabaseVault.ExportFile) = files.getValue(source.identity).inputStream()
    }
}
