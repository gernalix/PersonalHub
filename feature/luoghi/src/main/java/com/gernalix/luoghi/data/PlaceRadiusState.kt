package com.gernalix.luoghi.data

import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONObject

/** The legacy form stored its 75 m default as a number. Preserve other existing radii,
 * every explicit editor adjustment (including 75 m) and subsequent direct edits. */
internal class PlaceRadiusState(db: PersonalHubDatabase) {
    private val sql = db.openHelper.writableDatabase
    private val document = sql.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(KEY)).use {
        if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
    }
    private var changed = false

    fun automatic(place: PlaceEntity): Boolean {
        if (!document.has(place.uuid)) return place.radiusM == null || place.radiusM == CheckInPolicy.DEFAULT_RADIUS_M
        val last = document.optDouble(place.uuid, 0.0)
        return last > 0.0 && place.radiusM == last
    }

    /** Called inside the same transaction as the metadata and tags. */
    suspend fun adjust(dao: PlaceDao, place: PlaceEntity, suggested: Int?): Boolean {
        val meters = suggested?.toDouble() ?: return false
        if (meters == place.radiusM || !automatic(place)) return false
        dao.upsertPlace(place.copy(radiusM = meters))
        mark(place.uuid, meters)
        return !place.archived && place.lat != null && place.lon != null
    }

    fun mark(uuid: String, automaticMeters: Double?) {
        document.put(uuid, automaticMeters ?: 0.0)
        changed = true
    }

    fun forget(uuid: String) {
        if (document.remove(uuid) != null) changed = true
    }

    fun flush() {
        if (changed) sql.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf(KEY, document.toString()))
    }

    companion object {
        private const val KEY = "places.automatic-radius.v1"
    }
}
