package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.gernalix.personalhub.core.database.FinanceAttachmentBackup
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

/** Acquired local photo/document bytes, read from detached profile rows, never from arbitrary paths. */
internal object ExternalFileSnapshot {
    fun capture(context: Context, snapshot: File, profile: String, directory: File,
        members: MutableMap<String, File>): List<BundleAttachment> =
        capture(snapshot, profile, directory, members,
            mimeType = { uri -> RestoredBackupFiles.mimeType(context, uri) ?: runCatching { context.contentResolver.getType(uri) }.getOrNull() }) { uri ->
            RestoredBackupFiles.open(context, uri) ?: run {
            check(FinanceAttachmentBackup.isGrantedSource(context, uri)) {
                "A linked photo or document needs its original Android read permission"
            }
            context.contentResolver.openInputStream(uri)
            }
        }

    internal fun capture(snapshot: File, profile: String, directory: File,
        members: MutableMap<String, File>, mimeType: (Uri) -> String? = { null },
        open: (Uri) -> InputStream?): List<BundleAttachment> {
        val references = references(snapshot)
        val captured = mutableListOf<File>()
        val addedPaths = mutableListOf<String>()
        try {
            return references.map { (kind, id, source) ->
                val uri = Uri.parse(source)
                require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) {
                    "A linked photo or document must be acquired from a readable Android document"
                }
                val path = DatabaseBackupBundle.attachmentPath(profile, source)
                if (path !in members) {
                    val target = File.createTempFile("attachment-", ".bin", directory)
                    captured += target
                    val input = requireNotNull(open(uri)) { "A linked photo or document cannot be read" }
                    input.use { sourceStream ->
                        FileOutputStream(target).use { output -> sourceStream.copyTo(output); output.fd.sync() }
                    }
                    // Empty documents are legitimate; photo format validation belongs to its owner.
                    members[path] = target
                    addedPaths += path
                }
                val type = mimeType(uri)?.takeIf { it.length <= 128 && Regex("[a-zA-Z0-9.+*-]+/[a-zA-Z0-9.+*-]+").matches(it) }
                    ?: "application/octet-stream"
                BundleAttachment(profile, kind, id, source, path, type)
            }
        } catch (error: Throwable) {
            addedPaths.forEach(members::remove)
            captured.forEach(File::delete)
            throw error
        }
    }

    internal fun references(snapshot: File): List<Triple<String, String, String>> = SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            buildList {
                db.rawQuery("SELECT uuid,photo_uri FROM places WHERE photo_uri IS NOT NULL AND trim(photo_uri)<>''", null).use { rows ->
                    while (rows.moveToNext()) add(Triple("place_photo", rows.getString(0), rows.getString(1)))
                }
                db.rawQuery("SELECT id,value FROM hub_resources WHERE kind='saf_document'", null).use { rows ->
                    while (rows.moveToNext()) add(Triple("resource_document", rows.getString(0), rows.getString(1)))
                }
            }
        }

    internal fun sourceHash(source: String) = MessageDigest.getInstance("SHA-256")
        .digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
}
