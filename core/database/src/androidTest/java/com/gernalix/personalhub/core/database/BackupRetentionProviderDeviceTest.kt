package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import com.gernalix.personalhub.core.database.capsules.backup.*
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real DocumentsContract I/O with IDs changing at rename, backed only by owned test cache. */
class BackupFixtureDocumentsProvider : DocumentsProvider() {
    private val root get() = File(requireNotNull(context).cacheDir, "backup-provider-fixture").also { it.mkdirs() }
    private fun file(id: String): File {
        if (id == "root") return root
        if (id.isBlank() || '/' in id || id == "." || id == "..") throw FileNotFoundException()
        return File(root, id).also { check(it.canonicalFile.parentFile == root.canonicalFile) }
    }
    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE, DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.COLUMN_MIME_TYPES)
        return MatrixCursor(columns).apply { addRow(columns.map { when (it) {
            DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID -> "root"
            DocumentsContract.Root.COLUMN_TITLE -> "Owned backup QA"
            DocumentsContract.Root.COLUMN_FLAGS -> DocumentsContract.Root.FLAG_SUPPORTS_CREATE
            DocumentsContract.Root.COLUMN_MIME_TYPES -> "*/*"
            else -> null
        } }) }
    }
    private fun rows(projection: Array<out String>?, ids: List<String>): Cursor {
        val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_FLAGS, DocumentsContract.Document.COLUMN_SIZE)
        return MatrixCursor(columns).apply { ids.forEach { id ->
            val target = file(id)
            if (!target.exists()) throw FileNotFoundException()
            addRow(columns.map { when (it) {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                DocumentsContract.Document.COLUMN_DISPLAY_NAME -> target.name
                DocumentsContract.Document.COLUMN_MIME_TYPE -> if (id == "root") DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                DocumentsContract.Document.COLUMN_SIZE -> target.length()
                DocumentsContract.Document.COLUMN_FLAGS -> if (id == "root") DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
                    else DocumentsContract.Document.FLAG_SUPPORTS_WRITE or DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                else -> null
            } })
        } }
    }
    override fun queryDocument(documentId: String, projection: Array<out String>?) = rows(projection, listOf(documentId))
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        check(parentDocumentId == "root")
        return rows(projection, root.listFiles().orEmpty().filter { it.isFile }.map { it.name })
    }
    override fun isChildDocument(parentDocumentId: String, documentId: String) = parentDocumentId == "root" && file(documentId).isFile
    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        check(parentDocumentId == "root" && displayName != "root")
        check(file(displayName).createNewFile())
        return displayName
    }
    override fun renameDocument(documentId: String, displayName: String): String {
        check(documentId != "root" && displayName != "root" && !file(displayName).exists())
        check(file(documentId).renameTo(file(displayName)))
        return displayName
    }
    override fun deleteDocument(documentId: String) { check(documentId != "root" && file(documentId).delete()) }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        check(documentId != "root")
        return ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
    }
}

class BackupRetentionProviderDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val root get() = File(context.cacheDir, "backup-provider-fixture")
    private val folder = DocumentsContract.buildTreeDocumentUri("com.gernalix.personalhub.core.database.test.qa14.backupdocuments", "root")
    private var owned = false
    private lateinit var old: BackupVersion

    @Before fun setup() {
        check(context.packageName == "com.gernalix.personalhub.core.database.test.qa14")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        owned = true
        DatabaseGate.resume(); PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        root.deleteRecursively(); root.mkdirs()
        context.getSharedPreferences("personalhub_profiles", 0).edit().clear().commit()
        context.getSharedPreferences("personalhub_transfer", 0).edit().clear().putString("tree_uri", folder.toString()).commit()
        HubAutoExport.resetSchedulerForTests()
        HubAutoExport.setSchedulerForTests(object : HubAutoExport.Scheduler {
            override fun cancelLegacyWork(context: Context) = Unit
            override fun enqueuePeriodicRecovery(context: Context) = Unit
            override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) = Unit
        })
        DatabaseVault.setExportPublisherFactoryForTests(null) // Actual framework-backed production publisher.
        BackupExportSettings.setEncryptionEnabled(context, false)
        DatabasePreferences(context, "native-retention").edit().putString("value", "fixture").commit()
        val source = DatabaseVault.prepareDatabaseBundle(context)
        try {
            val time = System.currentTimeMillis() - 31 * BackupRetentionPolicy.DAY_MS
            val name = "personalhub-backup-$time-${UUID.randomUUID()}.phbackup.zip"
            val publisher = DatabaseVault.completeBackupPublisher(context, folder)
            val document = publisher.create(name)
            publisher.writeFrom(source, document)
            old = BackupVersion(name, document.identity, time, source.length(), source.inputStream().use {
                val digest = MessageDigest.getInstance("SHA-256"); val block = ByteArray(65536)
                while (true) { val n = it.read(block); if (n < 0) break; if (n > 0) digest.update(block, 0, n) }
                digest.digest().joinToString("") { b -> "%02x".format(b) }
            }, "plaintext")
            check(BackupVersionInventory.store(context.getSharedPreferences("personalhub_transfer", 0).edit(),
                folder.toString(), listOf(old), pending = false).commit())
        } finally { source.delete() }
    }
    @After fun cleanup() { if (owned) {
        DatabaseGate.resume(); PersonalHubDatabase.resetForTests()
        HubAutoExport.resetSchedulerForTests()
        DatabaseVault.setExportPublisherFactoryForTests(null)
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        root.deleteRecursively()
        context.getSharedPreferences("personalhub_transfer", 0).edit().clear().commit()
    } }

    @Test fun frameworkPublicationAndRetentionKeepTwoVerifiedCopiesAndNeverTouchLegacyFiles() {
        File(root, "personalhub.db").writeText("untracked legacy fixture")
        assertTrue(CompleteBackupExport.export(context))
        assertTrue(File(root, old.name).isFile)
        assertTrue(CompleteBackupExport.export(context))
        val records = BackupVersionInventory.load(context, folder.toString())
        assertEquals(2, records.size)
        assertFalse(File(root, old.name).exists())
        assertEquals("untracked legacy fixture", File(root, "personalhub.db").readText())
        assertTrue(records.all { DocumentsContract.getDocumentId(android.net.Uri.parse(it.identity)) == it.name })
        assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".partial") })
        assertFalse(CompleteBackupExport.status(context).retentionWarning)
        val probe = File.createTempFile("provider-backup-", ".zip", context.cacheDir)
        try {
            requireNotNull(context.contentResolver.openInputStream(android.net.Uri.parse(records.last().identity))).use { input ->
                probe.outputStream().use { input.copyTo(it) }
            }
            DatabaseBackupBundle.open(context, probe, 100_000_000, 100).use { assertEquals(1, it.metadata.profiles.size) }
        } finally { probe.delete() }
    }

    @Test fun changedOldDocumentIsPreservedWithWarningWhileTheNewBackupRemainsSuccessful() {
        assertTrue(CompleteBackupExport.export(context))
        File(root, old.name).writeText("changed outside backup owner")
        assertTrue(CompleteBackupExport.export(context))
        assertEquals("changed outside backup owner", File(root, old.name).readText())
        val status = CompleteBackupExport.status(context)
        assertEquals(3, status.savedCopies)
        assertTrue(status.retentionWarning)
        assertNull(status.error)
        assertTrue(status.lastSuccessfulAt > 0)
    }
}
