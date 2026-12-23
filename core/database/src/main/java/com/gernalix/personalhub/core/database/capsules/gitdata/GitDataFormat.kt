package com.gernalix.personalhub.core.database.capsules.gitdata

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.UUID

/** Local typed-value and integrity helpers shared with historical Undo and patch validation. */
internal object GitDataFormat {
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun decodeJsonValue(value: Any?): Any? =
        when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> when {
                value.has("\$base64") ->
                    Base64.decode(value.getString("\$base64"), Base64.DEFAULT)
                value.has("\$real") -> when (value.getString("\$real")) {
                    "NaN" -> Double.NaN
                    "Infinity" -> Double.POSITIVE_INFINITY
                    "-Infinity" -> Double.NEGATIVE_INFINITY
                    else -> error("Invalid encoded real")
                }
                else -> error("Unsupported encoded SQLite value")
            }
            is Boolean -> if (value) 1L else 0L
            is Number, is String -> value
            else -> error("Unsupported JSON value")
        }

    fun putValue(values: ContentValues, column: String, value: Any?) {
        when (val decoded = decodeJsonValue(value)) {
            null -> values.putNull(column)
            is ByteArray -> values.put(column, decoded)
            is String -> values.put(column, decoded)
            is Int -> values.put(column, decoded)
            is Long -> values.put(column, decoded)
            is Float -> values.put(column, decoded)
            is Double -> values.put(column, decoded)
            is Number -> values.put(column, decoded.toString())
            else -> error("Unsupported SQLite value for $column")
        }
    }

    fun jsonValueEquals(expected: Any?, actual: Any?): Boolean {
        val left = decodeJsonValue(expected)
        val right = decodeJsonValue(actual)
        if (left is ByteArray && right is ByteArray) return left.contentEquals(right)
        if (left is Number && right is Number) {
            return runCatching {
                BigDecimal(left.toString()).compareTo(BigDecimal(right.toString())) == 0
            }.getOrDefault(left.toDouble() == right.toDouble())
        }
        return left == right
    }

    fun requireSafeIdentifier(value: String) {
        require(value.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {            "Unsafe database identifier"
        }
    }

}

data class GitPatchPreview(
    val patchId: String,
    val author: String,
    val operationCount: Int,
    val inserts: Int,
    val updates: Int,
    val deletes: Int,
    val tables: List<String>,
    val verifiedRevision: String? = null,
    val sha256: String? = null,
)

internal object GitPatchEngine {
    fun apply(context: Context, patchBytes: ByteArray, verifiedRevision: String? = null) {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        applyToDatabase(db, patchBytes, verifiedRevision)
    }

