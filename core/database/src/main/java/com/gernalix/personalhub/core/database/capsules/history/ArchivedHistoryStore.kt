package com.gernalix.personalhub.core.database.capsules.history

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Durable historical payloads, separate from live row edits and their causal sequence. */
internal object ArchivedHistoryStore {
    const val EVENTS = "hub_history_archived_events"
    const val OBJECTS = "hub_history_archived_objects"
    val tables = setOf(EVENTS, OBJECTS)
    private const val CHUNK = 64 * 1024

    fun install(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $EVENTS(event_id TEXT PRIMARY KEY NOT NULL,payload BLOB NOT NULL,sha256 TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $OBJECTS(sha256 TEXT PRIMARY KEY NOT NULL,payload BLOB NOT NULL)")
    }

    /** Caller verifies the original signed batch before importing. No semantic action is emitted. */
    fun preserveEvent(db: SupportSQLiteDatabase, event: JSONObject): Boolean {
        require(event.getInt("format_version") == 1) { "Unsupported archived history format" }
        val id = event.getString("event_id")
        require(id.isNotBlank())
        val bytes = canonical(event).toByteArray(Charsets.UTF_8)
        val existing = event(db, id)
        require(existing == null || canonical(existing) == canonical(event)) { "Conflicting archived history identity" }
        if (existing == null) db.execSQL("INSERT INTO $EVENTS(event_id,payload,sha256) VALUES(?,?,?)",
            arrayOf(id, bytes, digest(bytes)))
        return existing == null
    }

    fun event(db: SupportSQLiteDatabase, id: String): JSONObject? {
        val expected = db.query("SELECT sha256 FROM $EVENTS WHERE event_id=?", arrayOf(id)).use {
            if (!it.moveToFirst()) return null
            it.getString(0)
        }
        val bytes = read(db, EVENTS, "event_id", id) ?: error("Archived history payload missing")
        check(digest(bytes) == expected) { "Archived history payload checksum mismatch" }
        return JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)).also {
            check(it.getString("event_id") == id) { "Archived history identity mismatch" }
        }
    }

    /** Cheap eligibility hint only; preview/apply still validate full contents and current state. */
    fun contains(db: SupportSQLiteDatabase, id: String): Boolean =
        db.query("SELECT 1 FROM $EVENTS WHERE event_id=? LIMIT 1", arrayOf(id)).use { it.moveToFirst() }

    fun preserveObject(db: SupportSQLiteDatabase, hash: String, bytes: ByteArray): Boolean {
        require(hash.matches(Regex("[a-f0-9]{64}")) && digest(bytes) == hash) { "Archived object checksum mismatch" }
        val existing = objectBytes(db, hash)
        check(existing == null || existing.contentEquals(bytes)) { "Conflicting archived object" }
        if (existing == null) db.execSQL("INSERT INTO $OBJECTS(sha256,payload) VALUES(?,?)", arrayOf(hash, bytes))
        return existing == null
    }

    fun objectBytes(db: SupportSQLiteDatabase, hash: String): ByteArray? = read(db, OBJECTS, "sha256", hash)?.also {
        check(digest(it) == hash) { "Archived object checksum mismatch" }
    }

    // BLOB byte offsets avoid CursorWindow limits and splitting Unicode code points in TEXT chunks.
    private fun read(db: SupportSQLiteDatabase, table: String, key: String, id: String): ByteArray? {
        val size = db.query("SELECT length(payload) FROM $table WHERE $key=?", arrayOf(id)).use {
            if (!it.moveToFirst()) return null
            it.getInt(0)
        }
        val result = ByteArrayOutputStream()
        var offset = 1
        while (result.size() < size) {
            val bytes = db.query("SELECT substr(payload,?,?) FROM $table WHERE $key=?", arrayOf<Any>(offset, CHUNK, id)).use {
                check(it.moveToFirst()) { "Archived history payload missing" }; it.getBlob(0)
            }
            check(bytes.isNotEmpty() && bytes.size <= size - result.size()) { "Truncated archived history payload" }
            result.write(bytes)
            offset += bytes.size
        }
        return result.toByteArray()
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Number -> JSONObject.numberToString(value)
        is Boolean -> value.toString()
        else -> error("Unsupported archived history value")
    }
}
