package com.gernalix.luoghi.capsules.geofence

import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.PlaceCheckInCounts
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val AUTOMATIC_VISIT_SOURCE = "Luoghi geofence automatic"
internal const val GEOFENCE_UNDO_SOURCE = "Luoghi geofence undo"

/** Deterministic, profile-local feedback in the canonical SQLite preferences document.
 * All reads/writes belong to the Places mutation mutex + Room transaction.
 * Explicit Undo is evidence; silence, dismissal and expiry are not.
 */
internal class GeofenceLearning(private val db: PersonalHubDatabase) {
    internal data class Zone(
        val id: String,
        val placeId: String,
        val latitude: Double,
        val longitude: Double,
        val radiusM: Int,
        val cancellations: Int,
        val lastCancelledAt: Long,
    )
    private val sql get() = db.openHelper.writableDatabase

    private fun read(): JSONObject = sql.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(NAMESPACE)).use {
        if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
    }

    private fun write(state: JSONObject) {
        sql.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)", arrayOf(NAMESPACE, state.toString()))
    }

    private fun decode(state: JSONObject): List<Zone> {
        val array = state.optJSONArray("zones") ?: JSONArray()
        return (0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            Zone(row.getString("id"), row.getString("placeId"), row.getDouble("latitude"), row.getDouble("longitude"),
                row.getInt("radiusM"), row.getInt("cancellations"), row.getLong("lastCancelledAt"))
        }
    }

    private fun writeZones(state: JSONObject, zones: List<Zone>) {
        state.put("zones", JSONArray(zones.map {
            JSONObject().put("id", it.id).put("placeId", it.placeId).put("latitude", it.latitude)
                .put("longitude", it.longitude).put("radiusM", it.radiusM)
                .put("cancellations", it.cancellations).put("lastCancelledAt", it.lastCancelledAt)
        }))
        write(state)
    }

    fun zones(): List<Zone> = decode(read())

    private fun near(zone: Zone, sample: LocationSample?): Boolean =
        precise(sample) && GeoSearch.distanceMeters(zone.latitude, zone.longitude, sample!!.latitude, sample.longitude) <= zone.radiusM

    /** Repeated callbacks from the same stay must not create additional rejection evidence. */
    fun suppression(placeId: String, sample: LocationSample?, detectedAt: Long, lastExitAt: Long?): String? {
        val matching = zones().filter { it.placeId == placeId && near(it, sample) }
        if (matching.any { detectedAt - it.lastCancelledAt < MIN_NEW_STAY_MS ||
            ((lastExitAt ?: 0L) <= it.lastCancelledAt && detectedAt - it.lastCancelledAt < 30 * 60_000L) })
            return "RECENT_ZONE_CORRECTION"
        if (matching.any { it.cancellations >= REJECTION_LIMIT }) return "LEARNED_EXCLUSION"
        return null
    }

    fun cancelledArrival(event: PlaceEventEntity, now: Long, lastExitAt: Long?) {
        val sample = sample(event) ?: return
        if (!precise(sample)) return
        val state = read()
        val zones = decode(state).toMutableList()
        val index = zones.indexOfFirst { it.placeId == event.placeId && near(it, sample) }
        if (index >= 0) {
            val current = zones[index]
            // Only independent stays, not repeated taps/callbacks while stationary.
            if (event.timestamp - current.lastCancelledAt < MIN_NEW_STAY_MS ||
                (lastExitAt ?: 0L) <= current.lastCancelledAt) return
            zones[index] = current.copy(cancellations = (current.cancellations + 1).coerceAtMost(REJECTION_LIMIT),
                lastCancelledAt = now)
        } else {
            // Bounded partial observations; never silently evict an active learned exclusion.
            if (zones.size >= MAX_ZONES) return
            zones += Zone(UUID.randomUUID().toString(), event.placeId, sample.latitude, sample.longitude,
                DEFAULT_ZONE_RADIUS_M, 1, now)
        }
        writeZones(state, zones)
    }

    /** A deliberate, accurately located manual visit contradicts local negative evidence. */
    fun manualArrival(placeId: String, sample: LocationSample?) {
        if (!precise(sample)) return
        val state = read()
        val zones = decode(state)
        val retained = zones.filterNot { it.placeId == placeId && near(it, sample) }
        if (retained.size != zones.size) writeZones(state, retained)
    }

    fun updateZone(id: String, radiusM: Int?): Boolean {
        require(radiusM == null || radiusM in 10..50)
        val state = read()
        val zones = decode(state)
        if (zones.none { it.id == id }) return false
        writeZones(state, if (radiusM == null) zones.filterNot { it.id == id }
            else zones.map { if (it.id == id) it.copy(radiusM = radiusM) else it })
        return true
    }

    /** Undo checkout explicitly suspends another automatic checkout until reliable reentry. */
    fun holdExit(sessionUuid: String, placeId: String, at: Long) {
        val state = read()
        state.put("exitHold", JSONObject().put("sessionUuid", sessionUuid).put("placeId", placeId).put("at", at))
        write(state)
    }

    fun exitHeld(sessionUuid: String): Boolean = read().optJSONObject("exitHold")?.optString("sessionUuid") == sessionUuid

    fun reliableReentry(sessionUuid: String, detectedAt: Long) {
        val state = read()
        val hold = state.optJSONObject("exitHold") ?: return
        if (hold.optString("sessionUuid") == sessionUuid && detectedAt > hold.optLong("at")) {
            state.remove("exitHold")
            write(state)
        }
    }

    /** No winner for an unvisited group or a tie. The active profile's committed check-ins
     * count equally, regardless of their source or whether the old visit has a GPS fix. */
    fun mostVisitedPlaceId(placeIds: Set<String>): String? {
        val totals = PlaceCheckInCounts.checkInTotalsForPlaces(sql, placeIds)
        val highest = totals.values.maxOrNull()?.takeIf { it > 0 } ?: return null
        return totals.entries.singleOrNull { it.value == highest }?.key
    }

    companion object {
        const val NAMESPACE = "places.geofence.learning.v1"
        const val REJECTION_LIMIT = 3
        const val DEFAULT_ZONE_RADIUS_M = 25
        private const val MAX_ZONES = 2000
        private const val MIN_NEW_STAY_MS = 5 * 60_000L
        private const val MAX_LEARNING_ACCURACY_M = 20.0

        fun precise(sample: LocationSample?): Boolean = sample != null &&
            GeoSearch.validCoordinates(sample.latitude, sample.longitude) &&
            sample.accuracyM?.let { it.isFinite() && it > 0 && it <= MAX_LEARNING_ACCURACY_M } == true

        fun sample(event: PlaceEventEntity): LocationSample? {
            val lat = event.lat ?: return null
            val lon = event.lon ?: return null
            return LocationSample(lat, lon, event.accuracyM, event.timestamp)
        }

        fun distance(place: PlaceEntity, sample: LocationSample?): Double? {
            if (sample == null || !GeoSearch.validCoordinates(sample.latitude, sample.longitude)) return null
            val lat = place.lat ?: return null
            val lon = place.lon ?: return null
            if (!GeoSearch.validCoordinates(lat, lon)) return null
            return GeoSearch.distanceMeters(sample.latitude, sample.longitude, lat, lon)
        }

        fun possible(place: PlaceEntity, sample: LocationSample): Boolean {
            val accuracy = sample.accuracyM?.takeIf { it.isFinite() && it > 0 } ?: return false
            return distance(place, sample)?.let { it <= CheckInPolicy.effectiveRadiusM(place) + accuracy } == true
        }

        fun confident(place: PlaceEntity, sample: LocationSample?): Boolean {
            val accuracy = sample?.accuracyM?.takeIf { it.isFinite() && it in 0.001..100.0 } ?: return false
            return distance(place, sample)?.let { it + accuracy <= CheckInPolicy.effectiveRadiusM(place) } == true
        }

        /** These names are placeholders emitted by historical/current Maps imports.
         * They may still represent legitimate saved places. Never merge them,
         * remove their geofences, or use their name alone as evidence for auto-arrival.
         */
        fun importedPlaceholder(place: PlaceEntity): Boolean =
            place.sourceApp in setOf("Google Maps", "Google Timeline") &&
                place.nickname.trim().lowercase(java.util.Locale.ROOT) in setOf("google maps place", "luogo google maps")

        /** When confirmation is needed, prefer the most visited place,
         * then a named place over a generic import, then measured distance.
         */
        fun ambiguousCandidate(candidates: List<PlaceEntity>, sample: LocationSample, preferredId: String?): PlaceEntity? =
            candidates.minWithOrNull(compareBy<PlaceEntity> { it.uuid != preferredId }
                .thenBy { importedPlaceholder(it) }
                .thenBy { distance(it, sample) ?: Double.POSITIVE_INFINITY }
                .thenBy { it.uuid })
    }
}

/** Bind Undo to the exact event version, not only its stable identifier. */
internal fun automaticEventFingerprint(event: PlaceEventEntity): String {
    val fields = JSONArray(listOf(event.id, event.eventUuid, event.sessionUuid, event.placeId, event.eventType,
        event.timestamp, event.lat, event.lon, event.accuracyM, event.source, event.notes))
    return java.security.MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
