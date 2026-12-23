package com.gernalix.luoghi

import com.gernalix.luoghi.data.PlaceCollection
import com.gernalix.luoghi.data.collection
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gernalix.luoghi.capsules.addressautocomplete.AddressAutocompleteLatestGate
import com.gernalix.luoghi.capsules.addressautocomplete.AddressAutocompletePolicy
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestion
import com.gernalix.luoghi.capsules.checkin.CheckInAttemptOutcomes
import com.gernalix.luoghi.capsules.checkin.CheckInCandidate
import com.gernalix.luoghi.capsules.checkin.CheckInMatchDecision
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.checkin.CheckInRejected
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.checkin.HistoryValidationError
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.location.LocationSource
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.capsules.places.SavedPlaceRadius
import com.gernalix.luoghi.capsules.places.PlaceEditBaseline
import com.gernalix.luoghi.capsules.places.PlaceEditConflict
import com.gernalix.luoghi.capsules.places.PlaceEditRejected
import com.gernalix.luoghi.capsules.places.PlaceListUiMapper
import com.gernalix.luoghi.capsules.places.PlaceListLocation
import com.gernalix.luoghi.capsules.places.PlaceSortCriterion
import com.gernalix.luoghi.capsules.places.PlaceSortDirection
import com.gernalix.luoghi.capsules.places.PlaceSortState
import com.gernalix.luoghi.capsules.places.PlaceListUiModel
import com.gernalix.luoghi.capsules.routedistance.RouteDistanceStatsUi
import com.gernalix.luoghi.capsules.stats.StatsSnapshot
import com.gernalix.luoghi.capsules.visits.VisitMapper
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.luoghi.capsules.visits.VisitUiModel
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeoMetadataEntity
import com.gernalix.luoghi.data.PlaceDeleteResult
import com.gernalix.luoghi.data.CheckInAttemptCandidateEntity
import com.gernalix.luoghi.data.CheckInAttemptDiagnostic
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.personalhub.contracts.database.HubTagEntity
import com.gernalix.personalhub.alerts.AlertRuleEntity
import com.gernalix.personalhub.core.alerts.PlaceAlertDraft
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

enum class PlaceLocationSource { ADDRESS, CURRENT_LOCATION, SAVED }

data class PlaceFormState(
    val uuid: String? = null,
    val nickname: String = "",
    val address: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    val radiusM: String = CheckInPolicy.DEFAULT_RADIUS_M.toInt().toString(),
    val notes: String = "",
    val photoUri: String = "",
    val tagsText: String = "",
    val sourceApp: String = "Luoghi",
    val locationSource: PlaceLocationSource = PlaceLocationSource.ADDRESS,
    val tagStatus: PlaceEditorTagStatus = PlaceEditorTagStatus.Ready,
    val publicPlaceId: String? = null,
    val radiusEdited: Boolean = false,
    val radiusSuggested: Boolean = false,
    val suggestedNickname: String? = null,
) {
    /** A typed address is not a resolved location. Existing records retain their original fix. */
    internal fun canSave(state: AddressAutocompleteState): Boolean =
        nickname.isNotBlank() && !state.loading &&
            (uuid != null || address.isBlank() || (lat != null && lon != null))

    /** Address metadata must never silently move an existing or GPS-positioned place. */
    fun withAddressText(value: String): PlaceFormState =
        if (uuid == null && locationSource == PlaceLocationSource.ADDRESS) {
            withSuggestedRadius(SavedPlaceRadius.suggested(nickname))
                .copy(address = value, lat = null, lon = null, publicPlaceId = null)
        } else {
            copy(address = value)
        }

    internal fun withSuggestedRadius(meters: Int?): PlaceFormState =
        if (uuid != null || radiusEdited) this else copy(
            radiusM = (meters ?: CheckInPolicy.DEFAULT_RADIUS_M.toInt()).toString(),
            radiusSuggested = meters != null,
        )

    internal fun withSuggestion(suggestion: AddressSuggestion): PlaceFormState {
        if (uuid != null || locationSource != PlaceLocationSource.ADDRESS) return this
        val public = suggestion.source == com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource.PublicPlace
        val fillName = nickname.isBlank() || nickname == suggestedNickname
        val autoName = suggestion.primaryText.takeIf { public && fillName }
        val label = autoName ?: if (fillName) "" else nickname
        return copy(nickname = label, publicPlaceId = suggestion.placeId.takeIf { public }, suggestedNickname = autoName)
            .withSuggestedRadius(suggestion.suggestedRadiusM ?: SavedPlaceRadius.suggested(label))
    }

    fun withResolvedAddress(value: String, latitude: Double?, longitude: Double?): PlaceFormState =
        if (uuid == null && locationSource == PlaceLocationSource.ADDRESS) {
            copy(address = value, lat = latitude, lon = longitude)
        } else {
            copy(address = value)
        }

    companion object {
        fun from(place: PlaceEntity) = PlaceFormState(
            uuid = place.uuid,
            nickname = place.nickname,
            address = place.address.orEmpty(),
            lat = place.lat,
            lon = place.lon,
            radiusM = place.radiusM?.toString() ?: CheckInPolicy.DEFAULT_RADIUS_M.toInt().toString(),
            notes = place.notes.orEmpty(),
            photoUri = place.photoUri.orEmpty(),
            sourceApp = place.sourceApp.orEmpty().ifBlank { "Luoghi" },
            locationSource = PlaceLocationSource.SAVED,
            tagStatus = PlaceEditorTagStatus.Loading,
        )
    }
}

enum class PlaceEditorTagStatus { Loading, Ready, Unavailable }

data class AddressAutocompleteState(
    val configured: Boolean,
    val loading: Boolean = false,
    val suggestions: List<AddressSuggestion> = emptyList(),
    val message: AddressMessage? = null,
    // Predicting labels cannot change a fix. A selected address or current GPS fix can.
    val searching: Boolean = false,
)

enum class AddressMessage {
    CONFIG_MISSING,
    SEARCH_TIMEOUT,
    SEARCH_FAILED,
    NO_RESULTS,
    RESOLUTION_TIMEOUT,
    RESOLUTION_FAILED,
    LOCATION_LOADING,
    LOCATION_PERMISSION_MISSING,
    LOCATION_UNAVAILABLE,
}

enum class CheckInMessage {
    LOCATION_PERMISSION_DENIED,
    LOCATION_UNAVAILABLE,
    VISIT_ACTION_FAILED,
    VISIT_OVERLAP,
    CHECKED_IN,
    CHECKED_OUT,
    UNKNOWN_PLACE,
    AMBIGUOUS_PLACE,
}

