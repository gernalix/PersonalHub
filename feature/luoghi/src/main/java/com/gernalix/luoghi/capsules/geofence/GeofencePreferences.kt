package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import android.content.SharedPreferences
import androidx.room.withTransaction
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import kotlinx.coroutines.sync.withLock

internal class GeofencePreferences(private val context: Context) {
    private val prefs = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("enabled", true)
    val dwellMinutes get() = prefs.getInt("dwell_minutes", 5)
    val enabledSince get() = prefs.getLong("enabled_since", 0)
    val quickDepartureEnabled get() = prefs.getBoolean("quick_departure_enabled", true)
    val recognitionSince get() = prefs.getLong("recognition_since", 0)
    val automaticVisits get() = prefs.getBoolean("automatic_visits", true)
    val recognizePublicPlaces get() = prefs.getBoolean("recognize_public_places", true)
    val notificationMinutes get() = prefs.getInt("visit_notification_minutes", 30).coerceIn(1, 120)

    suspend fun setAutomaticVisits(enabled: Boolean) = setMode("automatic_visits", enabled)

    suspend fun setRecognizePublicPlaces(enabled: Boolean) = setMode("recognize_public_places", enabled)

    private suspend fun setMode(key: String, enabled: Boolean) = DatabaseMutationCoordinator.mutex.withLock {
        if (prefs.getBoolean(key, true) == enabled) return@withLock
        check(DatabaseStartupGate.status(context).ready)
        val profile = DatabaseProfiles.activeProfileId(context)
        val db = PersonalHubDatabase.get(context)
        val now = System.currentTimeMillis()
        val withdrawn = db.withTransaction {
            val dao = db.placeDao()
            dao.pendingGeofencePrompt()?.takeIf {
                dao.resolveGeofencePrompt(it.id, "SUPERSEDED_" + it.transition.removeSuffix("_PENDING"), now) == 1
            }
        }
        check(prefs.edit().putBoolean(key, enabled).putLong("recognition_since", now).commit())
        withdrawn?.let { GeofenceDiagnosticJournal.cancelled(context, profile, it, "MODE_CHANGED", now) }
        PlaceGeofenceNotifier.cancel(context, if (withdrawn == null) "MODE_CHANGED" else null)
        PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
    }

    fun setNotificationMinutes(minutes: Int) {
        require(minutes in 1..120)
        check(prefs.edit().putInt("visit_notification_minutes", minutes).commit())
    }


    fun setQuickDeparture(enabled: Boolean) {
        check(prefs.edit().putBoolean("quick_departure_enabled", enabled).commit())
    }

    fun observeQuickDeparture(): Flow<Boolean> = observe { quickDepartureEnabled }
    fun observeDepartureAllowed(): Flow<Boolean> = observe { enabled && quickDepartureEnabled }

    private fun observe(value: () -> Boolean): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(value()) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(value())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    suspend fun update(enabled: Boolean, minutes: Int) = DatabaseMutationCoordinator.mutex.withLock {
        require(minutes in 1..60)
        val edit = prefs.edit().putBoolean("enabled", enabled).putInt("dwell_minutes", minutes)
        if (this.enabled != enabled || dwellMinutes != minutes) {
            edit.putLong("enabled_since", System.currentTimeMillis())
            PlaceGeofenceNotifier.cancel(context, "SETTINGS_CHANGED")
            GeofenceRegistrationHealth(context).clear(DatabaseProfiles.activeProfileId(context))
        }
        check(edit.commit())
        PlaceGeofenceReceiver.requestRestore(context)
    }
}
