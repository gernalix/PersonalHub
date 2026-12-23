package com.gernalix.personalhub.core.database

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Portable attachment data in a detached database export. These tables have no triggers and
 * leave the Room schema and the original attachment references compatible with older copies.
 */
object FinanceAttachmentBackup {
    internal const val FILES = "personalhub_backup_finance_files"
    internal const val CHUNKS = "personalhub_backup_finance_chunks"
    private const val CHUNK_BYTES = 128 * 1024

    private const val CREATE_FILES =
        "CREATE TABLE IF NOT EXISTS $FILES(id TEXT PRIMARY KEY NOT NULL REFERENCES finance_attachments(id) ON DELETE CASCADE, source TEXT NOT NULL, size INTEGER NOT NULL, sha256 TEXT NOT NULL)"
    private const val CREATE_CHUNKS =
        "CREATE TABLE IF NOT EXISTS $CHUNKS(id TEXT NOT NULL REFERENCES $FILES(id) ON DELETE CASCADE, part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY(id, part))"

    private data class Entry(val id: String, val source: String, val size: Long, val hash: String)

    /** Caller owns the database transaction and has already inserted the attachment row. */
    fun capture(db: SupportSQLiteDatabase, id: String, source: String, input: InputStream) {
        require(source.startsWith("content://") || source.startsWith("https://"))
        db.execSQL(CREATE_FILES)
        db.execSQL(CREATE_CHUNKS)
        db.execSQL("DELETE FROM $CHUNKS WHERE id=?", arrayOf(id))
        db.execSQL("DELETE FROM $FILES WHERE id=?", arrayOf(id))
        db.execSQL("INSERT INTO $FILES VALUES(?,?,0,'')", arrayOf(id, source))
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_BYTES)
        var size = 0L
        var part = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            size += count
            require(size <= 64L * 1024 * 1024) { "Photo exceeds 64 MiB" }
            digest.update(buffer, 0, count)
            db.execSQL("INSERT INTO $CHUNKS VALUES(?,?,?)", arrayOf<Any>(id, part++, buffer.copyOf(count)))
        }
        require(size > 0) { "Empty photo" }
        db.execSQL("UPDATE $FILES SET size=?,sha256=? WHERE id=?", arrayOf<Any>(size, digest.hex(), id))
    }

    fun hasSaved(db: SupportSQLiteDatabase, id: String, source: String): Boolean =
        hasFilesTable(db) &&
            db.query("SELECT 1 FROM $FILES WHERE id=? AND source=?", arrayOf(id, source)).use { it.moveToFirst() }

    /** Snapshot of retained references without reading attachment bytes. */
    fun savedAttachmentSources(db: SupportSQLiteDatabase): Map<String, String> {
        if (!hasFilesTable(db)) return emptyMap()
        return db.query("SELECT id,source FROM $FILES").use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getString(1)) }
        }
    }

    private fun hasFilesTable(db: SupportSQLiteDatabase): Boolean =
        db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(FILES)).use { it.moveToFirst() }

    internal fun populate(context: Context, snapshot: File): Boolean =
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            populate(db) { uri ->
                check(isGrantedSource(context, uri)) { "The attachment needs a user-granted document" }
                context.contentResolver.openInputStream(uri)
            }
        }

    /** A restored row cannot authorize reading a private provider or an unrelated device file. */
    fun isGrantedSource(context: Context, uri: Uri): Boolean {
        val authority = uri.authority ?: return false
        if (uri.scheme != "content" || authority == context.packageName ||
            authority.startsWith("${context.packageName}.")
        ) return false
        return context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }

    internal fun populate(db: SQLiteDatabase, open: (Uri) -> InputStream?): Boolean {
        val attachments = db.rawQuery(
            "SELECT id, uri FROM finance_attachments WHERE uri LIKE 'content://%'", null,
        ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) } }
        if (attachments.isEmpty() && !hasTable(db, FILES) && !hasTable(db, CHUNKS)) return false
        var captured = false
        db.beginTransaction()
        try {
            db.execSQL(CREATE_FILES)
            db.execSQL(CREATE_CHUNKS)
            db.execSQL("DELETE FROM $FILES WHERE NOT EXISTS (SELECT 1 FROM finance_attachments a WHERE a.id=$FILES.id AND a.uri=$FILES.source)")
            db.execSQL("DELETE FROM $CHUNKS WHERE id NOT IN (SELECT id FROM $FILES)")
            attachments.forEach { (id, source) ->
                if (db.rawQuery("SELECT 1 FROM $FILES WHERE id=?", arrayOf(id)).use { it.moveToFirst() }) return@forEach
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                val input = try {
                    requireNotNull(open(Uri.parse(source)))
                } catch (error: Exception) {
                    throw IllegalStateException("Could not read a Finance attachment. Reconnect the original file and retry the backup.", error)
                }
                input.use {
                    db.execSQL("INSERT INTO $FILES VALUES(?,?,0,'')", arrayOf(id, source))
                    val buffer = ByteArray(CHUNK_BYTES)
                    var part = 0
                    while (true) {
                        val count = it.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        digest.update(buffer, 0, count)
                        size += count
                        db.execSQL("INSERT INTO $CHUNKS VALUES(?,?,?)", arrayOf<Any>(id, part++, buffer.copyOf(count)))
                    }
                }
                require(size > 0) { "A Finance attachment is empty" }
                db.execSQL("UPDATE $FILES SET size=?,sha256=? WHERE id=?", arrayOf<Any>(size, digest.hex(), id))
                captured = true
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return captured
    }

    /** Retain first-captured bytes in the active profile so later exports need no SAF grant. */
    internal fun retainCaptured(context: Context, snapshot: File) = DatabaseGate.access {
        val live = PersonalHubDatabase.get(context).openHelper.writableDatabase
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use { copy ->
            live.beginTransaction()
            try {
                live.execSQL(CREATE_FILES)
                live.execSQL(CREATE_CHUNKS)
                copy.rawQuery("SELECT id,source,size,sha256 FROM $FILES", null).use { files ->
                    while (files.moveToNext()) {
                        val id = files.getString(0)
                        val source = files.getString(1)
                        val stillOwned = live.query(
                            "SELECT 1 FROM finance_attachments WHERE id=? AND uri=?",
                            arrayOf(id, source),
                        ).use { it.moveToFirst() }
                        if (!stillOwned) continue
                        val existingSource = live.query("SELECT source FROM $FILES WHERE id=?", arrayOf(id)).use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }
                        if (existingSource == source) continue
                        if (existingSource != null) live.execSQL("DELETE FROM $FILES WHERE id=?", arrayOf(id))
                        live.execSQL("INSERT INTO $FILES VALUES(?,?,?,?)",
                            arrayOf<Any>(id, source, files.getLong(2), files.getString(3)))
                        copy.rawQuery("SELECT part,bytes FROM $CHUNKS WHERE id=? ORDER BY part", arrayOf(id)).use { chunks ->
                            while (chunks.moveToNext()) live.execSQL("INSERT INTO $CHUNKS VALUES(?,?,?)",
                                arrayOf<Any>(id, chunks.getInt(0), chunks.getBlob(1)))
                        }
                    }
                }
                live.setTransactionSuccessful()
            } finally { live.endTransaction() }
        }
    }

    private fun hasTable(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name)).use { it.moveToFirst() }

    internal fun validate(db: SQLiteDatabase) {
        val files = hasTable(db, FILES)
        require(files == hasTable(db, CHUNKS)) { "Incomplete Finance attachment backup" }
        if (!files) return
        val entries = db.rawQuery(
            "SELECT f.id,f.source,f.size,f.sha256 FROM $FILES f JOIN finance_attachments a ON a.id=f.id AND a.uri=f.source",
            null,
        ).use { rows ->
            buildList { while (rows.moveToNext()) add(Entry(rows.getString(0), rows.getString(1), rows.getLong(2), rows.getString(3))) }
        }
        entries.forEach { entry ->
            require((entry.source.startsWith("content://") || entry.source.startsWith("https://")) && entry.size > 0)
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            var part = 0
            db.rawQuery("SELECT part,bytes FROM $CHUNKS WHERE id=? ORDER BY part", arrayOf(entry.id)).use { rows ->
                while (rows.moveToNext()) {
                    require(rows.getInt(0) == part++) { "Missing Finance attachment segment" }
                    val bytes = rows.getBlob(1)
                    require(bytes.size in 1..CHUNK_BYTES) { "Invalid Finance attachment segment" }
                    digest.update(bytes)
                    size += bytes.size
                }
            }
            require(size == entry.size && digest.hex() == entry.hash) { "Finance attachment integrity check failed" }
        }
    }

    /** The caller must keep the active database mounted throughout the read. */
    fun writeSaved(db: SupportSQLiteDatabase, id: String, source: String, output: OutputStream): Boolean {
        if (!hasFilesTable(db)) return false
        if (!db.query("SELECT 1 FROM $FILES WHERE id=? AND source=?", arrayOf(id, source)).use { it.moveToFirst() }) return false
        db.query("SELECT bytes FROM $CHUNKS WHERE id=? ORDER BY part", arrayOf(id)).use { rows ->
            while (rows.moveToNext()) output.write(rows.getBlob(0))
        }
        return true
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
}
