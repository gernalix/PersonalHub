package com.gernalix.personalhub.core.database.capsules.history

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** Adds the legacy archive for the active profile without restoring any domain tables. */
object ArchivedHistoryImport {
    private const val INDEX = "hub_git_history_index"
    private const val EVENTS = ArchivedHistoryStore.EVENTS
    private const val OBJECTS = ArchivedHistoryStore.OBJECTS
    private const val CHUNK = 64 * 1024
    private const val MAX_PAYLOAD = 64 * 1024 * 1024
    private val ageHeader = "age-encryption.org/v1\n".toByteArray(Charsets.US_ASCII)
    private val digestPattern = Regex("[a-f0-9]{64}")
    private val indexColumns = listOf(
        "id", "occurred_at", "author", "source", "reason", "group_id", "table_name", "operation",
        "row_key", "changed_columns", "history_path", "commit_sha", "reverted_by", "display_before", "display_after",
    )
    private val indexInsert = "INSERT INTO $INDEX(${indexColumns.joinToString()}) VALUES(${indexColumns.joinToString { "?" }})"

    fun requiresRecoveryKey(context: Context, uri: Uri): Boolean =
        requireNotNull(context.contentResolver.openInputStream(uri)).use(::isAge)

    fun merge(context: Context, uri: Uri, recoveryIdentity: String? = null): Int {
        val app = context.applicationContext
        val selectedProfile = DatabaseProfiles.activeProfileId(app)
        val directory = File(app.cacheDir, "history-import-${UUID.randomUUID()}")
        check(directory.mkdir())
        try {
            val staged = File(directory, "source.db")
            requireNotNull(app.contentResolver.openInputStream(uri)).buffered().use { input ->
                input.mark(ageHeader.size)
                val encrypted = isAge(input)
                input.reset()
                if (encrypted) {
                    BackupFileProtection.decrypt(app, input,
                        requireNotNull(recoveryIdentity) { "Recovery key required" },
                        DatabaseBackupBundle.MAX_UNCOMPRESSED_BYTES).use {
                        check(it.file.renameTo(staged)) { "Could not move private history staging" }
                    }
                } else {
                    require(recoveryIdentity == null) { "Selected archive is no longer encrypted" }
                    copyPlainSource(input, staged)
                }
            }
            DatabaseVault.validate(app, staged)
            require(DatabaseVault.readProfileIdentity(staged).id == selectedProfile) { "History belongs to another profile" }
            return DatabaseVault.withOperations {
                check(DatabaseProfiles.activeProfileId(app) == selectedProfile) { "The active profile changed" }
                SQLiteDatabase.openDatabase(staged.path, null, SQLiteDatabase.OPEN_READONLY).use { source ->
                    mergeArchive(PersonalHubDatabase.get(app).openHelper.writableDatabase, source)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun isAge(input: InputStream): Boolean = ageHeader.all { input.read() == it.toInt() }

    private fun copyPlainSource(input: InputStream, staged: File) {
        staged.outputStream().use { output ->
            val buffer = ByteArray(CHUNK)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= DatabaseBackupBundle.MAX_UNCOMPRESSED_BYTES) { "History source is too large" }
                output.write(buffer, 0, count)
            }
        }
    }

    internal fun mergeArchive(target: SupportSQLiteDatabase, source: SQLiteDatabase): Int {
        for (name in listOf(INDEX, EVENTS, OBJECTS)) {
            source.rawQuery("SELECT 1 FROM sqlite_master WHERE name=? AND type='table'", arrayOf(name)).use {
                require(it.moveToFirst()) { "History archive table missing" }
            }
        }
        source.rawQuery(
            "SELECT 1 FROM $EVENTS a LEFT JOIN $INDEX i ON a.event_id=i.id WHERE i.id IS NULL LIMIT 1", null,
        ).use { require(!it.moveToFirst()) { "Archived event has no index entry" } }

        var added = 0
        var changed = false
        val checkedObjects = mutableSetOf<String>()
        target.beginTransaction()
        try {
            source.rawQuery(
                "SELECT ${indexColumns.joinToString { "i.$it" }}, a.sha256, length(a.payload) " +
                    "FROM $EVENTS a JOIN $INDEX i ON a.event_id=i.id ORDER BY i.id",
                null,
            ).use { rows ->
                while (rows.moveToNext()) {
                    val index = readIndex(rows)
                    val id = index[0] as String
                    val payload = readPayload(source, EVENTS, "event_id", id, rows.getLong(16), rows.getString(15))
                    val event = JSONObject(payload.decodeToString(throwOnInvalidSequence = true))
                    val archivedIdentity = identity(event)
                    require(event.getString("event_id") == id && archivedIdentity == identity(index)) {
                        "Archive payload and index disagree"
                    }
                    target.query(
                        "SELECT occurred_at,table_name,upper(operation),row_key,group_id FROM $INDEX WHERE id=?",
                        arrayOf(id),
                    ).use { current ->
                        if (current.moveToFirst()) {
                            // Existing projection, undo markers and live metadata always win.
                            require(ArchiveIdentity(current.getLong(0), current.getString(1), current.getString(2),
                                current.getString(3), current.getString(4)) == archivedIdentity) {
                                "History identity conflicts with the active profile"
                            }
                        } else {
                            target.execSQL(indexInsert, index)
                            changed = true
                        }
                    }
                    for (side in listOf("before", "after")) {
                        val row = event.optJSONObject(side) ?: continue
                        for (column in row.keys()) {
                            val objectRef = row.optJSONObject(column)?.takeIf { it.has("\$object") } ?: continue
                            val hash = objectRef.getString("\$object")
                            val size = objectRef.getLong("size")
                            require(digestPattern.matches(hash) &&
                                objectRef.getString("path") == "objects/sha256/${hash.take(2)}/$hash.bin")
                            if (checkedObjects.add(hash)) {
                                val bytes = readPayload(source, OBJECTS, "sha256", hash, size, hash)
                                if (ArchivedHistoryStore.preserveObject(target, hash, bytes)) changed = true
                            } else {
                                source.rawQuery("SELECT length(payload) FROM $OBJECTS WHERE sha256=?", arrayOf(hash)).use {
                                    require(it.moveToFirst() && it.getLong(0) == size) { "Archived object size mismatch" }
                                }
                            }
                        }
                    }
                    if (ArchivedHistoryStore.preserveEvent(target, event)) {
                        added++
                        changed = true
                    }
                }
            }
            require(checkedObjects.size.toLong() == source.rawQuery("SELECT count(*) FROM $OBJECTS", null).use {
                check(it.moveToFirst())
                it.getLong(0)
            }) { "Archive contains unreferenced objects" }
            if (changed) target.execSQL("UPDATE hub_generation SET generation=generation+1 WHERE id=1")
            target.setTransactionSuccessful()
        } finally {
            target.endTransaction()
        }
        return added
    }

    private data class ArchiveIdentity(
        val time: Long, val table: String, val operation: String, val rowKey: String, val group: String?,
    )

    private fun identity(index: Array<Any?>) = ArchiveIdentity(
        index[1] as Long, index[6] as String, (index[7] as String).uppercase(Locale.ROOT),
        index[8] as String, index[5] as String?,
    )

    private fun identity(event: JSONObject) = ArchiveIdentity(
        event.getLong("timestamp_ms"), event.getString("table"), event.getString("operation").uppercase(Locale.ROOT),
        event.getString("row_key"), event.opt("group_id")?.takeUnless { it == JSONObject.NULL } as String?,
    )

    private fun readIndex(row: Cursor): Array<Any?> = Array(indexColumns.size) { i ->
        if (i == 1) row.getLong(i) else row.getString(i)
    }

    private fun readPayload(source: SQLiteDatabase, table: String, key: String, id: String, size: Long, hash: String): ByteArray {
        require(size in 0..MAX_PAYLOAD.toLong() && digestPattern.matches(hash)) { "Invalid archive member" }
        if (size == 0L) {
            source.rawQuery("SELECT 1 FROM $table WHERE $key=? AND length(payload)=0", arrayOf(id)).use {
                require(it.moveToFirst()) { "Archive member missing" }
            }
        }
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(CHUNK, bytes.size - offset)
            source.rawQuery(
                "SELECT substr(payload,?,?) FROM $table WHERE $key=? AND length(payload)=CAST(? AS INTEGER)",
                arrayOf((offset + 1).toString(), count.toString(), id, size.toString()),
            ).use {
                require(it.moveToFirst()) { "Archive member missing" }
                val chunk = it.getBlob(0)
                require(chunk.size == count) { "Archive member truncated" }
                chunk.copyInto(bytes, offset)
            }
            offset += count
        }
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        require(actual == hash) { "Archive member checksum mismatch" }
        return bytes
    }
}
