package com.gernalix.personalhub.core.database

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/** Derived per-profile totals. The canonical events and their counters commit or roll back together. */
object PlaceCheckInCounts {
    internal const val TABLE = "place_check_in_counts"
    private const val CREATE = """CREATE TABLE place_check_in_counts (
        place_id TEXT NOT NULL PRIMARY KEY REFERENCES places(uuid) ON DELETE CASCADE ON UPDATE CASCADE,
        check_ins INTEGER NOT NULL CHECK(typeof(check_ins)='integer' AND check_ins>=0)
    )"""
    private const val TOTALS = """SELECT p.uuid, COUNT(e.id) FROM places p
        LEFT JOIN place_events e ON e.place_id=p.uuid AND e.event_type='CHECK_IN'
        GROUP BY p.uuid"""

    internal val triggers = mapOf(
        "place_count_new_place" to """CREATE TRIGGER place_count_new_place AFTER INSERT ON places
            BEGIN INSERT INTO $TABLE(place_id,check_ins) VALUES(NEW.uuid,0); END""",
        "place_count_insert" to """CREATE TRIGGER place_count_insert AFTER INSERT ON place_events
            WHEN NEW.event_type='CHECK_IN' BEGIN
                UPDATE $TABLE SET check_ins=check_ins+1 WHERE place_id=NEW.place_id;
            END""",
        "place_count_delete" to """CREATE TRIGGER place_count_delete AFTER DELETE ON place_events
            WHEN OLD.event_type='CHECK_IN' BEGIN
                UPDATE $TABLE SET check_ins=check_ins-1 WHERE place_id=OLD.place_id;
            END""",
        "place_count_update" to """CREATE TRIGGER place_count_update AFTER UPDATE OF place_id,event_type ON place_events
            WHEN OLD.place_id!=NEW.place_id OR OLD.event_type!=NEW.event_type BEGIN
                UPDATE $TABLE SET check_ins=check_ins-1 WHERE place_id=OLD.place_id AND OLD.event_type='CHECK_IN';
                UPDATE $TABLE SET check_ins=check_ins+1 WHERE place_id=NEW.place_id AND NEW.event_type='CHECK_IN';
            END""",
    )

    /** Only the database-open transaction may initialize or repair this projection. */
    internal fun install(db: SupportSQLiteDatabase) {
        val present = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(TABLE))
            .use { it.moveToFirst() }
        val installed = db.query("SELECT name,sql FROM sqlite_master WHERE type='trigger' AND name GLOB 'place_count_*'").use {
            buildMap { while (it.moveToNext()) put(it.getString(0), it.getString(1)) }
        }
        if (present && installed == triggers) return
        if (!present) db.execSQL(CREATE)
        db.execSQL("DELETE FROM $TABLE")
        db.execSQL("INSERT INTO $TABLE(place_id,check_ins) $TOTALS")
        triggers.forEach { (name, sql) ->
            db.execSQL("DROP TRIGGER IF EXISTS $name")
            db.execSQL(sql)
        }
    }

    /** Older profiles and backups can lack the entire projection. Never trust a partial or stale copy. */
    internal fun validateIfPresent(db: SQLiteDatabase, installed: Set<String>) {
        val create = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(TABLE))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        if (create == null && installed.isEmpty()) return
        require(create == CREATE) { "Invalid place check-in counter table" }
        require(installed == triggers.keys) { "Incomplete place check-in counter triggers" }
        db.rawQuery("$TOTALS EXCEPT SELECT place_id,check_ins FROM $TABLE LIMIT 1", null).use {
            require(!it.moveToFirst()) { "Invalid place check-in totals" }
        }
    }

    /** Primary-key lookups only, even for a long visit history. Unsaved catalog entries have no row. */
    fun checkInTotalsForPlaces(db: SupportSQLiteDatabase, ids: Set<String>): Map<String, Long> = buildMap {
        for (batch in ids.chunked(400)) {
            val placeholders = batch.joinToString(",") { "?" }
            db.query("SELECT place_id,check_ins FROM $TABLE WHERE place_id IN ($placeholders)", batch.toTypedArray()).use {
                while (it.moveToNext()) put(it.getString(0), it.getLong(1))
            }
        }
    }
}
