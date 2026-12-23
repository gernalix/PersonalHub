package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.gernalix.personalhub.core.database.DatabaseProfiles
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Last platform-acknowledged registration, not a live GPS/Play Services query. */
internal enum class GeofenceHealthState { REGISTERED, LIMITED, WAITING_FOR_LOCATION, PERMISSION_MISSING, FAILED, DISABLED }

internal data class GeofenceHealthSnapshot(
    val state: GeofenceHealthState,
    val checkedAt: Long,
    val eligible: Int?,
    val monitored: Int?,
    val errorCode: Int?,
)

/** Runtime-only, profile-bound state. No coordinates, place identifiers or visit data are stored here. */
internal class GeofenceRegistrationHealth(private val context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("places_geofence_registration_health", Context.MODE_PRIVATE)

    fun read(profile: String): GeofenceHealthSnapshot? {
        val data = prefs.all
        if (data["profile"] != profile) return null
        val state = GeofenceHealthState.entries.firstOrNull { it.name == data["state"] } ?: return null
        val checkedAt = data["checked_at"] as? Long ?: return null
        return GeofenceHealthSnapshot(state, checkedAt, data["eligible"] as? Int, data["monitored"] as? Int,
            data["error_code"] as? Int)
    }

    fun observe(profile: String): Flow<GeofenceHealthSnapshot?> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(read(profile)) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(read(profile))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun record(profile: String, result: PlaceGeofenceResult, eligible: Int?, monitored: Int?, errorCode: Int? = null,
        enabled: Boolean = true, checkedAt: Long = System.currentTimeMillis()) {
        val state = when (result) {
            PlaceGeofenceResult.Success -> if (enabled) GeofenceHealthState.REGISTERED else GeofenceHealthState.DISABLED
            PlaceGeofenceResult.CapacityExceeded -> GeofenceHealthState.LIMITED
            PlaceGeofenceResult.WaitingForLocation -> GeofenceHealthState.WAITING_FOR_LOCATION
            PlaceGeofenceResult.PermissionMissing -> GeofenceHealthState.PERMISSION_MISSING
            PlaceGeofenceResult.RegistrationFailed -> GeofenceHealthState.FAILED
            else -> return
        }
        DatabaseProfiles.runIfActiveProfile(context, profile) {
            val edit = prefs.edit().clear().putString("profile", profile).putString("state", state.name).putLong("checked_at", checkedAt)
            eligible?.let { edit.putInt("eligible", it) }
            if (state in setOf(GeofenceHealthState.REGISTERED, GeofenceHealthState.LIMITED, GeofenceHealthState.WAITING_FOR_LOCATION)) {
                monitored?.let { edit.putInt("monitored", it) }
            }
            errorCode?.let { edit.putInt("error_code", it) }
            if (!edit.commit()) Log.w("PlaceGeofence", "Could not persist registration health")
        }
    }

    fun clear(profile: String) {
        DatabaseProfiles.runIfActiveProfile(context, profile) {
            if (read(profile) != null && !prefs.edit().clear().commit()) Log.w("PlaceGeofence", "Could not clear registration health")
        }
    }
}

/** Keep one existing WorkManager retry chain alive until a transient failure clears. */
internal fun shouldRetryGeofenceRegistration(result: PlaceGeofenceResult, enabled: Boolean): Boolean =
    enabled && (result == PlaceGeofenceResult.WaitingForLocation || result == PlaceGeofenceResult.RegistrationFailed)
