package com.gernalix.personalhub.core.database

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.backup.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PortableFileRestoreDeviceTest {
    @Test fun realProviderReadsRestoredFilesAndTheyCanBeCapturedAgainWithoutOldGrant() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
        PersonalHubDatabase.closeInstance(); context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        val originalUri = "content://missing-old-phone.documents/original"
        val bytes = ByteArray(131089) { (it * 17).toByte() }
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        sql.execSQL("INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('fixture-document','saf_document','Fixture',?,1,1,2)", arrayOf(originalUri))
        val snapshot = DatabaseVault.backupCurrent(context)
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("CREATE TABLE personalhub_backup_profile(id TEXT NOT NULL,name TEXT NOT NULL)")
            it.execSQL("INSERT INTO personalhub_backup_profile VALUES('personal','Personal')")
        }
        val payload = File.createTempFile("restore-fixture-", ".bin", context.cacheDir).apply { writeBytes(bytes) }
        val path = DatabaseBackupBundle.attachmentPath("personal", originalUri)
        val metadata = BundleMetadata("personal", 1,
            listOf(BundleProfile("personal", "Personal", DatabaseVault.validate(context, snapshot))), emptyList(),
            listOf(BundleAttachment("personal", "resource_document", "fixture-document", originalUri, path, "application/pdf")))
        val zip = DatabaseBackupBundle.create(context, metadata, mapOf("profiles/personal.db" to snapshot, path to payload))
        try {
            DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use { bundle ->
                PortableFileRestore.prepare(context, bundle).use { restored ->
                    val profile = restored.profiles.getValue("personal")
                    val uri = SQLiteDatabase.openDatabase(profile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("SELECT value,persistedPermission FROM hub_resources WHERE id='fixture-document'", null).use {
                            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(1)); Uri.parse(it.getString(0))
                        }
                    }
                    context.contentResolver.openInputStream(uri)!!.use { assertArrayEquals(bytes, it.readBytes()) }
                    assertEquals("application/pdf", context.contentResolver.getType(uri))
                    val intent = RestoredBackupFiles.configureOpenIntent(context, Intent(Intent.ACTION_VIEW, uri))
                    assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
                    assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
                    val recapture = File(context.cacheDir, "recapture-native").also { check(it.mkdir() || it.isDirectory) }
                    try {
                        val members = mutableMapOf("profiles/personal.db" to profile)
                        val attachments = ExternalFileSnapshot.capture(context, profile, "personal", recapture, members)
                        assertEquals(1, attachments.size)
                        assertArrayEquals(bytes, members.getValue(attachments.single().path).readBytes())
                    } finally { recapture.deleteRecursively() }
                }
            }
        } finally {
            zip.delete(); payload.delete(); snapshot.delete()
            PersonalHubDatabase.closeInstance(); context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }
}
