package com.gernalix.luoghi.capsules.geofence

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.withTransaction
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.capsules.places.PlaceEditConflict
import com.gernalix.luoghi.capsules.places.PlaceEditRejected
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.checkin.CheckInRejected
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceTransitionLogEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.location.PublicPlace
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Immutable notification payload. The IDs and fix never appear in an exported deep link. */
internal data class GeofenceChoice(
    val ids: List<String>,
    val sample: LocationSample?,
    val profile: String,
    val session: String?,
    val anchor: String,
    val rowId: Long,
    val at: Long,
) {
    enum class Result { CHOSEN, NONE, STALE }
    private data class Decision(val result: Result, val target: String? = null)
    private data class Option(val place: PlaceEntity, val venue: PublicPlace? = null)

    fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, GeofenceChoiceActivity::class.java).apply {
            data = Uri.Builder().scheme("places").authority("geofence-choice")
                .appendPath(profile).appendPath(rowId.toString()).appendPath(at.toString()).build()
            putExtra("session", session)
            putExtra("anchor", anchor)
            putStringArrayListExtra("places", ArrayList(ids))
            sample?.let {
                putExtra("latitude", it.latitude)
                putExtra("longitude", it.longitude)
                it.accuracyM?.let { value -> putExtra("accuracy", value) }
            }
        }
        return PendingIntent.getActivity(context, 0, intent, HubNotificationPlatform.pendingIntentFlags())
    }

    private suspend fun current(context: Context, dao: PlaceDao, now: Long): PlaceGeofenceTransitionLogEntity? {
        if (profile != DatabaseProfiles.activeProfileId(context)) return null
        val prefs = GeofencePreferences(context)
        if (!prefs.enabled || at <= prefs.enabledSince || now - at !in 0 until PROMPT_LIFETIME_MS) return null
        val prompt = dao.pendingGeofencePrompt()?.takeIf { it.id == rowId && it.bucket == -at && it.placeUuid == anchor }
            ?: return null
        if (PublicPlaceGeofences.inactiveAnchor(context, dao, anchor)) return null
        if ((dao.latestVisitTime() ?: 0L) >= at) return null
        val active = CheckInPolicy.activeVisit(dao.listActiveVisitCandidates())
        when (prompt.transition) {
            CHECK_IN_PENDING -> if (active != null || session != null) return null
            SWITCH_PENDING -> {
                if (active == null || active.eventUuid != session || active.timestamp >= at) return null
                val from = dao.activeGeofenceConfig(active.placeId) ?: return null
                if (!from.enabled || !from.exitEnabled || (from.lastEnterAt ?: 0L) >= at ||
                    dao.getPlace(active.placeId)?.archived != false) return null
            }
            else -> return null
        }
        return prompt
    }

    private suspend fun options(context: Context, dao: PlaceDao): List<Option> {
        val catalog = if (sample != null && ids.any { it.startsWith("osm:") })
            PublicPlaceGeofences.forArrival(context, dao, sample).associateBy { it.id } else emptyMap()
        val saved = ids.filterNot { it.startsWith("osm:") }.chunked(400)
            .flatMap { dao.placesByUuids(it) }.associateBy { it.uuid }
        val configs = dao.enabledGeofenceConfigs().associateBy { it.placeUuid }
        val edges = if (sample != null) PublicPlaceGeofences.savedEdges(context, dao, sample, saved.values.toList())
            else emptyMap()
        return ids.mapNotNull { id ->
            val venue = catalog[id]
            if (venue != null) return@mapNotNull Option(PublicPlaceGeofences.asCandidate(venue), venue)
            val place = saved[id] ?: return@mapNotNull null
            val config = configs[id] ?: return@mapNotNull null
            if (place.archived || !config.enterEnabled || (config.lastExitAt ?: 0L) >= at ||
                (sample != null && (!GeofenceLearning.possible(place, sample) ||
                    (edges[id] ?: 0.0) > (sample.accuracyM ?: 0.0)))) return@mapNotNull null
            Option(place)
        }
    }

    suspend fun candidates(context: Context, now: Long): List<PlaceEntity> =
        DatabaseMutationCoordinator.mutex.withLock {
            if (profile != DatabaseProfiles.activeProfileId(context)) return@withLock emptyList()
            val db = PersonalHubDatabase.get(context)
            db.withTransaction {
                val dao = db.placeDao()
                if (current(context, dao, now) == null) emptyList() else options(context, dao).map { it.place }
            }
        }

    suspend fun choose(context: Context, selected: String?, now: Long): Result =
        decide(context, selected, null, now).result

    /** Keep the original prompt alive in the editor. Saving creates both records, or neither. */
    suspend fun saveAndCheckIn(context: Context, draft: PlaceMutation, now: Long): String {
        require(draft.uuid == null && draft.nickname.isNotBlank())
        return decide(context, null, draft, now).target ?: throw PlaceEditRejected(PlaceEditConflict.Changed)
    }

    private suspend fun decide(context: Context, selected: String?, draft: PlaceMutation?, now: Long): Decision =
        DatabaseMutationCoordinator.mutex.withLock {
            val stale = Decision(Result.STALE)
            if (profile != DatabaseProfiles.activeProfileId(context) ||
                (selected != null && selected !in ids)) return@withLock stale
            val db = PersonalHubDatabase.get(context)
            val dao = db.placeDao()
            val decision = db.withTransaction {
                val prompt = current(context, dao, now) ?: return@withTransaction stale
                val candidates = options(context, dao)
                if (candidates.isEmpty()) return@withTransaction stale
                val kind = prompt.transition.removeSuffix("_PENDING")
                if (draft == null && selected == null) {
                    // A second callback from another fence in this group must not ask again.
                    for (id in ids) if (id != anchor) dao.insertGeofenceTransitionLog(
                        PlaceGeofenceTransitionLogEntity(placeUuid = id, transition = "DECLINED_$kind",
                            bucket = -at, createdAt = now))
                    check(dao.resolveGeofencePrompt(rowId, "DECLINED_$kind", now) == 1)
                    return@withTransaction Decision(Result.NONE)
                }
                val repo = PlaceRepository(context, db, dao)
                val target = if (draft != null) {
                    repo.createForGeofenceVisit(draft, sample)
                } else {
                    val option = candidates.singleOrNull { it.place.uuid == selected } ?: return@withTransaction stale
                    option.venue?.let { repo.materializePublicPlace(it) } ?: option.place.uuid
                }
                if (prompt.transition == SWITCH_PENDING) {
                    val from = requireNotNull(repo.activeVisitEvent())
                    check(from.placeId != target)
                    repo.recordRecoveredGeofenceSwitch(from.placeId, target, at, sample)
                } else {
                    val visit = repo.recordGeofenceVisit(target, PlaceGeofenceTransition.DWELL, at, sample)
                    if (visit is HistoryMutationResult.Failure) throw CheckInRejected(visit.error)
                }
                check(dao.resolveGeofencePrompt(rowId, "CONFIRMED_$kind", now) == 1)
                Decision(Result.CHOSEN, target)
            }
            if (decision.result != Result.STALE) {
                GeofenceDiagnosticJournal.notification(context, profile,
                    GeofenceDiagnosticJournal.promptKey(anchor, rowId, -at), "RESPONSE", now,
                    JSONObject().put("answer", if (decision.result == Result.CHOSEN) "YES" else "NO")
                        .put("choice", if (draft != null) "ADD" else decision.result.name)
                        .put("applied", true).put("selected", decision.target))
                PlaceGeofenceNotifier.cancel(context, null)
                if (decision.result == Result.CHOSEN) {
                    PlaceGeofenceNotifier.cancelAutomatic(context, "VISIT_CHANGED")
                    PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
                }
            }
            decision
        }

    companion object {
        fun read(intent: Intent): GeofenceChoice? {
            val data = intent.data ?: return null
            val parts = data.pathSegments
            if (data.scheme != "places" || data.authority != "geofence-choice" || parts.size != 3) return null
            val at = parts[2].toLongOrNull() ?: return null
            val row = parts[1].toLongOrNull() ?: return null
            val ids = intent.getStringArrayListExtra("places")?.distinct()?.takeIf { it.isNotEmpty() } ?: return null
            val anchor = intent.getStringExtra("anchor")?.takeIf { it in ids } ?: return null
            val sample = if (intent.hasExtra("latitude")) {
                val lat = intent.getDoubleExtra("latitude", Double.NaN)
                val lon = intent.getDoubleExtra("longitude", Double.NaN)
                if (!GeoSearch.validCoordinates(lat, lon)) return null
                LocationSample(lat, lon, intent.getDoubleExtra("accuracy", Double.NaN).takeIf { it.isFinite() }, at)
            } else null
            return GeofenceChoice(ids, sample, parts[0], intent.getStringExtra("session"), anchor, row, at)
        }
    }
}
