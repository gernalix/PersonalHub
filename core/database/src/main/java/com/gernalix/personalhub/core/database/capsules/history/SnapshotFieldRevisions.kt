package com.gernalix.personalhub.core.database.capsules.history

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID

data class SnapshotFieldRevision(val epoch: String, val revision: Long)

/** Causal tokens for owner-authorized snapshot inverses, including change-then-change-back.
 * These are metadata, not domain history or an alternate snapshot/backup store. */
object SnapshotFieldRevisions {
    const val TABLE = "hub_snapshot_field_revisions"
    private val fieldName = Regex("[A-Za-z][A-Za-z0-9_]*")
    private const val CREATE = """CREATE TABLE IF NOT EXISTS hub_snapshot_field_revisions (
        field TEXT NOT NULL PRIMARY KEY,
        epoch TEXT NOT NULL,
        revision INTEGER NOT NULL CHECK(typeof(revision)='integer' AND revision>=0)
    )"""

    private fun document(alias: String) = "CASE WHEN json_valid($alias.json) THEN $alias.json ELSE '{}' END"
    private fun value(alias: String) = "json_extract(${document(alias)}, '$.' || field)"
    private fun type(alias: String) = "json_type(${document(alias)}, '$.' || field)"

    fun expectedSql(): Map<String, String> = mapOf(
        "hub_snapshot_revision_INSERT" to """CREATE TRIGGER `hub_snapshot_revision_INSERT` AFTER INSERT ON snapshot
            WHEN NEW.id=1 BEGIN
                UPDATE $TABLE SET revision=revision+1 WHERE field='*' OR NOT json_valid(NEW.json)
                    OR ${type("NEW")} IS NOT NULL;
            END""".trimIndent(),
        "hub_snapshot_revision_UPDATE" to """CREATE TRIGGER `hub_snapshot_revision_UPDATE` AFTER UPDATE ON snapshot
            WHEN OLD.id=1 OR NEW.id=1 BEGIN
                UPDATE $TABLE SET revision=revision+1 WHERE
                    OLD.id IS NOT NEW.id OR NOT json_valid(OLD.json) OR NOT json_valid(NEW.json)
                    OR (field='*' AND OLD.json IS NOT NEW.json)
                    OR (field!='*' AND (${type("OLD")} IS NOT ${type("NEW")} OR ${value("OLD")} IS NOT ${value("NEW")}));
            END""".trimIndent(),
        // Deletion invalidates even an explicitly null field. A new snapshot is a new graph.
        "hub_snapshot_revision_DELETE" to """CREATE TRIGGER `hub_snapshot_revision_DELETE` AFTER DELETE ON snapshot
            WHEN OLD.id=1 BEGIN UPDATE $TABLE SET revision=revision+1; END""".trimIndent(),
    )

    /** Room open owns installation. Never run DDL while rendering History or reading a token. */
    fun install(db: SupportSQLiteDatabase) {
        val existed = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(TABLE)).use { it.moveToFirst() }
        val installed = db.query("SELECT name,sql FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_snapshot_revision_%'").use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), normalized(cursor.getString(1))) }
        }
        db.execSQL(CREATE)
        if (existed && installed != expectedSql().mapValues { normalized(it.value) }) {
            // A missing/changed tracker may have missed writes; never silently trust old tokens.
            db.execSQL("UPDATE $TABLE SET epoch=?", arrayOf(UUID.randomUUID().toString()))
        }
        expectedSql().forEach { (name, sql) ->
            db.execSQL("DROP TRIGGER IF EXISTS `$name`")
            db.execSQL(sql)
        }
    }

    /** Register before the domain mutation, inside its existing transaction. */
    fun track(db: SupportSQLiteDatabase, field: String): SnapshotFieldRevision {
        require(field == "*" || fieldName.matches(field))
        db.execSQL("INSERT OR IGNORE INTO $TABLE(field,epoch,revision) VALUES(?,?,0)", arrayOf(field, UUID.randomUUID().toString()))
        return checkNotNull(read(db, field))
    }

    /** A missing token is unknown ownership, never an implicit revision zero. */
    fun read(db: SupportSQLiteDatabase, field: String): SnapshotFieldRevision? {
        require(field == "*" || fieldName.matches(field))
        return db.query("SELECT epoch,revision FROM $TABLE WHERE field=?", arrayOf(field)).use {
            if (it.moveToFirst()) SnapshotFieldRevision(it.getString(0), it.getLong(1)) else null
        }
    }

    /** An owner changed authoritative session rows represented by the cached Timer
     * graph, even when no snapshot JSON field changed. Caller owns the SQL commit. */
    fun advanceGraphRevision(db: SupportSQLiteDatabase): SnapshotFieldRevision {
        track(db, "*")
        db.execSQL("UPDATE $TABLE SET revision=revision+1 WHERE field='*'")
        return checkNotNull(read(db, "*"))
    }

    /** Optional on older schema28 backups; imported executable SQL is validated separately. */
    fun validateIfPresent(db: SQLiteDatabase) {
        val exists = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(TABLE)).use { it.moveToFirst() }
        val triggers = db.rawQuery("SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_snapshot_revision_%'", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        if (!exists) {
            require(triggers.isEmpty()) { "Missing snapshot revision metadata" }
            return
        }
        require(triggers == expectedSql().keys) { "Incomplete snapshot revision triggers" }
        val create = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(TABLE)).use { it.moveToFirst(); it.getString(0) }
        require(normalized(create) == normalized(CREATE)) { "Invalid snapshot revision metadata" }
        db.rawQuery("SELECT field,epoch,revision,typeof(revision) FROM $TABLE", null).use { cursor ->
            while (cursor.moveToNext()) {
                require(!cursor.isNull(0) && !cursor.isNull(1) && !cursor.isNull(2)) { "Invalid snapshot revision metadata" }
                val field = cursor.getString(0)
                require(field == "*" || fieldName.matches(field)) { "Invalid snapshot revision field" }
                require(runCatching { UUID.fromString(cursor.getString(1)).toString() == cursor.getString(1) }.getOrDefault(false)) {
                    "Invalid snapshot revision epoch"
                }
                require(cursor.getString(3) == "integer" && cursor.getLong(2) >= 0) { "Invalid snapshot revision counter" }
            }
        }
    }

    private fun normalized(sql: String) = sql.replace("IF NOT EXISTS ", "").replace(Regex("\\s+"), " ").trim()
}
