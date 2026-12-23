package com.gernalix.personalhub.soldi

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.FinanceAttachmentBackup
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.File
import java.io.FileNotFoundException

/** Reads an attachment owned by the currently mounted profile. */
class SoldiAttachmentProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only attachment")
        val app = requireNotNull(context)
        val id = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException("Attachment not found")
        val scratch = File.createTempFile("soldi-attachment-", ".tmp", app.cacheDir)
        try {
            val fallback = DatabaseGate.access {
                val db = PersonalHubDatabase.get(app).openHelper.readableDatabase
                val source = db.query("SELECT uri FROM finance_attachments WHERE id=?", arrayOf(id)).use { rows ->
                    if (rows.moveToFirst()) rows.getString(0) else throw FileNotFoundException("Attachment not found")
                }
                val saved = scratch.outputStream().use { FinanceAttachmentBackup.writeSaved(db, id, source, it) }
                if (saved) null else Uri.parse(source)
            }
            if (fallback == null) return ParcelFileDescriptor.open(scratch, ParcelFileDescriptor.MODE_READ_ONLY)
            if (fallback.scheme == "https") {
                val connection = java.net.URL(fallback.toString()).openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 10000
                connection.readTimeout = 20000
                connection.instanceFollowRedirects = false
                try {
                    if (connection.responseCode != 200) throw FileNotFoundException("Remote photo unavailable")
                    connection.inputStream.use { input -> scratch.outputStream().use { input.copyTo(it) } }
                    return ParcelFileDescriptor.open(scratch, ParcelFileDescriptor.MODE_READ_ONLY)
                } finally { connection.disconnect() }
            }
            if (!FinanceAttachmentBackup.isGrantedSource(app, fallback)) {
                throw FileNotFoundException("Attachment not found")
            }
            return app.contentResolver.openFileDescriptor(fallback, "r")
                ?: throw FileNotFoundException("Attachment not readable")
        } finally { scratch.delete() }
    }

    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    companion object {
        fun reference(context: Context, id: String, original: String): String {
            if (!original.startsWith("content://") && !original.startsWith("https://")) return original
            return Uri.Builder().scheme("content").authority("${context.packageName}.soldi.attachments")
                .appendPath(id).build().toString()
        }
    }
}
