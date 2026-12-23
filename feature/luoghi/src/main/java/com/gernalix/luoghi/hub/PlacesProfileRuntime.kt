package com.gernalix.luoghi.hub

import android.app.Activity
import android.content.Context
import androidx.work.WorkManager
import java.io.File
import com.gernalix.luoghi.capsules.geofence.ActiveDepartureRuntime
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceNotifier
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import kotlinx.coroutines.sync.withLock
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.personalhub.core.database.PersonalHubDatabase

/** Host boundary for replacing platform geofences when the canonical profile changes. */
object PlacesProfileRuntime {
    private val catalogParts = Regex("(PLACES|ADDRESSES)[0-9]+[.]part")
    private val catalogScratch = Regex("public-osm-[0-9]+[.]tmp")

    private fun retiredDownloads(app: Context): List<File> {
        val dir = File(app.noBackupFilesDir, "places-catalog")
        val downloads = dir.listFiles().orEmpty().filter {
            it.isFile && (it.name == "greater-copenhagen.tsv.gzip" || it.name == "copenhagen.tsv.gzip" ||
                it.name.matches(catalogParts))
        }
        return downloads + app.cacheDir.listFiles().orEmpty().filter { it.isFile && it.name.matches(catalogScratch) }
    }

    /** Device-wide legacy downloads and grants. Never open or change a profile here. */
    fun retireCatalog(context: Context) {
        val app = context.applicationContext
        val geocoding = app.getSharedPreferences("places_geocoding", Context.MODE_PRIVATE)
        val fences = app.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        if (geocoding.contains("offline_catalog_generation")) geocoding.edit().remove("offline_catalog_generation").apply()
        if (fences.contains("recognize_public_places")) fences.edit().remove("recognize_public_places").apply()
        val manager = WorkManager.getInstance(app)
        manager.cancelUniqueWork("places-offline-catalog-places")
        manager.cancelUniqueWork("places-offline-catalog-addresses")
        for (file in retiredDownloads(app)) {
            if (!file.delete() && file.exists()) android.util.Log.w("Places", "Could not retire a catalog file")
        }
        val dir = File(app.noBackupFilesDir, "places-catalog")
        if (dir.isDirectory && dir.list()?.isEmpty() == true) dir.delete()
    }

    /** Signed review exposes one flag, never preference values, filenames or location data. */
    internal fun catalogRetired(context: Context): Boolean =
        !context.getSharedPreferences("places_geocoding", Context.MODE_PRIVATE).contains("offline_catalog_generation") &&
            !context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).contains("recognize_public_places") &&
            retiredDownloads(context).isEmpty()

    fun onAppResumed(activity: Activity) = ActiveDepartureRuntime.resumed(activity)
    fun onAppPaused(activity: Activity) = ActiveDepartureRuntime.paused(activity)

    suspend fun retireActiveProfile(context: Context) {
        val app = context.applicationContext
        ActiveDepartureRuntime.retire(app)
        val dao = PersonalHubDatabase.get(app).placeDao()
        PlaceGeofenceRegistrar(app, dao).removeGeofences()
        DatabaseMutationCoordinator.mutex.withLock {
            val now = System.currentTimeMillis()
            val prompt = dao.pendingGeofencePrompt()
            if (prompt != null && dao.resolveGeofencePrompt(prompt.id, "PROFILE_RETIRED", now) == 1) {
                com.gernalix.luoghi.capsules.geofence.GeofenceDiagnosticJournal.cancelled(app,
                    com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(app), prompt, "PROFILE_RETIRED", now)
                PlaceGeofenceNotifier.cancel(app, null)
            } else PlaceGeofenceNotifier.cancel(app, "PROFILE_RETIRED")
            PlaceGeofenceNotifier.cancelAutomatic(app, "PROFILE_RETIRED")
        }
    }

    suspend fun restoreActiveProfile(context: Context) {
        val app = context.applicationContext
        val db = PersonalHubDatabase.get(app)
        com.gernalix.luoghi.data.PlaceRepository(app, db, db.placeDao()).reconcileObsoleteGeofenceQuestion()
        PlaceGeofenceRegistrar(app, db.placeDao()).reconcile(refreshAnchor = true)
    }
}