enum class HistoryMessage {
    EVENT_UPDATED,
    EVENT_DELETED,
    SESSION_DELETED,
    CHECKED_IN,
    VISIT_CREATED,
    UNDONE,
    REDONE,
    EVENT_NOT_FOUND,
    INVALID_TIMESTAMP,
    CHECKOUT_BEFORE_CHECKIN,
    OVERLAP,
    DUPLICATE,
    ORPHAN_CHECKOUT,
    SESSION_NOT_FOUND,
    NOTHING_TO_UNDO,
    NOTHING_TO_REDO,
}

enum class GeofenceMessage {
    CAPACITY_EXCEEDED,
    WAITING_FOR_LOCATION,
    SAVED,
    PERMISSION_MISSING,
    COORDINATES_MISSING,
    REGISTRATION_FAILED,
}

enum class PlaceDeleteMessage {
    DELETED,
    ARCHIVED_REFERENCED,
    NOT_FOUND,
}

data class ActiveVisitUi(
    val checkInEventId: Long,
    val placeUuid: String,
    val placeName: String,
    val sinceMs: Long,
)

data class CheckInHomeState(
    val activeVisit: ActiveVisitUi? = null,
    val events: List<PlaceEventEntity> = emptyList(),
    val working: Boolean = false,
    val message: CheckInMessage? = null,
    val messagePlaceName: String? = null,
    val ambiguousCandidates: List<CheckInCandidate> = emptyList(),
    val pendingCheckInLocation: LocationSample? = null,
    val pendingAttemptId: String? = null,
    val recentAttempts: List<CheckInAttemptDiagnostic> = emptyList(),
)

data class HistoryUiState(
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val message: HistoryMessage? = null,
)

data class HomeUiState(
    val dataLoaded: Boolean = false,
    val placeQuery: String = "",
    val collection: PlaceCollection = PlaceCollection.SAVED,
    val historicalIds: Set<String> = emptySet(),
    val places: List<PlaceEntity> = emptyList(),
    val placeItems: List<PlaceListUiModel> = emptyList(),
    val visits: List<VisitUiModel> = emptyList(),
    val form: PlaceFormState = PlaceFormState(),
    val addressAutocomplete: AddressAutocompleteState = AddressAutocompleteState(configured = false),
    val checkIn: CheckInHomeState = CheckInHomeState(),
    val nowMs: Long = System.currentTimeMillis(),
    val stats: StatsSnapshot = StatsSnapshot(),
    val routeDistances: RouteDistanceStatsUi = RouteDistanceStatsUi(),
    val history: HistoryUiState = HistoryUiState(),
    val placeSort: PlaceSortState = PlaceSortState(),
    val currentListLocation: PlaceListLocation? = null,
    val listLocationUnavailable: Boolean = false,
    val geofenceConfigs: Map<String, PlaceGeofenceConfigEntity> = emptyMap(),
    val geofenceMessage: GeofenceMessage? = null,
    val placeDeleteMessage: PlaceDeleteMessage? = null,
    val placeTags: List<HubTagEntity> = emptyList(),
    val placeTagIds: Map<String, Set<String>> = emptyMap(),
    val selectedPlaceTagIds: Set<String> = emptySet(),
    val placesWithoutTags: Boolean = false,
    val placeAlertRules: List<AlertRuleEntity> = emptyList(),
    val placeAlertTagTargets: Map<String, Set<String>> = emptyMap(),
    internal val placeEditorSession: String = UUID.randomUUID().toString(),
)

internal sealed interface PlaceSaveState {
    data object Idle : PlaceSaveState
    data object Saving : PlaceSaveState
    data object Failed : PlaceSaveState
    data object CheckInOverlap : PlaceSaveState
    data class Rejected(val conflict: PlaceEditConflict) : PlaceSaveState
    class Saved(val uuid: String, val createSinceWhen: Boolean, val selectedSourceId: String?) : PlaceSaveState
}

