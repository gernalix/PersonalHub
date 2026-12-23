package com.gernalix.luoghi

import com.gernalix.luoghi.data.collection
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.luoghi.capsules.places.PlaceEditConflict
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import com.gernalix.luoghi.hub.loadPlaceValues
import com.gernalix.personalhub.core.hubcontext.HubValueHost
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gernalix.luoghi.capsules.mapviewer.MapViewerCapsule
import com.gernalix.luoghi.capsules.places.PlaceListUiModel
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.GoogleTimelineImport
import com.gernalix.luoghi.ui.visits.VisitsScreen
import com.gernalix.luoghi.ui.visits.formatVisitTimestampForInput
import com.gernalix.luoghi.ui.visits.parseVisitTimestampInput
import com.gernalix.luoghi.ui.home.HomeScreen
import com.gernalix.luoghi.ui.place.PlaceDetailScreen
import com.gernalix.luoghi.ui.place.PlaceMergeDialog
import com.gernalix.luoghi.ui.place.PlaceEditorDialog
import com.gernalix.luoghi.ui.place.asAddressSuggestion
import com.gernalix.personalhub.core.alerts.UnifiedAlertsRoute
import com.gernalix.luoghi.ui.theme.LuoghiTheme
import com.gernalix.luoghi.hub.PlacesHubAdapter
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.ui.ModuleHistoryHost
import com.gernalix.personalhub.core.ui.launchSinceWhenCreate
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var latestIntent by mutableStateOf<Intent?>(null)
    private var manualRequest by androidx.compose.runtime.mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        latestIntent = intent
        manualRequest = savedInstanceState?.getInt("manual_request") ?: 0
        if (savedInstanceState == null && intent.action == com.gernalix.luoghi.hub.PlacesManualCheckInRoute.ACTION) manualRequest += 1
        setContent {
            val request = latestIntent
            val placeId = request.hubPlaceId()
            val editPlace = placeId != null && HubDeepLinkContract.isEditRequest(request)
            LuoghiTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ModuleHistoryHost("places", request?.dataString to editPlace) {
                        HubValueHost(load = { loadPlaceValues(it) }) {
                            LuoghiHome(placeId, manualRequest, editPlace)
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("manual_request", manualRequest)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        latestIntent = intent
        if (intent.action == com.gernalix.luoghi.hub.PlacesManualCheckInRoute.ACTION) manualRequest += 1
    }
}

private fun Intent?.hubPlaceId(): String? = this?.data
    ?.takeIf { it.scheme == "personalhub" && it.host == "module" && it.path == "/places" }
    ?.getQueryParameter("placeId")?.takeIf(String::isNotBlank)

private enum class AppDestination { HOME, PLACE_DETAIL, VISITS, EXPLORE, PUBLIC }

@Composable
fun LuoghiHome(initialPlaceId: String? = null, manualRequest: Int = 0, initialEdit: Boolean = false) {
    LuoghiHomeContent(initialPlaceId, manualRequest, initialEdit)
}

@Composable
internal fun LuoghiHomeContent(
    initialPlaceId: String? = null, manualRequest: Int = 0, initialEdit: Boolean = false,
    initialNewPlace: PlaceFormState? = null,
    visit: com.gernalix.luoghi.capsules.geofence.GeofenceChoice? = null,
    onVisitSaved: () -> Unit = {},
    onVisitCancelled: () -> Unit = {},
) {
    val context = LocalContext.current
    val vm: LuoghiHomeViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                LuoghiHomeViewModel(
                    container = LuoghiAppContainer(context.applicationContext),
                ) as T
        },
    )
    val state by vm.state.collectAsState()
    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        vm.onCheckInPermissionResult(grants.values.any { it })
    }
    val onCheckAction = {
        if (vm.onPrimaryCheckAction(state.checkIn.activeVisit, hasAnyLocationPermission(context))) {
            locationLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
        }
    }
    LuoghiNavigation(
        state = state,
        vm = vm,
        initialPlaceId = initialPlaceId,
        initialEdit = initialEdit,
        onCheckAction = onCheckAction,
        manualRequest = manualRequest,
        initialNewPlace = initialNewPlace,
        visit = visit, onVisitSaved = onVisitSaved, onVisitCancelled = onVisitCancelled,
    )

}

