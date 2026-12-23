package com.gernalix.luoghi.data

import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagEntity
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.gernalix.personalhub.contracts.database.PlaceReferenceReader
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.capsules.geofence.PublicPlaceGeofences
import com.gernalix.luoghi.capsules.geometadata.PlaceGeoMetadataWorker
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.checkin.HistorySessionAnomaly
import com.gernalix.luoghi.capsules.checkin.HistorySessionCalculator
import com.gernalix.luoghi.capsules.checkin.HistoryValidationError
import com.gernalix.luoghi.capsules.checkin.CheckInAttemptOutcomes
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.checkin.CheckInRejected
import com.gernalix.luoghi.capsules.checkin.PlaceEventTypes
import com.gernalix.luoghi.capsules.checkin.PlaceHistorySession
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.geofence.GeofenceLearning
import com.gernalix.luoghi.capsules.geofence.GeofenceDiagnosticJournal
import com.gernalix.luoghi.capsules.geofence.AUTOMATIC_VISIT_SOURCE
import com.gernalix.luoghi.capsules.geofence.GEOFENCE_UNDO_SOURCE
import com.gernalix.luoghi.capsules.geofence.automaticEventFingerprint
import com.gernalix.personalhub.core.database.DatabaseProfiles
import kotlinx.coroutines.NonCancellable
import com.gernalix.luoghi.capsules.geofence.CHECK_IN_PENDING
import com.gernalix.luoghi.capsules.geofence.CHECK_OUT_PENDING
import com.gernalix.luoghi.capsules.geofence.SWITCH_PENDING
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceNotifier
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceTransition
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.capsules.places.PlaceEditBaseline
import com.gernalix.luoghi.capsules.places.PlaceEditConflict
import com.gernalix.luoghi.capsules.places.PlaceEditRejected
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.gernalix.luoghi.capsules.places.PlaceAutoTags
import com.gernalix.luoghi.capsules.places.SavedPlaceRadius
import com.gernalix.personalhub.core.location.PublicPlace
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.Locale

sealed interface PlaceDeleteResult {
    data object Deleted : PlaceDeleteResult
    data object ArchivedBecauseReferenced : PlaceDeleteResult
    data object NotFound : PlaceDeleteResult
}

