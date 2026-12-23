package com.gernalix.luoghi.capsules.geofence

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.MainActivity
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.location.FusedLocationCapsule
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Only one active visit; no continuous precise GPS, route history, alarm, or periodic worker. */
class ActiveDepartureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observation: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = GeofencePreferences(this)
        if (intent?.action == ACTION_STOP) {
            prefs.setQuickDeparture(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (BuildConfig.PLAY_DISTRIBUTION || !prefs.enabled || !prefs.quickDepartureEnabled ||
            !PlaceGeofenceRegistrar.hasBackgroundLocationPermission(this) || !PlaceGeofenceNotifier.available(this)) {
            stopSelf(); return START_NOT_STICKY
        }
        val channel = HubNotificationPlatform.ensureChannel(this, CHANNEL, getString(R.string.departure_channel),
            NotificationManager.IMPORTANCE_LOW) { setSound(null, null); enableVibration(false); setShowBadge(false) }
        if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) { stopSelf(); return START_NOT_STICKY }
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java), HubNotificationPlatform.pendingIntentFlags())
        val disable = PendingIntent.getService(this, ID, Intent(this, ActiveDepartureService::class.java).setAction(ACTION_STOP),
            HubNotificationPlatform.pendingIntentFlags())
        val note = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.departure_notification_title)).setContentText(getString(R.string.departure_notification_text))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.departure_disable), disable).build()
        try { HubNotificationPlatform.startForeground(this, ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) }
        catch (error: Exception) { Log.w(TAG, "Cannot start location foreground service; native fallback", error); stopSelf(); return START_NOT_STICKY }
        runningState.value = true
        if (observation?.isActive != true) observation = scope.launch {
            try {
                val db = ActiveDepartureRuntime.readyDatabase(applicationContext) ?: return@launch
                val profile = DatabaseProfiles.activeProfileId(applicationContext)
                ActiveDepartureRuntime.targets(applicationContext, profile, db).collectLatest { target ->
                    if (target == null) stopSelf() else monitor(target)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.w(TAG, "Adaptive monitoring unavailable; native fallback", error) }
            finally { stopSelf() }
        }
        // A system restart still revalidates the active visit, permissions, and preference before observing fixes.
        return START_STICKY
    }

    private suspend fun monitor(target: DepartureTarget) {
        val source = FusedLocationCapsule(applicationContext)
        val evidence = AdaptiveDepartureEvidence(target.latitude, target.longitude, target.radiusM, target.checkedInAt)
        var lastBurst = Long.MIN_VALUE
        suspend fun consider(sample: LocationSample): AdaptiveDepartureEvidence.Decision {
            val now = System.currentTimeMillis()
            PlaceGeofenceRegistrar.considerCoverageFix(applicationContext, target.profile, sample, now, "ADAPTIVE")
            val decision = evidence.observe(sample, now)
            val transition = when (decision) {
                AdaptiveDepartureEvidence.Decision.EXIT -> PlaceGeofenceTransition.EXIT
                AdaptiveDepartureEvidence.Decision.INSIDE -> PlaceGeofenceTransition.ENTER
                else -> null
            }
            if (transition != null) {
                PlaceGeofenceReceiver.handleAdaptiveBoundary(applicationContext, target.placeUuid, target.eventUuid, target.profile,
                    transition, sample, now)
            }
            return decision
        }
        Log.i(TAG, "Active visit departure monitoring started (balanced, bounded precision probes)")
        var firstFix = true
        source.departureLocations().collect { sample ->
            if (firstFix) { firstFix = false; Log.i(TAG, "Balanced location updates active") }
            if (!PlaceGeofenceRegistrar.hasBackgroundLocationPermission(applicationContext) || !PlaceGeofenceNotifier.available(applicationContext)) {
                stopSelf(); return@collect
            }
            if (consider(sample) == AdaptiveDepartureEvidence.Decision.VERIFY) {
                val now = SystemClock.elapsedRealtime()
                if (lastBurst == Long.MIN_VALUE || now - lastBurst >= 60_000L) {
                    lastBurst = now
                    // At most two short fresh probes after a plausible departure; no GPS requests while inside.
                    for (probe in 1..2) {
                        delay(5_000L)
                        val fresh = source.freshPreciseLocation() ?: break
                        if (consider(fresh) != AdaptiveDepartureEvidence.Decision.VERIFY) break
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        runningState.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "Active visit departure monitoring stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PlaceDeparture"
        private const val CHANNEL = "places_departure_monitor"
        private const val ID = 43192
        private const val ACTION_STOP = "com.gernalix.luoghi.action.DISABLE_QUICK_DEPARTURE"
        private val runningState = MutableStateFlow(false)
        internal val running = runningState.asStateFlow()
    }
}
