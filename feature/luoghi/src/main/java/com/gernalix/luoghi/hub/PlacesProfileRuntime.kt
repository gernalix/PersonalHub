package com.gernalix.luoghi.hub

import android.content.Context
import android.app.Activity
import com.gernalix.luoghi.capsules.geofence.ActiveDepartureRuntime
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceNotifier
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import kotlinx.coroutines.sync.withLock
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.personalhub.core.database.PersonalHubDatabase

/** Host boundary for replacing platform geofences when the canonical profile changes. */
object PlacesProfileRuntime {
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
