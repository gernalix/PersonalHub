package com.gernalix.luoghi.capsules.geofence

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** The saved events are authoritative, including backdated visits and changes made with Undo. */
internal object GeofenceVisitHistory {
    private fun origin(source: String) = when (source) {
        "Luoghi", "Luoghi manual" -> "MANUAL"
        AUTOMATIC_VISIT_SOURCE -> "AUTOMATIC"
        "Luoghi geofence" -> "CONFIRMED"
        "Google Timeline" -> "IMPORTED"
        else -> "OTHER"
    }

    fun page(db: SupportSQLiteDatabase, from: Long, to: Long, query: String?, before: String?, limit: Int,
        now: Long = System.currentTimeMillis()): JSONObject {
        require(from in 0L..to && limit in 1..50)
        val cursor = before?.split(':')?.map { value ->
            value.toLong().also { require(it >= 0L && it.toString() == value) }
        }
        require(cursor == null || cursor.size == 2)
        val floor = maxOf(from, now - GeofenceDiagnosticJournal.RETENTION_MS)
        val rows = JSONArray()
        var more = false
        var missed = 0
        var automatic = 0
        var manualExits = 0
        var automaticExits = 0
        // Stream only the last 30 days. Compute totals for the whole matching interval,
        // even on later pages. Never select coordinates, visit notes or provider payloads.
        db.query("""
            SELECT e.timestamp, e.id, e.event_type, e.source, e.place_id, p.nickname
            FROM place_events e JOIN places p ON e.place_id = p.uuid
            WHERE e.timestamp BETWEEN ? AND ? AND e.event_type IN ('CHECK_IN', 'CHECK_OUT')
            ORDER BY e.timestamp DESC, e.id DESC
        """.trimIndent(), arrayOf(floor, minOf(to, now))).use { events ->
            while (events.moveToNext()) {
                val place = events.getString(4)
                val name = events.getString(5)
                if (!query.isNullOrBlank() && !name.contains(query, ignoreCase = true) &&
                    !place.contains(query, ignoreCase = true)) continue
                val type = events.getString(2)
                val method = origin(events.getString(3))
                val miss = method == "MANUAL" && type == "CHECK_IN"
                if (miss) missed++
                if (method == "AUTOMATIC" && type == "CHECK_IN") automatic++
                if (method == "MANUAL" && type == "CHECK_OUT") manualExits++
                if (method == "AUTOMATIC" && type == "CHECK_OUT") automaticExits++
                val at = events.getLong(0)
                val id = events.getLong(1)
                if (cursor != null && (at > cursor[0] || at == cursor[0] && id >= cursor[1])) continue
                if (rows.length() >= limit) {
                    more = true
                    continue
                }
                rows.put(JSONObject().put("kind", "visit").put("sequence", "$at:$id")
                    .put("event_at_ms", at).put("event_type", type).put("origin", method)
                    .put("missed_check_in", miss).put("place_uuid", place.take(200))
                    .put("place_name", name.take(160)))
            }
        }
        return JSONObject().put("rows", rows).put("retention_days", 30)
            .put("next_before", if (more) rows.getJSONObject(limit - 1).getString("sequence") else JSONObject.NULL)
            .put("missed_check_ins", missed).put("automatic_check_ins", automatic).put("manual_check_outs", manualExits)
            .put("automatic_check_outs", automaticExits)
    }
}
