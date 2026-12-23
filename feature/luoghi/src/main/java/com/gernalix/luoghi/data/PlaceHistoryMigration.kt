package com.gernalix.luoghi.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** An explicit legacy-import selection, never an automatic startup migration. */
internal class PlaceHistoryMigration(
    private val keys: List<String>,
    private val batch: String,
    private val revert: Boolean,
) {
    private val placeholders = keys.joinToString(",") { "?" }
    private val marker = JSONObject().put("state", PlaceCollection.HISTORICAL.name).put("batch", batch).toString()

    /** Fail closed on intervening choices, edits, mixed identities or non-import activity.
     * A later visit alone must not block a point rollback of an unchanged batch marker. */
    fun eligible(db: SupportSQLiteDatabase): Boolean = eligible { sql, args -> db.query(sql, args) }

    private fun eligible(query: (String, Array<String>) -> Cursor): Boolean {
        if (revert) {
            return query("""SELECT count(*) FROM places p JOIN hub_preferences h
                ON h.namespace='places.collection.v1:'||p.uuid
                WHERE p.uuid IN ($placeholders) AND p.archived=1 AND h.json=?""",
                (keys + marker).toTypedArray()).use { it.moveToFirst() && it.getInt(0) == keys.size }
        }
        fun document(namespace: String) = query("SELECT json FROM hub_preferences WHERE namespace=?",
            arrayOf(namespace)).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject() }
        val radii = document("places.automatic-radius.v1")
        val shipments = document("shipments.v1").optJSONArray("shipments")
        if (shipments != null && (0 until shipments.length()).any {
                shipments.getJSONObject(it).optString("placeId") in keys
            }) return false
        // Intentionally conservative. Names, proximity, tags and visit counts are not identity.
        val sql = """SELECT p.uuid, l.owner_id, p.radius_m FROM places p JOIN place_links l
            ON l.place_uuid=p.uuid AND l.owner_app='Google Timeline' AND l.owner_type='google_place_id'
            WHERE p.uuid IN ($placeholders) AND p.archived=0 AND p.source_app IN ('Google Timeline','Google Maps')
            AND p.created_at=p.updated_at AND coalesce(p.notes,'')='' AND coalesce(p.photo_uri,'')=''
            AND NOT EXISTS (SELECT 1 FROM hub_preferences h WHERE h.namespace='places.collection.v1:'||p.uuid)
            AND NOT EXISTS (SELECT 1 FROM place_aliases WHERE place_uuid=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM hub_entity_aliases WHERE canonical_id=p.uuid OR alias_canonical_id=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM place_links k WHERE k.place_uuid=p.uuid AND k.id<>l.id
                AND NOT (k.owner_app='Luoghi' AND k.owner_type='visit_geofence_candidate'))
            AND NOT EXISTS (SELECT 1 FROM place_events e WHERE e.place_id=p.uuid
                AND e.source NOT IN ('Google Timeline','Google Maps','Luoghi geofence automatic'))
            AND NOT EXISTS (SELECT 1 FROM check_in_attempts WHERE selected_place_id=p.uuid AND outcome='SUCCESS')
            AND NOT EXISTS (SELECT 1 FROM mutation_events WHERE entity_id=p.uuid AND event_type='places.place.updated')
            AND NOT EXISTS (SELECT 1 FROM place_tag_cross_ref WHERE place_uuid=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM hub_tag_assignments a JOIN hub_entity_bindings b ON b.id=a.target_binding_id
                WHERE b.canonical_id=p.uuid AND b.module_id='places' AND b.entity_kind='place'
                AND a.provenance IS NOT 'automatic')
            AND NOT EXISTS (SELECT 1 FROM place_geofence_transition_log WHERE place_uuid=p.uuid
                AND transition='USER_OPT_OUT' AND bucket=0)
            AND NOT EXISTS (SELECT 1 FROM place_geofence_configs WHERE place_uuid=p.uuid AND
                (enabled<>1 OR enter_enabled<>1 OR exit_enabled<>1 OR enter_action<>'NOTIFY' OR exit_action<>'NOTIFY'))
            AND NOT EXISTS (SELECT 1 FROM finance_transactions WHERE placeId=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM finance_stores WHERE placeId=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM finance_recurrences WHERE placeId=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM sex_encounters WHERE luogo_id=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM hub_context_members WHERE entity_canonical_id=p.uuid)
            AND NOT EXISTS (SELECT 1 FROM alert_rules WHERE domain='PLACE' AND target_kind='ENTITY' AND entity_id=p.uuid)
        """
        return query(sql, keys.toTypedArray()).use { rows ->
            val matched = mutableSetOf<String>()
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                val external = rows.getString(1)
                val id = UUID.nameUUIDFromBytes("GoogleTimeline:v1:place:$external".toByteArray()).toString()
                if (external.isBlank() || id != key || !matched.add(key)) return false
                val radius = if (rows.isNull(2)) null else rows.getDouble(2)
                if (radii.has(key)) {
                    val last = radii.optDouble(key, 0.0)
                    if (last <= 0.0 || radius != last) return false
                } else if (radius != null && radius != 75.0) return false
            }
            matched == keys.toSet()
        }
    }

    private fun change(exec: (String, Array<Any>) -> Unit) {
        val from = if (revert) 1 else 0
        for (key in keys) {
            val namespace = "places.collection.v1:$key"
            if (revert) {
                exec("DELETE FROM hub_preferences WHERE namespace=? AND json=?", arrayOf(namespace, marker))
            } else {
                exec("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)", arrayOf(namespace, marker))
            }
            exec("UPDATE places SET archived=? WHERE uuid=? AND archived=?", arrayOf(1 - from, key, from))
        }
    }

    fun apply(db: SupportSQLiteDatabase) {
        check(db.inTransaction())
        change { sql, args -> db.execSQL(sql, args) }
        check(db.query("PRAGMA foreign_key_check").use { !it.moveToFirst() })
    }

    /** The verified preimage never receives a write. Exercise SQLite and all installed
     * triggers in a disposable copy before entering the Room transaction. */
    fun rehearse(context: Context, preimage: File): Boolean {
        val stage = File.createTempFile("places-rehearsal-", ".db", context.cacheDir)
        try {
            preimage.inputStream().use { input -> stage.outputStream().use { input.copyTo(it) } }
            SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
                copy.setForeignKeyConstraintsEnabled(true)
                copy.beginTransaction()
                try {
                    if (!eligible { sql, args -> copy.rawQuery(sql, args) }) return false
                    change { sql, args -> copy.execSQL(sql, args) }
                    val state = if (revert) "p.archived=0 AND h.namespace IS NULL" else "p.archived=1 AND h.json=?"
                    val args = if (revert) keys else keys + marker
                    check(copy.rawQuery("""SELECT count(*) FROM places p LEFT JOIN hub_preferences h
                        ON h.namespace='places.collection.v1:'||p.uuid WHERE p.uuid IN ($placeholders) AND $state""",
                        args.toTypedArray()).use { it.moveToFirst() && it.getInt(0) == keys.size })
                    check(copy.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
                    copy.setTransactionSuccessful()
                } finally {
                    copy.endTransaction()
                }
            }
            com.gernalix.personalhub.core.database.DatabaseVault.validate(context, stage)
            return true
        } finally {
            SQLiteDatabase.deleteDatabase(stage)
        }
    }
}
