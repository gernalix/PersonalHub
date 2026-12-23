package com.gernalix.personalhub.core.database.capsules.history

import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal

/** Metadata stays small even when a changed field contains an original photo or document. */
data class LocalHistoryChange(
    val sequence: Long,
    val id: String,
    val transactionId: String,
    val occurredAt: Long,
    val actor: String,
    val source: String,
    val reason: String?,
    val table: String,
    val operation: String,
    val beforeKey: String?,
    val afterKey: String?,
    val columns: List<String>,
    val revertedBy: String?,
)

/**
 * Durable local row history underneath the existing semantic History/Audit stream.
 * No commit, remote, token, scheduler or network is involved. UPDATE retains only changed fields;
 * INSERT/DELETE retain the complete row. Capture and provenance commit with the domain write.
 */
object LocalHistoryStore {
    const val TABLE = "hub_local_changes"
    const val TRIGGER_PREFIX = "hub_local_change_"
    const val FORMAT_VERSION = 2
    private const val PAYLOAD_CHUNK = 64 * 1024

    // These are projections, audit streams or caches, not independent domain row edits.
    // Their existing history remains in the database and in complete backups.
    internal val nonDomainTables = setOf(
        "snapshot", "snapshot_history", "snapshot_payloads", "audit_events", "integrity_stats",
        "ui_prefs_mirror", "backup_metadata", "global_stats_state", "route_distance_cache",
        "notification_state", "history_audit_log", "history_actions", "hub_activity_log",
        "mutation_events", "hub_entities", "notification_history",
    )

    internal fun captureTables(tables: Set<String>): Set<String> =
        tables.filterTo(linkedSetOf()) {
            (it !in SyncJournal.excluded || it == "finance_cards") && it !in nonDomainTables &&
                !it.startsWith("sqlite_")
        }

