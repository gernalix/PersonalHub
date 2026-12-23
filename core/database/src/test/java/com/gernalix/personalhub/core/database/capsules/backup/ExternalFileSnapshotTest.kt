package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.Uri
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExternalFileSnapshotTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var directory: File
    private lateinit var snapshot: File
    private val bytes = ByteArray(3 * 1024 * 1024 + 27) { it.toByte() }
    @Before fun setup() {
        directory = File(context.cacheDir, "external-fixture").also { it.deleteRecursively(); check(it.mkdir()) }
        snapshot = File(directory, "snapshot.db")
        SQLiteDatabase.openOrCreateDatabase(snapshot, null).use {
            it.execSQL("CREATE TABLE places(uuid TEXT PRIMARY KEY,photo_uri TEXT)")
            it.execSQL("CREATE TABLE hub_resources(id TEXT PRIMARY KEY,kind TEXT,value TEXT)")
        }
    }
    @After fun cleanup() { directory.deleteRecursively() }
    private fun place(id: String, source: String) = SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use {
        it.execSQL("INSERT INTO places VALUES(?,?)", arrayOf(id, source))
    }
    private fun resource(id: String, kind: String, source: String) = SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use {
        it.execSQL("INSERT INTO hub_resources VALUES(?,?,?)", arrayOf(id, kind, source))
    }
    private fun files() = mutableMapOf("profiles/personal.db" to snapshot)
    private fun payloadFiles() = directory.listFiles()!!.filter { it.name.startsWith("attachment-") }.toSet()

    @Test fun sharedPhotoAndDocumentReadOnceRetainDistinctOwnersAndRoundTripInTheBundle() {
        val uri = "content://granted.documents/shared-original"
        place("place-1", uri); resource("resource-1", "saf_document", uri)
        resource("link", "web_url", "https://example.org/link")
        resource("note", "note", "A note with no file")
        val members = files()
        var reads = 0
        val attachments = ExternalFileSnapshot.capture(snapshot, "personal", directory, members,
            mimeType = { "application/pdf" }) { reads++; bytes.inputStream() }
        assertEquals(1, reads)
        assertEquals(setOf("place_photo", "resource_document"), attachments.map { it.kind }.toSet())
        assertEquals(1, attachments.map { it.path }.distinct().size)
        assertTrue(attachments.all { it.mimeType == "application/pdf" })
        val metadata = BundleMetadata("personal", 1, listOf(BundleProfile("personal", "Personal", 1)), emptyList(), attachments)
        val zip = DatabaseBackupBundle.create(context, metadata, members)
        try {
            DatabaseBackupBundle.open(context, zip, 10_000_000, 20).use { verified ->
                assertEquals(attachments, verified.metadata.attachments)
                assertArrayEquals(bytes, verified.members.getValue(attachments.first().path).readBytes())
            }
        } finally { zip.delete() }
    }

    @Test fun emptyDocumentsRemainPortableInsteadOfBeingMisclassifiedAsMissing() {
        resource("empty", "saf_document", "content://granted.documents/empty")
        val members = files()
        val attachments = ExternalFileSnapshot.capture(snapshot, "personal", directory, members) { byteArrayOf().inputStream() }
        assertEquals(0L, members.getValue(attachments.single().path).length())
    }

    @Test fun secondUnreadableFileRollsBackAllPayloadsAndKeepsTheSourceAndOriginalInventory() {
        place("first", "content://granted.documents/first")
        place("second", "content://granted.documents/second")
        val members = files()
        var opens = 0
        assertThrows(IOException::class.java) {
            ExternalFileSnapshot.capture(snapshot, "personal", directory, members) {
                if (++opens == 2) throw IOException("fixture access lost") else bytes.inputStream()
            }
        }
        assertEquals(setOf("profiles/personal.db"), members.keys)
        assertTrue(payloadFiles().isEmpty()); assertTrue(snapshot.exists())
    }

    @Test fun partialStreamFailureDoesNotLeaveAnyUsablePayloadOrRemovePreviousMembers() {
        place("first", "content://granted.documents/first")
        val members = files()
        assertThrows(IOException::class.java) {
            ExternalFileSnapshot.capture(snapshot, "personal", directory, members) {
                object : FilterInputStream(bytes.inputStream()) {
                    var read = false
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (read) throw IOException("fixture disconnect")
                        read = true; return super.read(b, off, len)
                    }
                }
            }
        }
        assertTrue(payloadFiles().isEmpty()); assertEquals(setOf("profiles/personal.db"), members.keys)
    }

    @Test fun filePathsAndRemoteUrlsAreRefusedWithoutOpeningAnArbitrarySource() {
        for (source in listOf("file:///private/credential", "https://example.org/photo", "content:///missing-authority")) {
            SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("DELETE FROM places") }
            place("bad", source)
            var called = false
            assertThrows(IllegalArgumentException::class.java) {
                ExternalFileSnapshot.capture(snapshot, "personal", directory, files()) { called = true; bytes.inputStream() }
            }
            assertFalse(called); assertTrue(payloadFiles().isEmpty())
        }
    }

    @Test fun productionPathRejectsUngrantableAndOwnPrivateProvidersRatherThanTrustingStoredFlags() {
        resource("private", "saf_document", "content://${context.packageName}.fileprovider/private")
        assertThrows(IllegalStateException::class.java) { ExternalFileSnapshot.capture(context, snapshot, "personal", directory, files()) }
        assertTrue(payloadFiles().isEmpty())
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE hub_resources SET value='content://ungranted.documents/private'")
        }
        // Robolectric does not implement this Context URI check. Supply an explicit denied
        // Android permission result, without bypassing the production source guard.
        var checks = 0
        val denied = object : ContextWrapper(context) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
                checks++; return PackageManager.PERMISSION_DENIED
            }
        }
        assertThrows(IllegalStateException::class.java) { ExternalFileSnapshot.capture(denied, snapshot, "personal", directory, files()) }
        assertEquals(1, checks)
        assertTrue(payloadFiles().isEmpty())
    }

    @Test fun referencesToUnknownProfileOrWrongPayloadCannotBeDeclaredComplete() {
        val source = "content://granted.documents/a"
        val path = DatabaseBackupBundle.attachmentPath("personal", source)
        val member = File(directory, "member").apply { writeBytes(bytes) }
        val base = BundleMetadata("personal", 1, listOf(BundleProfile("personal", "Personal", 1)), emptyList())
        for (attachment in listOf(BundleAttachment("missing", "place_photo", "p", source, path),
            BundleAttachment("personal", "place_photo", "p", source, "../escape"),
            BundleAttachment("personal", "unknown", "p", source, path))) {
            assertThrows(IllegalArgumentException::class.java) {
                DatabaseBackupBundle.create(context, base.copy(attachments = listOf(attachment)), mapOf("profiles/personal.db" to snapshot, path to member))
            }
        }
    }
}
