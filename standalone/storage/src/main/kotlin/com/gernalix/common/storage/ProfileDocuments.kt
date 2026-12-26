package com.gernalix.common.storage

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

/** An immutable attachment in the same profile transaction as its owning record. Never a source URI. */
data class ProfileDocument(val id: String, val name: String, val mime: String, val bytes: Long)

/**
 * Store originals in bounded chunks so a single SQLite cursor window need not hold a whole attachment.
 * Call add/remove in ProfileStore.change and extract in ProfileStore.read. The caller owns the input.
 */
object ProfileDocuments {
    private const val CHUNK = 128 * 1024
    private const val LIMIT = 4L * 1024 * 1024 * 1024
    private val type = Regex("[A-Za-z0-9][A-Za-z0-9+._-]{0,126}/[A-Za-z0-9][A-Za-z0-9+._-]{0,126}")

    internal fun create(database: SQLiteDatabase) {
        database.execSQL("""CREATE TABLE local_documents(
            id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL,
            bytes INTEGER NOT NULL CHECK(bytes>=0), digest BLOB NOT NULL CHECK(length(digest)=32))""")
        database.execSQL("""CREATE TABLE local_document_parts(
            document TEXT NOT NULL REFERENCES local_documents(id) ON DELETE CASCADE,
            part INTEGER NOT NULL CHECK(part>=0), content BLOB NOT NULL CHECK(length(content) BETWEEN 1 AND $CHUNK),
            PRIMARY KEY(document,part))""")
    }

    private fun validateName(name: String, mime: String) {
        require(name.isNotBlank() && name.length <= 255 && name != "." && name != "..")
        require(name.none { it.isISOControl() || it == '/' || it == '\\' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
        require(type.matches(mime))
    }

    fun add(database: SQLiteDatabase, name: String, mime: String, input: InputStream): ProfileDocument {
        check(database.inTransaction())
        validateName(name, mime)
        val id = UUID.randomUUID().toString()
        val digest = MessageDigest.getInstance("SHA-256")
        database.execSQL("INSERT INTO local_documents VALUES(?,?,?,0,zeroblob(32))", arrayOf(id, name, mime))
        var bytes = 0L
        var position = 0
        val buffer = ByteArray(CHUNK)
        while (true) {
            var count = 0
            while (count < buffer.size) {
                val n = input.read(buffer, count, buffer.size - count)
                if (n < 0) break
                require(n > 0)
                count += n
            }
            if (count == 0) break
            bytes += count
            require(bytes <= LIMIT)
            digest.update(buffer, 0, count)
            database.execSQL("INSERT INTO local_document_parts VALUES(?,?,?)",
                arrayOf<Any>(id, position++, if (count == buffer.size) buffer else buffer.copyOf(count)))
        }
        database.execSQL("UPDATE local_documents SET bytes=?, digest=? WHERE id=?",
            arrayOf<Any>(bytes, digest.digest(), id))
        return ProfileDocument(id, name, mime, bytes)
    }

    fun remove(database: SQLiteDatabase, id: String) {
        require(Profile.isId(id))
        check(database.inTransaction())
        check(database.delete("local_documents", "id=?", arrayOf(id)) == 1)
    }

    /** Return a verified, caller-owned private file. Never derive paths from the stored display label. */
    fun extract(database: SQLiteDatabase, id: String, privateDirectory: File): Pair<ProfileDocument, File> {
        val output = File.createTempFile("document-", ".content", privateDirectory)
        try {
            val info = output.outputStream().use { verify(database, id, it) }
            return info to output
        } catch (error: Throwable) {
            output.delete()
            throw error
        }
    }

    internal fun validate(database: SQLiteDatabase) {
        database.rawQuery("SELECT id FROM local_documents", null).use { rows ->
            while (rows.moveToNext()) verify(database, rows.getString(0), null)
        }
    }

    private fun verify(database: SQLiteDatabase, id: String, output: OutputStream?): ProfileDocument {
        require(Profile.isId(id))
        val (item, expected) = database.rawQuery("SELECT name,mime,bytes,digest FROM local_documents WHERE id=?",
            arrayOf(id)).use { row ->
            require(row.moveToFirst())
            val doc = ProfileDocument(id, row.getString(0), row.getString(1), row.getLong(2))
            validateName(doc.name, doc.mime)
            require(doc.bytes in 0..LIMIT)
            doc to row.getBlob(3)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = item.bytes
        var part = 0L
        database.rawQuery("SELECT part,content FROM local_document_parts WHERE document=? ORDER BY part", arrayOf(id)).use {
            while (it.moveToNext()) {
                require(it.getLong(0) == part++)
                val buffer = it.getBlob(1)
                require(remaining > 0 && buffer.size.toLong() == minOf(remaining, CHUNK.toLong()))
                digest.update(buffer)
                output?.write(buffer)
                remaining -= buffer.size
            }
        }
        require(remaining == 0L && MessageDigest.isEqual(expected, digest.digest()))
        return item
    }
}
