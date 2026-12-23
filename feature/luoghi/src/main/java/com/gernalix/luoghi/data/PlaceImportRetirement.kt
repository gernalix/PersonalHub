package com.gernalix.luoghi.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseVault
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

private typealias ReadRows = (String) -> Cursor

/**
 * Retire the obsolete import indexes of an already visited collection. No place,
 * visit, alias or stat is deleted. Archive changes require explicit reviewed IDs.
 * A new unvisited import requires a separate review before its provenance is lost.
 */
internal class PlaceImportRetirement(private val archive: List<String>, private val revision: String) {
    private class Snapshot(query: ReadRows) {
        val places = mutableSetOf<String>()
        val archived = mutableSetOf<String>()
        val imported = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val linked = mutableSetOf<String>()
        val markers = mutableSetOf<String>()
        val protectedRules = mutableSetOf<String>()
        val removals = mutableSetOf<Pair<String, String>>()
        var events = 0
        var checkIns = 0
        private val fingerprint = MessageDigest.getInstance("SHA-256")

        // Stable key order and JSON framing also distinguish nulls and embedded delimiters.
        private fun scan(query: ReadRows, sql: String, visit: (Cursor) -> Unit): String {
            val hash = MessageDigest.getInstance("SHA-256")
            query(sql).use { rows ->
                while (rows.moveToNext()) {
                    visit(rows)
                    val row = JSONArray()
                    for (i in 0 until rows.columnCount) {
                        row.put(when (rows.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                            Cursor.FIELD_TYPE_INTEGER -> rows.getLong(i)
                            Cursor.FIELD_TYPE_FLOAT -> rows.getDouble(i)
                            else -> rows.getString(i)
                        })
                    }
                    hash.update(row.toString().toByteArray())
                    hash.update(10.toByte())
                }
            }
            val digest = hash.digest()
            fingerprint.update(digest)
            return digest.hex()
        }

        val placeHash = scan(query, """SELECT uuid,nickname,address,lat,lon,radius_m,notes,photo_uri,
            source_app,created_at,updated_at,first_check_in_at_place FROM places ORDER BY uuid""") {
            places += it.getString(0)
            if (it.getString(8) in setOf("Google Timeline", "Google Maps")) imported += it.getString(0)
        }
        val eventHash = scan(query, "SELECT * FROM place_events ORDER BY id") {
            events++
            visited += it.getString(it.getColumnIndexOrThrow("place_id"))
            if (it.getString(it.getColumnIndexOrThrow("event_type")) == "CHECK_IN") checkIns++
        }

        init {
            scan(query, "SELECT uuid FROM places WHERE archived=1 ORDER BY uuid") { archived += it.getString(0) }
            scan(query, "SELECT * FROM place_links WHERE $LINKS ORDER BY id") {
                linked += it.getString(it.getColumnIndexOrThrow("place_uuid"))
                removals += "place_links" to it.getLong(it.getColumnIndexOrThrow("id")).toString()
            }
            scan(query, "SELECT namespace,json FROM hub_preferences WHERE $MARKERS ORDER BY namespace") {
                markers += it.getString(0).removePrefix(PREFIX)
                removals += "hub_preferences" to it.getString(0)
            }
            scan(query, "SELECT * FROM place_geofence_transition_log WHERE $SIGNALS ORDER BY id") {
                removals += "place_geofence_transition_log" to it.getLong(it.getColumnIndexOrThrow("id")).toString()
            }
            scan(query, "SELECT * FROM place_geo_metadata WHERE $SNAPSHOTS ORDER BY place_uuid") {
                removals += "place_geo_metadata" to it.getString(it.getColumnIndexOrThrow("place_uuid"))
            }
            scan(query, "SELECT c.place_uuid,c.updated_at $DISABLED ORDER BY c.place_uuid") {
                protectedRules += it.getString(0)
            }
        }

        val revision = fingerprint.digest().hex()
        val candidates = imported.intersect(linked).intersect(visited) - archived - markers
        val unvisited = imported - visited

        fun summary() = JSONObject().put("revision", revision)
            .put("places", places.size).put("archived", archived.size).put("places_revision", placeHash)
            .put("events", events).put("check_ins", checkIns).put("events_revision", eventHash)
            .put("imported", imported.size).put("unvisited_imports", unvisited.size)
            .put("archive_candidates", candidates.size).put("preserve_disabled", protectedRules.size)
            .put("remove", JSONObject(removals.groupingBy { it.first }.eachCount()))

        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }

    private fun accepts(before: Snapshot) = before.revision == revision &&
        before.unvisited.isEmpty() && before.candidates.containsAll(archive)

    fun eligible(db: SupportSQLiteDatabase) = accepts(Snapshot { db.query(it) })

    // Table, operation and exact primary key for every allowed journal entry.
    private val expected = mutableSetOf<Triple<String, String, String>>()

    fun verify(effects: List<Triple<String, String, String>>) =
        expected.size == effects.size && effects.toSet() == expected

    private fun change(query: ReadRows, exec: (String, Array<Any>) -> Unit): JSONObject? {
        val before = Snapshot(query)
        if (!accepts(before)) return null
        expected.clear()
        for (key in archive) {
            exec("UPDATE places SET archived=1 WHERE uuid=? AND archived=0", arrayOf(key))
            expected += Triple("places", "UPDATE", key)
        }
        // Replace the old collection guard for previously disabled individual rules.
        if (before.protectedRules.isNotEmpty()) {
            exec("""INSERT INTO place_geofence_transition_log(place_uuid,transition,bucket,created_at)
                SELECT c.place_uuid,'USER_OPT_OUT',0,c.updated_at $DISABLED""", emptyArray())
            query("""SELECT id,place_uuid FROM place_geofence_transition_log
                WHERE transition='USER_OPT_OUT' AND bucket=0""").use { rows ->
                while (rows.moveToNext()) if (rows.getString(1) in before.protectedRules) {
                    expected += Triple("place_geofence_transition_log", "INSERT", rows.getLong(0).toString())
                }
            }
            check(expected.size == archive.size + before.protectedRules.size)
        }
        for ((table, key) in before.removals) expected += Triple(table, "DELETE", key)
        exec("DELETE FROM place_links WHERE $LINKS", emptyArray())
        exec("DELETE FROM hub_preferences WHERE $MARKERS", emptyArray())
        exec("DELETE FROM place_geofence_transition_log WHERE $SIGNALS", emptyArray())
        exec("DELETE FROM place_geo_metadata WHERE $SNAPSHOTS", emptyArray())

        val after = Snapshot(query)
        check(after.placeHash == before.placeHash && after.eventHash == before.eventHash)
        check(after.archived == before.archived + archive && after.removals.isEmpty())
        check(query("PRAGMA foreign_key_check").use { !it.moveToFirst() })
        return after.summary().put("newly_archived", archive.size)
    }

    fun apply(db: SupportSQLiteDatabase): JSONObject? {
        check(db.inTransaction())
        return change({ db.query(it) }, { sql, args -> db.execSQL(sql, args) })
    }

    /** Exercise the identical write and triggers on a disposable copy. Never write the rollback image. */
    fun rehearse(context: Context, preimage: File): Boolean {
        val stage = File.createTempFile("places-rehearsal-", ".db", context.cacheDir)
        try {
            preimage.inputStream().use { input -> stage.outputStream().use { input.copyTo(it) } }
            SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
                copy.setForeignKeyConstraintsEnabled(true)
                copy.beginTransaction()
                try {
                    if (change({ copy.rawQuery(it, null) }, { sql, args -> copy.execSQL(sql, args) }) == null) return false
                    copy.setTransactionSuccessful()
                } finally {
                    copy.endTransaction()
                }
            }
            DatabaseVault.validate(context, stage)
            return true
        } finally {
            SQLiteDatabase.deleteDatabase(stage)
        }
    }

    companion object {
        private const val PREFIX = "places.collection.v1:"
        private const val MARKERS = "namespace GLOB '$PREFIX*'"
        private const val LINKS = "owner_app='Google Timeline' AND owner_type='google_place_id'"
        private const val SIGNALS = "place_uuid GLOB 'osm:*' AND NOT EXISTS (SELECT 1 FROM places WHERE uuid=place_uuid)"
        private const val SNAPSHOTS = "source='OpenStreetMap / Fødevarestyrelsen'"
        private const val DISABLED = """FROM place_geofence_configs c
            JOIN hub_preferences h ON h.namespace='$PREFIX'||c.place_uuid
            WHERE c.enabled=0 AND NOT EXISTS (SELECT 1 FROM place_geofence_transition_log t
                WHERE t.place_uuid=c.place_uuid AND t.transition='USER_OPT_OUT' AND t.bucket=0)"""

        fun review(db: SupportSQLiteDatabase) = Snapshot { db.query(it) }.summary()
    }
}