    fun install(db: SupportSQLiteDatabase) {
        // SQLite REPLACE fires DELETE triggers only with recursive_triggers enabled.
        // Standalone/staging writers need this connection mode too; backups do not persist it.
        db.execSQL("PRAGMA recursive_triggers=ON")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE (
                sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                event_id TEXT NOT NULL UNIQUE,
                transaction_id TEXT NOT NULL,
                occurred_at INTEGER NOT NULL,
                actor TEXT NOT NULL, source TEXT NOT NULL, reason TEXT,
                table_name TEXT NOT NULL, operation TEXT NOT NULL,
                before_key TEXT, after_key TEXT, columns TEXT NOT NULL,
                before_payload TEXT, after_payload TEXT,
                payload_version INTEGER NOT NULL DEFAULT 2,
                reverted_by TEXT
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_local_changes_transaction ON $TABLE(transaction_id,sequence)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_local_changes_time ON $TABLE(occurred_at,sequence)")
        val tables = db.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        val installed = db.query("SELECT name,sql FROM sqlite_master WHERE type='trigger'").use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) }
        }
        captureTables(tables).forEach { table ->
            val columns = db.query("PRAGMA table_info(`${identifier(table)}`)").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(1)) }
            }
            val keys = SyncJournal.primaryKeys(db, table)
            check(keys.isNotEmpty()) { "Local history requires a primary key: $table" }
            listOf("INSERT", "UPDATE", "DELETE").forEach { operation ->
                val name = "$TRIGGER_PREFIX${table}_$operation"
                val expected = triggerSql(table, columns, keys, operation)
                if (installed[name]?.let(::normalizedSql) != normalizedSql(expected)) {
                    db.execSQL("DROP TRIGGER IF EXISTS `$name`")
                    db.execSQL(expected)
                }
            }
        }
    }

    /** Import validation compares this exact generator, never merely a trigger-name prefix. */
    internal fun triggerSql(table: String, columns: List<String>, keys: List<String>, operation: String): String {
        identifier(table)
        columns.forEach(::identifier)
        keys.forEach(::identifier)
        require(columns.isNotEmpty() && keys.isNotEmpty() && columns.containsAll(keys))
        require(operation in setOf("INSERT", "UPDATE", "DELETE"))
        fun changed(column: String) = "(typeof(OLD.`$column`) IS NOT typeof(NEW.`$column`) OR " +
            "OLD.`$column` COLLATE BINARY IS NOT NEW.`$column` COLLATE BINARY)"
        fun payload(prefix: String): String = if (operation == "UPDATE") {
            "rtrim(" + columns.joinToString(" || ") { column ->
                "CASE WHEN ${changed(column)} THEN ${atomSql("$prefix.`$column`")} || ':' ELSE '' END"
            } + ", ':')"
        } else columns.joinToString(" || ':' || ") { atomSql("$prefix.`$it`") }
        val capturedColumns = if (operation == "UPDATE") {
            "rtrim(" + columns.joinToString(" || ") { column ->
                "CASE WHEN ${changed(column)} THEN '$column,' ELSE '' END"
            } + ", ',')"
        } else "'${columns.joinToString(",")}'"
        fun key(prefix: String) = keys.joinToString(" || ':' || ") { atomSql("$prefix.`$it`") }
        val beforeKey = if (operation == "INSERT") "NULL" else key("OLD")
        val afterKey = if (operation == "DELETE") "NULL" else key("NEW")
        val before = if (operation == "INSERT") "NULL" else payload("OLD")
        val after = if (operation == "DELETE") "NULL" else payload("NEW")
        val condition = if (operation == "UPDATE") " WHEN " + columns.joinToString(" OR ", transform = ::changed) else ""
        // BEFORE DELETE records the parent before cascades, so sequence preserves actual order.
        val timing = if (operation == "DELETE") "BEFORE" else "AFTER"
        return """CREATE TRIGGER `$TRIGGER_PREFIX${table}_$operation` $timing $operation ON `$table`$condition BEGIN
            INSERT INTO $TABLE(event_id,transaction_id,occurred_at,actor,source,reason,table_name,operation,
                before_key,after_key,columns,before_payload,after_payload,payload_version)
            VALUES(lower(hex(randomblob(16))),
                COALESCE((SELECT group_id FROM hub_git_edit_context WHERE id=1),lower(hex(randomblob(16)))),
                CAST((julianday('now')-2440587.5)*86400000 AS INTEGER),
                COALESCE((SELECT actor FROM hub_git_edit_context WHERE id=1),'user'),
                COALESCE((SELECT source FROM hub_git_edit_context WHERE id=1),'ui'),
                (SELECT reason FROM hub_git_edit_context WHERE id=1),'$table','$operation',
                $beforeKey,$afterKey,$capturedColumns,$before,$after,$FORMAT_VERSION);
        END""".trimIndent()
    }

    fun byTransaction(db: SupportSQLiteDatabase, transactionId: String): List<LocalHistoryChange> = db.query(
        """SELECT sequence,event_id,transaction_id,occurred_at,actor,source,reason,table_name,
            operation,before_key,after_key,columns,reverted_by FROM $TABLE
            WHERE transaction_id=? ORDER BY sequence""".trimIndent(),
        arrayOf(transactionId),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(LocalHistoryChange(
                sequence = cursor.getLong(0), id = cursor.getString(1), transactionId = cursor.getString(2),
                occurredAt = cursor.getLong(3), actor = cursor.getString(4), source = cursor.getString(5),
                reason = if (cursor.isNull(6)) null else cursor.getString(6), table = cursor.getString(7),
                operation = cursor.getString(8), beforeKey = if (cursor.isNull(9)) null else cursor.getString(9),
                afterKey = if (cursor.isNull(10)) null else cursor.getString(10),
                columns = cursor.getString(11).split(','), revertedBy = if (cursor.isNull(12)) null else cursor.getString(12),
            ))
        }
    }

    /** Bound each cursor field below Android's CursorWindow limit. Never read SELECT *. */
    fun payload(db: SupportSQLiteDatabase, change: LocalHistoryChange, before: Boolean): Map<String, Any?>? {
        val column = if (before) "before_payload" else "after_payload"
        val length = db.query("SELECT length($column),payload_version FROM $TABLE WHERE sequence=? AND event_id=?",
            arrayOf<Any>(change.sequence, change.id)).use { cursor ->
            check(cursor.moveToFirst()) { "Local history payload missing" }
            check(cursor.getInt(1) == FORMAT_VERSION) { "Unsupported local history payload" }
            if (cursor.isNull(0)) return null
            cursor.getInt(0)
        }
        val encoded = StringBuilder(length)
        var start = 1
        while (encoded.length < length) {
            val chunk = db.query("SELECT substr($column,?,?) FROM $TABLE WHERE sequence=? AND event_id=?",
                arrayOf<Any>(start, PAYLOAD_CHUNK, change.sequence, change.id)).use { cursor ->
                check(cursor.moveToFirst()); cursor.getString(0)
            }
            check(chunk.isNotEmpty()) { "Truncated local history payload" }
            encoded.append(chunk)
            start += chunk.length
        }
        check(encoded.length == length)
        change.columns.forEach(::identifier)
        check(change.columns.distinct().size == change.columns.size) { "Duplicate local history columns" }
        val values = decodeValues(encoded.toString())
        check(values.size == change.columns.size) { "Local history columns differ" }
        return change.columns.zip(values).toMap()
    }

    /** Decode captured typed keys for domain-owned history consumers; never execute the text as SQL. */
    fun decodeValues(encoded: String): List<Any?> = encoded.split(':').map { atom ->
        require(atom.isNotEmpty())
        val value = atom.substring(1)
        when (atom[0]) {
            'n' -> { require(value.isEmpty()); null }
            'i' -> value.toLong()
            'r' -> when (value) { "Inf" -> Double.POSITIVE_INFINITY; "-Inf" -> Double.NEGATIVE_INFINITY; else -> value.toDouble().also { require(!it.isNaN()) } }
            't' -> hexBytes(value).decodeToString(throwOnInvalidSequence = true)
            'b' -> hexBytes(value)
            else -> error("Unsupported local history value")
        }
    }

    private fun hexBytes(value: String): ByteArray {
        require(value.length % 2 == 0)
        return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    // quote(TEXT) truncates embedded NUL. Typed hex retains those strings and original BLOB bytes;
    // SQLite's alternate-form-2 float formatter round-trips IEEE doubles at sufficient precision.
    private fun atomSql(value: String) = "(CASE typeof($value) " +
        "WHEN 'null' THEN 'n' WHEN 'integer' THEN 'i' || CAST($value AS TEXT) " +
        "WHEN 'real' THEN 'r' || printf('%!.26g',$value) " +
        "WHEN 'text' THEN 't' || hex(CAST($value AS BLOB)) WHEN 'blob' THEN 'b' || hex($value) END)"

    /** Use the capture codec for a typed key read from a legacy archive. */
    internal fun encodeKey(db: SupportSQLiteDatabase, values: Array<Any?>): String {
        require(values.isNotEmpty())
        val columns = values.indices.map { "k$it" }
        val bindings = columns.joinToString(",") { "?" }
        val expression = columns.joinToString(" || ':' || ", transform = ::atomSql)
        return db.query(
            "WITH key_values(${columns.joinToString(",")}) AS (VALUES($bindings)) SELECT $expression FROM key_values",
            values,
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
    }

    internal fun normalizedSql(sql: String): String =
        sql.replace("IF NOT EXISTS ", "").replace(Regex("\\s+"), " ").trim()

    private fun identifier(value: String): String {
        require(value.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid local history identifier" }
        return value
    }
}
