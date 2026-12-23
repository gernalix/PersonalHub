package com.gernalix.luoghi.capsules.geofence

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.mapviewer.OsmAndMapPlan
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class DepartureTarget(val profile: String, val placeUuid: String, val eventUuid: String,
    val checkedInAt: Long, val latitude: Double, val longitude: Double, val radiusM: Double)

/** Start only from a visible activity or an explicit notification action; no new periodic job. */
internal object ActiveDepartureRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foregroundOwner: Activity? = null
    private var foregroundJob: Job? = null

    fun resumed(activity: Activity) {
        if (BuildConfig.PLAY_DISTRIBUTION) return
        foregroundOwner = activity
        foregroundJob?.cancel()
        val app = activity.applicationContext
        foregroundJob = scope.launch {
            try {
                val db = withContext(Dispatchers.IO) { readyDatabase(app) } ?: return@launch
                val profile = withContext(Dispatchers.IO) { DatabaseProfiles.activeProfileId(app) }
                targets(app, profile, db).collect { target ->
                    if (foregroundOwner === activity) {
                        if (target == null) stop(app) else start(app, target.profile)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.w("PlaceDeparture", "Foreground visit observation unavailable", error) }
        }
    }

    fun paused(activity: Activity) {
        if (foregroundOwner !== activity) return
        foregroundOwner = null
        foregroundJob?.cancel()
        foregroundJob = null
    }

    suspend fun retire(context: Context) = withContext(Dispatchers.Main.immediate) {
        foregroundJob?.cancel()
        foregroundJob = null
        stop(context)
    }

    suspend fun syncAfterUserAction(context: Context) {
        if (BuildConfig.PLAY_DISTRIBUTION) return
        try {
            val app = context.applicationContext
            val db = readyDatabase(app) ?: return
            val profile = DatabaseProfiles.activeProfileId(app)
            val target = readTarget(app, profile, db.placeDao())
            if (target == null) stop(app) else start(app, target.profile)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { Log.w("PlaceDeparture", "Notification action could not start quick check-out", error) }
    }

    /** Native geofence delivery can permit a background FGS start. Android's actual
     * permission/start restrictions remain authoritative; native EXIT is the fallback.
     */
    suspend fun syncAfterGeofenceArrival(context: Context, detectedAt: Long) {
        if (BuildConfig.PLAY_DISTRIBUTION) return
        try {
            val app = context.applicationContext
            val db = readyDatabase(app) ?: return
            val profile = DatabaseProfiles.activeProfileId(app)
            val target = readTarget(app, profile, db.placeDao())
            if (target?.checkedInAt == detectedAt) start(app, target.profile)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { Log.w("PlaceDeparture", "Automatic visit monitor deferred; native fallback", error) }
    }

    suspend fun readyDatabase(context: Context): PersonalHubDatabase? = withContext(Dispatchers.IO) {
        if (DatabaseStartupGate.status(context).ready) PersonalHubDatabase.get(context) else null
    }

    fun targets(context: Context, profile: String, db: PersonalHubDatabase): Flow<DepartureTarget?> =
        combine(db.invalidationTracker.createFlow("place_events", "places", "place_geofence_configs"),
            GeofencePreferences(context).observeDepartureAllowed()) { _, _ -> readTarget(context, profile, db.placeDao()) }
            .distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun readTarget(context: Context, profile: String, dao: PlaceDao): DepartureTarget? =
        DatabaseMutationCoordinator.mutex.withLock {
            val prefs = GeofencePreferences(context)
            if (BuildConfig.PLAY_DISTRIBUTION || profile != DatabaseProfiles.activeProfileId(context) ||
                !prefs.enabled || !prefs.quickDepartureEnabled || !PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context) ||
                !PlaceGeofenceNotifier.available(context)) return@withLock null
            val visit = CheckInPolicy.activeVisit(dao.listActiveVisitCandidates()) ?: return@withLock null
            val rule = dao.activeGeofenceConfig(visit.placeId)
            val place = dao.getPlace(visit.placeId) ?: return@withLock null
            if (rule?.enabled != true || !rule.exitEnabled || place.archived) return@withLock null
            val lat = place.lat ?: return@withLock null
            val lon = place.lon ?: return@withLock null
            val radius = CheckInPolicy.effectiveRadiusM(place)
            if (!OsmAndMapPlan.valid(lat, lon) || !radius.isFinite() || radius <= 0) return@withLock null
            DepartureTarget(profile, place.uuid, visit.eventUuid, visit.timestamp, lat, lon, radius)
        }

    private fun start(context: Context, profile: String) {
        if (ActiveDepartureService.running.value) return
        DatabaseProfiles.runIfActiveProfile(context, profile) {
            try { ContextCompat.startForegroundService(context, Intent(context, ActiveDepartureService::class.java)) }
            catch (error: IllegalStateException) { Log.w("PlaceDeparture", "Android deferred quick check-out; native geofence remains active", error) }
            catch (error: SecurityException) { Log.w("PlaceDeparture", "Quick check-out permission unavailable; native fallback", error) }
        }
    }

    fun stop(context: Context) {
        if (!BuildConfig.PLAY_DISTRIBUTION) context.stopService(Intent(context, ActiveDepartureService::class.java))
    }
}
