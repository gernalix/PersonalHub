package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.luoghi.data.PlaceRepository
import kotlinx.coroutines.flow.Flow

class PlaceGeofenceCapsule(
    private val context: Context,
    private val repository: PlaceRepository,
) {
    val configs: Flow<List<PlaceGeofenceConfigEntity>> = repository.geofenceConfigs

    suspend fun save(config: PlaceGeofenceConfigEntity): PlaceGeofenceResult {
        if (repository.saveGeofenceConfig(config) < 0L) return PlaceGeofenceResult.PlaceMissing
        val app = context.applicationContext
        val dao = PersonalHubDatabase.get(app).placeDao()
        val result = PlaceGeofenceRegistrar(app, dao).reconcile()
        val place = dao.getPlace(config.placeUuid)
        val lat = place?.lat
        val lon = place?.lon
        return if (config.enabled && (config.enterEnabled || config.exitEnabled) && place != null &&
            (lat == null || lon == null || !GeoSearch.validCoordinates(lat, lon))) {
            PlaceGeofenceResult.CoordinatesMissing
        } else result
    }
}