class PlaceRepository(
    private val context: Context,
    private val database: PersonalHubDatabase = PersonalHubDatabase.get(context),
    private val dao: PlaceDao = database.placeDao(),
    private val placeReferences: PlaceReferenceReader = database,
) {
    val places: Flow<List<PlaceEntity>> = dao.observePlaces()
    internal val collectionSnapshot = dao.observePlaceCollections().distinctUntilChanged().map { it.collectionSnapshot() }
    internal val classificationInputs get() = dao.observeClassificationInputs()
    val geoMetadata: Flow<List<PlaceGeoMetadataEntity>> = dao.observeGeoMetadata()
    internal val canonicalAliases = dao.observeCanonicalPlaceAliases()

    suspend fun placesNeedingGeoMetadata(limit: Int): List<PlaceEntity> =
        dao.placesNeedingGeoMetadata(limit)

    /** A name by itself is never enough to select a branch for reverse lookup. */
    internal suspend fun localMetadata(place: PlaceEntity): PlaceGeoMetadataEntity? {
        val lat = place.lat ?: return null
        val lon = place.lon ?: return null
        if (lat !in 55.50..56.00 || lon !in 12.1..12.85) return null
        val aliases = dao.aliasesForPlace(place.uuid)
            .filter { it.appScope == null || it.appScope == "Google Timeline" }.map { it.alias }
        return PublicPlaceCatalog.get(context).matchingVenue(place, aliases)?.snapshot(place)
    }

    /** Discard outdated coordinates and remote responses that lost a race with local recognition. */
    suspend fun saveGeoMetadataIfUnchanged(metadata: PlaceGeoMetadataEntity) {
        val refresh = DatabaseMutationCoordinator.mutex.withLock {
            database.withTransaction {
                val current = dao.getPlace(metadata.placeUuid) ?: return@withTransaction false
                if (current.lat != metadata.latitudeSnapshot || current.lon != metadata.longitudeSnapshot)
                    return@withTransaction false
                if (metadata.source != PUBLIC_METADATA_SOURCE &&
                    dao.catalogSnapshots(listOf(current.uuid)).any {
                        it.latitudeSnapshot == current.lat && it.longitudeSnapshot == current.lon
                    }) return@withTransaction false
                dao.upsertGeoMetadata(metadata)
                PlaceTagAutomation(database).run {
                    assign(current, metadata.rawJson)
                    flush()
                }
                val sizes = PlaceRadiusState(database)
                val resize = sizes.adjust(dao, current, SavedPlaceRadius.suggested(current.nickname, metadata.rawJson))
                sizes.flush()
                resize
            }
        }
        if (refresh) PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
    }

    /** Re-evaluate imports and pre-existing records in short batches, away from the UI thread. */
    internal suspend fun backfillAutoTags() = withContext(Dispatchers.IO) {
        val places = dao.listAllPlacesForBackup()
        if (places.isEmpty()) return@withContext
        val metadata = dao.observeGeoMetadata().first().associateBy { it.placeUuid }
        val catalog = PublicPlaceCatalog.get(context)
        val recurring = PlaceAutoTags.recurringTags(catalog.places, places.map { it.nickname })
        val aliases = dao.listAliasesForBackup()
            .filter { it.appScope == null || it.appScope == "Google Timeline" }
            .groupBy({ it.placeUuid }, { it.alias })
        val ledger = PlaceTagAutomation(database)
        val radii = PlaceRadiusState(database)
        var refresh = false
        data class PendingEnrichment(
            val place: PlaceEntity, val raw: String?, val match: PublicPlace?,
            val details: PlaceGeoMetadataEntity?, val radius: Int?,
        )
        val pending = places.mapNotNull { place ->
            val lat = place.lat
            val lon = place.lon
            val cached = metadata[place.uuid]?.takeIf { it.latitudeSnapshot == lat && it.longitudeSnapshot == lon }
            val raw = cached?.rawJson
            val match = catalog.matchingVenue(place, aliases[place.uuid].orEmpty())
            val details = if (match != null && (cached == null || cached.status == "NO_MATCH" ||
                    cached.source == PUBLIC_METADATA_SOURCE)) match.snapshot(place).takeIf { it.rawJson != raw }
                else null
            val tags = PlaceAutoTags.fromSaved(place.nickname, raw, match, recurring)
            val suggested = SavedPlaceRadius.suggested(place.nickname, raw, match, tags)
            val resize = suggested != null && suggested.toDouble() != place.radiusM && radii.automatic(place)
            if (resize || ledger.needs(place.uuid, tags) || details != null)
                PendingEnrichment(place, raw, match, details, suggested) else null
        }
        for (batch in pending.chunked(32)) {
            DatabaseMutationCoordinator.mutex.withLock {
                database.withTransaction {
                    val updates = PlaceTagAutomation(database)
                    val sizes = PlaceRadiusState(database)
                    for ((place, raw, match, details, radius) in batch) {
                        if (dao.getPlace(place.uuid) != place) continue
                        if (details != null) dao.upsertGeoMetadata(details)
                        updates.assign(place, raw, match, recurring)
                        if (sizes.adjust(dao, place, radius)) refresh = true
                    }
                    updates.flush()
                    sizes.flush()
                }
            }
        }
        if (refresh) PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
    }

    /** The chooser owns the mutation mutex and includes the visit in this transaction. */
    internal suspend fun createForGeofenceVisit(draft: PlaceMutation, fix: LocationSample?): String {
        require(draft.uuid == null && draft.nickname.isNotBlank())
        val located = if (draft.lat == null || draft.lon == null) draft.copy(lat = fix?.latitude, lon = fix?.longitude)
            else draft
        val selected = located.publicPlaceId?.let { PublicPlaceCatalog.get(context).find(it) }
            ?.takeIf { it.latitude == located.lat && it.longitude == located.lon }
        return persistPlace(located, venue = selected)
    }

    /** Called inside the geofence transaction only after dwell or an explicit choice. */
    internal suspend fun materializePublicPlace(venue: PublicPlace): String {
        require(venue.isVenue)
        return persistPlace(PlaceMutation(
            uuid = null, nickname = venue.title, address = venue.address,
            lat = venue.latitude, lon = venue.longitude, radiusM = venue.fenceRadius, notes = null,
            sourceApp = "OpenStreetMap", publicPlaceId = venue.id, explicitRadius = false,
        ), venue = venue)
    }

    internal suspend fun insideMappedPlaces(places: List<PlaceEntity>, location: LocationSample): List<PlaceEntity> {
        val active = places.filterNot { it.archived }
        val possible = active.filter { GeofenceLearning.possible(it, location) }
        val distances = PublicPlaceGeofences.savedEdges(context, dao, location, possible)
        val tolerance = (location.accuracyM ?: 0.0).coerceIn(0.0, 50.0)
        return if (distances.isEmpty()) active else active.filter { (distances[it.uuid] ?: 0.0) <= tolerance }
    }

    private val sharedTags = SharedTagEngine(database)
    val placeTags: Flow<List<HubTagEntity>> = sharedTags.observe(HubTagNamespaces.PLACES)
    val placeTagAssignments = sharedTags.observeAssignments(HubTagNamespaces.PLACES)
    val events: Flow<List<PlaceEventEntity>> = dao.observeEvents()
    val recentCheckInAttempts: Flow<List<CheckInAttemptDiagnostic>> = dao.observeRecentCheckInAttemptDiagnostics(8)
    val geofenceConfigs: Flow<List<PlaceGeofenceConfigEntity>> = dao.observeGeofenceConfigs()
    val globalStatsState: Flow<GlobalStatsStateEntity?> = dao.observeGlobalStatsState()
    val latestUndoableHistoryAction: Flow<HistoryActionEntity?> = dao.observeLatestUndoableAction()
    val latestRedoableHistoryAction: Flow<HistoryActionEntity?> = dao.observeLatestRedoableAction()

    suspend fun listPlaceTags(): List<HubTagEntity> = sharedTags.search(HubTagNamespaces.PLACES, "", 500)

    suspend fun tagsForPlace(placeUuid: String): List<HubTagEntity> = sharedTags.tags(HubEntityRef("places", "place", placeUuid))

    suspend fun setPlaceTags(placeUuid: String, names: Collection<String>) {
        DatabaseMutationCoordinator.mutex.withLock {
            database.withTransaction { replacePlaceTagNames(placeUuid, names) }
        }
    }

    private suspend fun replacePlaceTagNames(placeUuid: String, names: Collection<String>) {
        val target = HubEntityRef("places", "place", placeUuid)
        val assigned = sharedTags.tags(target).groupBy { SharedTagEngine.normalize(it.name) }
        val desiredIds = buildList {
            for (name in names.map(String::trim).filter(String::isNotEmpty).distinctBy(SharedTagEngine::normalize)) {
                val current = assigned[SharedTagEngine.normalize(name)]
                if (!current.isNullOrEmpty()) {
                    // Keep the actual assigned identities, including global tags with the same name.
                    addAll(current.map { it.id })
                } else {
                    val tag = sharedTags.getOrCreate(HubTagNamespaces.PLACES, name)
                    if (tag.archived) sharedTags.archive(tag.id, false)
                    add(tag.id)
                }
            }
        }
        sharedTags.replace(target, HubTagNamespaces.PLACES, desiredIds)
    }

    suspend fun bulkAddPlaceTags(placeUuids: Collection<String>, tagIds: Collection<String>) {
        sharedTags.bulkAdd(placeUuids.distinct().map { HubEntityRef("places", "place", it) }, tagIds.distinct())
    }

    suspend fun bulkRemovePlaceTags(placeUuids: Collection<String>, tagIds: Collection<String>) {
        sharedTags.bulkRemove(placeUuids.distinct().map { HubEntityRef("places", "place", it) }, tagIds.distinct())
    }

    suspend fun savePlace(
        uuid: String?,
        nickname: String,
        address: String?,
        lat: Double?,
        lon: Double?,
        radiusM: Double?,
        notes: String?,
        sourceApp: String?,
        photoUri: String? = null,
        tagNames: Collection<String>? = null,
    ): String {
        val mutation = PlaceMutation(
            uuid = uuid,
            nickname = nickname,
            address = address,
            lat = lat,
            lon = lon,
            radiusM = radiusM,
            notes = notes,
            photoUri = photoUri,
            sourceApp = sourceApp.orEmpty(),
            tagNames = tagNames?.toSet(),
        )
        return savePlace(mutation)
    }

    internal suspend fun savePlace(mutation: PlaceMutation, baseline: PlaceEditBaseline? = null): String {
        val venue = mutation.publicPlaceId?.takeIf { mutation.uuid == null }?.let {
            PublicPlaceCatalog.get(context).find(it)
        }?.takeIf { it.latitude == mutation.lat && it.longitude == mutation.lon }
        val (uuid, refreshGeofences) = DatabaseMutationCoordinator.mutex.withLock {
            database.withTransaction {
                val previous = mutation.uuid?.let { dao.getPlace(it) }
                val saved = persistPlace(mutation, baseline, venue)
                val geometryChanged = previous == null || !previous.archived &&
                    (previous.lat != mutation.lat || previous.lon != mutation.lon || previous.radiusM != mutation.radiusM)
                val hasGeofence = geometryChanged && dao.geofenceConfig(saved)?.let { config ->
                    config.enabled && (config.enterEnabled || config.exitEnabled)
                } == true
                saved to hasGeofence
            }
        }
        if (refreshGeofences) PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
        if (venue == null) enqueueGeoMetadata(mutation.lat, mutation.lon)
        return uuid
    }

    internal suspend fun savePlaceWithCheckIn(
        mutation: PlaceMutation,
        location: LocationSample,
        attemptId: String?,
    ): String {
        val placeUuid = mutateVisit(learnManualArrival = true) {
            val uuid = persistPlace(mutation)
            persistImmediateCheckIn(uuid, location)
            if (attemptId != null) finishCheckInAttempt(
                attemptId = attemptId,
                outcome = CheckInAttemptOutcomes.SUCCESS,
                stage = "NEW_PLACE_CHECKED_IN",
                selectedPlaceId = uuid,
                matchedPlaceId = uuid,
            )
            uuid
        }
        PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
        enqueueGeoMetadata(mutation.lat, mutation.lon)
        return placeUuid
    }

    private suspend fun persistPlace(
        mutation: PlaceMutation, baseline: PlaceEditBaseline? = null, venue: PublicPlace? = null,
    ): String {
        val now = System.currentTimeMillis()
        val existing = mutation.uuid?.takeIf { it.isNotBlank() }?.let { dao.getPlace(it) }
        if (baseline != null) {
            if (existing == null) throw PlaceEditRejected(PlaceEditConflict.Missing)
            // A visit can update its first check-in and timestamp without changing the place form.
            val comparable = existing.copy(updatedAt = baseline.place.updatedAt,
                firstCheckInAtPlace = baseline.place.firstCheckInAtPlace)
            if (comparable != baseline.place) throw PlaceEditRejected(PlaceEditConflict.Changed)
            if (mutation.tagNames != null && tagsForPlace(existing.uuid).associate { it.id to it.name } != baseline.tagNamesById) {
                throw PlaceEditRejected(PlaceEditConflict.Changed)
            }
        }
        if (existing == null && PlaceIdentity.candidates(
                mutation.nickname, mutation.address, mutation.lat, mutation.lon,
                dao.listPlaces(), dao.listAliasesForBackup(),
            ).isNotEmpty()
        ) throw PlaceEditRejected(PlaceEditConflict.Duplicate)
        if (venue != null && PublicPlaceGeofences.unclaimed(dao, listOf(venue)).isEmpty()) {
            throw PlaceEditRejected(PlaceEditConflict.Duplicate)
        }
        val uuid = existing?.uuid ?: venue?.savedUuid ?: mutation.uuid?.takeIf { isValidUuid(it) } ?: UUID.randomUUID().toString()
        val radius = if (existing == null && !mutation.explicitRadius) {
            SavedPlaceRadius.suggested(mutation.nickname, match = venue)?.toDouble() ?: mutation.radiusM
        } else mutation.radiusM
        if (mutation.explicitRadius || (existing == null && radius != null && radius != CheckInPolicy.DEFAULT_RADIUS_M)) {
            PlaceRadiusState(database).run {
                mark(uuid, radius.takeUnless { mutation.explicitRadius })
                flush()
            }
        }
        dao.upsertPlace(
            PlaceEntity(
                uuid = uuid,
                nickname = mutation.nickname.trim(),
                address = mutation.address.cleanNullable(),
                lat = mutation.lat,
                lon = mutation.lon,
                radiusM = radius,
                notes = mutation.notes.cleanNullable(),
                photoUri = mutation.photoUri.cleanNullable(),
                sourceApp = mutation.sourceApp.cleanNullable(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
                archived = existing?.archived ?: false,
                firstCheckInAtPlace = existing?.firstCheckInAtPlace,
            ),
        )
        if (existing == null && !BuildConfig.PLAY_DISTRIBUTION) {
            dao.insertMissingGeofenceDefaults(now, uuid)
        }
        mutation.tagNames?.let { replacePlaceTagNames(uuid, it) }
        if (existing == null) {
            val place = requireNotNull(dao.getPlace(uuid))
            if (venue != null) dao.upsertGeoMetadata(venue.snapshot(place))
            PlaceTagAutomation(database).run {
                assign(place, match = venue)
                flush()
            }
        }
        return uuid
    }

    private fun enqueueGeoMetadata(lat: Double?, lon: Double?) {
        if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
            try {
                PlaceGeoMetadataWorker.enqueue(context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Luoghi", "Place saved but could not schedule reverse geocoding (${error.javaClass.simpleName})")
            }
        }
    }

    suspend fun beginCheckInAttempt(source: String = "Luoghi"): CheckInAttemptEntity {
        val attempt = CheckInAttemptEntity(source = source)
        dao.upsertCheckInAttempt(attempt)
        return attempt
    }

    suspend fun updateCheckInAttemptLocation(attemptId: String, location: LocationSample) {
        val current = dao.checkInAttempt(attemptId) ?: return
        dao.upsertCheckInAttempt(
            current.copy(
                stage = "LOCATION_CAPTURED",
                lat = location.latitude,
                lon = location.longitude,
                accuracyM = location.accuracyM,
            )
        )
    }

    suspend fun markCheckInAttemptStage(
        attemptId: String,
        stage: String,
        outcome: String = CheckInAttemptOutcomes.IN_PROGRESS,
        errorCode: String? = null,
        errorMessage: String? = null,
    ) {
        val current = dao.checkInAttempt(attemptId) ?: return
        dao.upsertCheckInAttempt(
            current.copy(
                stage = stage,
                outcome = outcome,
                errorCode = errorCode.cleanNullable(),
                errorMessage = sanitizeAttemptError(errorMessage).cleanNullable(),
            )
        )
    }

    suspend fun replaceCheckInAttemptCandidates(
        attemptId: String,
        candidates: List<CheckInAttemptCandidateEntity>,
    ) {
        database.withTransaction {
            dao.deleteCheckInAttemptCandidates(attemptId)
            if (candidates.isNotEmpty()) dao.insertCheckInAttemptCandidates(candidates)
        }
    }

    suspend fun checkInAttemptCandidates(attemptId: String): List<CheckInAttemptCandidateEntity> =
        dao.checkInAttemptCandidates(attemptId)

    suspend fun finishCheckInAttempt(
        attemptId: String,
        outcome: String,
        stage: String,
        selectedPlaceId: String? = null,
        matchedPlaceId: String? = null,
        errorCode: String? = null,
        errorMessage: String? = null,
    ) {
        val current = dao.checkInAttempt(attemptId) ?: return
        dao.upsertCheckInAttempt(
            current.copy(
                finishedAt = System.currentTimeMillis(),
                stage = stage,
                outcome = outcome,
                selectedPlaceId = selectedPlaceId ?: current.selectedPlaceId,
                matchedPlaceId = matchedPlaceId ?: current.matchedPlaceId,
                errorCode = errorCode.cleanNullable(),
                errorMessage = sanitizeAttemptError(errorMessage).cleanNullable(),
            )
        )
    }

    suspend fun recoverInterruptedCheckInAttempts(): Int {
        val stale = dao.inProgressCheckInAttempts()
        stale.forEach { attempt ->
            val priorErrorCode = attempt.errorCode?.takeIf { it.isNotBlank() }
            val interruptedStage = when {
                attempt.stage.startsWith("AMBIGUOUS") -> "AMBIGUOUS_INTERRUPTED"
                attempt.stage.startsWith("NO_MATCH") -> "NO_MATCH_INTERRUPTED"
                else -> "RECOVERY"
            }
            val interruptedMessage = when (priorErrorCode) {
                "AMBIGUOUS_MATCH" -> "Ambiguous check-in interrupted before place selection"
                "NO_MATCH" -> "No-match check-in interrupted before completion"
                else -> "Attempt interrupted before completion"
            }
            dao.upsertCheckInAttempt(
                attempt.copy(
                    finishedAt = attempt.finishedAt ?: System.currentTimeMillis(),
                    stage = interruptedStage,
                    outcome = CheckInAttemptOutcomes.INTERRUPTED,
                    errorCode = priorErrorCode ?: "PROCESS_INTERRUPTED",
                    errorMessage = interruptedMessage,
                )
            )
        }
        return stale.size
    }

    suspend fun deletePlace(uuid: String): PlaceDeleteResult {
        val result = DatabaseMutationCoordinator.mutex.withLock {
            database.withTransaction {
                val place = dao.getPlace(uuid) ?: return@withTransaction PlaceDeleteResult.NotFound
                if (placeReferences.referenceCount(uuid) > 0 || dao.linksForPlace(uuid).isNotEmpty()) {
                    dao.setPlaceArchived(uuid, archived = true, updatedAt = System.currentTimeMillis())
                    PlaceDeleteResult.ArchivedBecauseReferenced
                } else if (dao.deletePlaceByUuid(place.uuid) > 0) {
                    PlaceTagAutomation(database).run { forget(place.uuid); flush() }
                    PlaceRadiusState(database).run { forget(place.uuid); flush() }
                    PlaceDeleteResult.Deleted
                } else {
                    PlaceDeleteResult.NotFound
                }
            }
        }
        if (result == PlaceDeleteResult.Deleted) {
            com.gernalix.personalhub.core.hubcontext.HubContextRuntime.canonicalDeletedIfInitialized(
                com.gernalix.personalhub.contracts.database.HubEntityRef("places", "place", uuid),
            )
        }
        if (result != PlaceDeleteResult.NotFound) PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
        return result
    }

    suspend fun archivePlace(uuid: String, archived: Boolean = true): Int =
        changeCollection(uuid, if (archived) PlaceCollection.ARCHIVE else PlaceCollection.SAVED)

    suspend fun changeCollection(uuid: String, destination: PlaceCollection): Int {
        val changed = DatabaseMutationCoordinator.mutex.withLock {
            database.withTransaction {
                if (dao.getPlace(uuid) == null) return@withTransaction 0
                dao.setPlaceInactive(uuid, destination != PlaceCollection.SAVED)
                dao.putPlaceCollection(uuid, destination.encode())
                if (destination == PlaceCollection.SAVED && !BuildConfig.PLAY_DISTRIBUTION) {
                    dao.insertMissingGeofenceDefaults(System.currentTimeMillis(), uuid)
                }
                1
            }
        }
        if (changed > 0) {
            reconcileObsoleteGeofenceQuestion()
            PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
        }
        return changed
    }

    suspend fun saveGeofenceConfig(config: PlaceGeofenceConfigEntity): Long {
        return DatabaseMutationCoordinator.mutex.withLock {
            val now = System.currentTimeMillis()
            var withdrawn: PlaceGeofenceTransitionLogEntity? = null
            val saved = database.withTransaction {
                if (dao.getPlace(config.placeUuid)?.archived != false) return@withTransaction -1L
                val existing = dao.geofenceConfig(config.placeUuid)
                val pending = dao.pendingGeofencePrompt()
                if (pending?.placeUuid == config.placeUuid && (!config.enabled ||
                        ((pending.transition == CHECK_IN_PENDING || pending.transition == SWITCH_PENDING) && !config.enterEnabled) ||
                        (pending.transition == CHECK_OUT_PENDING && !config.exitEnabled))) {
                    if (dao.resolveGeofencePrompt(pending.id, "RULE_DISABLED", now) == 1) withdrawn = pending
                }
                // Record the user's individual choice atomically with the rule. Old disabled
                // rows without this marker do not prove an explicit opt-out.
                if (config.enabled) dao.clearGeofenceOptOut(config.placeUuid)
                else dao.insertGeofenceTransitionLog(
                    PlaceGeofenceTransitionLogEntity(placeUuid = config.placeUuid, transition = "USER_OPT_OUT", bucket = 0, createdAt = now)
                )
                dao.upsertGeofenceConfig(
                    if (existing == null) config.copy(createdAt = now, updatedAt = now)
                    else config.copy(
                        id = existing.id,
                        lastEnterAt = existing.lastEnterAt,
                        lastExitAt = existing.lastExitAt,
                        createdAt = existing.createdAt,
                        updatedAt = now,
                    )
                )
            }
            withdrawn?.let { prompt ->
                com.gernalix.luoghi.capsules.geofence.GeofenceDiagnosticJournal.cancelled(context,
                    com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context), prompt, "RULE_DISABLED", now)
                PlaceGeofenceNotifier.cancel(context, null)
            }
            saved
        }
    }

    private suspend fun <T> mutateVisit(learnManualArrival: Boolean = false, mutation: suspend () -> T): T =
        DatabaseMutationCoordinator.mutex.withLock {
            val profile = DatabaseProfiles.activeProfileId(context)
            val now = System.currentTimeMillis()
            var changed = false
            var withdrawn: PlaceGeofenceTransitionLogEntity? = null
            val result = database.withTransaction {
                val before = activeVisitEvent()
                val value = mutation()
                val after = activeVisitEvent()
                changed = before != after
                if (changed) {
                    dao.pendingGeofencePrompt()?.let { prompt ->
                        if (dao.resolveGeofencePrompt(prompt.id, "SUPERSEDED_" + prompt.transition.removeSuffix("_PENDING"), now) == 1) {
                            withdrawn = prompt
                        }
                    }
                    if (learnManualArrival && after != null && before?.eventUuid != after.eventUuid) {
                        GeofenceLearning(database).manualArrival(after.placeId, GeofenceLearning.sample(after))
                    }
                }
                value
            }
            if (changed) withContext(NonCancellable) {
                withdrawn?.let { GeofenceDiagnosticJournal.cancelled(context, profile, it, "MANUAL_VISIT_CHANGED", now) }
                PlaceGeofenceNotifier.cancel(context, if (withdrawn == null) "MANUAL_VISIT_CHANGED" else null)
                PlaceGeofenceNotifier.cancelAutomatic(context, "MANUAL_VISIT_CHANGED")
            }
            result
        }

    internal suspend fun reconcileObsoleteGeofenceQuestion() = DatabaseMutationCoordinator.mutex.withLock {
        val profile = DatabaseProfiles.activeProfileId(context)
        val now = System.currentTimeMillis()
        PlaceGeofenceNotifier.cancelInactiveAutomatic(context, dao)
        val withdrawn = database.withTransaction {
            val prompt = dao.pendingGeofencePrompt() ?: return@withTransaction null
            val active = activeVisitEvent()
            val inactive = PublicPlaceGeofences.inactiveAnchor(context, dao, prompt.placeUuid) ||
                (prompt.transition == SWITCH_PENDING && active != null && dao.getPlace(active.placeId)?.archived != false)
            val obsolete = inactive || when (prompt.transition) {
                CHECK_IN_PENDING -> active != null
                SWITCH_PENDING -> active == null || active.placeId == prompt.placeUuid || active.timestamp >= -prompt.bucket
                CHECK_OUT_PENDING -> active?.placeId != prompt.placeUuid || active.timestamp >= -prompt.bucket
                else -> false
            }
            prompt.takeIf { obsolete && dao.resolveGeofencePrompt(prompt.id,
                "SUPERSEDED_" + prompt.transition.removeSuffix("_PENDING"), now) == 1 }
        }
        withdrawn?.let {
            GeofenceDiagnosticJournal.cancelled(context, profile, it, "VISIT_CHANGED_ON_RESTORE", now)
            PlaceGeofenceNotifier.cancel(context, null)
        }
    }

    suspend fun recordPlaceEvent(
        placeUuid: String,
        eventType: String,
        location: LocationSample?,
        source: String = "Luoghi",
        notes: String? = null,
        timestamp: Long = System.currentTimeMillis(),
        geofencePlaceUuids: Collection<String> = emptyList(),
    ): Long = recordPlaceEventEntity(
        event = PlaceEventEntity(
            placeId = placeUuid,
            eventType = eventType,
            timestamp = timestamp,
            lat = location?.latitude,
            lon = location?.longitude,
            accuracyM = location?.accuracyM,
            source = source,
            notes = notes.cleanNullable(),
        ),
        mutationSource = "place_events.${eventType.lowercase()}",
        geofencePlaceUuids = geofencePlaceUuids,
    )

    suspend fun recordPlaceEventEntity(
        event: PlaceEventEntity,
        mutationSource: String = "place_events.${event.eventType.lowercase()}",
        geofencePlaceUuids: Collection<String> = emptyList(),
    ): Long = mutateVisit(learnManualArrival = event.eventType == PlaceEventTypes.CHECK_IN &&
        event.source in setOf("Luoghi", "Luoghi manual")) {
        persistPlaceEvent(event, geofencePlaceUuids)
    }

    internal suspend fun recordImmediateCheckIn(
        placeUuid: String,
        location: LocationSample,
        source: String,
        geofencePlaceUuids: Collection<String>,
    ): Long = mutateVisit(learnManualArrival = true) {
        persistImmediateCheckIn(placeUuid, location, source, geofencePlaceUuids)
    }.also { refreshLimitedGeofences() }

    private fun refreshLimitedGeofences() {
        PlaceGeofenceRegistrar.coverage.value?.let {
            if (it.eligible > it.monitored) PlaceGeofenceReceiver.requestRestore(context)
        }
    }

    private suspend fun persistImmediateCheckIn(
        placeUuid: String,
        location: LocationSample,
        source: String = "Luoghi",
        geofencePlaceUuids: Collection<String> = emptyList(),
    ): Long {
        val event = PlaceEventEntity(
            placeId = placeUuid,
            eventType = PlaceEventTypes.CHECK_IN,
            lat = location.latitude,
            lon = location.longitude,
            accuracyM = location.accuracyM,
            source = source,
        )
        validateNewEvents(listOf(event))?.let { throw CheckInRejected(it) }
        return persistPlaceEvent(event, geofencePlaceUuids)
    }

    internal suspend fun activeVisitEvent(): PlaceEventEntity? = CheckInPolicy.activeVisit(dao.listActiveVisitCandidates())

    internal suspend fun hasActiveVisit(): Boolean = activeVisitEvent() != null

    internal suspend fun recordActiveVisitCheckout(checkInEventId: Long, location: LocationSample?): Long? =
        mutateVisit {
            val active = activeVisitEvent()?.takeIf { it.id == checkInEventId }
                ?: return@mutateVisit null
            val now = System.currentTimeMillis()
            persistVisitCheckout(active, maxOf(now, active.timestamp + 1), location, "Luoghi", notes = null, now = now)
        }.also { if (it != null) refreshLimitedGeofences() }

    private suspend fun persistPlaceEvent(
        event: PlaceEventEntity,
        geofencePlaceUuids: Collection<String> = emptyList(),
    ): Long {
        val normalized = normalizedEventForInsert(event)
        val candidateIds = (listOf(normalized.placeId) + geofencePlaceUuids).distinct()
        if (normalized.eventType == PlaceEventTypes.CHECK_IN && candidateIds.size > 1) {
            // Typed visit -> place links retain the original disambiguation cohort.
            // They are committed with the chosen visit, never inferred from later GPS.
            candidateIds.forEach { candidateId ->
                require(dao.getPlace(candidateId) != null) { "Check-in candidate is no longer available" }
                dao.insertLink(PlaceLinkEntity(
                    placeUuid = candidateId,
                    ownerApp = VISIT_GEOFENCE_OWNER,
                    ownerType = VISIT_GEOFENCE_LINK_TYPE,
                    ownerId = normalized.sessionUuid,
                    createdAt = normalized.timestamp,
                    updatedAt = normalized.timestamp,
                ))
            }
        }
        val id = dao.insertEvent(normalized)
        val saved = normalized.copy(id = id)
        dao.recalculateStatsBaselines()
        dao.insertAuditLog(
            HistoryAuditLogEntity(
                action = AUDIT_EVENT_CREATED,
                entityType = ENTITY_EVENT,
                entityId = saved.eventUuid,
                sessionUuid = saved.sessionUuid,
                afterJson = eventJson(saved).toString(),
                source = saved.source,
            )
        )
        return id
    }

    /** Includes the chosen place first, followed by its original persisted candidates. */
    suspend fun geofencePlacesForEvent(eventId: Long): List<String> {
        val event = dao.getEvent(eventId) ?: return emptyList()
        return geofencePlacesForSession(event.placeId, event.sessionUuid)
    }

    suspend fun geofencePlacesForActiveVisit(placeUuid: String): List<String> {
        val active = activeVisitEvent()?.takeIf { it.placeId == placeUuid }
        return if (active == null) listOf(placeUuid) else geofencePlacesForSession(placeUuid, active.sessionUuid)
    }

    private suspend fun geofencePlacesForSession(placeUuid: String, sessionUuid: String): List<String> =
        (listOf(placeUuid) + dao.linksForOwner(VISIT_GEOFENCE_OWNER, VISIT_GEOFENCE_LINK_TYPE, sessionUuid)
            .map { it.placeUuid }).distinct()

    suspend fun recordManualCheckIn(
        placeUuid: String,
        timestamp: Long = System.currentTimeMillis(),
        location: LocationSample? = null,
        source: String = "Luoghi manual",
        notes: String? = null,
    ): HistoryMutationResult =
        recordCanonicalVisit(
            placeUuid = placeUuid,
            checkInAt = timestamp,
            checkOutAt = null,
            checkInLocation = location,
            checkOutLocation = null,
            source = source,
            notes = notes,
        ).also { if (it == HistoryMutationResult.Success) refreshLimitedGeofences() }

    suspend fun recordManualVisit(
        placeUuid: String,
        checkInAt: Long,
        checkOutAt: Long?,
        source: String = "Luoghi manual",
        notes: String? = null,
    ): HistoryMutationResult =
        recordCanonicalVisit(
            placeUuid = placeUuid,
            checkInAt = checkInAt,
            checkOutAt = checkOutAt,
            checkInLocation = null,
            checkOutLocation = null,
            source = source,
            notes = notes,
        )

    suspend fun closeCanonicalVisit(
        placeUuid: String,
        timestamp: Long = System.currentTimeMillis(),
        location: LocationSample? = null,
        source: String = "Luoghi manual",
        notes: String? = null,
    ): HistoryMutationResult {
        return mutateVisit { persistCanonicalCheckout(placeUuid, timestamp, location, source, notes) }
    }

    private suspend fun persistCanonicalCheckout(
        placeUuid: String,
        timestamp: Long,
        location: LocationSample?,
        source: String,
        notes: String?,
    ): HistoryMutationResult {
        val active = activeVisitEvent()
            ?.takeIf { it.placeId == placeUuid }
            ?: return HistoryMutationResult.Failure(HistoryValidationError.SESSION_NOT_FOUND)
        return try {
            persistVisitCheckout(active, timestamp, location, source, notes)
            HistoryMutationResult.Success
        } catch (rejected: CheckInRejected) {
            HistoryMutationResult.Failure(rejected.reason)
        }
    }

    private suspend fun persistVisitCheckout(
        active: PlaceEventEntity,
        timestamp: Long,
        location: LocationSample?,
        source: String,
        notes: String?,
        now: Long = System.currentTimeMillis(),
    ): Long {
        if (timestamp <= active.timestamp) {
            throw CheckInRejected(HistoryValidationError.CHECKOUT_BEFORE_CHECKIN)
        }
        val checkout = PlaceEventEntity(
            sessionUuid = active.sessionUuid,
            placeId = active.placeId,
            eventType = PlaceEventTypes.CHECK_OUT,
            timestamp = timestamp,
            lat = location?.latitude,
            lon = location?.longitude,
            accuracyM = location?.accuracyM,
            source = source,
            notes = notes.cleanNullable(),
        )
        // Closing a keyed visit at or before now can only shorten its existing interval.
        // A future timestamp or an unkeyed event can change which intervals overlap.
        if (active.sessionUuid.isBlank() || timestamp > now) {
            val events = dao.listEvents()
            val existing = HistorySessionCalculator.groupedSessions(events)
            // SQLite gives the inserted row an ID after existing rows with this timestamp.
            val pendingCheckout = checkout.copy(id = Long.MAX_VALUE)
            val proposed = HistorySessionCalculator.groupedSessions(events + pendingCheckout)
            if (proposed.none { it.checkIn == active && it.checkOut == pendingCheckout }) {
                throw CheckInRejected(HistoryValidationError.OVERLAP)
            }
            validateHistoryChange(existing, proposed, now)?.let { throw CheckInRejected(it) }
        }
        return persistPlaceEvent(checkout)
    }

    /** The receiver owns the mutation mutex and Room transaction for this write. */
    internal suspend fun recordGeofenceVisit(
        placeUuid: String,
        transition: PlaceGeofenceTransition,
        timestamp: Long,
        fix: LocationSample? = null,
    ): HistoryMutationResult = if (dao.getPlace(placeUuid)?.archived != false) {
        HistoryMutationResult.Failure(HistoryValidationError.EVENT_NOT_FOUND)
    } else when (transition) {
        PlaceGeofenceTransition.ENTER -> HistoryMutationResult.Failure(HistoryValidationError.INVALID_TIMESTAMP)
        PlaceGeofenceTransition.DWELL ->
            persistCanonicalVisit(placeUuid, timestamp, null, fix, null, "Luoghi geofence", null)
        PlaceGeofenceTransition.EXIT ->
            persistCanonicalCheckout(placeUuid, timestamp, null, "Luoghi geofence", null)
    }

    /** Receiver-only, within its existing mutation transaction. */
    internal suspend fun recordAutomaticGeofenceVisit(placeUuid: String, transition: PlaceGeofenceTransition,
        at: Long, location: LocationSample, recoveryFrom: String? = null): PlaceEventEntity? {
        if (dao.getPlace(placeUuid)?.archived != false ||
            (recoveryFrom != null && dao.getPlace(recoveryFrom)?.archived != false)) return null
        val active = activeVisitEvent()
        if (transition == PlaceGeofenceTransition.EXIT) {
            if (active == null || active.placeId != placeUuid || at <= active.timestamp) return null
            val id = try { persistVisitCheckout(active, at, location, AUTOMATIC_VISIT_SOURCE, notes = null) }
                catch (_: CheckInRejected) { return null }
            return dao.getEvent(id)
        }
        if (transition != PlaceGeofenceTransition.DWELL) return null
        if (recoveryFrom != null) {
            if (active == null || active.placeId != recoveryFrom || active.placeId == placeUuid || at <= active.timestamp) return null
            // Independent, reliable outside evidence closes A at the observed time, never an invented departure.
            persistVisitCheckout(active, at, location, AUTOMATIC_VISIT_SOURCE,
                "Departure time unknown; ended at the detection of another saved place.")
        } else if (active != null) return null
        val result = persistCanonicalVisit(placeUuid, at, null, location, null, AUTOMATIC_VISIT_SOURCE, null)
        if (result is HistoryMutationResult.Failure) {
            if (recoveryFrom != null) throw CheckInRejected(result.error) // rollback both writes
            return null
        }
        return activeVisitEvent()?.takeIf { it.placeId == placeUuid && it.timestamp == at && it.source == AUTOMATIC_VISIT_SOURCE }
            ?: error("Committed automatic arrival not found")
    }

    /** Undo only the exact automatic event, while it is still the latest valid visit state.
     * An already closed arrival, changed event, or later visit cannot be removed by a stale action.
     */
    internal suspend fun undoAutomaticGeofenceEvent(eventUuid: String, fingerprint: String, now: Long): Boolean {
        val event = dao.getEventByUuid(eventUuid) ?: return false
        if (dao.getPlace(event.placeId)?.archived != false || automaticEventFingerprint(event) != fingerprint ||
            dao.hasGeofenceCorrectionAction(eventUuid, GEOFENCE_UNDO_SOURCE) ||
            !canCorrectAutomaticEvent(event, now)) return false
        val arrival = event.eventType == PlaceEventTypes.CHECK_IN
        val learning = GeofenceLearning(database)
        if (arrival) learning.cancelledArrival(event, now, dao.geofenceConfig(event.placeId)?.lastExitAt)
        else learning.holdExit(event.sessionUuid, event.placeId, now)
        val action = HistoryActionEntity(actionType = ACTION_EVENT_DELETE, entityId = event.eventUuid,
            sessionUuid = event.sessionUuid, beforeJson = eventJson(event).toString(), source = GEOFENCE_UNDO_SOURCE,
            reason = if (arrival) "Automatic check-in corrected" else "Automatic check-out corrected")
        if (dao.deleteEventByUuid(eventUuid) != 1) error("Automatic event changed during Undo")
        dao.insertHistoryAction(action)
        dao.insertAuditLog(HistoryAuditLogEntity(actionUuid = action.actionUuid, action = AUDIT_EVENT_DELETED,
            entityType = ENTITY_EVENT, entityId = event.eventUuid, sessionUuid = event.sessionUuid,
            beforeJson = action.beforeJson, source = GEOFENCE_UNDO_SOURCE, reason = action.reason))
        dao.recalculateStatsBaselines()
        return true
    }

    private suspend fun canCorrectAutomaticEvent(event: PlaceEventEntity, now: Long): Boolean {
        if (event.source != AUTOMATIC_VISIT_SOURCE || event.timestamp > now || event.sessionUuid.isBlank()) return false
        val events = dao.listEvents()
        if (events.any { it.id != event.id && (it.timestamp > event.timestamp ||
                    (it.timestamp == event.timestamp && it.id > event.id)) }) return false
        val active = activeVisitEvent()
        val session = dao.eventsForSession(event.sessionUuid)
        if (event.eventType == PlaceEventTypes.CHECK_IN) {
            return active?.eventUuid == event.eventUuid && session.size == 1
        }
        if (event.eventType != PlaceEventTypes.CHECK_OUT || active != null || session.size != 2 ||
            session.first().eventType != PlaceEventTypes.CHECK_IN || session.last().eventUuid != event.eventUuid) return false
        val existing = HistorySessionCalculator.groupedSessions(events)
        val proposed = HistorySessionCalculator.groupedSessions(events.filterNot { it.eventUuid == event.eventUuid })
        return validateHistoryChange(existing, proposed, now) == null
    }

    /** Called only inside the receiver's mutex and Room transaction. Failure rolls back both writes. */
    internal suspend fun recordRecoveredGeofenceSwitch(from: String, to: String, at: Long, fix: LocationSample? = null) {
        if (dao.getPlace(from)?.archived != false || dao.getPlace(to)?.archived != false) {
            throw CheckInRejected(HistoryValidationError.EVENT_NOT_FOUND)
        }
        fun requireSuccess(result: HistoryMutationResult) {
            if (result is HistoryMutationResult.Failure) throw CheckInRejected(result.error)
        }
        requireSuccess(persistCanonicalCheckout(from, at, null, "Luoghi geofence",
            "Departure time unknown; ended at the confirmed detection of another saved place."))
        requireSuccess(persistCanonicalVisit(to, at, null, fix, null, "Luoghi geofence", null))
    }

    private suspend fun recordCanonicalVisit(
        placeUuid: String,
        checkInAt: Long,
        checkOutAt: Long?,
        checkInLocation: LocationSample?,
        checkOutLocation: LocationSample?,
        source: String,
        notes: String?,
    ): HistoryMutationResult {
        return mutateVisit(learnManualArrival = checkOutAt == null && source in setOf("Luoghi", "Luoghi manual")) {
            persistCanonicalVisit(placeUuid, checkInAt, checkOutAt, checkInLocation, checkOutLocation, source, notes)
        }
    }

    private suspend fun persistCanonicalVisit(
        placeUuid: String,
        checkInAt: Long,
        checkOutAt: Long?,
        checkInLocation: LocationSample?,
        checkOutLocation: LocationSample?,
        source: String,
        notes: String?,
    ): HistoryMutationResult {
        if (checkInAt <= 0L) return HistoryMutationResult.Failure(HistoryValidationError.INVALID_TIMESTAMP)
        if (checkOutAt != null && checkOutAt <= checkInAt) {
            return HistoryMutationResult.Failure(HistoryValidationError.CHECKOUT_BEFORE_CHECKIN)
        }
        dao.getPlace(placeUuid)
            ?: return HistoryMutationResult.Failure(HistoryValidationError.EVENT_NOT_FOUND)
        val sessionUuid = UUID.randomUUID().toString()
        val checkIn = PlaceEventEntity(
            sessionUuid = sessionUuid,
            placeId = placeUuid,
            eventType = PlaceEventTypes.CHECK_IN,
            timestamp = checkInAt,
            lat = checkInLocation?.latitude,
            lon = checkInLocation?.longitude,
            accuracyM = checkInLocation?.accuracyM,
            source = source,
            notes = notes.cleanNullable(),
        )
        val newEvents = buildList {
            add(checkIn)
            if (checkOutAt != null) {
                add(
                    PlaceEventEntity(
                        sessionUuid = sessionUuid,
                        placeId = placeUuid,
                        eventType = PlaceEventTypes.CHECK_OUT,
                        timestamp = checkOutAt,
                        lat = checkOutLocation?.latitude,
                        lon = checkOutLocation?.longitude,
                        accuracyM = checkOutLocation?.accuracyM,
                        source = source,
                        notes = notes.cleanNullable(),
                    )
                )
            }
        }
        validateNewEvents(newEvents)?.let { return HistoryMutationResult.Failure(it) }
        val saved = newEvents.map { event ->
            val id = dao.insertEvent(event)
            event.copy(id = id)
        }
        dao.recalculateStatsBaselines()
        saved.forEach { event ->
            dao.insertAuditLog(
                HistoryAuditLogEntity(
                    action = AUDIT_EVENT_CREATED,
                    entityType = ENTITY_EVENT,
                    entityId = event.eventUuid,
                    sessionUuid = event.sessionUuid,
                    afterJson = eventJson(event).toString(),
                    source = event.source,
                )
            )
        }
        return HistoryMutationResult.Success
    }

    private suspend fun validateNewEvents(newEvents: List<PlaceEventEntity>): HistoryValidationError? {
        val existing = dao.listEvents()
        val now = System.currentTimeMillis()
        val existingSessions = HistorySessionCalculator.groupedSessions(existing)
        val newCheckIn = newEvents.first { it.eventType == PlaceEventTypes.CHECK_IN }
        val newCheckOut = newEvents.firstOrNull { it.eventType == PlaceEventTypes.CHECK_OUT }
        val duplicate = existingSessions.any { session ->
            session.placeId == newCheckIn.placeId &&
                session.startMs == newCheckIn.timestamp &&
                session.endMs == newCheckOut?.timestamp
        }
        if (duplicate) return HistoryValidationError.DUPLICATE
        val candidateSessions = HistorySessionCalculator.groupedSessions(existing + newEvents)
        return validateHistoryChange(existingSessions, candidateSessions, now)
    }

    suspend fun editHistoryEvent(
        eventId: Long,
        newTimestamp: Long,
        notes: String?,
        reason: String? = null,
        source: String = "Luoghi",
    ): HistoryMutationResult {
        if (newTimestamp <= 0L) return HistoryMutationResult.Failure(HistoryValidationError.INVALID_TIMESTAMP)
        return mutateVisit {
                val before = dao.getEvent(eventId)
                ?: return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.EVENT_NOT_FOUND)
                val after = before.copy(
                timestamp = newTimestamp,
                notes = notes.cleanNullable(),
            )
                validateEventReplacement(before, after)?.let { error ->
                    return@mutateVisit HistoryMutationResult.Failure(error)
                }
                dao.updateEvent(after)
                val action = HistoryActionEntity(
                actionType = ACTION_EVENT_UPDATE,
                entityId = before.eventUuid,
                sessionUuid = before.sessionUuid,
                beforeJson = eventJson(before).toString(),
                afterJson = eventJson(after).toString(),
                source = source,
                reason = reason.cleanNullable(),
            )
                dao.insertHistoryAction(action)
                dao.insertAuditLog(
                HistoryAuditLogEntity(
                    actionUuid = action.actionUuid,
                    action = AUDIT_EVENT_MODIFIED,
                    entityType = ENTITY_EVENT,
                    entityId = before.eventUuid,
                    sessionUuid = before.sessionUuid,
                    beforeJson = action.beforeJson,
                    afterJson = action.afterJson,
                    source = source,
                    reason = reason.cleanNullable(),
                )
            )
                dao.recalculateStatsBaselines()
                HistoryMutationResult.Success
        }
    }

    suspend fun deleteHistoryEvent(
        eventId: Long,
        reason: String? = null,
        source: String = "Luoghi",
    ): HistoryMutationResult {
        return mutateVisit {
                val before = dao.getEvent(eventId)
                ?: return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.EVENT_NOT_FOUND)
            val sessionEvents = dao.eventsForSession(before.sessionUuid)
            val wouldOrphanCheckout = (before.eventType == PlaceEventTypes.CHECK_IN) &&
                sessionEvents.any { it.eventType == PlaceEventTypes.CHECK_OUT }
            if (wouldOrphanCheckout) {
                return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.ORPHAN_CHECKOUT)
            }
            val action = HistoryActionEntity(
                actionType = ACTION_EVENT_DELETE,
                entityId = before.eventUuid,
                sessionUuid = before.sessionUuid,
                beforeJson = eventJson(before).toString(),
                afterJson = null,
                source = source,
                reason = reason.cleanNullable(),
            )
            val deleted = dao.deleteEventByUuid(before.eventUuid)
            if (deleted == 0) {
                return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.EVENT_NOT_FOUND)
            }
            dao.insertHistoryAction(action)
            dao.insertAuditLog(
                HistoryAuditLogEntity(
                    actionUuid = action.actionUuid,
                    action = AUDIT_EVENT_DELETED,
                    entityType = ENTITY_EVENT,
                    entityId = before.eventUuid,
                    sessionUuid = before.sessionUuid,
                    beforeJson = action.beforeJson,
                    source = source,
                    reason = reason.cleanNullable(),
                )
            )
            dao.recalculateStatsBaselines()
                HistoryMutationResult.Success
        }
    }

    suspend fun deleteHistorySession(
        sessionUuid: String,
        reason: String? = null,
        source: String = "Luoghi",
    ): HistoryMutationResult {
        return mutateVisit {
                val before = dao.eventsForSession(sessionUuid)
            if (before.isEmpty()) {
                return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.SESSION_NOT_FOUND)
            }
            val action = HistoryActionEntity(
                actionType = ACTION_SESSION_DELETE,
                entityId = sessionUuid,
                sessionUuid = sessionUuid,
                beforeJson = eventsJson(before).toString(),
                afterJson = null,
                source = source,
                reason = reason.cleanNullable(),
            )
            val deleted = dao.deleteEventsBySessionUuid(sessionUuid)
            if (deleted == 0) {
                return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.SESSION_NOT_FOUND)
            }
            dao.insertHistoryAction(action)
            dao.insertAuditLog(
                HistoryAuditLogEntity(
                    actionUuid = action.actionUuid,
                    action = AUDIT_SESSION_DELETED,
                    entityType = ENTITY_SESSION,
                    entityId = sessionUuid,
                    sessionUuid = sessionUuid,
                    beforeJson = action.beforeJson,
                    source = source,
                    reason = reason.cleanNullable(),
                )
            )
            dao.recalculateStatsBaselines()
                HistoryMutationResult.Success
        }
    }

    suspend fun undoLatestHistoryAction(source: String = "Luoghi"): HistoryMutationResult {
        return mutateVisit {
                val action = dao.latestUndoableAction()
                ?: return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.NOTHING_TO_UNDO)
            when (action.actionType) {
                ACTION_EVENT_UPDATE -> dao.insertEvent(eventFromJson(action.beforeJson))
                ACTION_EVENT_DELETE -> {
                    val restored = eventFromJson(action.beforeJson)
                    if (action.source == GEOFENCE_UNDO_SOURCE) {
                        val existing = dao.listEvents()
                        if (existing.any { it.id == restored.id || it.eventUuid == restored.eventUuid })
                            return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.DUPLICATE)
                        if (restored.eventType == PlaceEventTypes.CHECK_OUT &&
                            existing.none { it.sessionUuid == restored.sessionUuid && it.eventType == PlaceEventTypes.CHECK_IN })
                            return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.ORPHAN_CHECKOUT)
                        validateHistoryChange(HistorySessionCalculator.groupedSessions(existing),
                            HistorySessionCalculator.groupedSessions(existing + restored), System.currentTimeMillis())?.let {
                            return@mutateVisit HistoryMutationResult.Failure(it)
                        }
                        if (restored.eventType == PlaceEventTypes.CHECK_IN)
                            GeofenceLearning(database).manualArrival(restored.placeId, GeofenceLearning.sample(restored))
                        else GeofenceLearning(database).reliableReentry(restored.sessionUuid, Long.MAX_VALUE)
                    }
                    dao.insertEvent(restored)
                }
                ACTION_SESSION_DELETE -> eventsFromJson(action.beforeJson).forEach { dao.insertEvent(it) }
                else -> return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.NOTHING_TO_UNDO)
            }
            dao.updateHistoryActionStatus(action.actionUuid, ACTION_STATUS_UNDONE, System.currentTimeMillis())
            dao.insertAuditLog(
                HistoryAuditLogEntity(
                    actionUuid = action.actionUuid,
                    action = AUDIT_UNDO,
                    entityType = action.entityTypeForAudit(),
                    entityId = action.entityId,
                    sessionUuid = action.sessionUuid,
                    beforeJson = action.afterJson,
                    afterJson = action.beforeJson,
                    source = source,
                    reason = action.reason,
                )
            )
            dao.recalculateStatsBaselines()
                HistoryMutationResult.Success
        }
    }

    suspend fun redoLatestHistoryAction(source: String = "Luoghi"): HistoryMutationResult {
        return mutateVisit {
                val action = dao.latestRedoableAction()
                ?: return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.NOTHING_TO_REDO)
            when (action.actionType) {
                ACTION_EVENT_UPDATE -> dao.insertEvent(eventFromJson(requireNotNull(action.afterJson)))
                ACTION_EVENT_DELETE -> {
                    if (action.source == GEOFENCE_UNDO_SOURCE) {
                        val event = dao.getEventByUuid(action.entityId)
                            ?: return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.EVENT_NOT_FOUND)
                        val now = System.currentTimeMillis()
                        if (event != eventFromJson(action.beforeJson) || !canCorrectAutomaticEvent(event, now))
                            return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.OVERLAP)
                        val learning = GeofenceLearning(database)
                        if (event.eventType == PlaceEventTypes.CHECK_IN)
                            learning.cancelledArrival(event, now, dao.geofenceConfig(event.placeId)?.lastExitAt)
                        else learning.holdExit(event.sessionUuid, event.placeId, now)
                    }
                    dao.deleteEventByUuid(action.entityId)
                }
                ACTION_SESSION_DELETE -> dao.deleteEventsBySessionUuid(requireNotNull(action.sessionUuid))
                else -> return@mutateVisit HistoryMutationResult.Failure(HistoryValidationError.NOTHING_TO_REDO)
            }
            dao.updateHistoryActionStatus(action.actionUuid, ACTION_STATUS_APPLIED, System.currentTimeMillis())
            dao.insertAuditLog(
                HistoryAuditLogEntity(
                    actionUuid = action.actionUuid,
                    action = AUDIT_REDO,
                    entityType = action.entityTypeForAudit(),
                    entityId = action.entityId,
                    sessionUuid = action.sessionUuid,
                    beforeJson = action.beforeJson,
                    afterJson = action.afterJson,
                    source = source,
                    reason = action.reason,
                )
            )
            dao.recalculateStatsBaselines()
                HistoryMutationResult.Success
        }
    }

    private suspend fun normalizedEventForInsert(event: PlaceEventEntity): PlaceEventEntity {
        val eventUuid = event.eventUuid.ifBlank { UUID.randomUUID().toString() }
        val sessionUuid = when (event.eventType) {
            PlaceEventTypes.CHECK_IN -> event.sessionUuid.takeUnless { it.isBlank() } ?: eventUuid
            PlaceEventTypes.CHECK_OUT -> {
                event.sessionUuid.takeIf { (it.isNotBlank()) && (it != event.eventUuid) }
                    ?: activeVisitEvent()
                        ?.takeIf { it.placeId == event.placeId }
                        ?.sessionUuid
                    ?: eventUuid
            }
            else -> event.sessionUuid.takeUnless { it.isBlank() } ?: eventUuid
        }
        return event.copy(eventUuid = eventUuid, sessionUuid = sessionUuid)
    }

    private suspend fun validateEventReplacement(
        before: PlaceEventEntity,
        after: PlaceEventEntity,
    ): HistoryValidationError? {
        val existingEvents = dao.listEvents()
        val candidateEvents = existingEvents.map { if (it.eventUuid == before.eventUuid) after else it }
        val existing = HistorySessionCalculator.groupedSessions(existingEvents)
        val proposed = HistorySessionCalculator.groupedSessions(candidateEvents)
        if (before.sessionUuid.isBlank()) {
            val original = existing.firstOrNull { before in it.events }
            val checkIn = original?.checkIn
            val checkOut = original?.checkOut
            if (checkIn != null && checkOut != null && (before == checkIn || before == checkOut)) {
                val start = if (before == checkIn) after.timestamp else checkIn.timestamp
                val end = if (before == checkOut) after.timestamp else checkOut.timestamp
                if (end <= start) return HistoryValidationError.CHECKOUT_BEFORE_CHECKIN
                val paired = proposed.any {
                    it.checkIn?.eventUuid == checkIn.eventUuid && it.checkOut?.eventUuid == checkOut.eventUuid
                }
                if (!paired) return HistoryValidationError.OVERLAP
            }
        }
        return validateHistoryChange(existing, proposed, System.currentTimeMillis())
    }

    private fun validateHistoryChange(
        existing: List<PlaceHistorySession>,
        proposed: List<PlaceHistorySession>,
        now: Long,
    ): HistoryValidationError? {
        val priorByKey = existing.associateBy { it.sessionKey }
        val changed = proposed.filter { priorByKey[it.sessionKey]?.events != it.events }
        if (changed.any { HistorySessionAnomaly.NEGATIVE_DURATION in it.anomalies }) {
            return HistoryValidationError.CHECKOUT_BEFORE_CHECKIN
        }
        val openCount = proposed.count { it.isOpen }
        if (openCount > 1 && openCount > existing.count { it.isOpen }) return HistoryValidationError.OVERLAP

        for (session in changed) {
            val previous = priorByKey[session.sessionKey]
            if (previous != null && previous.startMs == session.startMs && previous.endMs == session.endMs) continue
            for (other in proposed) {
                if (other.sessionKey == session.sessionKey) continue
                if (overlapDuration(session, other, now) > overlapDuration(previous, priorByKey[other.sessionKey], now)) {
                    return HistoryValidationError.OVERLAP
                }
            }
        }
        return null
    }

    private fun overlapDuration(a: PlaceHistorySession?, b: PlaceHistorySession?, now: Long): Long {
        val startA = a?.startMs ?: return 0L
        val startB = b?.startMs ?: return 0L
        val start = maxOf(startA, startB)
        val end = minOf(a.endMs ?: now, b.endMs ?: now)
        return if (end <= start) 0L else (end - start).takeIf { it > 0L } ?: Long.MAX_VALUE
    }

    private fun HistoryActionEntity.entityTypeForAudit(): String =
        if (actionType == ACTION_SESSION_DELETE) ENTITY_SESSION else ENTITY_EVENT

    private fun eventJson(event: PlaceEventEntity): JSONObject =
        JSONObject()
            .put("id", event.id)
            .put("event_uuid", event.eventUuid)
            .put("session_uuid", event.sessionUuid)
            .put("place_id", event.placeId)
            .put("event_type", event.eventType)
            .put("timestamp", event.timestamp)
            .putNullable("lat", event.lat)
            .putNullable("lon", event.lon)
            .putNullable("accuracy_m", event.accuracyM)
            .put("source", event.source)
            .putNullable("notes", event.notes)

    private fun eventsJson(events: List<PlaceEventEntity>): JSONArray =
        JSONArray().apply {
            events.sortedWith(compareBy<PlaceEventEntity> { it.timestamp }.thenBy { it.id })
                .forEach { put(eventJson(it)) }
        }

    private fun eventFromJson(json: String): PlaceEventEntity {
        val obj = JSONObject(json)
        return PlaceEventEntity(
            id = obj.optLong("id", 0L),
            eventUuid = obj.optNullableString("event_uuid") ?: UUID.randomUUID().toString(),
            sessionUuid = obj.optNullableString("session_uuid") ?: UUID.randomUUID().toString(),
            placeId = obj.getString("place_id").let { original ->
                database.openHelper.readableDatabase.query(
                    "SELECT canonical_id FROM hub_entity_aliases WHERE alias_canonical_id=?",
                    arrayOf(original),
                ).use { if (it.moveToFirst()) it.getString(0) else original }
            },
            eventType = obj.getString("event_type"),
            timestamp = obj.getLong("timestamp"),
            lat = obj.optNullableDouble("lat"),
            lon = obj.optNullableDouble("lon"),
            accuracyM = obj.optNullableDouble("accuracy_m"),
            source = obj.optNullableString("source") ?: "Luoghi",
            notes = obj.optNullableString("notes"),
        )
    }

    private fun eventsFromJson(json: String): List<PlaceEventEntity> {
        val array = JSONArray(json)
        return (0 until array.length()).map { index -> eventFromJson(array.getJSONObject(index).toString()) }
    }

    private fun JSONObject.putNullable(key: String, value: Any?): JSONObject =
        put(key, value ?: JSONObject.NULL)

    private fun JSONObject.optNullableString(key: String): String? =
        if (has(key) && !isNull(key)) getString(key) else null

    private fun JSONObject.optNullableDouble(key: String): Double? =
        if (has(key) && !isNull(key)) getDouble(key) else null

    suspend fun createAlias(placeUuid: String, alias: String, appScope: String?): Long {
        val now = System.currentTimeMillis()
        return DatabaseMutationCoordinator.mutex.withLock {
            dao.insertAlias(
                PlaceAliasEntity(
                    placeUuid = placeUuid,
                    alias = alias.trim(),
                    appScope = appScope.cleanNullable(),
                    createdAt = now,
                    updatedAt = now,
                )
            )
        }
    }

    suspend fun updateAlias(id: Long, placeUuid: String, alias: String, appScope: String?): Long {
        val now = System.currentTimeMillis()
        return DatabaseMutationCoordinator.mutex.withLock {
            val createdAt = withContext(Dispatchers.IO) { dao.getAliasBlocking(id)?.createdAt } ?: now
            dao.insertAlias(
                PlaceAliasEntity(
                    id = id,
                    placeUuid = placeUuid,
                    alias = alias.trim(),
                    appScope = appScope.cleanNullable(),
                    createdAt = createdAt,
                    updatedAt = now,
                )
            )
        }
    }

    fun deleteAlias(id: Long): Int {
        return runBlocking(Dispatchers.IO) {
            DatabaseMutationCoordinator.mutex.withLock { dao.deleteAliasByIdBlocking(id) }
        }
    }

    suspend fun createLink(placeUuid: String, ownerApp: String, ownerType: String, ownerId: String): Long {
        val now = System.currentTimeMillis()
        return DatabaseMutationCoordinator.mutex.withLock {
            dao.insertLink(
                PlaceLinkEntity(
                    placeUuid = placeUuid,
                    ownerApp = ownerApp,
                    ownerType = ownerType,
                    ownerId = ownerId,
                    createdAt = now,
                    updatedAt = now,
                )
            )
        }
    }

    suspend fun updateLink(id: Long, placeUuid: String, ownerApp: String, ownerType: String, ownerId: String): Long {
        val now = System.currentTimeMillis()
        return DatabaseMutationCoordinator.mutex.withLock {
            val createdAt = withContext(Dispatchers.IO) { dao.getLinkBlocking(id)?.createdAt } ?: now
            dao.insertLink(
                PlaceLinkEntity(
                    id = id,
                    placeUuid = placeUuid,
                    ownerApp = ownerApp,
                    ownerType = ownerType,
                    ownerId = ownerId,
                    createdAt = createdAt,
                    updatedAt = now,
                )
            )
        }
    }

    fun deleteLink(id: Long): Int {
        return runBlocking(Dispatchers.IO) {
            DatabaseMutationCoordinator.mutex.withLock { dao.deleteLinkByIdBlocking(id) }
        }
    }

    companion object {
        private const val VISIT_GEOFENCE_OWNER = "Luoghi"
        private const val VISIT_GEOFENCE_LINK_TYPE = "visit_geofence_candidate"
        private const val ACTION_EVENT_UPDATE = "EVENT_UPDATE"
        private const val ACTION_EVENT_DELETE = "EVENT_DELETE"
        private const val ACTION_SESSION_DELETE = "SESSION_DELETE"
        private const val ACTION_STATUS_APPLIED = "APPLIED"
        private const val ACTION_STATUS_UNDONE = "UNDONE"
        private const val AUDIT_EVENT_CREATED = "EVENT_CREATED"
        private const val AUDIT_EVENT_MODIFIED = "EVENT_MODIFIED"
        private const val AUDIT_EVENT_DELETED = "EVENT_DELETED"
        private const val AUDIT_SESSION_DELETED = "SESSION_DELETED"
        private const val AUDIT_UNDO = "UNDO"
        private const val AUDIT_REDO = "REDO"
        private const val ENTITY_EVENT = "EVENT"
        private const val ENTITY_SESSION = "SESSION"

        fun isValidUuid(value: String): Boolean =
            runCatching { UUID.fromString(value) }.isSuccess
    }
}

private fun String?.cleanNullable(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

private fun sanitizeAttemptError(message: String?): String? =
    message
        ?.lineSequence()
        ?.firstOrNull()
        ?.replace(Regex("""[/?][^\s:]+"""), "<path>")
        ?.take(160)