@Composable
private fun LuoghiNavigation(
    state: HomeUiState,
    vm: LuoghiHomeViewModel,
    initialPlaceId: String?,
    initialEdit: Boolean,
    onCheckAction: () -> Unit,
    manualRequest: Int,
    initialNewPlace: PlaceFormState?,
    visit: com.gernalix.luoghi.capsules.geofence.GeofenceChoice?,
    onVisitSaved: () -> Unit,
    onVisitCancelled: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var placeMergeOpen by androidx.compose.runtime.remember { mutableStateOf(false) }
    var timelineImporting by androidx.compose.runtime.remember { mutableStateOf(false) }
    var timelineImportFeedback by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
    val timelineDocumentPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null && !timelineImporting) {
            timelineImporting = true
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            GoogleTimelineImport.importFrom(context, stream)
                        } ?: error("Cannot open Timeline JSON")
                    }
                    timelineImportFeedback = resources.getString(
                        R.string.timeline_import_success,
                        result.visits, result.places, result.skipped,
                    )
                } catch (_: Exception) {
                    timelineImportFeedback = resources.getString(R.string.timeline_import_failure)
                } finally {
                    timelineImporting = false
                }
            }
        }
    }
    var destinationName by rememberSaveable { mutableStateOf(AppDestination.HOME.name) }
    var selectedPlaceId by rememberSaveable { mutableStateOf<String?>(null) }
    var visitsFilterPlaceId by rememberSaveable { mutableStateOf<String?>(null) }
    var initialVisitId by rememberSaveable { mutableStateOf<String?>(null) }
    var editorOpen by rememberSaveable { mutableStateOf(value = false) }
    var draftOpened by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(initialNewPlace, state.dataLoaded) {
        if (initialNewPlace != null && !draftOpened && state.dataLoaded) {
            draftOpened = true
            vm.newGeofencePlace(initialNewPlace)
            editorOpen = true
        }
    }
    val placeSaveState by vm.placeSaveState.collectAsState()
    var globalStatsOpen by rememberSaveable { mutableStateOf(value = false) }
    var pendingDeletePlaceId by rememberSaveable { mutableStateOf<String?>(null) }
    var manualVisitPlaceId by rememberSaveable { mutableStateOf<String?>(null) }
    var manualVisitOpen by rememberSaveable { mutableStateOf(false) }
    var manualVisitSaving by androidx.compose.runtime.remember { mutableStateOf(false) }
    var manualVisitError by androidx.compose.runtime.remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(manualVisitOpen) { manualVisitError = null }
    var handledManualRequest by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(manualRequest) {
        if (manualRequest > handledManualRequest) {
            handledManualRequest = manualRequest
            manualVisitPlaceId = null
            manualVisitOpen = true
        }
    }
    var geofencePlaceId by rememberSaveable { mutableStateOf<String?>(null) }
    val visitsListState: LazyListState = rememberLazyListState()
    val destinationState = rememberSaveableStateHolder()
    var detailFromExplore by rememberSaveable { mutableStateOf(false) }
    val destination = runCatching { AppDestination.valueOf(destinationName) }.getOrDefault(AppDestination.HOME)
    fun resolveItem(id: String): PlaceListUiModel? = state.placeItems.firstOrNull { it.place.uuid == id }
        ?: state.places.firstOrNull { it.uuid == id }?.let { place ->
            com.gernalix.luoghi.capsules.places.PlaceListUiMapper.map(listOf(place), state.stats.places,
                state.visits, state.placeSort, state.currentListLocation).single()
        }
    val detailPlaceId = selectedPlaceId
    val selectedItem = detailPlaceId?.let(::resolveItem)
    val pendingDelete = pendingDeletePlaceId?.let { id -> state.placeItems.firstOrNull { it.place.uuid == id } }

    var initialNavigationHandled by rememberSaveable(initialPlaceId) { mutableStateOf(false) }
    LaunchedEffect(initialPlaceId, state.dataLoaded) {
        if (!initialNavigationHandled && state.dataLoaded && initialPlaceId != null) {
            val resolvedId = if (state.places.any { it.uuid == initialPlaceId }) initialPlaceId else withContext(Dispatchers.IO) {
                com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule(context)
                    .localKey("places/place", initialPlaceId)
            }
            val resolved = state.places.firstOrNull { it.uuid == resolvedId }
            if (resolved != null) {
                initialNavigationHandled = true
                selectedPlaceId = resolved.uuid
                destinationName = AppDestination.PLACE_DETAIL.name
                if (initialEdit) {
                    vm.editPlace(resolved)
                    editorOpen = true
                }
            }
        }
    }

    fun openHome() {
        destinationName = AppDestination.HOME.name
        selectedPlaceId = null
        visitsFilterPlaceId = null
        initialVisitId = null
    }
    fun openDetail(item: PlaceListUiModel) {
        detailFromExplore = destination == AppDestination.EXPLORE
        selectedPlaceId = item.place.uuid
        destinationName = AppDestination.PLACE_DETAIL.name
    }
    fun openVisits(placeId: String? = null, visitId: String? = null) {
        visitsFilterPlaceId = placeId
        initialVisitId = visitId
        destinationName = AppDestination.VISITS.name
    }
    fun edit(item: PlaceListUiModel) {
        vm.editPlace(item.place)
        editorOpen = true
    }
    fun showMap(item: PlaceListUiModel) {
        context.startActivity(MapViewerCapsule.globalMapIntent(context, listOf(item.place)))
    }
    fun navigateBack() {
        when (destination) {
            AppDestination.HOME -> Unit
            AppDestination.EXPLORE, AppDestination.PUBLIC -> openHome()
            AppDestination.PLACE_DETAIL -> if (detailFromExplore) destinationName = AppDestination.EXPLORE.name else openHome()

            AppDestination.VISITS -> {
                val detail = visitsFilterPlaceId?.let(::resolveItem)
                if (detail != null) openDetail(detail) else openHome()
            }
        }
    }

    LaunchedEffect(state.checkIn.pendingCheckInLocation, state.checkIn.message) {
        if (state.checkIn.pendingCheckInLocation != null && state.checkIn.message == CheckInMessage.UNKNOWN_PLACE) {
            editorOpen = true
        }
    }
    val detailMissing = state.dataLoaded && detailPlaceId != null && selectedItem == null
    LaunchedEffect(detailPlaceId, detailMissing) {
        if (detailMissing && selectedPlaceId == detailPlaceId) {
            openHome()
        }
    }
    BackHandler(enabled = destination != AppDestination.HOME, onBack = ::navigateBack)
    if (timelineImportFeedback != null) {
        AlertDialog(
            onDismissRequest = { timelineImportFeedback = null },
            title = { Text(stringResource(R.string.timeline_import_title)) },
            text = { Text(timelineImportFeedback.orEmpty()) },
            confirmButton = {
                TextButton(onClick = { timelineImportFeedback = null }) {
                    Text("OK")
                }
            },
        )
    }

    if (placeMergeOpen) PlaceMergeDialog(state.places.filterNot { it.archived }, onDismiss = { placeMergeOpen = false })

    when (destination) {
        AppDestination.HOME -> HomeScreen(
            state = state,
            onManualCheckIn = { manualVisitPlaceId = null; manualVisitOpen = true },
            onImportTimeline = {
                if (!timelineImporting) {
                    timelineDocumentPicker.launch("*/*")
                }
            },
            onMergePlaces = { if (!timelineImporting) placeMergeOpen = true },
            onCheckAction = onCheckAction,
            onAmbiguousCheckIn = vm::selectAmbiguousCheckIn,
            onCancelAmbiguousCheckIn = vm::cancelAmbiguousCheckIn,
            onPlaceQueryChange = vm::updatePlaceQuery,
            onOpenPlace = ::openDetail,
            onEditPlace = ::edit,
            onPlaceVisits = { openVisits(it.place.uuid) },
            onPlaceMap = ::showMap,
            onDeletePlace = { pendingDeletePlaceId = it.place.uuid },
            onSortPlaces = vm::updatePlaceSort,
            onRefreshLocation = vm::refreshListLocation,
            onToggleTagFilter = vm::togglePlaceTagFilter,
            onExplore = { destinationName = AppDestination.EXPLORE.name },
            onCollection = vm::selectCollection,
            onPublicPlaces = { destinationName = AppDestination.PUBLIC.name },
            onGlobalMap = {
                context.startActivity(MapViewerCapsule.globalMapIntent(context, state.placeItems.map { it.place }))
            },
            onGlobalStats = {
                globalStatsOpen = true
                vm.refreshRouteDistanceStats()
            },
            onHistorySearch = {
                context.startActivity(Intent(Intent.ACTION_VIEW, HubDeepLinkContract.moduleHistoryUri("places")).setPackage(context.packageName))
            },
            onOpenVisits = { openVisits(visitId = it) },
            onNewPlace = {
                vm.newPlace()
                editorOpen = true
            },
        )

        AppDestination.PUBLIC -> destinationState.SaveableStateProvider("public") {
            com.gernalix.luoghi.ui.place.PublicPlacesScreen(::openHome) { place ->
                vm.newPlace()
                vm.selectAddressSuggestion(place.asAddressSuggestion())
                editorOpen = true
            }
        }
        AppDestination.EXPLORE -> destinationState.SaveableStateProvider("explore") {
            com.gernalix.luoghi.ui.explore.ExplorePlacesScreen(state.places.filterNot { it.archived }, ::openHome) { place ->
                resolveItem(place.uuid)?.let(::openDetail)
            }
        }
        AppDestination.PLACE_DETAIL -> selectedItem?.let { item ->
            PlaceDetailScreen(
                item = item,
                stats = state.stats.places.firstOrNull { it.place.uuid == item.place.uuid },
                onBack = ::navigateBack,
                onEdit = { edit(item) },
                onMap = { showMap(item) },
                onHistory = {
                    openVisits(item.place.uuid)
                },
                onCheckInNow = { vm.manualCheckIn(item.place.uuid) },
                onAddManualVisit = { manualVisitPlaceId = item.place.uuid; manualVisitOpen = true },
                onAlerts = {
                    context.startActivity(
                        UnifiedAlertsRoute.intent(context, UnifiedAlertsRoute.Filter.PLACES, item.place.uuid)
                    )
                },
                onGeofenceSettings = { geofencePlaceId = item.place.uuid },
                collection = item.place.collection(state.historicalIds),
                onMove = { vm.movePlace(item.place.uuid, it) },
            )
        }
        AppDestination.VISITS -> {
            val filterName = visitsFilterPlaceId?.let { id ->
                resolveItem(id)?.place?.nickname
            }
            VisitsScreen(
                visits = state.visits,
                events = state.checkIn.events,
                isLoading = !state.dataLoaded,
                filterPlaceId = visitsFilterPlaceId,
                filterPlaceName = filterName,
                places = state.places,
                initialVisitId = initialVisitId,
                listState = visitsListState,
                onBack = ::navigateBack,
                onEditEvent = vm::editHistoryEvent,
                onDeleteEvent = vm::deleteHistoryEvent,
                onDeleteVisit = vm::deleteHistorySession,
            )
        }
    }

    val savedPlace = placeSaveState as? PlaceSaveState.Saved
    LaunchedEffect(savedPlace) {
        if (savedPlace != null && vm.consumePlaceSave(savedPlace) && editorOpen) {
            editorOpen = false
            // Consuming the save clears this effect's key. Finish the handoff in the
            // navigation scope so that a suspended source lookup survives recomposition.
            scope.launch {
                try {
                    if (savedPlace.createSinceWhen) {
                        PlacesHubAdapter(context).sinceWhenSource(savedPlace.uuid)
                            ?.let { context.launchSinceWhenCreate(it, savedPlace.selectedSourceId) }
                    }
                } finally {
                    if (visit != null) onVisitSaved()
                }
            }
        }
    }
    if (editorOpen && savedPlace == null && state.placeEditorSession == vm.placeEditorSession) key(state.placeEditorSession) {
        val session = state.placeEditorSession
        val editorLocationPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { grants ->
            if (editorOpen && state.form.uuid == null && vm.acceptsPlaceEditorResult(session)) {
                if (grants.values.any { it }) vm.useCurrentPlaceLocation()
                else vm.onPlaceLocationPermissionDenied()
            }
        }
        PlaceEditorDialog(
            form = state.form,
            addressState = state.addressAutocomplete,
            saving = placeSaveState == PlaceSaveState.Saving,
            saveError = when (val saveState = placeSaveState) {
                is PlaceSaveState.Rejected -> when (saveState.conflict) {
                    PlaceEditConflict.Missing -> R.string.place_save_missing
                    PlaceEditConflict.Changed -> R.string.place_save_changed
                    PlaceEditConflict.Duplicate -> R.string.place_save_duplicate
                }
                PlaceSaveState.CheckInOverlap -> R.string.place_save_checkin_overlap
                PlaceSaveState.Failed -> R.string.place_save_failed
                else -> null
            },
            onAddressChange = vm::updateAddress,
            onAddressSuggestion = vm::selectAddressSuggestion,
            onUseCurrentLocation = {
                if (vm.acceptsPlaceEditorResult(session)) {
                    if (hasAnyLocationPermission(context)) vm.useCurrentPlaceLocation()
                    else editorLocationPermissionLauncher.launch(arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                    ))
                }
            },
            onUseAddressLocation = vm::usePlaceAddressLocation,
            onNicknameChange = vm::updateNickname,
            onRadiusChange = vm::updateRadius,
            onNotesChange = vm::updateNotes,
            onPhotoChange = { reference ->
                if (editorOpen && vm.acceptsPlaceEditorResult(session)) vm.updatePhotoUri(reference)
            },
            onTagsChange = vm::updatePlaceTags,
            visitDetectedAt = visit?.at,
            onSave = { createSinceWhen, sourceId ->
                if (visit == null) vm.savePlace(createSinceWhen, sourceId)
                else vm.savePlace(createSinceWhen, sourceId, saveAndCheckIn = { draft ->
                    visit.saveAndCheckIn(context.applicationContext, draft, System.currentTimeMillis())
                })
            },
            onSavePlaceOnly = if (visit == null && placeSaveState == PlaceSaveState.CheckInOverlap) {
                { createSinceWhen, sourceId -> vm.savePlace(createSinceWhen, sourceId, saveWithoutCheckIn = true) }
            } else null,
            onDismiss = {
                editorOpen = false
                vm.newPlace()
                if (visit != null) onVisitCancelled()
            },
        )
    }
    if (globalStatsOpen) {
        GlobalStatsDialog(state = state, onDismiss = { globalStatsOpen = false })
    }
    state.placeDeleteMessage?.let { message ->
        AlertDialog(
            onDismissRequest = vm::clearPlaceDeleteMessage,
            title = { Text(stringResource(R.string.delete_place)) },
            text = {
                Text(
                    stringResource(
                        when (message) {
                            PlaceDeleteMessage.DELETED -> R.string.delete_place_deleted
                            PlaceDeleteMessage.ARCHIVED_REFERENCED -> R.string.delete_place_archived_referenced
                            PlaceDeleteMessage.NOT_FOUND -> R.string.delete_place_not_found
                        }
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = vm::clearPlaceDeleteMessage) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
    pendingDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDeletePlaceId = null },
            title = { Text(stringResource(R.string.delete_place)) },
            text = { Text(stringResource(R.string.delete_place_confirm_format, item.place.nickname)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deletePlace(item.place.uuid)
                        pendingDeletePlaceId = null
                    },
                ) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeletePlaceId = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    if (manualVisitOpen && state.dataLoaded) {
        ManualVisitDialog(
            places = state.places.filterNot { it.archived },
            initialPlaceId = manualVisitPlaceId,
            saving = manualVisitSaving,
            errorMessage = manualVisitError?.let { stringResource(it) },
            onDismiss = { if (!manualVisitSaving) manualVisitOpen = false },
            onSave = { placeId, checkInAt, checkOutAt, notes ->
                manualVisitSaving = true
                manualVisitError = null
                vm.addManualVisit(placeId, checkInAt, checkOutAt, notes) { result ->
                    manualVisitSaving = false
                    if (result is com.gernalix.luoghi.capsules.checkin.HistoryMutationResult.Success) {
                        manualVisitOpen = false
                    } else {
                        manualVisitError = when ((result as? com.gernalix.luoghi.capsules.checkin.HistoryMutationResult.Failure)?.error) {
                            com.gernalix.luoghi.capsules.checkin.HistoryValidationError.OVERLAP -> R.string.history_error_overlap
                            com.gernalix.luoghi.capsules.checkin.HistoryValidationError.DUPLICATE -> R.string.history_error_duplicate
                            else -> R.string.manual_visit_save_failed
                        }
                    }
                }
            },
        )
    }
    geofencePlaceId?.let { placeId ->
        val place = state.places.firstOrNull { it.uuid == placeId && !it.archived }
        if (place != null) {
            GeofenceSettingsDialog(
                place = place,
                initial = state.geofenceConfigs[placeId] ?: PlaceGeofenceConfigEntity(placeUuid = placeId),
                onDismiss = { geofencePlaceId = null },
                onSave = {
                    vm.saveGeofenceConfig(it)
                    geofencePlaceId = null
                },
            )
        }
    }
    state.geofenceMessage?.let { message ->
        AlertDialog(
            onDismissRequest = vm::clearGeofenceMessage,
            title = { Text(stringResource(R.string.geofence_settings)) },
            text = {
                Text(
                    stringResource(
                        when (message) {
                            GeofenceMessage.SAVED -> R.string.geofence_saved
                            GeofenceMessage.CAPACITY_EXCEEDED -> R.string.geofence_capacity
                            GeofenceMessage.WAITING_FOR_LOCATION -> R.string.geofence_waiting_for_location
                            GeofenceMessage.PERMISSION_MISSING -> R.string.geofence_permission_missing
                            GeofenceMessage.COORDINATES_MISSING -> R.string.geofence_coordinates_required
                            GeofenceMessage.REGISTRATION_FAILED -> R.string.geofence_registration_failed
                        }
                    )
                )
            },
            confirmButton = { TextButton(onClick = vm::clearGeofenceMessage) { Text(stringResource(R.string.close)) } },
        )
    }
}

@Composable
private fun ManualVisitDialog(
    places: List<com.gernalix.luoghi.data.PlaceEntity>,
    initialPlaceId: String?,
    saving: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSave: (String, Long, Long?, String?) -> Unit,
) {
    var selectedPlaceId by rememberSaveable { mutableStateOf(initialPlaceId) }
    var placeQuery by rememberSaveable { mutableStateOf("") }
    var choosingPlace by rememberSaveable { mutableStateOf(initialPlaceId == null) }
    var intervalFailed by rememberSaveable { mutableStateOf(false) }
    val selectedPlace = places.firstOrNull { it.uuid == selectedPlaceId }
    var checkInText by rememberSaveable {
        mutableStateOf(formatVisitTimestampForInput(System.currentTimeMillis()))
    }
    var checkOutText by rememberSaveable {
        mutableStateOf(formatVisitTimestampForInput(System.currentTimeMillis() + 3_600_000L))
    }
    var notesText by rememberSaveable { mutableStateOf("") }
    var parseFailed by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.manual_check_in)) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { choosingPlace = !choosingPlace }) {
                    Text(selectedPlace?.nickname ?: stringResource(R.string.manual_visit_choose_place))
                }
                if (choosingPlace) {
                    com.gernalix.personalhub.core.ui.HubSearchField(
                        value = placeQuery, onValueChange = { placeQuery = it },
                        label = stringResource(R.string.manual_visit_place),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    LazyColumn(Modifier.heightIn(max = 160.dp)) {
                        items(places.filter { it.nickname.contains(placeQuery, true) || it.address.orEmpty().contains(placeQuery, true) }
                            .sortedBy { it.nickname.lowercase(java.util.Locale.ROOT) }, key = { it.uuid }) { place ->
                                TextButton(onClick = { selectedPlaceId = place.uuid; choosingPlace = false }) {
                                    Text(listOfNotNull(place.nickname, place.address?.takeIf { it.isNotBlank() }).joinToString(" · "))
                                }
                            }
                    }
                }
                if (places.isEmpty()) Text(stringResource(R.string.manual_visit_no_places))
                errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (parseFailed) Text(stringResource(R.string.history_timestamp_invalid), color = MaterialTheme.colorScheme.error)
                if (intervalFailed) Text(stringResource(R.string.manual_visit_invalid_interval), color = MaterialTheme.colorScheme.error)
                com.gernalix.personalhub.core.ui.HubOutlinedTextField(
                    value = checkInText,
                    onValueChange = {
                        checkInText = it
                        parseFailed = false
                        intervalFailed = false
                    },
                    label = { Text(stringResource(R.string.manual_visit_check_in)) },
                    supportingText = { Text(stringResource(R.string.history_timestamp_hint)) },
                    isError = parseFailed,
                    modifier = Modifier.fillMaxWidth(),
                )
                com.gernalix.personalhub.core.ui.HubOutlinedTextField(
                    value = checkOutText,
                    onValueChange = {
                        checkOutText = it
                        parseFailed = false
                        intervalFailed = false
                    },
                    label = { Text(stringResource(R.string.manual_visit_check_out)) },
                    supportingText = { Text(stringResource(R.string.manual_visit_open_hint)) },
                    isError = parseFailed,
                    modifier = Modifier.fillMaxWidth(),
                )
                com.gernalix.personalhub.core.ui.HubOutlinedTextField(
                    value = notesText,
                    onValueChange = { notesText = it },
                    label = { Text(stringResource(R.string.notes)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = selectedPlace != null && !saving, onClick = {
                val checkIn = parseVisitTimestampInput(checkInText)
                val checkOut = checkOutText.trim().takeIf { it.isNotEmpty() }?.let { parseVisitTimestampInput(it) }
                if (checkIn == null || (checkOutText.isNotBlank() && checkOut == null)) {
                    parseFailed = true
                } else if (checkOut != null && checkOut <= checkIn) {
                    intervalFailed = true
                } else {
                    onSave(requireNotNull(selectedPlace).uuid, checkIn, checkOut, notesText)
                }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun GeofenceSettingsDialog(
    place: com.gernalix.luoghi.data.PlaceEntity,
    initial: PlaceGeofenceConfigEntity,
    onDismiss: () -> Unit,
    onSave: (PlaceGeofenceConfigEntity) -> Unit,
) {
    if (BuildConfig.PLAY_DISTRIBUTION) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.geofence_settings)) },
            text = { Text(stringResource(R.string.geofence_play_unavailable)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
        )
        return
    }
    var enabled by rememberSaveable(initial.placeUuid) { mutableStateOf(initial.enabled) }
    var enterEnabled by rememberSaveable(initial.placeUuid) { mutableStateOf(initial.enterEnabled) }
    var exitEnabled by rememberSaveable(initial.placeUuid) { mutableStateOf(initial.exitEnabled) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.geofence_settings)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(place.nickname.ifBlank { stringResource(R.string.unnamed_place) }, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.geofence_radius_help,
                    com.gernalix.luoghi.capsules.checkin.CheckInPolicy.effectiveRadiusM(place).toInt()),
                    style = MaterialTheme.typography.bodySmall)
                if (place.lat == null || place.lon == null) {
                    Text(stringResource(R.string.geofence_coordinates_required), color = MaterialTheme.colorScheme.error)
                }
                CheckRow(checked = enabled, label = stringResource(R.string.geofence_enabled), onCheckedChange = { enabled = it })
                Text(stringResource(R.string.geofence_background_disclosure), style = MaterialTheme.typography.bodySmall)
                if (enabled && !com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar.hasBackgroundLocationPermission(LocalContext.current)) {
                    val context = LocalContext.current
                    Text(stringResource(R.string.geofence_permission_guidance), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = {
                        context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", context.packageName, null)))
                    }) { Text(stringResource(R.string.geofence_open_app_settings)) }
                }
                CheckRow(enterEnabled, stringResource(R.string.geofence_prompt_arrival), enabled) { enterEnabled = it }
                CheckRow(exitEnabled, stringResource(R.string.geofence_prompt_departure), enabled) { exitEnabled = it }
                Text(stringResource(R.string.geofence_overlap_help), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.geofence_manual_alerts_help), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    initial.copy(
                        enabled = enabled,
                        enterEnabled = enterEnabled,
                        exitEnabled = exitEnabled,
                    )
                )
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun CheckRow(checked: Boolean, label: String, enabled: Boolean = true, onCheckedChange: (Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, enabled = enabled, onCheckedChange = null)
        Text(label)
    }
}

private fun hasAnyLocationPermission(context: android.content.Context): Boolean =
    (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) ||
        (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED)
