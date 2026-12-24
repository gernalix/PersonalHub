package com.gernalix.luoghi.capsules.geofence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.util.Log
import org.json.JSONObject
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.checkin.CheckInRejected
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.location.FusedLocationCapsule
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.mapviewer.OsmAndMapPlan
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceGeofenceTransitionLogEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.google.android.gms.location.GeofencingEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

internal const val CHECK_IN_PENDING = "CHECK_IN_PENDING"
internal const val CHECK_OUT_PENDING = "CHECK_OUT_PENDING"
internal const val SWITCH_PENDING = "SWITCH_PENDING"
internal const val PROMPT_LIFETIME_MS = 30 * 60_000L
private const val DECLINE_COOLDOWN_MS = 10 * 60_000L
private const val MAX_ARRIVAL_VERIFICATION_DELAY_MS = 5 * 60_000L
private const val MAX_ARRIVAL_FIX_AGE_MS = 30_000L

/** Bind a delayed check to the visit and mode that existed at the signal. */
internal data class ArrivalState(val automatic: Boolean = true, val activeEvent: String? = null)

class PlaceGeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.PLAY_DISTRIBUTION) return
        val app = context.applicationContext
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, ACTION_RESTORE -> {
                val refresh = intent.getBooleanExtra(REFRESH_ANCHOR, false)
                if (intent.action == ACTION_RESTORE) { enqueueRestore(app, ExistingWorkPolicy.REPLACE, refresh); return }
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        GeofenceDiagnosticJournal.coverage(app, DatabaseProfiles.activeProfileId(app), JSONObject()
                            .put("state", "UNKNOWN").put("acknowledged", false)
                            .put("reason", if (intent.action == Intent.ACTION_BOOT_COMPLETED) "BOOT" else "PACKAGE_REPLACED"), force = true)
                    } catch (_: Exception) { Log.w("PlaceGeofence", "Startup diagnostic unavailable") }
                    finally {
                        try { enqueueRestore(app, ExistingWorkPolicy.REPLACE, refresh) }
                        finally { pending?.finish() }
                    }
                }
                return
            }
            ACTION_GEOFENCE_TRANSITION, ACTION_ANSWER, ACTION_DISMISS, ACTION_AUTO_UNDO, ACTION_AUTO_DISMISS,
            ACTION_COVERAGE_FIX -> Unit
            else -> return
        }
        if (!isForActiveProfile(app, intent)) {
            if (BuildConfig.DEBUG && intent.action == ACTION_GEOFENCE_TRANSITION) {
                Log.d("PlaceGeofence", "Native event rejected: inactive profile")
            }
            return
        }
        val received = System.currentTimeMillis()
        val pending = goAsync() ?: return
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!isForActiveProfile(app, intent)) return@launch
                if (intent.action == ACTION_COVERAGE_FIX) {
                    val profile = intent.getStringExtra(PlaceGeofenceRegistrar.PROFILE_ID) ?: return@launch
                    if (intent.data?.scheme != "places" || intent.data?.authority != "geofence-coverage" ||
                        intent.data?.pathSegments != listOf(profile, "position")) return@launch
                    @Suppress("DEPRECATION")
                    val fix = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(LocationManager.KEY_LOCATION_CHANGED, Location::class.java)
                        else intent.getParcelableExtra<Location>(LocationManager.KEY_LOCATION_CHANGED)
                    if (fix != null) {
                        val sample = LocationSample(fix.latitude, fix.longitude, fix.accuracy.toDouble().takeIf { fix.hasAccuracy() }, fix.time)
                        PlaceGeofenceRegistrar.considerCoverageFix(app, profile, sample, received, "PASSIVE")
                        PlaceGeofenceRegistrar.checkArrivalFromCoverage(app, profile, sample)
                    }
                    return@launch
                }
                if (intent.action == ACTION_DISMISS) {
                    recordDismissal(app, intent, received)
                    return@launch
                }
                if (intent.action == ACTION_AUTO_DISMISS) {
                    recordAutomaticDismissal(app, intent, received)
                    return@launch
                }
                if (!DatabaseStartupGate.status(app).ready) {
                    if (intent.action == ACTION_GEOFENCE_TRANSITION) {
                        val event = GeofencingEvent.fromIntent(intent)
                        val profile = intent.getStringExtra(PlaceGeofenceRegistrar.PROFILE_ID)!!
                        if (event != null) event.triggeringGeofences.orEmpty().forEach { fence ->
                            GeofenceDiagnosticJournal.transition(app, profile, fence.requestId, null,
                                PlaceGeofenceTransition.fromGeofenceTransition(event.geofenceTransition)?.name ?: "UNKNOWN",
                                "DATABASE_UNAVAILABLE", event.triggeringLocation?.time, received, "NATIVE")
                        }
                        if (BuildConfig.DEBUG) Log.d("PlaceGeofence", "Native event rejected: database unavailable")
                    }
                    return@launch
                }
                if (intent.action == ACTION_AUTO_UNDO) {
                    if (undoAutomatic(app, intent, received)) ActiveDepartureRuntime.syncAfterUserAction(app)
                } else if (intent.action == ACTION_ANSWER) {
                    answer(app, intent, received)
                    // A notification's explicit Yes action is an Android-authorized FGS start context.
                    if (intent.data?.lastPathSegment == "true") ActiveDepartureRuntime.syncAfterUserAction(app)
                } else {
                    val event = GeofencingEvent.fromIntent(intent) ?: return@launch
                    val profile = intent.getStringExtra(PlaceGeofenceRegistrar.PROFILE_ID)!!
                    if (event.hasError()) {
                        PlaceGeofenceRegistrar.onPlatformReset(app, profile, event.errorCode)
                        return@launch
                    }
                    val fix = event.triggeringLocation
                    val ids = event.triggeringGeofences.orEmpty().map { it.requestId }
                    val transition = PlaceGeofenceTransition.fromGeofenceTransition(event.geofenceTransition)
                    if (transition == null) {
                        ids.forEach { GeofenceDiagnosticJournal.transition(app, profile, it, null,
                            "UNKNOWN_${event.geofenceTransition}", "UNSUPPORTED_TRANSITION", fix?.time, received, "NATIVE") }
                        return@launch
                    }
                    if (BuildConfig.DEBUG) {
                        Log.d("PlaceGeofence", "Native event: transition=$transition fences=${ids.size} hasFix=${fix != null}")
                    }
                    if (fix == null) {
                        recordMissingFix(app, profile, ids, transition, received)
                        return@launch
                    }
                    // Use the time of the fix, not the delivery time of a batched broadcast.
                    val detected = fix.time
                    val sample = LocationSample(fix.latitude, fix.longitude, fix.accuracy.toDouble().takeIf { fix.hasAccuracy() }, detected)
                    val placeIds = ids.filterNot { it == PlaceGeofenceRegistrar.RENEWAL_FENCE }
                    val boundaryExit = transition == PlaceGeofenceTransition.EXIT && PlaceGeofenceRegistrar.RENEWAL_FENCE in ids
                    val refreshed = if (boundaryExit || placeIds.isNotEmpty())
                        PlaceGeofenceRegistrar.considerCoverageFix(app, profile, sample, received, "NATIVE", boundaryExit)
                        else false
                    if (PlaceGeofenceRegistrar.RENEWAL_FENCE in ids && !refreshed)
                        GeofenceDiagnosticJournal.transition(app, profile, PlaceGeofenceRegistrar.RENEWAL_FENCE,
                            "Coverage boundary", transition.name, "BOUNDARY_REJECTED_OR_COALESCED",
                            detected, received, "NATIVE", sample.accuracyM)
                    if (placeIds.isNotEmpty()) {
                        val results = try {
                            handleDeliveredTransitions(app, placeIds, transition, received, sample, profile)
                        }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) {
                            placeIds.forEach { GeofenceDiagnosticJournal.transition(app, profile, it, null, transition.name,
                                "PROCESSING_FAILED", detected, received, "NATIVE", sample.accuracyM) }
                            throw error
                        }
                        if (transition == PlaceGeofenceTransition.ENTER) {
                            scheduleArrivalVerification(app, profile, sample, received, results)
                        }
                        if (transition == PlaceGeofenceTransition.DWELL && GeofencePreferences(app).automaticVisits)
                            ActiveDepartureRuntime.syncAfterGeofenceArrival(app, detected)
                        if (BuildConfig.DEBUG) {
                            val outcomes = results.values.groupingBy { it.javaClass.simpleName }.eachCount()
                            Log.d("PlaceGeofence", "Native event processed: transition=$transition outcomes=$outcomes")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("PlaceGeofence", "Geofence processing failed", error)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_GEOFENCE_TRANSITION = "com.gernalix.luoghi.action.GEOFENCE_TRANSITION"
        const val ACTION_RESTORE = "com.gernalix.luoghi.action.GEOFENCE_RESTORE"
        internal const val ACTION_ANSWER = "com.gernalix.luoghi.action.GEOFENCE_ANSWER"
        internal const val ACTION_DISMISS = "com.gernalix.luoghi.action.GEOFENCE_DISMISS"
        internal const val ACTION_COVERAGE_FIX = "com.gernalix.luoghi.action.GEOFENCE_COVERAGE_FIX"
        internal const val ACTION_AUTO_UNDO = "com.gernalix.luoghi.action.GEOFENCE_AUTO_UNDO"
        internal const val ACTION_AUTO_DISMISS = "com.gernalix.luoghi.action.GEOFENCE_AUTO_DISMISS"

        internal const val REFRESH_ANCHOR = "refresh_anchor"
        internal const val RESTORE_WORK = "places-restore-geofences"

        private fun enqueueRestore(context: Context, policy: ExistingWorkPolicy, refreshAnchor: Boolean, delayMinutes: Long = 0) {
            val work = OneTimeWorkRequestBuilder<PlaceGeofenceRestoreWorker>()
                .setInputData(workDataOf(REFRESH_ANCHOR to refreshAnchor))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(RESTORE_WORK, policy, work)
        }

        internal fun requestCoverageRefresh(context: Context) {
            if (BuildConfig.PLAY_DISTRIBUTION || !GeofencePreferences(context).enabled) return
            // Use the existing unique worker chain without cancelling a registration
            // that may already be between the remove/add calls. The durable work
            // carries a fresh-anchor request even if the process dies.
            enqueueRestore(context, ExistingWorkPolicy.APPEND_OR_REPLACE, refreshAnchor = true)
        }

        internal fun ensureRecovery(context: Context) {
            if (BuildConfig.PLAY_DISTRIBUTION || !GeofencePreferences(context).enabled) return
            // Startup, manual settings and geometry changes can reconcile outside the worker.
            // KEEP preserves an already pending/running recovery and its backoff.
            runCatching { enqueueRestore(context, ExistingWorkPolicy.KEEP, refreshAnchor = true, delayMinutes = 2) }
                .onFailure { Log.w("PlaceGeofence", "Could not enqueue registration recovery", it) }
        }

        internal fun requestRestore(context: Context, refreshAnchor: Boolean = false) {
            if (!BuildConfig.PLAY_DISTRIBUTION) {
                context.sendBroadcast(Intent(context, PlaceGeofenceReceiver::class.java)
                    .setAction(ACTION_RESTORE).putExtra(REFRESH_ANCHOR, refreshAnchor))
            }
        }

        internal fun recordDismissal(context: Context, intent: Intent, received: Long) {
            if (intent.action != ACTION_DISMISS || !isForActiveProfile(context, intent)) return
            val parts = intent.data?.pathSegments.orEmpty()
            if (intent.data?.scheme != "places" || intent.data?.authority != "geofence-dismiss" ||
                parts.size != 4 || parts[0] != DatabaseProfiles.activeProfileId(context)) return
            val id = parts[2].toLongOrNull() ?: return
            val bucket = parts[3].toLongOrNull() ?: return
            GeofenceDiagnosticJournal.notification(context, parts[0],
                GeofenceDiagnosticJournal.promptKey(parts[1], id, bucket), "DISMISSED", received)
        }

        internal fun recordAutomaticDismissal(context: Context, intent: Intent, received: Long) {
            if (intent.action != ACTION_AUTO_DISMISS || !isForActiveProfile(context, intent)) return
            val data = intent.data ?: return
            val parts = data.pathSegments
            if (data.scheme != "places" || data.authority != "geofence-auto-dismiss" || parts.size != 2 ||
                parts[0] != DatabaseProfiles.activeProfileId(context)) return
            GeofenceDiagnosticJournal.notification(context, parts[0], PlaceGeofenceNotifier.automaticKey(parts[1]),
                "DISMISSED", received)
        }

        internal suspend fun undoAutomatic(context: Context, intent: Intent, now: Long): Boolean =
            DatabaseMutationCoordinator.mutex.withLock {
                if (intent.action != ACTION_AUTO_UNDO || !isForActiveProfile(context, intent)) return@withLock false
                val data = intent.data ?: return@withLock false
                val parts = data.pathSegments
                if (data.scheme != "places" || data.authority != "geofence-undo" || parts.size != 4 ||
                    parts[0] != DatabaseProfiles.activeProfileId(context) ||
                    !parts[2].matches(Regex("[0-9a-f]{64}"))) return@withLock false
                val expires = parts[3].toLongOrNull() ?: return@withLock false
                val db = PersonalHubDatabase.get(context)
                val applied = if (now > expires) false else db.withTransaction {
                    PlaceRepository(context, db, db.placeDao()).undoAutomaticGeofenceEvent(parts[1], parts[2], now)
                }
                GeofenceDiagnosticJournal.notification(context, parts[0], PlaceGeofenceNotifier.automaticKey(parts[1]),
                    "RESPONSE", now, JSONObject().put("answer", "UNDO").put("applied", applied)
                        .put("outcome", if (applied) "VISIT_CORRECTED" else "STALE_OR_CHANGED_EVENT"))
                if (applied) PlaceGeofenceNotifier.cancelAutomatic(context, null, parts[1])
                applied
            }

        internal fun isForActiveProfile(context: Context, intent: Intent): Boolean =
            intent.getStringExtra(PlaceGeofenceRegistrar.PROFILE_ID) == DatabaseProfiles.activeProfileId(context)

        internal suspend fun recordMissingFix(
            context: Context, profile: String, ids: Collection<String>, transition: PlaceGeofenceTransition, received: Long,
        ) = DatabaseMutationCoordinator.mutex.withLock {
            if (profile != DatabaseProfiles.activeProfileId(context) ||
                !DatabaseStartupGate.status(context).ready) return@withLock
            val dao = PersonalHubDatabase.get(context).placeDao()
            val names = ids.distinct().chunked(400).flatMap { dao.placesByUuids(it) }.associate { it.uuid to it.nickname }
            DatabaseProfiles.runIfActiveProfile(context, profile) {
                ids.forEach { GeofenceDiagnosticJournal.transition(context, profile, it, names[it], transition.name,
                    "MISSING_FIX", null, received, "NATIVE") }
            }
        }

        suspend fun handleTransitions(context: Context, placeUuids: Collection<String>, transition: PlaceGeofenceTransition,
            nowMs: Long, sample: LocationSample? = null): Map<String, PlaceGeofenceResult> =
            process(context, placeUuids, transition, nowMs, nowMs, sample, DatabaseProfiles.activeProfileId(context))
                .filterValues { it != PlaceGeofenceResult.PlaceMissing && it != PlaceGeofenceResult.CoordinatesMissing }

        suspend fun handleTransition(context: Context, placeUuid: String, transition: PlaceGeofenceTransition,
            nowMs: Long): PlaceGeofenceResult =
            process(context, listOf(placeUuid), transition, nowMs, nowMs, null, DatabaseProfiles.activeProfileId(context)).get(placeUuid) ?: PlaceGeofenceResult.PlaceMissing

        internal suspend fun handleDeliveredTransitions(
            context: Context, ids: Collection<String>, transition: PlaceGeofenceTransition,
            received: Long, sample: LocationSample, profile: String,
            defer: (List<String>, Long, Long, ArrivalState) -> Unit = { places, enteredAt, due, state ->
                enqueueArrival(context, profile, enteredAt, places, due, state)
            },
            clock: () -> Long = System::currentTimeMillis,
        ): Map<String, PlaceGeofenceResult> =
            process(context, ids, transition, sample.capturedAt, received, sample, profile,
                processingClock = clock, deferNativeDwell = defer)

        /** Same transaction, identity, notification and confirmation path as native EXIT. */
        internal suspend fun handleAdaptiveBoundary(context: Context, placeUuid: String, eventUuid: String,
            profile: String, transition: PlaceGeofenceTransition, sample: LocationSample, now: Long) {
            if (transition == PlaceGeofenceTransition.DWELL || now - sample.capturedAt !in 0L..30_000L) return
            process(context, listOf(placeUuid), transition, sample.capturedAt, now, sample, profile, eventUuid)
        }

        /** Use an already available position as the start of a possible stay. The same
         * durable token and fresh second fix are required as for a native ENTER. */
        internal suspend fun observeArrival(
            context: Context, profile: String, sample: LocationSample, source: String, ids: List<String>,
            now: Long = System.currentTimeMillis(),
            enqueue: (List<String>, Long) -> Unit = { candidates, due ->
                enqueueArrival(context, profile, sample.capturedAt, candidates, due)
            },
        ) {
            val at = sample.capturedAt
            if (BuildConfig.PLAY_DISTRIBUTION || ids.isEmpty() || now - at !in 0L..MAX_ARRIVAL_FIX_AGE_MS ||
                !PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context) ||
                !DatabaseStartupGate.status(context).ready) return
            val prefs = GeofencePreferences(context)
            val candidates = DatabaseMutationCoordinator.mutex.withLock {
                if (DatabaseProfiles.activeProfileId(context) != profile || !prefs.automaticVisits ||
                    !prefs.enabled || at <= maxOf(prefs.enabledSince, prefs.recognitionSince)) return
                val db = PersonalHubDatabase.get(context)
                val dao = db.placeDao()
                db.withTransaction {
                    if (CheckInPolicy.activeVisit(dao.listActiveVisitCandidates()) != null ||
                        (dao.latestVisitTime() ?: 0L) >= at || dao.pendingGeofencePrompt() != null)
                        return@withTransaction emptyList()
                    dao.placesByUuids(ids).filter { place ->
                        if (place.archived || !GeofenceLearning.confident(place, sample)) return@filter false
                        val config = dao.activeGeofenceConfig(place.uuid) ?: return@filter false
                        // Repeated fixes must neither postpone a pending check nor restart
                        // the same stay after a DWELL, manual checkout or Undo.
                        if (!config.enabled || !config.enterEnabled ||
                            (config.lastEnterAt ?: 0L) > (config.lastExitAt ?: 0L)) return@filter false
                        recordSignal(dao, config, PlaceGeofenceTransition.ENTER, at)
                    }
                }
            }
            if (candidates.isEmpty()) return
            enqueue(candidates.map { it.uuid }, at + prefs.dwellMinutes * 60_000L)
            candidates.forEach { place ->
                GeofenceDiagnosticJournal.transition(context, profile, place.uuid, place.nickname,
                    "ARRIVAL_OBSERVATION", "ARRIVAL_VERIFICATION_SCHEDULED", at, now, source, sample.accuracyM)
            }
        }

        internal suspend fun scheduleArrivalVerification(
            context: Context, profile: String, sample: LocationSample, received: Long,
            results: Map<String, PlaceGeofenceResult>,
            enqueue: (List<String>, Long) -> Unit = { candidates, due ->
                enqueueArrival(context, profile, sample.capturedAt, candidates, due)
            },
        ) {
            val prefs = GeofencePreferences(context)
            if (profile != DatabaseProfiles.activeProfileId(context) || !prefs.enabled || !prefs.automaticVisits ||
                received - sample.capturedAt !in 0L..120_000L || sample.accuracyM?.let { it in 0.001..100.0 } != true) return
            val dao = PersonalHubDatabase.get(context).placeDao()
            if (CheckInPolicy.activeVisit(dao.listActiveVisitCandidates()) != null) return
            val ids = results.filterValues { it == PlaceGeofenceResult.Success }.keys
            if (ids.isEmpty()) return
            val candidates = dao.placesByUuids(ids.toList()).filter { place ->
                // A native ENTER with the estimated point inside can start a check at
                // the edge. Only a fresh, confidently inside second fix can commit.
                !place.archived && (GeofenceLearning.distance(place, sample) ?: Double.POSITIVE_INFINITY) <=
                    CheckInPolicy.effectiveRadiusM(place) && dao.activeGeofenceConfig(place.uuid)?.awaitsArrivalAt(sample.capturedAt) == true
            }.map { it.uuid }
            if (candidates.isEmpty()) return
            enqueue(candidates, sample.capturedAt + prefs.dwellMinutes * 60_000L)
        }

        private fun enqueueArrival(context: Context, profile: String, enteredAt: Long, candidates: List<String>,
            due: Long, state: ArrivalState = ArrivalState()) {
            val work = OneTimeWorkRequestBuilder<PlaceGeofenceArrivalWorker>()
                .setInputData(workDataOf(PlaceGeofenceRegistrar.PROFILE_ID to profile, "entered_at" to enteredAt,
                    "places" to candidates.toTypedArray(), "expected_automatic" to state.automatic,
                    "expected_visit" to state.activeEvent))
                .setInitialDelay((due - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "places-verify-arrival:$profile:$enteredAt:${candidates.sorted().hashCode()}", ExistingWorkPolicy.KEEP, work)
        }

        internal suspend fun verifyArrival(
            context: Context, ids: List<String>, profile: String, enteredAt: Long,
            location: suspend () -> LocationSample?, clock: () -> Long = System::currentTimeMillis,
            state: ArrivalState = ArrivalState(),
        ) {
            val prefs = GeofencePreferences(context)
            if (profile != DatabaseProfiles.activeProfileId(context) ||
                !arrivalVerificationIsDue(prefs, enteredAt, clock(), state) || !DatabaseStartupGate.status(context).ready) return

            val dao = PersonalHubDatabase.get(context).placeDao()
            if (CheckInPolicy.activeVisit(dao.listActiveVisitCandidates())?.eventUuid != state.activeEvent ||
                (dao.latestVisitTime() ?: 0L) >= enteredAt) return
            val candidates = ids.filter { id ->
                dao.activeGeofenceConfig(id)?.awaitsArrivalAt(enteredAt) == true &&
                    dao.lastGeofenceSignal(id) == PlaceGeofenceTransition.ENTER.name
            }
            if (candidates.isEmpty()) return
            val sample = location()
            val now = clock()
            if (sample == null || !arrivalVerificationIsDue(prefs, enteredAt, sample.capturedAt, state) ||
                now - sample.capturedAt !in 0L..MAX_ARRIVAL_FIX_AGE_MS) {
                if (profile == DatabaseProfiles.activeProfileId(context)) candidates.forEach { id ->
                    GeofenceDiagnosticJournal.transition(context, profile, id, dao.getPlace(id)?.nickname,
                        "DWELL", "ARRIVAL_VERIFICATION_NO_FRESH_FIX", sample?.capturedAt, now, "ARRIVAL_FALLBACK")
                }
                return
            }
            process(context, candidates, PlaceGeofenceTransition.DWELL, sample.capturedAt, now, sample, profile,
                arrivalEnteredAt = enteredAt, processingClock = clock, arrivalState = state)
            if (state.automatic) ActiveDepartureRuntime.syncAfterGeofenceArrival(context, sample.capturedAt)
        }

        private fun arrivalVerificationIsDue(
            prefs: GeofencePreferences, enteredAt: Long, now: Long, state: ArrivalState,
        ): Boolean {
            val dwellMs = prefs.dwellMinutes * 60_000L
            return prefs.enabled && prefs.automaticVisits == state.automatic && enteredAt > prefs.enabledSince &&
                now - enteredAt in dwellMs..(dwellMs + MAX_ARRIVAL_VERIFICATION_DELAY_MS)
        }

        private fun PlaceGeofenceConfigEntity.awaitsArrivalAt(enteredAt: Long): Boolean =
            enabled && enterEnabled && lastEnterAt == enteredAt && (lastExitAt ?: 0L) < enteredAt

        private suspend fun process(context: Context, ids: Collection<String>, transition: PlaceGeofenceTransition,
            detected: Long, received: Long, sample: LocationSample?, profile: String,
            adaptiveEventUuid: String? = null, arrivalEnteredAt: Long? = null,
            processingClock: () -> Long = { received },
            arrivalState: ArrivalState = ArrivalState(),
            deferNativeDwell: ((List<String>, Long, Long, ArrivalState) -> Unit)? = null,
        ): Map<String, PlaceGeofenceResult> =
            DatabaseMutationCoordinator.mutex.withLock {
                val now = processingClock()
                val prefs = GeofencePreferences(context)
                if (profile != DatabaseProfiles.activeProfileId(context)) return@withLock emptyMap()
                if (!prefs.enabled || detected <= prefs.enabledSince || detected > received ||
                    now - detected !in 0 until PROMPT_LIFETIME_MS) {
                    if (adaptiveEventUuid == null) ids.distinct().forEach { id ->
                        GeofenceDiagnosticJournal.transition(context, profile, id, null, transition.name,
                            when { !prefs.enabled -> "GEOFENCE_DISABLED"; detected <= prefs.enabledSince -> "BEFORE_ENABLE"; else -> "STALE_OR_FUTURE_FIX" },
                            detected, received, if (arrivalEnteredAt == null) "NATIVE" else "ARRIVAL_FALLBACK",
                            sample?.accuracyM, processed = now)
                    }
                    return@withLock emptyMap()
                }
                if (arrivalEnteredAt != null && !arrivalVerificationIsDue(prefs, arrivalEnteredAt, now, arrivalState))
                    return@withLock emptyMap()
                if (arrivalEnteredAt != null && now - detected !in 0L..MAX_ARRIVAL_FIX_AGE_MS)
                    return@withLock emptyMap()
                val db = PersonalHubDatabase.get(context)
                val dao = db.placeDao()
                val adaptivePlaceId = adaptiveEventUuid?.let { ids.singleOrNull() ?: return@withLock emptyMap() }
                val automatic = prefs.automaticVisits
                val learning = GeofenceLearning(db)
                var automaticEvent: PlaceEventEntity? = null
                var automaticDuration: Long? = null
                var offer: PlaceGeofenceTransitionLogEntity? = null
                var name = ""
                var session: String? = null
                var previousName: String? = null
                var choiceIds = emptyList<String>()
                var cancel = false
                var cancelledPrompt: PlaceGeofenceTransitionLogEntity? = null
                var cancelReason = "SUPERSEDED"
                val outcomes = linkedMapOf<String, String>()
                val diagnosticPlaces = linkedMapOf<String, PlaceEntity>()
                val dwellMs = prefs.dwellMinutes * 60_000L
                val delayed = mutableMapOf<Pair<Long, ArrivalState>, MutableList<String>>()
                val results = db.withTransaction {
                    val active = CheckInPolicy.activeVisit(dao.listActiveVisitCandidates())
                    if (arrivalEnteredAt != null && (active?.eventUuid != arrivalState.activeEvent ||
                        (dao.latestVisitTime() ?: 0L) >= arrivalEnteredAt))
                        return@withTransaction emptyMap()
                    var pending = dao.pendingGeofencePrompt()
                    if (adaptivePlaceId != null) {
                        val id = adaptivePlaceId
                        if (!prefs.quickDepartureEnabled || active == null || active.eventUuid != adaptiveEventUuid ||
                            active.placeId != id || active.timestamp >= detected) return@withTransaction emptyMap()
                        val place = dao.getPlace(id) ?: return@withTransaction emptyMap()
                        val config = dao.activeGeofenceConfig(id)
                        if (place.archived || config?.enabled != true || !config.exitEnabled) return@withTransaction emptyMap()
                        val checkoutPending = pending?.placeUuid == id && pending.transition == CHECK_OUT_PENDING &&
                            now + pending.bucket in 0 until PROMPT_LIFETIME_MS
                        if (transition == PlaceGeofenceTransition.EXIT && (checkoutPending || !reliableExit(place, sample)))
                            return@withTransaction emptyMap()
                        if (transition == PlaceGeofenceTransition.ENTER &&
                            ((!checkoutPending && !(automatic && learning.exitHeld(active.sessionUuid))) ||
                                !reliableArrival(place, sample))) return@withTransaction emptyMap()
                    }
                    var firstEligible: PlaceEntity? = null
                    val eligibleArrivals = mutableListOf<PlaceEntity>()
                    var autoReason: String? = null
                    var overlapPreferred: String? = null
                    var overlapsPendingArrival = false
                    val results = linkedMapOf<String, PlaceGeofenceResult>()
                    val recordedSignals = hashSetOf<String>()
                    val orderedIds = ids.distinct().sorted()
                    val places = orderedIds.chunked(400).flatMap { dao.placesByUuids(it) }.associateBy { it.uuid }
                    diagnosticPlaces.putAll(places)
                    val configs = dao.enabledGeofenceConfigs().associateBy { it.placeUuid }
                    // A missed EXIT must not silence an independently verified, distant arrival.
                    val recoveryFrom = if (transition == PlaceGeofenceTransition.DWELL && active != null &&
                        active.timestamp < detected && configs[active.placeId]?.exitEnabled == true &&
                        !(automatic && learning.exitHeld(active.sessionUuid))) {
                        dao.getPlace(active.placeId)?.takeIf { !it.archived && reliableExit(it, sample) &&
                            (sample?.accuracyM ?: Double.POSITIVE_INFINITY) <= 100.0 }
                    } else null
                    for (id in orderedIds) {
                        val config = configs[id]
                        val place = places[id]
                        val entered = config?.lastEnterAt
                        results[id] = when {
                            config?.enabled != true || place == null || place.archived -> PlaceGeofenceResult.PlaceMissing
                            place.lat == null || place.lon == null || !OsmAndMapPlan.valid(place.lat!!, place.lon!!) ->
                                PlaceGeofenceResult.CoordinatesMissing
                            arrivalEnteredAt != null && (!config.awaitsArrivalAt(arrivalEnteredAt) ||
                                dao.lastGeofenceSignal(id) != PlaceGeofenceTransition.ENTER.name) ->
                                PlaceGeofenceResult.DuplicateTransition
                            arrivalEnteredAt != null && !GeofenceLearning.confident(place, sample) -> {
                                outcomes[id] = "ARRIVAL_VERIFICATION_OUTSIDE_OR_UNCERTAIN"
                                PlaceGeofenceResult.Success
                            }
                            // Unusable DWELL does not consume the ENTER token or invalidate a question.
                            // Reliable outside evidence still vetoes a pending arrival verification.
                            automatic && transition == PlaceGeofenceTransition.DWELL && sample != null &&
                                !GeofenceLearning.possible(place, sample) -> {
                                if (active == null && sample.accuracyM?.let { it in 0.001..100.0 } == true &&
                                    reliableExit(place, sample)) recordSignal(dao, config, transition, detected)
                                outcomes[id] = "DWELL_OUTSIDE_OR_INVALID_FIX"
                                PlaceGeofenceResult.Success
                            }
                            // A native DWELL can be delivered before the configured stay.
                            // Compare delivery with ENTER, since both can share one fix.
                            // Preserve ENTER for a fresh check and for a possible EXIT.
                            deferNativeDwell != null && transition == PlaceGeofenceTransition.DWELL &&
                                entered != null && entered > prefs.enabledSince && detected >= entered &&
                                config.awaitsArrivalAt(entered) && received - entered < dwellMs &&
                                dao.lastGeofenceSignal(id) == PlaceGeofenceTransition.ENTER.name -> {
                                val state = ArrivalState(automatic, active?.eventUuid)
                                delayed.getOrPut(entered to state) { mutableListOf() }.add(id)
                                outcomes[id] = "DWELL_BEFORE_THRESHOLD"
                                PlaceGeofenceResult.Success
                            }
                            !recordSignal(dao, config, transition, detected) -> PlaceGeofenceResult.DuplicateTransition
                            else -> {
                                recordedSignals += id
                                if (automatic && transition == PlaceGeofenceTransition.ENTER &&
                                    active?.placeId == id && GeofenceLearning.confident(place, sample)) {
                                    learning.reliableReentry(active.sessionUuid, detected)
                                }
                                val zoneSuppression = if (automatic && transition == PlaceGeofenceTransition.DWELL)
                                    learning.suppression(id, sample, detected, config.lastExitAt) else null
                                val heldExit = automatic && transition == PlaceGeofenceTransition.EXIT &&
                                    active?.placeId == id && learning.exitHeld(active.sessionUuid)
                                val canOffer = when (transition) {
                                    PlaceGeofenceTransition.DWELL -> config.enterEnabled && zoneSuppression == null && (active == null ||
                                        (recoveryFrom != null && id != recoveryFrom.uuid && reliableArrival(place, sample)))
                                    PlaceGeofenceTransition.EXIT -> config.exitEnabled && active?.placeId == id && reliableExit(place, sample) &&
                                        (!automatic || (!heldExit && active.timestamp < detected && now - detected <= 120_000L &&
                                            sample?.accuracyM?.let { it <= 100.0 } == true))
                                    PlaceGeofenceTransition.ENTER -> false
                                }
                                outcomes[id] = when {
                                    zoneSuppression != null -> zoneSuppression
                                    heldExit -> "AUTO_EXIT_UNDO_HOLD"
                                    canOffer && firstEligible == null -> "ELIGIBLE"
                                    canOffer -> "ANOTHER_CANDIDATE_SELECTED"
                                    transition == PlaceGeofenceTransition.ENTER -> "ENTER_WAITING_FOR_DWELL"
                                    transition == PlaceGeofenceTransition.EXIT && !config.exitEnabled -> "EXIT_RULE_DISABLED"
                                    transition == PlaceGeofenceTransition.EXIT && active?.placeId != id -> "EXIT_NO_ACTIVE_VISIT"
                                    transition == PlaceGeofenceTransition.EXIT -> "EXIT_UNCERTAIN_LOCATION"
                                    !config.enterEnabled -> "DWELL_RULE_DISABLED"
                                    else -> "DWELL_BLOCKED_ACTIVE_VISIT"
                                }
                                if (firstEligible == null && canOffer) firstEligible = place
                                if (canOffer && transition == PlaceGeofenceTransition.DWELL) eligibleArrivals += place
                                if (adaptiveEventUuid != null && transition == PlaceGeofenceTransition.EXIT && canOffer) {
                                    dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(
                                        placeUuid = id, transition = "EXIT_ADAPTIVE", bucket = -detected, createdAt = now))
                                }
                                if (transition == PlaceGeofenceTransition.DWELL && !canOffer) {
                                    val reason = zoneSuppression ?: if (!config.enterEnabled) "DWELL_BLOCKED_RULE" else "DWELL_BLOCKED_ACTIVE"
                                    dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(
                                        placeUuid = id, transition = reason, bucket = -detected, createdAt = now))
                                }
                                PlaceGeofenceResult.Success
                            }
                        }
                    }
                    if (firstEligible != null) {
                        if (automatic && transition == PlaceGeofenceTransition.EXIT) autoReason = "RELIABLE_EXIT"
                        if (transition == PlaceGeofenceTransition.DWELL && sample == null && eligibleArrivals.size > 1) {
                            choiceIds = eligibleArrivals.map { it.uuid }
                        }
                        if (transition == PlaceGeofenceTransition.DWELL && sample != null) {
                            // Include unregistered geometry, respecting the user's per-place opt-outs.
                            var correctedThisStay = false
                            val plausible = dao.listPlaces().filter { candidate ->
                                val config = configs[candidate.uuid]
                                if (config?.enterEnabled != true || candidate.uuid == active?.placeId ||
                                    (config.lastExitAt ?: 0L) >= detected ||
                                    !GeofenceLearning.possible(candidate, sample)) return@filter false
                                if (!automatic) return@filter true
                                val reason = learning.suppression(candidate.uuid, sample, detected, config.lastExitAt)
                                // An Undo must not let a delayed signal silently pick the runner-up.
                                if (reason == "RECENT_ZONE_CORRECTION") correctedThisStay = true
                                reason == null
                            }
                            val plausibleIds = plausible.mapTo(hashSetOf()) { it.uuid }
                            // Rank the whole overlap, including saved places outside the delivered batch.
                            // Only a current, eligible dwell can authorize a visit to the winner.
                            val preferred = if (plausibleIds.size > 1) learning.mostVisitedPlaceId(plausibleIds) else null
                            overlapPreferred = preferred
                            overlapsPendingArrival = pending?.placeUuid in plausibleIds
                            val chosenId = plausibleIds.singleOrNull() ?: preferred
                            val confident = eligibleArrivals.firstOrNull {
                                automatic && !correctedThisStay && it.uuid == chosenId && now - detected <= 120_000L &&
                                    GeofenceLearning.confident(it, sample)
                            }
                            if (confident != null) {
                                firstEligible = confident
                                autoReason = when {
                                    preferred != null -> "MOST_VISITED"
                                    else -> "UNAMBIGUOUS_DWELL"
                                }
                            } else {
                                // Do not guess from UUID order. Ask only for a remaining plausible
                                // candidate when the counts tie or evidence is insufficient.
                                firstEligible = GeofenceLearning.ambiguousCandidate(
                                    eligibleArrivals.filter { it.uuid in plausibleIds }, sample, preferred)
                                    // In confirmation-only mode the native DWELL may reuse the earlier
                                    // ENTER fix. Preserve a single valid signal, never auto-confirm it.
                                    ?: eligibleArrivals.singleOrNull()?.takeIf { !automatic && plausible.isEmpty() }
                                if (plausible.size > 1) {
                                    choiceIds = plausible.sortedWith(compareBy<PlaceEntity> { it.uuid != preferred }
                                        .thenBy { GeofenceLearning.importedPlaceholder(it) }
                                        .thenBy { GeofenceLearning.distance(it, sample) ?: Double.MAX_VALUE }
                                        .thenBy { it.nickname }.thenBy { it.uuid }).map { it.uuid }
                                }
                            }
                            // The diagnostic disposition must reflect the actual final choice,
                            // not the preliminary UUID ordering before overlap resolution.
                            val chosen = firstEligible
                            for (candidate in eligibleArrivals) {
                                outcomes[candidate.uuid] = when {
                                    chosen == null || candidate.uuid !in plausibleIds -> "DWELL_OUTSIDE_OR_INVALID_FIX"
                                    candidate.uuid == chosen.uuid -> "ELIGIBLE"
                                    GeofenceLearning.importedPlaceholder(candidate) && !GeofenceLearning.importedPlaceholder(chosen) ->
                                        "PLACEHOLDER_DEPRIORITIZED"
                                    else -> "ANOTHER_CANDIDATE_SELECTED"
                                }
                            }
                        }
                    }
                    val prior = pending
                    if (prior != null) {
                        fun canInvalidatePrompt(placeId: String): Boolean = when (results[placeId]) {
                            PlaceGeofenceResult.Success -> placeId in recordedSignals
                            // At the latest timestamp a contradictory boundary makes the offer unsafe.
                            PlaceGeofenceResult.DuplicateTransition -> configs[placeId]?.let { config ->
                                detected == maxOf(config.lastEnterAt ?: 0L, config.lastExitAt ?: 0L)
                            } == true
                            else -> false
                        }
                        val at = -prior.bucket
                        val arrivalPrompt = prior.transition == CHECK_IN_PENDING || prior.transition == SWITCH_PENDING
                        val oppositeBoundary = if (arrivalPrompt) transition == PlaceGeofenceTransition.EXIT
                            else transition != PlaceGeofenceTransition.EXIT
                        val crossed = detected >= at && oppositeBoundary && canInvalidatePrompt(prior.placeUuid)
                        val expired = at <= prefs.enabledSince || now - at >= PROMPT_LIFETIME_MS
                        val visitChanged = when (prior.transition) {
                            CHECK_IN_PENDING -> active != null
                            SWITCH_PENDING -> active == null || active.placeId == prior.placeUuid || active.timestamp >= at ||
                                (detected >= at && transition != PlaceGeofenceTransition.EXIT && canInvalidatePrompt(active.placeId))
                            else -> active?.placeId != prior.placeUuid
                        }
                        val betterEvidence = prior.transition == CHECK_OUT_PENDING && recoveryFrom?.uuid == prior.placeUuid &&
                            firstEligible != null && detected > at
                        val replacedByAutomatic = automatic && autoReason != null && firstEligible != null &&
                            (transition == PlaceGeofenceTransition.EXIT ||
                                (detected >= at && (prior.placeUuid == firstEligible?.uuid ||
                                    (arrivalPrompt && overlapsPendingArrival && overlapPreferred == firstEligible?.uuid) ||
                                    dao.getPlace(prior.placeUuid)?.let { reliableExit(it, sample) } == true)))
                        val betterNamedEvidence = automatic && arrivalPrompt && transition == PlaceGeofenceTransition.DWELL &&
                            detected >= at && sample != null && overlapPreferred != prior.placeUuid && firstEligible?.let {
                                it.uuid != prior.placeUuid && !GeofenceLearning.importedPlaceholder(it)
                            } == true && dao.getPlace(prior.placeUuid)?.let {
                                GeofenceLearning.importedPlaceholder(it) && GeofenceLearning.possible(it, sample)
                            } == true
                        if (crossed || expired || visitChanged || betterEvidence || replacedByAutomatic || betterNamedEvidence) {
                            dao.resolveGeofencePrompt(prior.id, "SUPERSEDED_" + prior.transition.removeSuffix("_PENDING"), now)
                            cancel = true
                            cancelledPrompt = prior
                            cancelReason = when {
                                now - at >= PROMPT_LIFETIME_MS -> "EXPIRED"
                                at <= prefs.enabledSince -> "SETTINGS_CHANGED"
                                crossed -> "OPPOSITE_BOUNDARY"
                                visitChanged -> "VISIT_CHANGED"
                                replacedByAutomatic -> "AUTOMATIC_VISIT"
                                betterNamedEvidence -> "BETTER_NAMED_CANDIDATE"
                                else -> "BETTER_EVIDENCE"
                            }
                            pending = null
                        }
                    }
                    val kind = when {
                        transition == PlaceGeofenceTransition.EXIT -> CHECK_OUT_PENDING
                        recoveryFrom != null -> SWITCH_PENDING
                        else -> CHECK_IN_PENDING
                    }
                    val place = firstEligible
                    val blocked = if (place == null) null else when {
                        pending != null -> "PROMPT_BLOCKED_PENDING"
                        (dao.latestVisitTime() ?: 0) >= detected -> "PROMPT_BLOCKED_HISTORY"
                        autoReason == null && (listOf(kind.removeSuffix("_PENDING")) +
                            if (kind == SWITCH_PENDING) listOf("CHECK_IN", "CHECK_OUT") else emptyList()).any { decision ->
                            val last = if (automatic) dao.lastGeofenceDecisionForPlace(place.uuid, "DECLINED_$decision")
                                else dao.lastGeofenceDecision("DECLINED_$decision")
                            last?.let { now - it < DECLINE_COOLDOWN_MS } == true
                        } -> "PROMPT_BLOCKED_COOLDOWN"
                        !PlaceGeofenceNotifier.available(context) -> "PROMPT_BLOCKED_NOTIFICATIONS"
                        else -> null
                    }
                    if (place != null && blocked != null) {
                        outcomes[place.uuid] = blocked
                        dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(
                            placeUuid = place.uuid, transition = blocked, bucket = -detected, createdAt = now))
                    }
                    if (place != null && blocked == null && autoReason != null && sample != null) {
                        val repository = PlaceRepository(context, db, dao)
                        val event = repository.recordAutomaticGeofenceVisit(place.uuid, transition, detected, sample, recoveryFrom?.uuid)
                        if (event != null) {
                            automaticEvent = event
                            automaticDuration = if (transition == PlaceGeofenceTransition.EXIT) active?.let { detected - it.timestamp } else null
                            name = place.nickname
                            outcomes[place.uuid] = if (transition == PlaceGeofenceTransition.EXIT) "AUTO_CHECK_OUT_$autoReason" else "AUTO_CHECK_IN_$autoReason"
                            dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(placeUuid = place.uuid,
                                transition = if (transition == PlaceGeofenceTransition.EXIT) "AUTO_CHECK_OUT" else "AUTO_CHECK_IN",
                                bucket = -detected, createdAt = now))
                            if (recoveryFrom != null) dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(
                                placeUuid = recoveryFrom.uuid, transition = "AUTO_CHECK_OUT_RECOVERY", bucket = -detected, createdAt = now))
                        } else outcomes[place.uuid] = "AUTO_REJECTED_HISTORY"
                    } else if (place != null && blocked == null) {
                        val row = PlaceGeofenceTransitionLogEntity(placeUuid = place.uuid, transition = kind, bucket = -detected, createdAt = now)
                        val key = dao.insertGeofenceTransitionLog(row)
                        if (key > 0) {
                            offer = row.copy(id = key)
                            outcomes[place.uuid] = "PROMPT_CREATED_" + kind.removeSuffix("_PENDING")
                            name = place.nickname
                            session = active?.eventUuid
                            if (kind == SWITCH_PENDING) previousName = recoveryFrom?.nickname
                        }
                    }
                    results
                }
                cancelledPrompt?.let { prior -> GeofenceDiagnosticJournal.cancelled(context, profile, prior, cancelReason, now) }
                if (cancel) PlaceGeofenceNotifier.cancel(context, null)
                automaticEvent?.let { event ->
                    // Single visit notification; a new checkout replaces the preceding arrival.
                    PlaceGeofenceNotifier.cancel(context, "AUTOMATIC_VISIT")
                    if (profile == DatabaseProfiles.activeProfileId(context)) {
                        PlaceGeofenceNotifier.showAutomatic(context, event, name, profile,
                            prefs.notificationMinutes * 60_000L, automaticDuration)
                        if (PlaceGeofenceRegistrar.coverage.value?.let { it.eligible > it.monitored } == true)
                            requestRestore(context)
                    }
                }
                offer?.let { row ->
                    val choice = if (choiceIds.isEmpty()) null else GeofenceChoice(
                        choiceIds, sample, profile, session, row.placeUuid, row.id, detected)
                    if (profile != DatabaseProfiles.activeProfileId(context) ||
                        !PlaceGeofenceNotifier.show(context, row, name, profile, session,
                            PROMPT_LIFETIME_MS - (now - detected), previousName, choice)) {
                        dao.resolveGeofencePrompt(row.id, "UNDELIVERED_" + row.transition.removeSuffix("_PENDING"), now)
                    }
                }
                for ((id, result) in results) {
                    val place = diagnosticPlaces[id]
                    val distance = if (sample != null && place?.lat != null && place.lon != null &&
                        GeoSearch.validCoordinates(sample.latitude, sample.longitude) && GeoSearch.validCoordinates(place.lat!!, place.lon!!))
                        GeoSearch.distanceMeters(sample.latitude, sample.longitude, place.lat!!, place.lon!!) else null
                    val outcome = outcomes[id] ?: when (result) {
                        PlaceGeofenceResult.PlaceMissing -> "PLACE_MISSING_OR_DISABLED"
                        PlaceGeofenceResult.CoordinatesMissing -> "COORDINATES_MISSING"
                        PlaceGeofenceResult.DuplicateTransition -> "DUPLICATE_OR_OUT_OF_ORDER"
                        else -> "NOT_ELIGIBLE"
                    }
                    GeofenceDiagnosticJournal.transition(context, profile, id, place?.nickname, transition.name,
                        outcome, detected, received, when {
                            arrivalEnteredAt != null -> "ARRIVAL_FALLBACK"
                            adaptiveEventUuid != null -> "ADAPTIVE"
                            else -> "NATIVE"
                        }, sample?.accuracyM, distance, processed = now)
                }
                for ((key, candidates) in delayed) {
                    val (entered, state) = key
                    deferNativeDwell?.invoke(candidates, entered, entered + dwellMs, state)
                }
                results
            }

        private fun reliableExit(place: PlaceEntity, sample: LocationSample?): Boolean {
            val accuracy = sample?.accuracyM?.takeIf { it.isFinite() && it > 0 } ?: return false
            if (!GeoSearch.validCoordinates(sample.latitude, sample.longitude)) return false
            val lat = place.lat ?: return false
            val lon = place.lon ?: return false
            if (!OsmAndMapPlan.valid(lat, lon)) return false
            val distance = GeoSearch.distanceMeters(sample.latitude, sample.longitude, lat, lon)
            return distance > CheckInPolicy.effectiveRadiusM(place) + accuracy
        }

        private fun reliableArrival(place: PlaceEntity, sample: LocationSample?): Boolean {
            val accuracy = sample?.accuracyM?.takeIf { it.isFinite() && it > 0 } ?: return false
            if (!GeoSearch.validCoordinates(sample.latitude, sample.longitude)) return false
            val lat = place.lat ?: return false
            val lon = place.lon ?: return false
            if (!OsmAndMapPlan.valid(lat, lon)) return false
            return GeoSearch.distanceMeters(sample.latitude, sample.longitude, lat, lon) + accuracy <= CheckInPolicy.effectiveRadiusM(place)
        }

        private suspend fun recordSignal(dao: PlaceDao, config: PlaceGeofenceConfigEntity, transition: PlaceGeofenceTransition, at: Long): Boolean {
            val last = maxOf(config.lastEnterAt ?: 0, config.lastExitAt ?: 0)
            if (at < last) return false
            // A second EXIT fix can be the first whose accuracy clears the boundary.
            val previous = if (transition != PlaceGeofenceTransition.EXIT && at - last < 120_000L) {
                dao.lastGeofenceSignal(config.placeUuid)
            } else null
            // DWELL is a separate platform decision and may carry the same position timestamp as ENTER.
            val dwellSharesEnterFix = transition == PlaceGeofenceTransition.DWELL &&
                previous == PlaceGeofenceTransition.ENTER.name && config.lastEnterAt == at && config.lastExitAt != at
            if (at == last && !dwellSharesEnterFix) return false
            if (previous == transition.name) return false
            val inserted = dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(
                placeUuid = config.placeUuid, transition = transition.name, bucket = -at, createdAt = at))
            if (inserted <= 0) return false
            if (transition == PlaceGeofenceTransition.EXIT) dao.markGeofenceExit(config.placeUuid, at)
            else dao.markGeofenceEnter(config.placeUuid, at)
            return true
        }

        internal suspend fun answer(context: Context, intent: Intent, now: Long) = DatabaseMutationCoordinator.mutex.withLock {
            val parts = intent.data?.pathSegments ?: return@withLock
            if (intent.action != ACTION_ANSWER || parts.size != 5 || !isForActiveProfile(context, intent) ||
                parts[0] != DatabaseProfiles.activeProfileId(context)) return@withLock
            val yes = parts[4].toBooleanStrictOrNull() ?: return@withLock
            val db = PersonalHubDatabase.get(context)
            val dao = db.placeDao()
            var disposition = "STALE_OR_MISSING_PROMPT"
            val resolved = try { db.withTransaction {
                val prompt = dao.pendingGeofencePrompt() ?: return@withTransaction false
                if (prompt.id != parts[2].toLongOrNull() || prompt.placeUuid != parts[1] ||
                    prompt.bucket != parts[3].toLongOrNull()) return@withTransaction false
                val at = -prompt.bucket
                val prefs = GeofencePreferences(context)
                val repository = PlaceRepository(context, db, dao)
                val active = repository.activeVisitEvent()
                val arrival = prompt.transition == CHECK_IN_PENDING
                val switching = prompt.transition == SWITCH_PENDING
                val config = dao.activeGeofenceConfig(prompt.placeUuid)
                val fromConfig = if (switching && active != null) dao.activeGeofenceConfig(active.placeId) else null
                val valid = prefs.enabled && at > prefs.enabledSince && now - at in 0 until PROMPT_LIFETIME_MS &&
                    config?.enabled == true && dao.getPlace(prompt.placeUuid)?.archived == false &&
                    when {
                        arrival -> config.enterEnabled && active == null && (config.lastExitAt ?: 0) < at
                        switching -> config.enterEnabled && active != null && active.placeId != prompt.placeUuid &&
                            active.eventUuid == intent.getStringExtra("session") && active.timestamp < at &&
                            fromConfig?.enabled == true && fromConfig.exitEnabled &&
                            (fromConfig.lastEnterAt ?: 0) < at && (config.lastExitAt ?: 0) < at &&
                            dao.getPlace(active.placeId)?.archived == false
                        else -> config.exitEnabled && active?.placeId == prompt.placeUuid && active.eventUuid == intent.getStringExtra("session") &&
                            (config.lastEnterAt ?: 0) < at
                    }
                val status = when {
                    !valid || (dao.latestVisitTime() ?: 0) >= at -> "SUPERSEDED_"
                    !yes -> "DECLINED_"
                    switching -> {
                        repository.recordRecoveredGeofenceSwitch(requireNotNull(active).placeId, prompt.placeUuid, at)
                        "CONFIRMED_"
                    }
                    repository.recordGeofenceVisit(prompt.placeUuid,
                        if (arrival) PlaceGeofenceTransition.DWELL else PlaceGeofenceTransition.EXIT, at) == HistoryMutationResult.Success -> "CONFIRMED_"
                    else -> "SUPERSEDED_"
                }
                disposition = status + prompt.transition.removeSuffix("_PENDING")
                dao.resolveGeofencePrompt(prompt.id, disposition, now) == 1
            } } catch (rejected: CheckInRejected) {
                disposition = "SUPERSEDED_SWITCH"
                // The transaction rolled back both visits. Invalidate only the exact answered prompt.
                val prompt = dao.pendingGeofencePrompt()
                prompt != null && prompt.id == parts[2].toLongOrNull() && prompt.placeUuid == parts[1] &&
                    prompt.bucket == parts[3].toLongOrNull() && dao.resolveGeofencePrompt(prompt.id, "SUPERSEDED_SWITCH", now) == 1
            }
            val id = parts[2].toLongOrNull()
            val bucket = parts[3].toLongOrNull()
            if (id != null && bucket != null) {
                val applied = resolved && (disposition.startsWith("CONFIRMED_") || disposition.startsWith("DECLINED_"))
                val key = GeofenceDiagnosticJournal.promptKey(parts[1], id, bucket)
                GeofenceDiagnosticJournal.notification(context, parts[0], key, "RESPONSE", now,
                    JSONObject().put("answer", if (yes) "YES" else "NO").put("applied", applied).put("outcome", disposition))
                if (resolved && !applied) GeofenceDiagnosticJournal.notification(context, parts[0], key, "CANCELLED", now,
                    JSONObject().put("reason", disposition))
            }
            if (resolved) {
                PlaceGeofenceNotifier.cancel(context, null)
                if (disposition.startsWith("CONFIRMED_")) PlaceGeofenceNotifier.cancelAutomatic(context, "VISIT_CHANGED")
            }
        }
    }
}

class PlaceGeofenceArrivalWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (BuildConfig.PLAY_DISTRIBUTION) return@withContext Result.success()
        val profile = inputData.getString(PlaceGeofenceRegistrar.PROFILE_ID) ?: return@withContext Result.failure()
        val ids = inputData.getStringArray("places") ?: return@withContext Result.failure()
        val enteredAt = inputData.getLong("entered_at", 0L)
        PlaceGeofenceReceiver.verifyArrival(applicationContext, ids.toList(), profile, enteredAt,
            FusedLocationCapsule(applicationContext)::freshPreciseLocation,
            state = ArrivalState(inputData.getBoolean("expected_automatic", true), inputData.getString("expected_visit")))
        Result.success()
    }
}

class PlaceGeofenceRestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        if (!DatabaseStartupGate.status(app).ready) return@withContext Result.failure()
        val db = PersonalHubDatabase.get(app)
        val dao = db.placeDao()
        val profile = DatabaseProfiles.activeProfileId(app)
        PlaceRepository(app, db, dao).reconcileObsoleteGeofenceQuestion()
        val result = PlaceGeofenceRegistrar(app, dao).reconcileForWorker(
            refreshAnchor = inputData.getBoolean(PlaceGeofenceReceiver.REFRESH_ANCHOR, false),
        )
        if (result == PlaceGeofenceResult.Success || result == PlaceGeofenceResult.CapacityExceeded) {
            PlaceGeofenceRegistrar.checkArrivalFromCoverage(app, profile)
        }
        // WorkManager bounds exponential backoff; do not abandon an enabled geofence after
        // three transient service failures. No second periodic worker or location polling.
        when {
            shouldRetryGeofenceRegistration(result, GeofencePreferences(app).enabled) -> Result.retry()
            result == PlaceGeofenceResult.RegistrationFailed -> Result.failure()
            else -> Result.success()
        }
    }
}