class LuoghiHomeViewModel(
    private val container: LuoghiAppContainer,
    private val visitLocation: LocationSource = container.location,
) : ViewModel() {
    private val mutableState = MutableStateFlow(
        HomeUiState(
            addressAutocomplete = AddressAutocompleteState(
                configured = container.addressAutocomplete.isConfigured,
                message = if (container.addressAutocomplete.isConfigured) null else AddressMessage.CONFIG_MISSING,
            ),
        ),
    )
    private var addressSearchJob: Job? = null
    private val addressLatestGate = AddressAutocompleteLatestGate()
    private var lastAddressSearchQuery: String? = null
    internal val placeEditorSession get() = mutableState.value.placeEditorSession
    private var placeAtEditorOpen: PlaceEntity? = null
    private var tagsAtEditorOpen: Map<String, String>? = null
    private var placeTagsEdited = false
    private val savingCheckInAttempts = mutableSetOf<String>()
    private var awaitingCheckInPermission = false
    private val mutablePlaceSaveState = MutableStateFlow<PlaceSaveState>(PlaceSaveState.Idle)
    internal val placeSaveState = mutablePlaceSaveState.asStateFlow()

    private val historyActionState = combine(
        container.checkIns.latestUndoableHistoryAction,
        container.checkIns.latestRedoableHistoryAction,
    ) { undoable, redoable ->
        (undoable != null) to (redoable != null)
    }

    // Aggregate visit history independently of UI-only state (search text, dialogs,
    // selection) and check-in diagnostics. Journal stage updates must not rescan
    // the complete visit history while the user is waiting for a GPS fix.
    private val placeAggregate = combine(
        combine(container.places.collectionSnapshot, container.places.tagAssignments, container.places.tags,
            container.places.geoMetadata, container.places.canonicalAliases) { places, assignments, tags, geo, aliases ->
            Triple(places, assignments, tags) to (geo to aliases)
        },
        container.checkIns.events.map { events -> events to CheckInPolicy.activeVisit(events) },
        container.stats.globalStatsState,
        mutableState.map { it.nowMs }.distinctUntilChanged(),
        HubContextRuntime.contextChanges(),
    ) { placeData, eventSnapshot, globalStatsState, requestedNowMs, _ ->
        val events = eventSnapshot.first
        val (placeTriple, _) = placeData
        val places = placeTriple.first.places
        val nowMs = maxOf(requestedNowMs, System.currentTimeMillis())
        val visits = VisitMapper.map(events, places, nowMs, HubContextRuntime.temporalFacts())
        val stats = container.stats.snapshot(places, events, globalStatsState, nowMs, visits)
        Triple(placeData, eventSnapshot, Triple(nowMs, visits, stats))
    }.flowOn(Dispatchers.Default)

    val state: StateFlow<HomeUiState> = combine(
        placeAggregate, mutableState, container.geofences.configs, container.checkIns.recentAttempts,
    ) { aggregate, state, geofenceConfigs, attempts ->
        val (placeData, eventSnapshot, computed) = aggregate
        val (events, activeVisit) = eventSnapshot
        val (nowMs, visits, stats) = computed
        val (placeTriple, metadata) = placeData
        val (geo, aliases) = metadata
        val (snapshot, tagAssignments, tags) = placeTriple
        val places = snapshot.places
        val aliasesByUuid = aliases.groupBy({ it.placeUuid }, { it.alias })
        val geoByUuid = geo.associateBy { it.placeUuid }
        val placeTagIds = tagAssignments.filter { it.moduleId == "places" && it.entityKind == "place" }
            .groupBy({ it.canonicalId }, { it.tagId }).mapValues { it.value.toSet() }
        val activeTagIds = tags.filterNot { it.archived }.map { it.id }.toSet()
        val selectedTags = state.selectedPlaceTagIds.intersect(activeTagIds)
        val tagNames = tags.associate { it.id to it.name }
        val visiblePlaces = places.filter { place ->
            if (place.collection(snapshot.historicalIds) != state.collection) return@filter false
            val assigned = placeTagIds[place.uuid].orEmpty()
            com.gernalix.luoghi.capsules.places.PlaceSearch.matchesTags(assigned, selectedTags, state.placesWithoutTags) && com.gernalix.luoghi.capsules.places.PlaceSearch.matches(
                place, assigned.mapNotNull(tagNames::get), state.placeQuery,
                (listOf(geoByUuid[place.uuid]?.searchText.orEmpty()) + aliasesByUuid[place.uuid].orEmpty()).joinToString(" "),
            )
        }
        state.copy(
            dataLoaded = true,
            places = places,
            historicalIds = snapshot.historicalIds,
            geofenceConfigs = geofenceConfigs.associateBy { it.placeUuid },
            visits = visits,
            checkIn = state.checkIn.withDerivedVisit(places, events, activeVisit).copy(recentAttempts = attempts),
            nowMs = nowMs,
            stats = stats,
            routeDistances = state.routeDistances,
            placeItems = PlaceListUiMapper.map(
                places = visiblePlaces,
                stats = stats.places,
                visits = visits,
                sort = state.placeSort,
                currentLocation = state.currentListLocation,
            ),
            placeTagIds = placeTagIds,
            placeTags = tags,
            selectedPlaceTagIds = selectedTags,
        )
    }.flowOn(Dispatchers.Default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = mutableState.value,
    )

    init {
        observeHistoryActions()
        viewModelScope.launch { container.checkIns.recoverInterruptedAttempts() }
        viewModelScope.launch(Dispatchers.IO) {
            container.places.classificationInputs.distinctUntilChanged().collect {
                try {
                    container.places.backfillAutoTags()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("Places", "Automatic tags deferred", error)
                }
            }
        }
    }

    fun selectCollection(collection: PlaceCollection) {
        mutableState.update { it.copy(collection = collection) }
    }

    fun movePlace(uuid: String, collection: PlaceCollection) {
        viewModelScope.launch {
            if (container.places.changeCollection(uuid, collection) > 0) selectCollection(collection)
        }
    }

    fun updatePlaceQuery(value: String) {
        mutableState.update { it.copy(placeQuery = value) }
    }

    fun togglePlaceTagFilter(filter: com.gernalix.personalhub.core.hubcontext.HubTagFilter) {
        mutableState.update { current ->
            current.copy(
                placesWithoutTags = filter.noTags,
                selectedPlaceTagIds = if (filter.noTags) emptySet() else filter.include,
            )
        }
    }

    private fun observeHistoryActions() {
        viewModelScope.launch {
            historyActionState.collect { (canUndo, canRedo) ->
                mutableState.update {
                    it.copy(history = it.history.copy(canUndo = canUndo, canRedo = canRedo))
                }
            }
        }
    }

    fun editPlace(place: PlaceEntity) {
        val session = if (mutableState.value.checkIn.message == CheckInMessage.UNKNOWN_PLACE) {
            newPlace()
            placeEditorSession
        } else {
            startPlaceEditorSession()
        }
        placeAtEditorOpen = place
        mutableState.update {
            it.copy(
                form = PlaceFormState.from(place),
                placeEditorSession = session,
                addressAutocomplete = resetAddressState(),
            )
        }
        viewModelScope.launch {
            val tags = try {
                container.places.tagsForPlace(place.uuid)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Luoghi", "Could not load place tags (${error.javaClass.simpleName})")
                if (placeEditorSession == session) {
                    mutableState.update { it.copy(form = it.form.copy(tagStatus = PlaceEditorTagStatus.Unavailable)) }
                }
                return@launch
            }
            if (placeEditorSession == session) {
                tagsAtEditorOpen = tags.associate { it.id to it.name }
                mutableState.update {
                    it.copy(form = it.form.copy(tagsText = tags.joinToString(", ") { tag -> tag.name },
                        tagStatus = PlaceEditorTagStatus.Ready))
                }
            }
        }
    }

    internal fun newGeofencePlace(draft: PlaceFormState) {
        newPlace()
        mutableState.update { it.copy(form = draft) }
    }

    fun newPlace() {
        val pendingCheckIn = mutableState.value.checkIn
        val pendingAttemptId = pendingCheckIn.pendingAttemptId
        val cancellationDiagnostic = when {
            pendingCheckIn.ambiguousCandidates.isNotEmpty() ->
                Triple("AMBIGUOUS_USER_CANCELLED", "AMBIGUOUS_MATCH", "User cancelled ambiguous place selection")
            pendingCheckIn.message == CheckInMessage.UNKNOWN_PLACE ->
                Triple("NO_MATCH_USER_CANCELLED", "NO_MATCH", "User cancelled new-place check-in")
            else ->
                Triple("USER_CANCELLED", "USER_CANCELLED", "User cancelled pending check-in")
        }
        val session = startPlaceEditorSession()
        mutableState.update {
            it.copy(
                form = PlaceFormState(),
                placeEditorSession = session,
                addressAutocomplete = resetAddressState(),
                checkIn = it.checkIn.copy(
                    message = null,
                    messagePlaceName = null,
                    ambiguousCandidates = emptyList(),
                    pendingCheckInLocation = null,
                    pendingAttemptId = null,
                ),
            )
        }
        if (pendingAttemptId != null && pendingAttemptId !in savingCheckInAttempts) {
            viewModelScope.launch {
                container.checkIns.finishAttempt(
                    attemptId = pendingAttemptId,
                    outcome = CheckInAttemptOutcomes.USER_CANCELLED,
                    stage = cancellationDiagnostic.first,
                    errorCode = cancellationDiagnostic.second,
                    errorMessage = cancellationDiagnostic.third,
                )
            }
        }
    }

    fun updateNickname(value: String) {
        mutableState.update { current ->
            val form = current.form.copy(nickname = value, suggestedNickname = null)
            current.copy(form = if (form.publicPlaceId == null) form.withSuggestedRadius(SavedPlaceRadius.suggested(value)) else form)
        }
    }

    fun updateRadius(value: String) {
        mutableState.update { it.copy(form = it.form.copy(radiusM = value.filterRadiusText(),
            radiusEdited = true, radiusSuggested = false)) }
    }

    fun updateNotes(value: String) {
        mutableState.update { it.copy(form = it.form.copy(notes = value)) }
    }

    fun updatePhotoUri(value: String) {
        mutableState.update { it.copy(form = it.form.copy(photoUri = value)) }
    }

    internal fun acceptsPlaceEditorResult(session: String): Boolean {
        val saveState = mutablePlaceSaveState.value
        return session == placeEditorSession && saveState != PlaceSaveState.Saving && saveState !is PlaceSaveState.Saved
    }

    fun updatePlaceTags(value: String) {
        if (mutableState.value.form.tagStatus != PlaceEditorTagStatus.Ready) return
        placeTagsEdited = true
        mutableState.update { it.copy(form = it.form.copy(tagsText = value)) }
    }

    fun loadPlaceAlertData() {
        viewModelScope.launch { refreshPlaceAlertDataNow() }
    }

    fun createPlaceAlert(draft: PlaceAlertDraft) {
        viewModelScope.launch {
            container.alerts.create(draft)
            refreshPlaceAlertDataNow()
        }
    }

    fun updatePlaceAlert(ruleId: String, draft: PlaceAlertDraft) {
        viewModelScope.launch {
            container.alerts.update(ruleId, draft)
            refreshPlaceAlertDataNow()
        }
    }

    fun deletePlaceAlert(ruleId: String) {
        viewModelScope.launch {
            container.alerts.delete(ruleId)
            refreshPlaceAlertDataNow()
        }
    }

    fun setPlaceAlertEnabled(ruleId: String, enabled: Boolean) {
        viewModelScope.launch {
            container.alerts.setEnabled(ruleId, enabled)
            refreshPlaceAlertDataNow()
        }
    }

    private suspend fun refreshPlaceAlertDataNow() {
        val tags = container.places.listTags()
        val rules = container.alerts.listRules()
        val targets = container.alerts.placeTagTargets(rules.map { it.id })
        mutableState.update {
            it.copy(
                placeTags = tags,
                placeAlertRules = rules,
                placeAlertTagTargets = targets,
            )
        }
    }

    fun useCurrentPlaceLocation() {
        if (mutableState.value.form.uuid != null) return
        addressSearchJob?.cancel()
        addressLatestGate.invalidate()
        lastAddressSearchQuery = null
        val request = addressLatestGate.next(mutableState.value.form.address)
        mutableState.update { it.copy(addressAutocomplete = it.addressAutocomplete.copy(
            loading = true, searching = false, suggestions = emptyList(), message = AddressMessage.LOCATION_LOADING,
        )) }
        addressSearchJob = viewModelScope.launch {
            val location = try {
                container.location.currentLocation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (!addressLatestGate.isLatest(request, mutableState.value.form.address)) return@launch
            mutableState.update { current ->
                current.copy(
                    form = if (location != null) current.form.copy(
                        lat = location.latitude, lon = location.longitude, publicPlaceId = null,
                        locationSource = PlaceLocationSource.CURRENT_LOCATION,
                    ) else current.form,
                    addressAutocomplete = current.addressAutocomplete.copy(
                        loading = false,
                        message = if (location == null) AddressMessage.LOCATION_UNAVAILABLE else null,
                    ),
                )
            }
        }
    }

    fun usePlaceAddressLocation() {
        if (mutableState.value.form.uuid != null) return
        addressSearchJob?.cancel()
        addressLatestGate.invalidate()
        lastAddressSearchQuery = null
        mutableState.update { it.copy(form = it.form.copy(
            lat = null, lon = null, locationSource = PlaceLocationSource.ADDRESS, publicPlaceId = null,
        )) }
        updateAddress(mutableState.value.form.address)
    }

    fun onPlaceLocationPermissionDenied() {
        mutableState.update { it.copy(addressAutocomplete = it.addressAutocomplete.copy(
            loading = false, message = AddressMessage.LOCATION_PERMISSION_MISSING,
        )) }
    }

    fun updateAddress(value: String) {
        val query = value.trim()
        val shouldSearch = AddressAutocompletePolicy.shouldSearch(query, container.addressAutocomplete.isConfigured)
        val duplicateSearch = shouldSearch && AddressAutocompletePolicy.isDuplicateSearch(lastAddressSearchQuery, value)
        mutableState.update {
            it.copy(
                form = it.form.withAddressText(value),
                addressAutocomplete = if (duplicateSearch) {
                    it.addressAutocomplete
                } else {
                    resetAddressState().copy(
                        message = if (container.addressAutocomplete.isConfigured) null else AddressMessage.CONFIG_MISSING,
                    )
                },
            )
        }
        if (!shouldSearch) {
            addressLatestGate.invalidate()
            addressSearchJob?.cancel()
            lastAddressSearchQuery = null
            return
        }
        if (duplicateSearch) return
        addressSearchJob?.cancel()
        lastAddressSearchQuery = query
        val request = addressLatestGate.next(query)
        addressSearchJob = viewModelScope.launch {
            delay(AddressAutocompletePolicy.DEBOUNCE_MS.milliseconds)
            mutableState.update { it.copy(addressAutocomplete = it.addressAutocomplete.copy(searching = true)) }
            runCatching {
                withTimeoutOrNull(AddressAutocompletePolicy.SEARCH_TIMEOUT_MS.milliseconds) {
                    withContext(Dispatchers.IO) {
                        AddressAutocompletePolicy.limitSuggestions(container.addressAutocomplete.search(query))
                    }
                } ?: throw AddressOperationTimeoutException()
            }
                .onSuccess { suggestions ->
                    if (!addressLatestGate.isLatest(request, mutableState.value.form.address)) return@onSuccess
                    mutableState.update {
                        it.copy(
                            addressAutocomplete = it.addressAutocomplete.copy(
                                searching = false,
                                suggestions = suggestions,
                                message = if (suggestions.isEmpty()) AddressMessage.NO_RESULTS else null,
                            )
                        )
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    if (!addressLatestGate.isLatest(request, mutableState.value.form.address)) {
                        return@onFailure
                    }
                    lastAddressSearchQuery = null
                    mutableState.update {
                        it.copy(
                            addressAutocomplete = it.addressAutocomplete.copy(
                                searching = false,
                                suggestions = emptyList(),
                                message = if (error is AddressOperationTimeoutException) {
                                    AddressMessage.SEARCH_TIMEOUT
                                } else {
                                    AddressMessage.SEARCH_FAILED
                                },
                            ),
                        )
                    }
                }
        }
    }

    fun selectAddressSuggestion(suggestion: AddressSuggestion) {
        addressSearchJob?.cancel()
        addressLatestGate.invalidate()
        lastAddressSearchQuery = null
        val request = addressLatestGate.next(mutableState.value.form.address)
        addressSearchJob = viewModelScope.launch {
            mutableState.update { it.copy(addressAutocomplete = it.addressAutocomplete.copy(loading = true, searching = false, message = null)) }
            runCatching {
                withTimeoutOrNull(AddressAutocompletePolicy.RESOLVE_TIMEOUT_MS.milliseconds) {
                    withContext(Dispatchers.IO) {
                        container.addressAutocomplete.resolve(suggestion)
                    }
                } ?: throw AddressOperationTimeoutException()
            }
                .onSuccess { resolved ->
                    if (!addressLatestGate.isLatest(request, mutableState.value.form.address)) return@onSuccess
                    mutableState.update {
                        it.copy(
                            form = it.form.withSuggestion(suggestion).withResolvedAddress(
                                resolved.address,
                                resolved.latitude,
                                resolved.longitude,
                            ),
                            addressAutocomplete = it.addressAutocomplete.copy(
                                loading = false,
                                suggestions = emptyList(),
                                message = null,
                            ),
                        )
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    if (!addressLatestGate.isLatest(request, mutableState.value.form.address)) return@onFailure
                    mutableState.update {
                        it.copy(
                            addressAutocomplete = it.addressAutocomplete.copy(
                                loading = false,
                                message = if (error is AddressOperationTimeoutException) {
                                    AddressMessage.RESOLUTION_TIMEOUT
                                } else {
                                    AddressMessage.RESOLUTION_FAILED
                                },
                            )
                        )
                    }
                }
        }
    }

    fun savePlace(
        createSinceWhen: Boolean,
        selectedSourceId: String?,
        saveWithoutCheckIn: Boolean = false,
        saveAndCheckIn: (suspend (PlaceMutation) -> String)? = null,
    ) {
        val snapshot = mutableState.value
        val form = snapshot.form
        if (!form.canSave(snapshot.addressAutocomplete)) return
        when (mutablePlaceSaveState.value) {
            PlaceSaveState.Saving, is PlaceSaveState.Saved -> return
            else -> Unit
        }
        val session = placeEditorSession
        val baseline = placeAtEditorOpen?.let { PlaceEditBaseline(it, tagsAtEditorOpen) }
        val originalTagText = baseline?.tagNamesById?.values?.joinToString(", ").orEmpty()
        val tagNames = if (placeTagsEdited && form.tagsText != originalTagText) parsePlaceTagText(form.tagsText) else null
        val pendingCheckIn = snapshot.checkIn.takeIf {
            form.uuid == null && it.message == CheckInMessage.UNKNOWN_PLACE
        }
        val pendingAttemptId = pendingCheckIn?.pendingAttemptId
        val checkInLocation = pendingCheckIn?.pendingCheckInLocation
            ?.takeIf { !saveWithoutCheckIn && form.locationSource == PlaceLocationSource.CURRENT_LOCATION }
        if (pendingAttemptId != null && !savingCheckInAttempts.add(pendingAttemptId)) return
        mutablePlaceSaveState.value = PlaceSaveState.Saving
        viewModelScope.launch {
            val originalPlace = baseline?.place
            val mutation = PlaceMutation(
                uuid = form.uuid,
                nickname = form.nickname,
                address = form.address,
                lat = form.lat,
                lon = form.lon,
                radiusM = if (originalPlace != null && form.radiusM == PlaceFormState.from(originalPlace).radiusM) {
                    originalPlace.radiusM
                } else form.radiusM.toDoubleOrNull()?.coerceAtLeast(MIN_RADIUS_M),
                notes = form.notes,
                photoUri = form.photoUri.ifBlank { null },
                tagNames = tagNames,
                publicPlaceId = form.publicPlaceId,
                explicitRadius = form.radiusEdited,
                sourceApp = if (originalPlace != null) originalPlace.sourceApp.orEmpty() else form.sourceApp,
            )
            val savedUuid = try {
                withContext(Dispatchers.IO) {
                    if (saveAndCheckIn != null) saveAndCheckIn(mutation)
                    else persistPlace(mutation, baseline, checkInLocation, pendingAttemptId)
                }
            } catch (cancelled: CancellationException) {
                if (placeEditorSession == session) mutablePlaceSaveState.value = PlaceSaveState.Idle
                throw cancelled
            } catch (rejected: PlaceEditRejected) {
                if (placeEditorSession == session) mutablePlaceSaveState.value = PlaceSaveState.Rejected(rejected.conflict)
                return@launch
            } catch (error: Exception) {
                val overlap = error is CheckInRejected && error.reason == HistoryValidationError.OVERLAP
                if (!overlap) Log.w("Luoghi", "Could not save place (${error.javaClass.simpleName})")
                try {
                    if (pendingAttemptId != null) recordPlaceSaveAttempt(pendingAttemptId, error)
                } finally {
                    if (placeEditorSession == session) {
                        mutablePlaceSaveState.value = if (overlap) PlaceSaveState.CheckInOverlap else PlaceSaveState.Failed
                    }
                }
                return@launch
            } finally {
                if (pendingAttemptId != null) savingCheckInAttempts.remove(pendingAttemptId)
            }
            val editorStillOpen = placeEditorSession == session
            val nextSession = if (editorStillOpen) startPlaceEditorSession() else null
            mutableState.update { current ->
                val checkIn = if (pendingAttemptId != null && current.checkIn.pendingAttemptId == pendingAttemptId) {
                    current.checkIn.copy(
                        message = if (checkInLocation != null) CheckInMessage.CHECKED_IN else null,
                        messagePlaceName = if (checkInLocation != null) form.nickname.trim() else null,
                        pendingCheckInLocation = null,
                        pendingAttemptId = null,
                        ambiguousCandidates = emptyList(),
                        working = false,
                    )
                } else current.checkIn
                if (nextSession != null) {
                    current.copy(
                        form = PlaceFormState(),
                        placeEditorSession = nextSession,
                        addressAutocomplete = resetAddressState(),
                        checkIn = checkIn,
                    )
                } else {
                    current.copy(checkIn = checkIn)
                }
            }
            if (editorStillOpen) {
                mutablePlaceSaveState.value = PlaceSaveState.Saved(savedUuid, createSinceWhen, selectedSourceId)
            }
        }
    }

    internal fun consumePlaceSave(saved: PlaceSaveState.Saved): Boolean =
        mutablePlaceSaveState.compareAndSet(saved, PlaceSaveState.Idle)

    private suspend fun persistPlace(
        mutation: PlaceMutation,
        baseline: PlaceEditBaseline?,
        checkInLocation: LocationSample?,
        pendingAttemptId: String?,
    ): String {
        if (checkInLocation != null) {
            return container.checkIns.checkInNewPlace(mutation, checkInLocation, pendingAttemptId)
        }
        if (baseline != null) return container.places.saveEdit(mutation, baseline)
        val uuid = container.places.save(mutation)
        if (pendingAttemptId != null) recordPlaceSaveAttempt(pendingAttemptId)
        return uuid
    }

    private suspend fun recordPlaceSaveAttempt(attemptId: String, error: Exception? = null) {
        withContext(Dispatchers.IO) {
            if (error == null) {
                recordCheckInDiagnostic {
                    container.checkIns.finishAttempt(
                        attemptId = attemptId,
                        outcome = CheckInAttemptOutcomes.USER_CANCELLED,
                        stage = "NEW_PLACE_SAVED_WITHOUT_CHECK_IN",
                    )
                }
            } else {
                recordFailedCheckIn(attemptId, error, stage = "NEW_PLACE_CHECK_IN_FAILED")
            }
        }
    }

    internal fun onPrimaryCheckAction(displayedVisit: ActiveVisitUi?, hasLocationPermission: Boolean): Boolean {
        val display = state.value
        val checkIn = mutableState.value.checkIn
        if (!display.dataLoaded || checkIn.working || checkIn.pendingAttemptId != null ||
            display.checkIn.activeVisit?.checkInEventId != displayedVisit?.checkInEventId
        ) return false

        when {
            displayedVisit != null -> launchCheckAction { checkOut(displayedVisit) }
            hasLocationPermission -> launchCheckIn(granted = true)
            else -> {
                awaitingCheckInPermission = true
                markCheckActionWorking()
                return true
            }
        }
        return false
    }

    internal fun onCheckInPermissionResult(granted: Boolean) {
        if (!awaitingCheckInPermission) return
        awaitingCheckInPermission = false
        launchCheckIn(granted)
    }

    private fun launchCheckIn(granted: Boolean) = launchCheckAction {
        // Room may know about a new visit before the asynchronously derived button does.
        if (container.checkIns.hasActiveVisit()) return@launchCheckAction
        val attempt = container.checkIns.beginAttempt()
        try {
            if (granted) {
                checkInAtCurrentLocation(attempt.id)
            } else {
                container.checkIns.finishAttempt(
                    attemptId = attempt.id,
                    outcome = CheckInAttemptOutcomes.PERMISSION_DENIED,
                    stage = "PERMISSION_DENIED",
                    errorCode = "LOCATION_PERMISSION_DENIED",
                    errorMessage = "Location permission denied",
                )
                mutableState.update {
                    it.copy(checkIn = it.checkIn.copy(message = CheckInMessage.LOCATION_PERMISSION_DENIED))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            recordFailedCheckIn(attempt.id, error)
            throw error
        }
    }

    private fun markCheckActionWorking() {
        mutableState.update {
            it.copy(checkIn = it.checkIn.copy(working = true, message = null, messagePlaceName = null))
        }
    }

    private fun launchCheckAction(action: suspend () -> Unit) {
        markCheckActionWorking()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val overlap = error is CheckInRejected && error.reason == HistoryValidationError.OVERLAP
                if (!overlap) Log.w("Luoghi", "Visit action failed (${error.javaClass.simpleName})")
                mutableState.update {
                    it.copy(checkIn = it.checkIn.copy(
                        message = if (overlap) CheckInMessage.VISIT_OVERLAP else CheckInMessage.VISIT_ACTION_FAILED,
                        ambiguousCandidates = emptyList(),
                        pendingCheckInLocation = null,
                        pendingAttemptId = null,
                    ))
                }
            } finally {
                mutableState.update { it.copy(checkIn = it.checkIn.copy(working = false)) }
            }
        }
    }

    private suspend fun recordFailedCheckIn(
        attemptId: String,
        error: Exception,
        stage: String = "CHECK_IN_FAILED",
        selectedPlaceId: String? = null,
    ) =
        recordCheckInDiagnostic {
            container.checkIns.finishAttempt(
                attemptId = attemptId,
                outcome = CheckInAttemptOutcomes.PERSISTENCE_FAILED,
                stage = stage,
                selectedPlaceId = selectedPlaceId,
                errorCode = (error as? CheckInRejected)?.reason?.name ?: error.javaClass.simpleName,
                errorMessage = error.message,
            )
        }

    private suspend fun recordCheckInDiagnostic(write: suspend () -> Unit) {
        try {
            write()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (diagnosticError: Exception) {
            Log.w("Luoghi", "Could not update check-in diagnostics (${diagnosticError.javaClass.simpleName})")
        }
    }

    fun refreshRouteDistanceStats() {
        val snapshot = state.value
        viewModelScope.launch {
            mutableState.update { it.copy(routeDistances = it.routeDistances.copy(loading = true)) }
            val stats = withContext(Dispatchers.IO) {
                container.routeDistances.stats(
                    places = snapshot.places,
                    events = snapshot.checkIn.events,
                    nowMs = System.currentTimeMillis(),
                )
            }
            mutableState.update { it.copy(routeDistances = stats) }
        }
    }

    fun updatePlaceSort(criterion: PlaceSortCriterion, direction: PlaceSortDirection) {
        mutableState.update { it.copy(placeSort = PlaceSortState(criterion, direction)) }
        if (criterion == PlaceSortCriterion.DISTANCE) refreshListLocation()
    }

    fun refreshListLocation() {
        viewModelScope.launch {
            val location = runCatching { container.location.currentLocation() }.getOrNull()
            mutableState.update {
                it.copy(
                    currentListLocation = location?.let { sample ->
                        PlaceListLocation(sample.latitude, sample.longitude)
                    },
                    listLocationUnavailable = location == null,
                )
            }
        }
    }

    fun selectAmbiguousCheckIn(placeUuid: String) {
        val checkInState = mutableState.value.checkIn
        if (checkInState.working) return
        val location = checkInState.pendingCheckInLocation ?: return
        val attemptId = checkInState.pendingAttemptId ?: return
        val candidate = checkInState.ambiguousCandidates.firstOrNull { it.place.uuid == placeUuid } ?: return
        launchCheckAction {
            try {
                container.checkIns.checkIn(
                    placeUuid, location,
                    geofencePlaceUuids = checkInState.ambiguousCandidates.map { it.place.uuid },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                recordFailedCheckIn(attemptId, error, stage = "AMBIGUOUS_SELECTION_FAILED", selectedPlaceId = placeUuid)
                throw error
            }
            recordCheckInDiagnostic {
                container.checkIns.finishAttempt(
                    attemptId = attemptId,
                    outcome = CheckInAttemptOutcomes.SUCCESS,
                    stage = "AMBIGUOUS_SELECTION_CHECKED_IN",
                    selectedPlaceId = placeUuid,
                    matchedPlaceId = placeUuid,
                )
            }
            mutableState.update {
                it.copy(
                    checkIn = it.checkIn.copy(
                        message = CheckInMessage.CHECKED_IN,
                        messagePlaceName = candidate.place.nickname,
                        ambiguousCandidates = emptyList(),
                        pendingCheckInLocation = null,
                        pendingAttemptId = null,
                    )
                )
            }
        }
    }

    internal fun cancelAmbiguousCheckIn() {
        val checkIn = mutableState.value.checkIn
        if (!checkIn.working && checkIn.ambiguousCandidates.isNotEmpty()) newPlace()
    }

    fun deletePlace(uuid: String) {
        viewModelScope.launch {
            val result = container.places.delete(uuid)
            if (mutableState.value.form.uuid == uuid) newPlace()
            mutableState.update {
                it.copy(
                    placeDeleteMessage = when (result) {
                        PlaceDeleteResult.Deleted -> PlaceDeleteMessage.DELETED
                        PlaceDeleteResult.ArchivedBecauseReferenced -> PlaceDeleteMessage.ARCHIVED_REFERENCED
                        PlaceDeleteResult.NotFound -> PlaceDeleteMessage.NOT_FOUND
                    }
                )
            }
        }
    }

    fun clearPlaceDeleteMessage() {
        mutableState.update { it.copy(placeDeleteMessage = null) }
    }

    fun editHistoryEvent(eventId: Long, timestamp: Long, notes: String?) {
        viewModelScope.launch {
            val result = container.checkIns.editEvent(eventId, timestamp, notes)
            applyHistoryResult(result, HistoryMessage.EVENT_UPDATED)
        }
    }

    fun deleteHistoryEvent(eventId: Long) {
        viewModelScope.launch {
            val result = container.checkIns.deleteEvent(eventId)
            applyHistoryResult(result, HistoryMessage.EVENT_DELETED)
        }
    }

    fun deleteHistorySession(sessionUuid: String) {
        viewModelScope.launch {
            val result = container.checkIns.deleteSession(sessionUuid)
            applyHistoryResult(result, HistoryMessage.SESSION_DELETED)
        }
    }

    fun undoHistory() {
        viewModelScope.launch {
            val result = container.checkIns.undoHistory()
            applyHistoryResult(result, HistoryMessage.UNDONE)
        }
    }

    fun redoHistory() {
        viewModelScope.launch {
            val result = container.checkIns.redoHistory()
            applyHistoryResult(result, HistoryMessage.REDONE)
        }
    }

    fun clearHistoryMessage() {
        mutableState.update { it.copy(history = it.history.copy(message = null)) }
    }

    fun manualCheckIn(placeUuid: String) {
        viewModelScope.launch {
            val result = container.checkIns.manualCheckIn(placeUuid)
            applyHistoryResult(result, HistoryMessage.CHECKED_IN)
        }
    }

    fun addManualVisit(
        placeUuid: String, checkInAt: Long, checkOutAt: Long?, notes: String?,
        onResult: (HistoryMutationResult?) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = try {
                container.checkIns.manualVisit(placeUuid, checkInAt, checkOutAt, notes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (result != null) applyHistoryResult(result, HistoryMessage.VISIT_CREATED)
            onResult(result)
        }
    }

    fun saveGeofenceConfig(config: PlaceGeofenceConfigEntity) {
        viewModelScope.launch {
            val result = container.geofences.save(config)
            mutableState.update {
                it.copy(
                    geofenceMessage = when (result) {
                        com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult.Success -> GeofenceMessage.SAVED
                        com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult.CapacityExceeded -> GeofenceMessage.CAPACITY_EXCEEDED
                        com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult.WaitingForLocation -> GeofenceMessage.WAITING_FOR_LOCATION
                        com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult.PermissionMissing -> GeofenceMessage.PERMISSION_MISSING
                        com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult.CoordinatesMissing -> GeofenceMessage.COORDINATES_MISSING
                        else -> GeofenceMessage.REGISTRATION_FAILED
                    }
                )
            }
        }
    }

    fun clearGeofenceMessage() {
        mutableState.update { it.copy(geofenceMessage = null) }
    }

    private suspend fun checkInAtCurrentLocation(attemptId: String) {
        val location = readVisitLocation()
        if (location == null) {
            container.checkIns.finishAttempt(
                attemptId = attemptId,
                outcome = CheckInAttemptOutcomes.LOCATION_UNAVAILABLE,
                stage = "LOCATION_UNAVAILABLE",
                errorCode = "LOCATION_UNAVAILABLE",
                errorMessage = "Current location unavailable",
            )
            mutableState.update {
                it.copy(
                    checkIn = it.checkIn.copy(
                        message = CheckInMessage.LOCATION_UNAVAILABLE,
                    )
                )
            }
            return
        }
        container.checkIns.updateAttemptLocation(attemptId, location)

        when (val decision = container.checkIns.chooseMappedPlace(state.value.places, location)) {
            is CheckInMatchDecision.Matched -> {
                container.checkIns.replaceAttemptCandidates(
                    attemptId,
                    attemptCandidateRows(
                        attemptId,
                        decision.candidate,
                        listOf(decision.candidate),
                        "MATCHED",
                        location,
                    ),
                )
                val result = container.checkIns.manualCheckIn(decision.candidate.place.uuid, location = location)
                if (result is HistoryMutationResult.Failure) {
                    container.checkIns.finishAttempt(
                        attemptId = attemptId,
                        outcome = CheckInAttemptOutcomes.PERSISTENCE_FAILED,
                        stage = "MATCHED_CHECK_IN_FAILED",
                        matchedPlaceId = decision.candidate.place.uuid,
                        errorCode = result.error.name,
                        errorMessage = result.error.name,
                    )
                    applyHistoryResult(result, HistoryMessage.CHECKED_IN)
                    return
                }
                recordCheckInDiagnostic {
                    container.checkIns.finishAttempt(
                        attemptId = attemptId,
                        outcome = CheckInAttemptOutcomes.SUCCESS,
                        stage = "MATCHED_CHECKED_IN",
                        selectedPlaceId = decision.candidate.place.uuid,
                        matchedPlaceId = decision.candidate.place.uuid,
                    )
                }
                mutableState.update {
                    it.copy(
                        checkIn = it.checkIn.copy(
                            message = CheckInMessage.CHECKED_IN,
                            messagePlaceName = decision.candidate.place.nickname,
                        )
                    )
                }
            }

            is CheckInMatchDecision.Ambiguous -> {
                container.checkIns.replaceAttemptCandidates(
                    attemptId,
                    attemptCandidateRows(
                        attemptId,
                        null,
                        decision.candidates,
                        "AMBIGUOUS",
                        location,
                    ),
                )
                container.checkIns.markAttemptStage(
                    attemptId = attemptId,
                    stage = "AMBIGUOUS_SELECTION_PENDING",
                    outcome = CheckInAttemptOutcomes.IN_PROGRESS,
                    errorCode = "AMBIGUOUS_MATCH",
                    errorMessage = "Multiple places matched the current location",
                )
                mutableState.update {
                    it.copy(
                        checkIn = it.checkIn.copy(
                            message = CheckInMessage.AMBIGUOUS_PLACE,
                            ambiguousCandidates = decision.candidates,
                            pendingCheckInLocation = location,
                            pendingAttemptId = attemptId,
                        )
                    )
                }
            }

            CheckInMatchDecision.UnknownPlace -> {
                container.checkIns.markAttemptStage(
                    attemptId = attemptId,
                    stage = "NO_MATCH_FORM_OPEN",
                    outcome = CheckInAttemptOutcomes.IN_PROGRESS,
                    errorCode = "NO_MATCH",
                    errorMessage = "No saved place matched the current location",
                )
                withContext(Dispatchers.Main) {
                    val session = startPlaceEditorSession()
                    mutableState.update {
                        it.copy(
                            placeEditorSession = session,
                            form = PlaceFormState(
                                lat = location.latitude,
                                lon = location.longitude,
                                locationSource = PlaceLocationSource.CURRENT_LOCATION,
                                radiusM = CheckInPolicy.DEFAULT_RADIUS_M.toInt().toString(),
                                notes = "",
                            ),
                            addressAutocomplete = resetAddressState(),
                            checkIn = it.checkIn.copy(
                                message = CheckInMessage.UNKNOWN_PLACE,
                                ambiguousCandidates = emptyList(),
                                pendingCheckInLocation = location,
                                pendingAttemptId = attemptId,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun checkOut(active: ActiveVisitUi) {
        val location = readVisitLocation()
        if (!container.checkIns.checkOutActiveVisit(active.checkInEventId, location)) return
        mutableState.update {
            it.copy(checkIn = it.checkIn.copy(
                message = CheckInMessage.CHECKED_OUT,
                messagePlaceName = active.placeName,
            ))
        }
    }

    private suspend fun readVisitLocation(): LocationSample? = try {
        visitLocation.currentLocation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("Luoghi", "Could not read visit location (${error.javaClass.simpleName})")
        null
    }

    private fun startPlaceEditorSession(): String {
        placeAtEditorOpen = null
        tagsAtEditorOpen = null
        placeTagsEdited = false
        mutablePlaceSaveState.value = PlaceSaveState.Idle
        container.addressAutocomplete.resetSession()
        addressSearchJob?.cancel()
        addressLatestGate.invalidate()
        lastAddressSearchQuery = null
        return UUID.randomUUID().toString()
    }

    private fun resetAddressState(): AddressAutocompleteState =
        AddressAutocompleteState(
            configured = container.addressAutocomplete.isConfigured,
            message = if (container.addressAutocomplete.isConfigured) null else AddressMessage.CONFIG_MISSING,
        )

    private fun applyHistoryResult(result: HistoryMutationResult, successMessage: HistoryMessage) {
        val message = when (result) {
            HistoryMutationResult.Success -> successMessage
            is HistoryMutationResult.Failure -> result.error.toHistoryMessage()
        }
        mutableState.update { it.copy(history = it.history.copy(message = message)) }
    }

    private fun HistoryValidationError.toHistoryMessage(): HistoryMessage =
        when (this) {
            HistoryValidationError.EVENT_NOT_FOUND -> HistoryMessage.EVENT_NOT_FOUND
            HistoryValidationError.INVALID_TIMESTAMP -> HistoryMessage.INVALID_TIMESTAMP
            HistoryValidationError.CHECKOUT_BEFORE_CHECKIN -> HistoryMessage.CHECKOUT_BEFORE_CHECKIN
            HistoryValidationError.OVERLAP -> HistoryMessage.OVERLAP
            HistoryValidationError.DUPLICATE -> HistoryMessage.DUPLICATE
            HistoryValidationError.ORPHAN_CHECKOUT -> HistoryMessage.ORPHAN_CHECKOUT
            HistoryValidationError.SESSION_NOT_FOUND -> HistoryMessage.SESSION_NOT_FOUND
            HistoryValidationError.NOTHING_TO_UNDO -> HistoryMessage.NOTHING_TO_UNDO
            HistoryValidationError.NOTHING_TO_REDO -> HistoryMessage.NOTHING_TO_REDO
        }

    private fun String.filterRadiusText(): String =
        filter { it.isDigit() || it == '.' }.let { value ->
            if (value.count { it == '.' } <= 1) value else value.substringBefore('.') + "." + value.substringAfter('.').replace(".", "")
        }

    private fun parsePlaceTagText(value: String): Set<String> =
        value.split(',', ';', '\n')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toCollection(linkedSetOf())

    companion object {
        private const val MIN_RADIUS_M = 5.0
    }
}

private class AddressOperationTimeoutException : RuntimeException()

private suspend fun <T> preservingCancellation(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

private fun attemptCandidateRows(
    attemptId: String,
    selected: CheckInCandidate?,
    candidates: List<CheckInCandidate>,
    result: String,
    location: LocationSample,
): List<CheckInAttemptCandidateEntity> =
    candidates.mapIndexed { index, candidate ->
        CheckInAttemptCandidateEntity(
            attemptId = attemptId,
            placeId = candidate.place.uuid,
            placeNameSnapshot = candidate.place.nickname.takeIf { it.isNotBlank() } ?: candidate.place.address,
            distanceM = candidate.distanceM,
            thresholdM = CheckInPolicy.matchThresholdM(candidate.place, location),
            rank = index + 1,
            result = if (candidate.place.uuid == selected?.place?.uuid) "MATCHED" else result,
        )
    }

private fun CheckInHomeState.withDerivedVisit(
    places: List<PlaceEntity>,
    events: List<PlaceEventEntity>,
    active: PlaceEventEntity?,
): CheckInHomeState = copy(
    events = events,
    activeVisit = active?.let { visit ->
        ActiveVisitUi(
            checkInEventId = visit.id,
            placeUuid = visit.placeId,
            placeName = places.firstOrNull { it.uuid == visit.placeId }?.nickname.orEmpty(),
            sinceMs = visit.timestamp,
        )
    },
)
