package com.gernalix.luoghi.capsules.geofence

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.net.toUri
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import com.google.android.gms.common.api.ApiException
import androidx.core.content.ContextCompat
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.geofence.GeofenceCoverage.distanceBetween
import com.gernalix.luoghi.capsules.location.FusedLocationCapsule
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.location.isUsableForCoverage
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.capsules.mapviewer.OsmAndMapPlan
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PlaceGeofenceRegistrar(
    private val context: Context,
    private val dao: PlaceDao,
) {
    private val appContext = context.applicationContext
    private val client by lazy { LocationServices.getGeofencingClient(appContext) }

    suspend fun reconcile(refreshAnchor: Boolean = false): PlaceGeofenceResult {
        val result = reconcileForWorker(refreshAnchor)
        if (shouldRetryGeofenceRegistration(result, GeofencePreferences(appContext).enabled)) {
            PlaceGeofenceReceiver.ensureRecovery(appContext)
        }
        return result
    }

    internal suspend fun reconcileForWorker(refreshAnchor: Boolean = false): PlaceGeofenceResult =
        registrationLock.withLock { reconcileLocked(refreshAnchor) }

    internal data class Registration(
        val request: GeofencingRequest?,
        val result: PlaceGeofenceResult,
        val eligible: Int = 0,
        val anchor: LocationSample? = null,
        val diagnosticPlan: JSONObject = JSONObject(),
    )

    private data class Installed(val profile: String, val fences: List<Geofence>, val anchor: LocationSample?)
    private data class Recenter(val profile: String, val location: LocationSample, val reason: String)
    internal data class Coverage(val eligible: Int, val monitored: Int, val waitingForLocation: Boolean)

    internal suspend fun registration(
        location: LocationSample? = null,
        retained: Set<String> = emptySet(),
        initialLocation: suspend () -> LocationSample? = { null },
    ): Registration {
        val prefs = GeofencePreferences(context)
        if (BuildConfig.PLAY_DISTRIBUTION) return Registration(null, PlaceGeofenceResult.Success)
        dao.restoreGeofenceDefaults(System.currentTimeMillis())
        if (!prefs.enabled) return Registration(null, PlaceGeofenceResult.Success)
        val configs = dao.enabledGeofenceConfigs().associateBy { it.placeUuid }
        val places = dao.listPlaces()
        val saved = places.mapNotNull { place ->
            val config = configs[place.uuid] ?: return@mapNotNull null
            val lat = place.lat ?: return@mapNotNull null
            val lon = place.lon ?: return@mapNotNull null
            val radius = CheckInPolicy.effectiveRadiusM(place).toFloat()
            if (!OsmAndMapPlan.valid(lat, lon) || !radius.isFinite() || radius <= 0 ||
                (!config.enterEnabled && !config.exitEnabled)) return@mapNotNull null
            // A boundary crossing invalidates obsolete questions even for one-way rules.
            val boundaries = Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT
            val transitions = if (config.enterEnabled) boundaries or Geofence.GEOFENCE_TRANSITION_DWELL else boundaries
            GeofenceCoverage.Candidate(place.uuid, lat, lon, radius, place.updatedAt) to
                fence(place.uuid, lat, lon, radius, transitions, prefs.dwellMinutes * 60_000)
        }
        val active = CheckInPolicy.activeVisit(dao.listActiveVisitCandidates())?.placeId
        val recognize = PublicPlaceGeofences.allowed(appContext, prefs)
        val fix = if (saved.size > MAX_GEOFENCES || recognize) (location ?: initialLocation())?.takeIf {
            OsmAndMapPlan.valid(it.latitude, it.longitude)
        } else null
        val inRegion = recognize && fix != null && PublicPlaceGeofences.inRegion(fix)
        val anchor = fix?.takeIf { saved.size > MAX_GEOFENCES || inRegion }
        val public = if (inRegion && anchor != null)
            PublicPlaceGeofences.forRegistration(appContext, dao, anchor, saved.size) else emptyList()
        val publicCandidates = public.map(PublicPlaceGeofences::asCandidate)
        val candidates = saved + publicCandidates.map { place ->
            val lat = requireNotNull(place.lat)
            val lon = requireNotNull(place.lon)
            val radius = CheckInPolicy.effectiveRadiusM(place).toFloat()
            GeofenceCoverage.Candidate(place.uuid, lat, lon, radius, 0L) to fence(
                place.uuid, lat, lon, radius, Geofence.GEOFENCE_TRANSITION_DWELL, prefs.dwellMinutes * 60_000,
            )
        }
        val overflow = candidates.size > if (anchor == null) MAX_GEOFENCES else MAX_GEOFENCES - 1
        val selection = GeofenceCoverage.select(candidates.map { it.first }, anchor, retained, active)
        val distances = selection.distancesToEdge
        val byCandidateId = candidates.associate { (zone, fence) -> zone.id to fence }
        val selectedPlaces = selection.orderedIds.take(selection.placeLimit).map(byCandidateId::getValue)
        val monitored = if (anchor == null) selectedPlaces else selectedPlaces +
            fence(RENEWAL_FENCE, anchor.latitude, anchor.longitude, if (inRegion) 200f else requireNotNull(selection.renewalRadiusM), Geofence.GEOFENCE_TRANSITION_EXIT, 0)
        val request = if (monitored.isEmpty()) null else request(monitored)
        val result = when {
            (overflow || recognize) && fix == null -> PlaceGeofenceResult.WaitingForLocation
            overflow -> PlaceGeofenceResult.CapacityExceeded
            else -> PlaceGeofenceResult.Success
        }
        // Preserve the actual ordering, including confident containment and the retention bonus.
        val selected = monitored.mapTo(hashSetOf()) { it.requestId }
        val byId = (places + publicCandidates).associateBy { it.uuid }
        val ranked = selection.orderedIds.mapIndexed { index, id -> id to (index + 1) }.toMap()
        fun summary(id: String): JSONObject {
            val place = byId.getValue(id)
            return JSONObject().put("place_uuid", id).put("place_name", place.nickname.take(160))
                .put("radius_m", CheckInPolicy.effectiveRadiusM(place).takeIf { it.isFinite() } ?: JSONObject.NULL)
                .put("distance_to_edge_m", distances[id]?.takeIf { it.isFinite() } ?: JSONObject.NULL)
                .put("rank", ranked[id] ?: JSONObject.NULL).put("retained", id in retained)
        }
        val monitoredPlaces = JSONArray(monitored.filter { it.requestId != RENEWAL_FENCE }.map { fence ->
            val id = fence.requestId
            summary(id).put("reason", when {
                id == active -> "ACTIVE_VISIT"
                !overflow -> "ALL_ELIGIBLE"
                anchor == null -> "NO_ANCHOR_RECENCY"
                id in selection.confidentlyInside -> "CONFIDENTLY_INSIDE"
                id in retained -> "RANK_WITH_RETENTION_BONUS"
                else -> "NEAREST_EDGE_RANK"
            }).put("transition_types", fence.transitionTypes).put("dwell_ms", fence.loiteringDelay)
        })
        val excluded = JSONArray()
        var excludedCount = 0
        var excludedBytes = 0
        for (place in places + publicCandidates) {
            val id = place.uuid
            if (id in selected) continue
            excludedCount++
            val config = configs[id]
            val radius = CheckInPolicy.effectiveRadiusM(place)
            val reason = when {
                id.startsWith("osm:") -> "CAPACITY"
                config == null -> "NOT_ENABLED"
                place.lat == null || place.lon == null || !OsmAndMapPlan.valid(place.lat!!, place.lon!!) -> "INVALID_COORDINATES"
                !radius.isFinite() || radius <= 0 -> "INVALID_RADIUS"
                !config.enterEnabled && !config.exitEnabled -> "NO_TRANSITIONS_ENABLED"
                else -> "CAPACITY"
            }
            val row = summary(id).put("reason", reason)
            val bytes = row.toString().toByteArray(Charsets.UTF_8).size + 1
            if (excludedBytes + bytes <= 90 * 1024) { excluded.put(row); excludedBytes += bytes }
        }
        val macro = monitored.firstOrNull { it.requestId == RENEWAL_FENCE }?.let {
            JSONObject().put("id", RENEWAL_FENCE).put("latitude", it.latitude).put("longitude", it.longitude)
                .put("radius_m", it.radius.toDouble()).put("anchor_accuracy_m", anchor?.accuracyM?.takeIf { a -> a.isFinite() } ?: JSONObject.NULL)
                .put("anchor_captured_at_ms", anchor?.capturedAt ?: JSONObject.NULL)
        }
        val diagnostics = JSONObject().put("eligible", candidates.size).put("selected", monitoredPlaces)
            .put("excluded", excluded).put("excluded_count", excludedCount).put("excluded_truncated", excludedCount - excluded.length())
            .put("technical_fence", macro ?: JSONObject.NULL).put("slot_count", monitored.size)
            .put("anchor_available", anchor != null).put("dwell_ms", prefs.dwellMinutes * 60_000)
        return Registration(request, result, candidates.size, anchor, diagnostics)
    }

    private fun fence(id: String, lat: Double, lon: Double, radius: Float, transitions: Int, dwell: Int): Geofence =
        Geofence.Builder().setRequestId(id).setCircularRegion(lat, lon, radius).setTransitionTypes(transitions)
            .setLoiteringDelay(dwell).setExpirationDuration(Geofence.NEVER_EXPIRE).build()

    private fun request(fences: List<Geofence>): GeofencingRequest = GeofencingRequest.Builder()
        .setInitialTrigger(if (GeofencePreferences(appContext).automaticVisits)
            GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_DWELL
            else GeofencingRequest.INITIAL_TRIGGER_DWELL)
        .addGeofences(fences).build()

    @SuppressLint("MissingPermission")
    private suspend fun reconcileLocked(refreshAnchor: Boolean): PlaceGeofenceResult {
        if (BuildConfig.PLAY_DISTRIBUTION) return PlaceGeofenceResult.Success
        val profile = DatabaseProfiles.activeProfileId(appContext)
        val health = GeofenceRegistrationHealth(appContext)
        val enabled = GeofencePreferences(appContext).enabled
        val reset = platformReset.getAndSet(false)
        val previous = installed?.takeIf { it.profile == profile && !reset }
        val canRegister = hasBackgroundLocationPermission(appContext)
        val pendingMove = recenter.getAndSet(null)?.takeIf {
            it.profile == profile && it.location.capturedAt >= (previous?.anchor?.capturedAt ?: 0)
        }
        val moved = pendingMove?.location
        val previousAnchor = previous?.anchor
        val now = System.currentTimeMillis()
        var exitNeedsFix = false
        val plan = registration(previousAnchor.takeUnless { refreshAnchor || moved != null },
            previous?.fences.orEmpty().mapTo(hashSetOf()) { it.requestId }) {
            if (!canRegister) return@registration null
            val source = FusedLocationCapsule(appContext)
            val exit = moved?.takeIf { it.isUsableForCoverage(now) }
            val fresh = if (exit != null) source.cachedCoverageLocation(exit.capturedAt) ?: exit
                else source.coverageLocation(moved?.capturedAt ?: 0L)
            exitNeedsFix = moved != null && fresh == null
            if (moved == null && previousAnchor != null && (fresh == null ||
                    distanceBetween(previousAnchor, fresh) < GeofenceCoverage.SLOT_HYSTERESIS_M)) previousAnchor
            else fresh ?: previousAnchor
        }
        val retryExit = exitNeedsFix && moved != null
        val nextResult = if (retryExit) PlaceGeofenceResult.WaitingForLocation else plan.result
        val fences = plan.request?.geofences.orEmpty()
        val journal = GeofenceDiagnosticJournal
        fun recordCoverage(state: String, acknowledged: Boolean, reason: String, error: Int? = null, force: Boolean = false) {
            val row = JSONObject(plan.diagnosticPlan.toString()).put("state", state).put("acknowledged", acknowledged)
                .put("reason", reason).put("error_code", error ?: JSONObject.NULL)
                .put("eligible", plan.eligible).put("slot_count", fences.size)
            if (!row.has("selected")) row.put("selected", JSONArray()).put("excluded", JSONArray()).put("technical_fence", JSONObject.NULL)
            journal.coverage(appContext, profile, row, force)
        }
        val cause = when {
            reset -> "PLATFORM_RESET"
            previous == null -> "NO_IN_MEMORY_REGISTRATION"
            pendingMove != null -> pendingMove.reason
            refreshAnchor -> "REFRESH_REQUEST"
            else -> "RECONCILE"
        }
        val passiveWanted = enabled && canRegister &&
            (plan.eligible > MAX_GEOFENCES || PublicPlaceGeofences.allowed(appContext))
        if (!passiveWanted) syncPassiveCoverage(profile, false)
        if (fences.isNotEmpty() && !canRegister) {
            installed = null
            coverageState.value = null
            health.record(profile, PlaceGeofenceResult.PermissionMissing, plan.eligible, null)
            recordCoverage("UNKNOWN", false, "PERMISSION_MISSING")
            return PlaceGeofenceResult.PermissionMissing
        }
        val intent = pendingIntent(profile)
        var stage = "remove"
        var errorCode: Int? = null
        val oldFences = previous?.fences?.associateBy { it.requestId }
        val plannedChanges = oldFences == null || fences.isEmpty() || oldFences.size != fences.size ||
            fences.any { oldFences[it.requestId]?.sameRegistration(it) != true }
        if (plannedChanges) recordCoverage("ATTEMPT", false, cause)
        val result = try {
            withTimeoutOrNull(10_000L) {
                val prior = previous?.fences?.associateBy { it.requestId }
                if (prior == null || fences.isEmpty()) client.removeGeofences(intent).asUnit()
                else {
                    val obsolete = prior.keys - fences.map { it.requestId }.toSet()
                    if (obsolete.isNotEmpty()) client.removeGeofences(obsolete.toList()).asUnit()
                }
                // Updating only changed fences preserves the dwell clocks of retained places.
                val additions = fences.filter { fence -> prior?.get(fence.requestId)?.sameRegistration(fence) != true }
                stage = "add"
                if (additions.isNotEmpty()) client.addGeofences(request(additions), intent).asUnit()
                installed = Installed(profile, fences, plan.anchor)
                if (retryExit) noteRecenter(requireNotNull(pendingMove))
                coverageState.value = Coverage(
                    plan.eligible, fences.count { it.requestId != RENEWAL_FENCE }, nextResult == PlaceGeofenceResult.WaitingForLocation,
                )
                Log.i("PlaceGeofence", "Registration result=$nextResult eligible=${plan.eligible} monitored=${fences.count { it.requestId != RENEWAL_FENCE }} anchor=${plan.anchor != null}")
                nextResult
            }
        } catch (cancelled: CancellationException) {
            installed = null
            coverageState.value = null
            health.clear(profile)
            recordCoverage("UNKNOWN", false, "CANCELLED_$stage", force = true)
            if (pendingMove != null) noteRecenter(pendingMove)
            throw cancelled
        } catch (error: Exception) {
            errorCode = (error as? ApiException)?.statusCode
            Log.w("PlaceGeofence", "Registration failed stage=$stage status=$errorCode exception=${error.javaClass.simpleName} eligible=${plan.eligible} attempted=${fences.size}")
            null
        }
        if (result != null) {
            if (passiveWanted) syncPassiveCoverage(profile, true)
            health.record(profile, result, plan.eligible, fences.count { it.requestId != RENEWAL_FENCE }, enabled = enabled)
            recordCoverage(when {
                !enabled -> "DISABLED"
                result == PlaceGeofenceResult.WaitingForLocation -> "ACK_WAITING_FOR_LOCATION"
                result == PlaceGeofenceResult.CapacityExceeded -> "ACK_LIMITED"
                else -> "ACK_REGISTERED"
            }, true, if (plannedChanges) cause else "UNCHANGED_REGISTRATION")
            return result
        }
        Log.w("PlaceGeofence", "Registration not completed stage=$stage eligible=${plan.eligible} attempted=${fences.size}")
        installed = null
        coverageState.value = null
        if (pendingMove != null) noteRecenter(pendingMove)
        health.record(profile, PlaceGeofenceResult.RegistrationFailed, plan.eligible, null, errorCode)
        recordCoverage("UNKNOWN", false, "REGISTRATION_FAILED_$stage", errorCode, force = true)
        return PlaceGeofenceResult.RegistrationFailed
    }

    private fun Geofence.sameRegistration(other: Geofence): Boolean =
        latitude == other.latitude && longitude == other.longitude && radius == other.radius &&
            transitionTypes == other.transitionTypes && loiteringDelay == other.loiteringDelay

    suspend fun removeGeofences() = registrationLock.withLock {
        if (BuildConfig.PLAY_DISTRIBUTION) return@withLock
        val profile = DatabaseProfiles.activeProfileId(appContext)
        GeofenceDiagnosticJournal.coverage(appContext, profile, JSONObject().put("state", "ATTEMPT")
            .put("acknowledged", false).put("reason", "REMOVE_ALL"))
        try { client.removeGeofences(pendingIntent(profile)).asUnit() }
        catch (error: Exception) {
            GeofenceDiagnosticJournal.coverage(appContext, profile, JSONObject().put("state", "UNKNOWN")
                .put("acknowledged", false).put("reason", "REMOVE_FAILED")
                .put("error_code", (error as? ApiException)?.statusCode ?: JSONObject.NULL), force = true)
            throw error
        }
        GeofenceDiagnosticJournal.coverage(appContext, profile, JSONObject().put("state", "ACK_REMOVED")
            .put("acknowledged", true).put("reason", "REMOVE_ALL").put("slot_count", 0)
            .put("selected", JSONArray()).put("technical_fence", JSONObject.NULL))
        syncPassiveCoverage(profile, false)
        GeofenceRegistrationHealth(appContext).clear(profile)
        installed = null
        recenter.set(null)
        coverageState.value = null
    }

    /** System passive provider only: receive locations already requested elsewhere.
     * Register just while the native slot limit is exceeded. The explicit,
     * profile-bound PendingIntent remains usable with no Activity/process alive.
     * Cancellation invalidates the old token even if platform removal fails.
     */
    @SuppressLint("MissingPermission")
    private fun syncPassiveCoverage(profile: String, wanted: Boolean) {
        if (passiveState == (profile to wanted)) return
        val intent = passiveCoverageIntent(appContext, profile)
        try {
            val manager = requireNotNull(appContext.getSystemService(LocationManager::class.java))
            if (wanted) {
                // A 100 m movement filter can skip the entire diameter of a small saved zone.
                manager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 60_000L, 25f, intent)
            } else {
                try { manager.removeUpdates(intent) } finally { intent.cancel() }
            }
            passiveState = profile to wanted
            GeofenceDiagnosticJournal.transition(appContext, profile, RENEWAL_FENCE, "Coverage boundary",
                "PASSIVE_SUBSCRIPTION", if (wanted) "PASSIVE_REGISTERED" else "PASSIVE_REMOVED",
                null, System.currentTimeMillis(), "PASSIVE")
        } catch (error: Exception) {
            if (!wanted) intent.cancel()
            passiveState = null
            GeofenceDiagnosticJournal.transition(appContext, profile, RENEWAL_FENCE, "Coverage boundary",
                "PASSIVE_SUBSCRIPTION", if (wanted) "PASSIVE_REGISTRATION_FAILED" else "PASSIVE_REMOVAL_FAILED",
                null, System.currentTimeMillis(), "PASSIVE")
            Log.w("PlaceGeofence", "Passive coverage subscription unavailable; native fallback", error)
        }
    }

    private fun pendingIntent(profile: String): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            PendingIntent.FLAG_MUTABLE
        val intent = Intent(appContext, PlaceGeofenceReceiver::class.java).apply {
            action = PlaceGeofenceReceiver.ACTION_GEOFENCE_TRANSITION
            data = "places://geofence/$profile/transitions".toUri()
            putExtra(PROFILE_ID, profile)
        }
        return PendingIntent.getBroadcast(appContext, 0, intent, flags)
    }

    companion object {
        private val registrationLock = Mutex()
        @Volatile private var installed: Installed? = null
        private val recenter = AtomicReference<Recenter?>()
        // Written under registrationLock; a process restart revalidates the subscription.
        private var passiveState: Pair<String, Boolean>? = null
        private val platformReset = AtomicBoolean()

        internal fun onPlatformReset(context: Context, profile: String, errorCode: Int) =
            DatabaseProfiles.runIfActiveProfile(context, profile) {
                platformReset.set(true)
                coverageState.value = null
                val health = GeofenceRegistrationHealth(context)
                health.record(profile, PlaceGeofenceResult.RegistrationFailed, health.read(profile)?.eligible, null, errorCode)
                GeofenceDiagnosticJournal.coverage(context, profile, JSONObject().put("state", "UNKNOWN")
                    .put("acknowledged", false).put("reason", "PLATFORM_ERROR").put("error_code", errorCode), force = true)
                PlaceGeofenceReceiver.requestRestore(context)
            }
        private val coverageState = MutableStateFlow<Coverage?>(null)
        internal val coverage = coverageState.asStateFlow()
        internal const val RENEWAL_FENCE = "places-coverage-boundary"

        internal fun passiveCoverageIntent(context: Context, profile: String): PendingIntent =
            PendingIntent.getBroadcast(context, 0,
                Intent(context, PlaceGeofenceReceiver::class.java)
                    .setAction(PlaceGeofenceReceiver.ACTION_COVERAGE_FIX)
                    .setData("places://geofence-coverage/$profile/position".toUri())
                    .putExtra(PROFILE_ID, profile),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

        /** A passive fix or a new coverage anchor can start the dwell clock while the
         * app is closed, including when Android never sends an initial ENTER. */
        internal suspend fun checkArrivalFromCoverage(
            context: Context, profile: String, passive: LocationSample? = null,
        ) {
            if (platformReset.get() || profile != DatabaseProfiles.activeProfileId(context)) return
            val current = installed?.takeIf { it.profile == profile }
            val fix = passive ?: current?.anchor ?: return
            val accuracy = fix.accuracyM?.takeIf { it in 0.001..100.0 } ?: return
            val now = System.currentTimeMillis()
            if (!GeoSearch.validCoordinates(fix.latitude, fix.longitude) ||
                now - fix.capturedAt !in 0L..30_000L || !GeofencePreferences(context).automaticVisits) return
            val ids = if (current != null) {
                if (fix.capturedAt < (current.anchor?.capturedAt ?: 0L)) return
                current.fences.filter {
                    it.transitionTypes and Geofence.GEOFENCE_TRANSITION_ENTER != 0 &&
                        GeoSearch.distanceMeters(fix.latitude, fix.longitude, it.latitude, it.longitude) + accuracy <= it.radius
                }.map { it.requestId }
            } else {
                // A passive PendingIntent can revive the process without an in-memory
                // registration. The receiver rechecks current geometry and settings.
                val last = GeofenceDiagnosticJournal.latestAcknowledgedCoverage(context, profile, now) ?: return
                if (fix.capturedAt < last.optLong("recorded_at_ms")) return
                val selected = last.optJSONArray("selected") ?: return
                (0 until minOf(selected.length(), MAX_GEOFENCES)).mapNotNull { i ->
                    val zone = selected.optJSONObject(i) ?: return@mapNotNull null
                    zone.optString("place_uuid").takeIf { it.isNotBlank() &&
                        zone.optInt("transition_types") and Geofence.GEOFENCE_TRANSITION_ENTER != 0 }
                }
            }
            PlaceGeofenceReceiver.observeArrival(context, profile, fix,
                if (passive == null) "COVERAGE" else "PASSIVE", ids, now)
        }

        internal fun considerCoverageFix(context: Context, profile: String, sample: LocationSample,
            now: Long, source: String, nativeBoundary: Boolean = false): Boolean {
            if (BuildConfig.PLAY_DISTRIBUTION || profile != DatabaseProfiles.activeProfileId(context) ||
                !GeofencePreferences(context).enabled || !hasBackgroundLocationPermission(context)) return false
            val arrivingInRegion = PublicPlaceGeofences.inRegion(sample) && PublicPlaceGeofences.allowed(context)
            val current = installed?.takeIf { it.profile == profile }
            val boundary = current?.fences?.firstOrNull { it.requestId == RENEWAL_FENCE }
            var anchor = current?.anchor
            var radius = boundary?.radius?.toDouble()
            if (current != null) {
                if (boundary == null && !arrivingInRegion && coverageState.value?.waitingForLocation != true) return false
            } else {
                // Use acknowledged coverage to reject obsolete callbacks even if they
                // are the first event in a cold process after a newer registration.
                val health = GeofenceRegistrationHealth(context).read(profile)
                if ((health?.state == GeofenceHealthState.REGISTERED && !arrivingInRegion) ||
                    health?.state == GeofenceHealthState.DISABLED ||
                    health?.state == GeofenceHealthState.PERMISSION_MISSING) return false
                val last = GeofenceDiagnosticJournal.latestAcknowledgedCoverage(context, profile, now)
                val hint = last?.optJSONObject("technical_fence")
                if (hint != null) {
                    val lat = hint.optDouble("latitude")
                    val lon = hint.optDouble("longitude")
                    val r = hint.optDouble("radius_m")
                    val captured = hint.optLong("anchor_captured_at_ms", last.optLong("recorded_at_ms"))
                    if (GeoSearch.validCoordinates(lat, lon) && r.isFinite() && r > 0) {
                        anchor = LocationSample(lat, lon, null, captured)
                        radius = r
                    }
                }
            }
            if (!GeofenceCoverage.shouldRecenterForFix(anchor, radius, sample, now, nativeBoundary)) return false
            val reason = when {
                nativeBoundary -> "COVERAGE_BOUNDARY_EXIT"
                source == "PASSIVE" -> "COVERAGE_PASSIVE_FIX"
                source == "ADAPTIVE" -> "COVERAGE_ADAPTIVE_FIX"
                else -> "COVERAGE_NATIVE_FIX"
            }
            // Coalesce fixes while one request is outstanding; once consumed,
            // another request is appended to the same unique WorkManager chain.
            val move = Recenter(profile, sample, reason)
            val first = noteRecenter(move)
            if (!first) return false
            val queued = runCatching { PlaceGeofenceReceiver.requestCoverageRefresh(context) }
                .onFailure {
                    // Optional coverage recovery must not abort the visit callback.
                    recenter.compareAndSet(move, null)
                    Log.w("PlaceGeofence", "Coverage refresh enqueue failed", it)
                }.isSuccess
            GeofenceDiagnosticJournal.transition(context, profile, RENEWAL_FENCE, "Coverage boundary",
                if (nativeBoundary) "EXIT" else "COVERAGE_FIX",
                if (queued) "REFRESH_REQUESTED" else "REFRESH_ENQUEUE_FAILED",
                sample.capturedAt, now, source, sample.accuracyM, anchor?.let { distanceBetween(it, sample) })
            return queued
        }

        private fun noteRecenter(move: Recenter): Boolean {
            while (true) {
                val old = recenter.get()
                if (old?.profile == move.profile && old.location.capturedAt >= move.location.capturedAt) return false
                if (recenter.compareAndSet(old, move)) return old?.profile != move.profile
            }
        }
        internal const val MAX_GEOFENCES = GeofenceCoverage.MAX_GEOFENCES
        const val PROFILE_ID = "profile_id"
        fun hasBackgroundLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED)

    }
}

private suspend fun com.google.android.gms.tasks.Task<Void>.asUnit(): Unit =
    suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { continuation.resume(Unit) }
        addOnFailureListener { error -> continuation.resumeWithException(error) }
        addOnCanceledListener { continuation.resumeWithException(java.util.concurrent.CancellationException()) }
    }