    /**
     * Applies a patch to a disposable coherent database copy. This is the PH "what-if branch"
     * preview: optimistic preconditions, SQLite constraints and FK closure are exercised without
     * touching the live database. The returned summary can be reviewed before cherry-pick.
     */
    fun preview(context: Context, patchBytes: ByteArray): GitPatchPreview {
        val patch = validatePatch(patchBytes)
        val stage = DatabaseVault.backupCurrent(context)
        try {
            val temporary = PersonalHubDatabase.openTemporary(context, stage.absolutePath)
            try {
                applyToDatabase(temporary.openHelper.writableDatabase, patchBytes)
            } finally {
                temporary.close()
            }
            SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery("PRAGMA quick_check", null).use {
                    require(it.moveToFirst() && it.getString(0) == "ok") {
                        "Patch preview failed SQLite integrity check"
                    }
                }
                db.rawQuery("PRAGMA foreign_key_check", null).use {
                    require(!it.moveToFirst()) { "Patch preview breaks database relationships" }
                }
            }
            val operations = patch.getJSONArray("operations")
            var inserts = 0
            var updates = 0
            var deletes = 0
            val tables = linkedSetOf<String>()
            for (i in 0 until operations.length()) {
                val operation = operations.getJSONObject(i)
                tables += operation.getString("table")
                when (operation.getString("op")) {
                    "insert" -> inserts++
                    "update" -> updates++
                    "delete" -> deletes++
                }
            }
            return GitPatchPreview(
                patchId = patch.optString("patch_id").ifBlank { "remote-patch" },
                author = patch.optString("author").ifBlank { "chatgpt" },
                operationCount = operations.length(),
                inserts = inserts,
                updates = updates,
                deletes = deletes,
                tables = tables.sorted(),
            )
        } finally {
            stage.delete()
            listOf("-wal", "-shm", "-journal").forEach { File(stage.path + it).delete() }
        }
    }

    private fun validatePatch(patchBytes: ByteArray): JSONObject =
        JSONObject(String(patchBytes, Charsets.UTF_8)).also { patch ->
            require(patch.getInt("format_version") == 1) { "Unsupported patch format" }
            require(patch.getInt("schema_version") == PersonalHubDatabase.SCHEMA_VERSION) {
                "Patch targets a different database schema"
            }
        }

    private fun applyToDatabase(db: SupportSQLiteDatabase, patchBytes: ByteArray, verifiedRevision: String? = null) {
        val patch = validatePatch(patchBytes)
        val operations = patch.getJSONArray("operations")
        val patchId = patch.optString("patch_id").ifBlank { "remote-patch" }
        val author = patch.optString("author").ifBlank { "chatgpt" }
        db.beginTransaction()
        try {
            require(!GitDataTracking.isPatchApplied(db, patchId)) { "Patch was already applied" }
            GitDataTracking.setEditContext(
                db = db,
                author = author,
                source = "remote_patch",
                reason = patch.optString("reason").takeIf { it.isNotBlank() },
                groupId = patchId,
            )
            for (i in 0 until operations.length()) applyOperation(db, operations.getJSONObject(i))
            db.query("PRAGMA quick_check").use {
                require(it.moveToFirst() && it.getString(0) == "ok") { "Patch fails integrity verification" }
            }
            db.query("PRAGMA foreign_key_check").use {
                require(!it.moveToFirst()) { "Patch would break database relationships" }
            }
            val metadata = JSONObject().put("patch_id",patchId).put("sha256",GitDataFormat.sha256(patchBytes))
                .put("revision",verifiedRevision ?: JSONObject.NULL).put("author",author)
                .put("schema_version",patch.getInt("schema_version")).put("operation_count",operations.length())
                .put("tables",JSONArray((0 until operations.length()).map { operations.getJSONObject(it).getString("table") }.distinct()))
            GitDataTracking.markPatchApplied(db, patchId, metadata.toString())
            db.setTransactionSuccessful()
        } finally {
            GitDataTracking.clearEditContext(db)
            db.endTransaction()
        }
    }

    private fun applyOperation(db: SupportSQLiteDatabase, operation: JSONObject) {
        val table = operation.getString("table")
        GitDataFormat.requireSafeIdentifier(table)
        require(table !in SyncJournal.excluded && table != GitDataTracking.TABLE) {
            "Patch cannot modify operational table"
        }
        val columns = db.query("PRAGMA table_info(`$table`)").use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(
                    Triple(cursor.getString(1), cursor.getInt(5), cursor.getInt(0)),
                )
            }
        }
        require(columns.isNotEmpty()) { "Unknown patch table: $table" }
        val allowed = columns.map { it.first }.toSet()
        val primary = columns.filter { it.second > 0 }.sortedBy { it.second }.map { it.first }
        require(primary.isNotEmpty()) { "Patch table has no primary key" }

        val key = operation.getJSONObject("key")
        require(key.keys().asSequence().toSet() == primary.toSet()) {
            "Patch key does not match primary key"
        }
        val whereArgs = primary.map { GitDataFormat.decodeJsonValue(key.get(it)) }.toTypedArray()
        val where = primary.joinToString(" AND ") { "`$it`=?" }
        val current = readRow(db, table, allowed, where, whereArgs)
        val op = operation.getString("op")

        val expected = operation.optJSONObject("expect")
        if (expected != null) {
            require(current != null) { "Patch precondition row is missing" }
            expected.keys().forEach { column ->
                require(column in allowed) { "Unknown patch column: $column" }
                require(GitDataFormat.jsonValueEquals(expected.get(column), current.get(column))) {
                    "Patch precondition failed for $table.$column"
                }
            }
        }

        when (op) {
            "insert" -> {
                require(current == null) { "Patch insert row already exists" }
                val values = values(operation.getJSONObject("values"), allowed)
                primary.forEach { column ->
                    if (!values.containsKey(column)) {
                        GitDataFormat.putValue(values, column, key.get(column))
                    }
                }
                require(db.insert(table, SQLiteDatabase.CONFLICT_ABORT, values) != -1L) {
                    "Patch insert failed"
                }
            }
            "update" -> {
                require(current != null) { "Patch update row is missing" }
                val payload = operation.getJSONObject("values")
                primary.forEach { require(!payload.has(it)) { "Patch cannot change a primary key" } }
                val values = values(payload, allowed)
                require(values.size() > 0) { "Patch update has no values" }
                require(db.update(table, SQLiteDatabase.CONFLICT_ABORT, values, where, whereArgs) == 1) {
                    "Patch update matched an unexpected number of rows"
                }
            }
            "delete" -> {
                require(current != null) { "Patch delete row is missing" }
                require(db.delete(table, where, whereArgs) == 1) {
                    "Patch delete matched an unexpected number of rows"
                }
            }
            else -> error("Unsupported patch operation: $op")
        }
    }

    private fun values(source: JSONObject, allowed: Set<String>): ContentValues =
        ContentValues().also { values ->
            source.keys().forEach { column ->
                require(column in allowed) { "Unknown patch column: $column" }
                GitDataFormat.putValue(values, column, source.get(column))
            }
        }

    private fun readRow(
        db: SupportSQLiteDatabase,
        table: String,
        columns: Set<String>,
        where: String,
        args: Array<Any?>,
    ): JSONObject? {
        val ordered = columns.sorted()
        return db.query(
            "SELECT ${ordered.joinToString(",") { "`$it`" }} FROM `$table` WHERE $where LIMIT 2",
            args,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val row = JSONObject()
            for (i in ordered.indices) row.put(ordered[i], encodeSupportValue(cursor, i))
            require(!cursor.moveToNext()) { "Patch key is not unique" }
            row
        }
    }

    private fun encodeSupportValue(cursor: Cursor, index: Int): Any =
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
            Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
            Cursor.FIELD_TYPE_BLOB -> JSONObject().put(
                "\$base64",                Base64.encodeToString(cursor.getBlob(index), Base64.NO_WRAP),
            )
            else -> error("Unsupported SQLite value")
        }
}
