package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.fenceRadius
import com.gernalix.luoghi.data.isSamePlace
import com.gernalix.luoghi.data.savedUuid
import com.gernalix.personalhub.core.location.PublicPlace
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import com.gernalix.personalhub.core.location.boundaryDistanceM
import org.json.JSONObject

/** Public entries are transient until a verified arrival. A private place always owns its rules. */
internal object PublicPlaceGeofences {
    fun allowed(context: Context, prefs: GeofencePreferences = GeofencePreferences(context)): Boolean =
        !BuildConfig.PLAY_DISTRIBUTION && prefs.enabled && prefs.automaticVisits && prefs.recognizePublicPlaces &&
            PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context)

    fun inRegion(location: LocationSample) =
        location.latitude in 55.50..56.00 && location.longitude in 12.10..12.85

    fun asCandidate(venue: PublicPlace) = PlaceEntity(
        uuid = venue.id, nickname = venue.title, address = venue.details, lat = venue.latitude, lon = venue.longitude,
        radiusM = venue.fenceRadius, sourceApp = "OpenStreetMap", createdAt = 0L, updatedAt = 0L,
    )

    /** Only build fences for nearby destinations. An arrival checks the entire local index again. */
    suspend fun forRegistration(context: Context, dao: PlaceDao, anchor: LocationSample, saved: Int): List<PublicPlace> {
        val limit = (GeofenceCoverage.MAX_GEOFENCES - 1 - saved).coerceIn(24, 80)
        return nearby(context, dao, anchor, 1_200.0).sortedBy { venue ->
            GeoSearch.distanceMeters(anchor.latitude, anchor.longitude, venue.latitude, venue.longitude) - venue.fenceRadius
        }.take(limit)
    }

    suspend fun forArrival(context: Context, dao: PlaceDao, sample: LocationSample): List<PublicPlace> {
        val accuracy = sample.accuracyM?.takeIf { it in 0.001..50.0 } ?: return emptyList()
        if (!inRegion(sample) || !allowed(context)) return emptyList()
        return nearby(context, dao, sample, accuracy).filter { venue ->
            val edge = venue.boundaryDistanceM(sample.latitude, sample.longitude)
            GeofenceLearning.possible(asCandidate(venue), sample) && (edge == null || edge <= accuracy)
        }
    }

    /** Only apply an outline to the matching coordinates and radius. A custom circle wins. */
    suspend fun savedEdges(
        context: Context, dao: PlaceDao, sample: LocationSample, possible: List<PlaceEntity>,
    ): Map<String, Double> {
        if (!inRegion(sample)) return emptyMap()
        val candidates = possible.filter { (it.radiusM ?: 0.0) >= 40.0 }.associateBy { it.uuid }
        if (candidates.isEmpty()) return emptyMap()
        val rows = candidates.keys.chunked(400).flatMap { dao.catalogSnapshots(it) }
        if (rows.isEmpty()) return emptyMap()
        val catalog = PublicPlaceCatalog.get(context)
        return buildMap {
            for (row in rows) {
                val place = candidates[row.placeUuid] ?: continue
                if (row.latitudeSnapshot != place.lat || row.longitudeSnapshot != place.lon) continue
                val id = runCatching { JSONObject(row.rawJson).getString("catalog_id") }.getOrNull() ?: continue
                val venue = catalog.find(id) ?: continue
                if (venue.fenceRadius != place.radiusM || GeoSearch.distanceMeters(
                        venue.latitude, venue.longitude, row.latitudeSnapshot, row.longitudeSnapshot) > 60.0) continue
                venue.boundaryDistanceM(sample.latitude, sample.longitude)?.let { put(place.uuid, it) }
            }
        }
    }

    suspend fun inactiveAnchor(context: Context, dao: PlaceDao, id: String): Boolean {
        if (!id.startsWith("osm:")) return dao.getPlace(id)?.archived != false
        val venue = PublicPlaceCatalog.get(context).find(id) ?: return true
        return unclaimed(dao, listOf(venue)).isEmpty()
    }

    private suspend fun nearby(
        context: Context, dao: PlaceDao, here: LocationSample, limit: Double,
    ): List<PublicPlace> {
        val public = PublicPlaceCatalog.get(context).nearby(here.latitude, here.longitude, 2_700.0)
            .filter { venue ->
                val distance = GeoSearch.distanceMeters(here.latitude, here.longitude, venue.latitude, venue.longitude)
                val reach = if (limit < 100.0) venue.radiusM + limit else maxOf(limit, venue.radiusM + 200.0)
                distance <= reach
            }
        if (public.isEmpty()) return emptyList()
        return unclaimed(dao, public)
    }

    /** Registration, arrival and delayed choices share this identity check. A catalog
     * rename or a moved pin must not bypass an existing UUID, including a merged one. */
    internal suspend fun unclaimed(dao: PlaceDao, public: List<PublicPlace>): List<PublicPlace> {
        val existing = dao.listAllPlacesForBackup()
        val owned = existing.mapTo(hashSetOf()) { it.uuid }
        owned.addAll(dao.mergedPlaceIds())
        dao.publicPlaceSnapshots().mapNotNullTo(owned) { raw ->
            runCatching { JSONObject(raw).getString("catalog_id") }.getOrNull()
        }
        val aliases = if (existing.isEmpty()) emptyMap() else dao.listAliasesForBackup()
            .filter { it.appScope == null || it.appScope == "Google Timeline" }
            .groupBy({ it.placeUuid }, { it.alias })
        return public.filter { venue ->
            venue.id !in owned && venue.savedUuid !in owned && existing.none { saved ->
                val lat = saved.lat ?: return@none false
                val lon = saved.lon ?: return@none false
                kotlin.math.abs(lat - venue.latitude) < 0.0006 && kotlin.math.abs(lon - venue.longitude) < 0.0011 &&
                    venue.isSamePlace(saved, aliases[saved.uuid].orEmpty())
            }
        }
    }
}
