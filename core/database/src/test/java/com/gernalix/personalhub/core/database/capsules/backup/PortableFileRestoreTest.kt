package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Intent
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableFileRestoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val oldUri = "content://old-phone.documents/original"
    private val bytes = ByteArray(131089) { (it * 31).toByte() }
    private lateinit var snapshot: File
    private lateinit var zip: File
    private lateinit var verified: VerifiedDatabaseBundle
    private val sql get() = PersonalHubDatabase.get(context).openHelper.writableDatabase
    @Before fun setup() {
        PersonalHubDatabase.resetForTests(); context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        HubAutoExport.resetSchedulerForTests(); DatabaseVault.setDirectorySyncForTests { }
        RestoredBackupFiles.root(context).deleteRecursively()
        sql.execSQL("INSERT INTO places(uuid,nickname,photo_uri,created_at,updated_at,archived) VALUES('place-1','Keep title',?,1,2,0)", arrayOf(oldUri))
        sql.execSQL("INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('document-1','saf_document','Keep document',?,1,1,2)", arrayOf(oldUri))
        snapshot = DatabaseVault.backupCurrent(context)
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("CREATE TABLE personalhub_backup_profile(id TEXT NOT NULL,name TEXT NOT NULL)")
            it.execSQL("INSERT INTO personalhub_backup_profile VALUES('personal','Personal')")
        }
        val payload = File(context.cacheDir, "portable-source").apply { writeBytes(bytes) }
        val path = DatabaseBackupBundle.attachmentPath("personal", oldUri)
        val metadata = BundleMetadata("personal", 1,
            listOf(BundleProfile("personal", "Personal", DatabaseVault.validate(context, snapshot))), emptyList(),
            listOf(BundleAttachment("personal", "place_photo", "place-1", oldUri, path, "image/png"),
                BundleAttachment("personal", "resource_document", "document-1", oldUri, path, "application/pdf")))
        zip = DatabaseBackupBundle.create(context, metadata, mapOf("profiles/personal.db" to snapshot, path to payload))
        payload.delete()
        verified = DatabaseBackupBundle.open(context, zip, 100_000_000, 20)
    }
    @After fun cleanup() {
        if (::verified.isInitialized) verified.close()
        if (::zip.isInitialized) zip.delete()
        if (::snapshot.isInitialized) snapshot.delete()
        RestoredBackupFiles.root(context).deleteRecursively()
        PersonalHubDatabase.resetForTests(); context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        HubAutoExport.resetSchedulerForTests(); DatabaseVault.setDirectorySyncForTests(null)
    }
    private fun row(file: File, query: String): List<String?> = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery(query, null).use { c -> assertTrue(c.moveToFirst()); (0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) } }
    }
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
    private fun restoredFolders() = RestoredBackupFiles.root(context).listFiles()?.toSet().orEmpty()

    @Test fun detachedReferencesAndBytesAreRestoredWithoutOldProviderOrChangingSourceAndCanBeBackedUpAgain() {
        val original = hash(verified.members.getValue("profiles/personal.db"))
        var photoUri: Uri? = null
        PortableFileRestore.prepare(context, verified).use { prepared ->
            val profile = prepared.profiles.getValue("personal")
            val photo = row(profile, "SELECT nickname,photo_uri,updated_at FROM places WHERE uuid='place-1'")
            val document = row(profile, "SELECT title,value,persistedPermission,updatedAt FROM hub_resources WHERE id='document-1'")
            assertEquals("Keep title", photo[0]); assertEquals("2", photo[2])
            assertEquals("Keep document", document[0]); assertEquals("0", document[2]); assertEquals("2", document[3])
            photoUri = Uri.parse(photo[1])
            RestoredBackupFiles.open(context, photoUri!!)!!.use { assertArrayEquals(bytes, it.readBytes()) }
            RestoredBackupFiles.open(context, Uri.parse(document[1]))!!.use { assertArrayEquals(bytes, it.readBytes()) }
            assertEquals("image/png", RestoredBackupFiles.mimeType(context, photoUri!!))
            assertEquals("application/pdf", RestoredBackupFiles.mimeType(context, Uri.parse(document[1])))
            val members = mutableMapOf("profiles/personal.db" to profile)
            val captureDir = File(context.cacheDir, "rebackup-test").also { check(it.mkdir() || it.isDirectory) }
            try {
                val attachments = ExternalFileSnapshot.capture(context, profile, "personal", captureDir, members)
                assertEquals(2, attachments.size)
                attachments.forEach { assertArrayEquals(bytes, members.getValue(it.path).readBytes()) }
            } finally { captureDir.deleteRecursively() }
            assertEquals(prepared.generations.getValue("personal"), DatabaseVault.validate(context, profile))
            assertEquals(listOf("import", "backup_restore"), row(profile,
                "SELECT actor,source FROM hub_local_changes WHERE table_name='places' ORDER BY sequence DESC LIMIT 1"))
        }
        assertThrows(Exception::class.java) { RestoredBackupFiles.open(context, photoUri!!)?.close() }
        assertEquals(original, hash(verified.members.getValue("profiles/personal.db")))
        sql.query("SELECT photo_uri FROM places WHERE uuid='place-1'").use { it.moveToFirst(); assertEquals(oldUri, it.getString(0)) }
    }

    @Test fun successfulDatabaseCommitKeepsOwnedFilesWhileClosingDetachedProfileCopies() {
        val prepared = PortableFileRestore.prepare(context, verified)
        val profile = prepared.profiles.getValue("personal")
        val uri = Uri.parse(row(profile, "SELECT photo_uri FROM places WHERE uuid='place-1'")[0])
        prepared.keepFilesAfterDatabaseCommit(); prepared.close()
        assertFalse(profile.exists())
        RestoredBackupFiles.open(context, uri)!!.use { assertArrayEquals(bytes, it.readBytes()) }
    }

    @Test fun missingReferenceDeclarationRejectsOldIncompleteBundleAndCleansAllNewFiles() {
        val incomplete = VerifiedDatabaseBundle(verified.metadata.copy(attachments = emptyList()), verified.members, File(context.cacheDir, "unused-fixture"))
        val before = restoredFolders()
        assertThrows(IllegalArgumentException::class.java) { PortableFileRestore.prepare(context, incomplete).close() }
        assertEquals(before, restoredFolders())
    }

    @Test fun wrongProfileIdentityRefusesRetargetingAndLeavesNoOwnedFiles() {
        val wrong = VerifiedDatabaseBundle(verified.metadata.copy(profiles = verified.metadata.profiles.map { it.copy(name = "Different") }),
            verified.members, File(context.cacheDir, "unused-fixture"))
        val before = restoredFolders()
        assertThrows(IllegalArgumentException::class.java) { PortableFileRestore.prepare(context, wrong).close() }
        assertEquals(before, restoredFolders())
    }

    @Test fun viewerGetsOnlySingleFileReadGrantAndTheCorrectMimeType() {
        PortableFileRestore.prepare(context, verified).use { prepared ->
            val document = row(prepared.profiles.getValue("personal"), "SELECT value FROM hub_resources WHERE id='document-1'")[0]
            val uri = Uri.parse(document)
            val intent = RestoredBackupFiles.configureOpenIntent(context, Intent(Intent.ACTION_VIEW, uri))
            assertEquals("application/pdf", intent.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
            assertEquals(1, intent.clipData!!.itemCount); assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
            val other = RestoredBackupFiles.configureOpenIntent(context,
                Intent(Intent.ACTION_VIEW, Uri.parse("content://${context.packageName}.fileprovider/cache/private")))
            assertEquals(0, other.flags); assertNull(other.clipData)
        }
    }

    @Test fun ownedReaderRejectsOtherRootsTraversalFragmentsAndSymbolicLinks() {
        assertNull(RestoredBackupFiles.open(context, Uri.parse("content://${context.packageName}.fileprovider/cache/private")))
        for (suffix in listOf("../private", "bad/directory/file", "00000000-0000-0000-0000-000000000000/../../private")) {
            assertThrows(IllegalArgumentException::class.java) {
                RestoredBackupFiles.open(context, Uri.parse("content://${context.packageName}.fileprovider/restored_attachments/$suffix"))
            }
        }
        val owned = RestoredBackupFiles.newDirectory(context)
        val target = File(context.cacheDir, "must-not-open").apply { writeText("private fixture") }
        val link = File(owned, RestoredBackupFiles.fileName("image/png"))
        Files.createSymbolicLink(link.toPath(), target.toPath())
        val uri = Uri.Builder().scheme("content").authority("${context.packageName}.fileprovider")
            .appendPath("restored_attachments").appendPath(owned.name).appendPath(link.name).build()
        assertThrows(IllegalArgumentException::class.java) { RestoredBackupFiles.open(context, uri)?.close() }
        assertTrue(target.exists()); target.delete()
    }
}
