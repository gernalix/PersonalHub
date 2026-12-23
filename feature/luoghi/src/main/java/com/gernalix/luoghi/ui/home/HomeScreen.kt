package com.gernalix.luoghi.ui.home

import com.gernalix.luoghi.data.PlaceCollection
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import com.gernalix.luoghi.ui.visits.WhereWasIDialog
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.List
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material3.Button
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.ClipEntry
import android.content.ClipData
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.CHECKIN_BUTTON_TAG
import com.gernalix.luoghi.CheckInHomeState
import com.gernalix.luoghi.CheckInMessage
import com.gernalix.luoghi.HomeUiState
import com.gernalix.luoghi.R
import com.gernalix.personalhub.core.hubcontext.HubTagFilter
import kotlinx.coroutines.launch
import com.gernalix.luoghi.capsules.places.PlaceListUiModel
import com.gernalix.luoghi.capsules.places.PlaceSortCriterion
import com.gernalix.luoghi.capsules.places.PlaceSortDirection
import com.gernalix.luoghi.capsules.places.PlaceSortState
import com.gernalix.luoghi.data.CheckInAttemptCandidateEntity
import com.gernalix.luoghi.data.CheckInAttemptDiagnostic
import com.gernalix.luoghi.ui.common.localizedTime
import com.gernalix.luoghi.ui.places.PlaceListItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: HomeUiState,
    onCheckAction: () -> Unit,
    onAmbiguousCheckIn: (String) -> Unit,
    onCancelAmbiguousCheckIn: () -> Unit,
    onOpenPlace: (PlaceListUiModel) -> Unit,
    onEditPlace: (PlaceListUiModel) -> Unit,
    onPlaceVisits: (PlaceListUiModel) -> Unit,
    onPlaceMap: (PlaceListUiModel) -> Unit,
    onDeletePlace: (PlaceListUiModel) -> Unit,
    onSortPlaces: (PlaceSortCriterion, PlaceSortDirection) -> Unit,
    onPlaceQueryChange: (String) -> Unit,
    onRefreshLocation: () -> Unit,
    onToggleTagFilter: (HubTagFilter) -> Unit,
    onExplore: () -> Unit,
    onGlobalMap: () -> Unit,
    onGlobalStats: () -> Unit,
    onHistorySearch: () -> Unit,
    onOpenVisits: (String?) -> Unit,
    onNewPlace: () -> Unit,
    onManualCheckIn: () -> Unit,
    onImportTimeline: () -> Unit,
    onMergePlaces: () -> Unit,
    onPublicPlaces: () -> Unit = {},
    onCollection: (PlaceCollection) -> Unit = {},
) {
    // Echo edits synchronously. The derived Room/statistics flow can acknowledge
    // them later; feeding its older value back to the IME can discard an edit.
    // Keep this outside the lazy item so scrolling cannot discard the draft.
    var placeQueryDraft by rememberSaveable { mutableStateOf(state.placeQuery) }
    LaunchedEffect(Unit) { onPlaceQueryChange(placeQueryDraft) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var whereWasIOpen by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var tagsOpen by rememberSaveable { mutableStateOf(false) }
    var recentVisitsOpen by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val availableTags = state.placeTags.filterNot { it.archived }
    val tagCounts = remember(state.placeItems, state.placeTagIds) {
        com.gernalix.luoghi.capsules.places.PlaceSearch.countTaggedRecords(
            state.placeItems.map { it.place.uuid }, state.placeTagIds,
        )
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.home_title),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                actions = {
                    FilledTonalIconButton(onClick = onNewPlace) {
                        Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.new_place))
                    }
                    Box {
                        IconButton(
                            onClick = { menuOpen = true },
                            modifier = Modifier.testTag("places-home-menu"),
                        ) {
                            Icon(Icons.Outlined.MoreVert, contentDescription = stringResource(R.string.places_more_actions))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.where_was_i)) },
                                modifier = Modifier.testTag("places-where-was-i"),
                                onClick = { menuOpen = false; whereWasIOpen = true },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.recent_visits)) },
                                onClick = { menuOpen = false; recentVisitsOpen = true },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.view_all_history)) },
                                onClick = { menuOpen = false; onOpenVisits(null) },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.history_search)) },
                                onClick = { menuOpen = false; onHistorySearch() },
                            )
                            androidx.compose.material3.HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.timeline_import_action)) },
                                enabled = state.dataLoaded,
                                modifier = Modifier.testTag("places-import-google-timeline"),
                                onClick = { menuOpen = false; onImportTimeline() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.places_merge_menu)) },
                                enabled = state.dataLoaded && state.places.count { !it.archived } > 1,
                                modifier = Modifier.testTag("places-merge"),
                                onClick = { menuOpen = false; onMergePlaces() },
                            )
                            if (state.checkIn.recentAttempts.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.checkin_diagnostics_open)) },
                                    onClick = { menuOpen = false; diagnosticsOpen = true },
                                )
                            }
                        }
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = true,
                    onClick = { scope.launch { listState.animateScrollToItem(0) } },
                    icon = { Icon(Icons.Outlined.List, contentDescription = null) },
                    label = { Text(stringResource(R.string.places)) },
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onPublicPlaces,
                    modifier = Modifier.testTag("places-public"),
                    icon = { Icon(Icons.Outlined.Place, contentDescription = null) },
                    label = { Text(stringResource(R.string.public_tab)) },
                )
                NavigationBarItem(
                    selected = false,
                    enabled = state.places.isNotEmpty(),
                    onClick = onGlobalMap,
                    icon = { Icon(Icons.Outlined.Map, contentDescription = null) },
                    label = { Text(stringResource(R.string.map)) },
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onExplore,
                    modifier = Modifier.testTag("places-explore"),
                    icon = { Icon(Icons.Outlined.Explore, contentDescription = null) },
                    label = { Text(stringResource(R.string.places_explore_action)) },
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onGlobalStats,
                    icon = { Icon(Icons.Outlined.BarChart, contentDescription = null) },
                    label = { Text(stringResource(R.string.statistics)) },
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .testTag("places-home-list")
                .fillMaxSize()
                .padding(innerPadding),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp),
        ) {
            item(key = "check-in") {
                CheckInPanel(
                    checkIn = state.checkIn,
                    onCheckAction = onCheckAction,
                    onAmbiguousCheckIn = onAmbiguousCheckIn,
                    onCancelAmbiguousCheckIn = onCancelAmbiguousCheckIn,
                    onManualCheckIn = onManualCheckIn,
                    manualCheckInEnabled = state.dataLoaded && state.places.any { !it.archived },
                )
            }
            item(key = "places-query") {
                Column(
                    modifier = Modifier.padding(top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PlaceCollection.entries.forEach { collection ->
                            val label = when (collection) {
                                PlaceCollection.SAVED -> R.string.places_saved
                                PlaceCollection.HISTORICAL -> R.string.places_historical
                                PlaceCollection.ARCHIVE -> R.string.places_archive
                            }
                            FilterChip(
                                selected = state.collection == collection,
                                onClick = { onCollection(collection) },
                                label = { Text(stringResource(label)) },
                            )
                        }
                    }
                    val searchLabel = stringResource(R.string.places_search_compact)
                    com.gernalix.personalhub.core.ui.HubSearchField(
                        value = placeQueryDraft,
                        onValueChange = { value ->
                            placeQueryDraft = value
                            onPlaceQueryChange(value)
                        },
                        placeholder = searchLabel,
                        showSearchIcon = true,
                        modifier = Modifier.fillMaxWidth().testTag("places-live-search")
                            .semantics { contentDescription = searchLabel },
                    )
                    Text(
                        text = stringResource(R.string.places_geodata_attribution),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item(key = "places-controls") {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                            Text(
                                pluralStringResource(R.plurals.places_count, state.placeItems.size, state.placeItems.size),
                                modifier = Modifier.testTag("places-count"),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        PlacesSortBar(
                            sort = state.placeSort,
                            onSortPlaces = onSortPlaces,
                            onRefreshLocation = onRefreshLocation,
                        )
                        if (state.dataLoaded) {
                            TextButton(
                                onClick = { tagsOpen = true },
                                modifier = Modifier.testTag("places-tag-filters-open"),
                            ) {
                                Icon(Icons.Outlined.Tune, contentDescription = null)
                                Text(
                                    if (state.placesWithoutTags) stringResource(R.string.places_filters_count, 1)
                                    else if (state.selectedPlaceTagIds.isEmpty()) stringResource(R.string.places_filters)
                                    else stringResource(R.string.places_filters_count, state.selectedPlaceTagIds.size),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                        if (state.placesWithoutTags || state.selectedPlaceTagIds.isNotEmpty()) {
                            IconButton(onClick = { onToggleTagFilter(HubTagFilter()) },
                                modifier = Modifier.testTag("places-clear-tag-filters")) {
                                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.places_clear_tag_filters))
                            }
                        }
                    }
                    TextButton(
                        onClick = { onOpenVisits(null) },
                        modifier = Modifier.testTag("places-open-visits"),
                    ) { Text(stringResource(R.string.visits_title)) }
                }
                if (state.listLocationUnavailable && state.placeSort.criterion == PlaceSortCriterion.DISTANCE) {
                    Text(
                        stringResource(R.string.sort_distance_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.placeItems.isEmpty()) {
                item(key = "places-empty") {
                    Text(
                        stringResource(R.string.places_no_matches),
                        modifier = Modifier.padding(vertical = 20.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                itemsIndexed(state.placeItems, key = { _, item -> item.place.uuid }) { index, item ->
                    val corners = MaterialTheme.shapes.medium
                    val square = CornerSize(0.dp)
                    val shape = when {
                        state.placeItems.size == 1 -> corners
                        index == 0 -> corners.copy(bottomStart = square, bottomEnd = square)
                        index == state.placeItems.lastIndex -> corners.copy(topStart = square, topEnd = square)
                        else -> null
                    }
                    if (index > 0) HorizontalDivider()
                    Column(
                        modifier = (if (shape != null) Modifier.clip(shape) else Modifier)
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                    ) {
                        PlaceListItem(
                            item = item,
                            showDistance = state.placeSort.criterion == PlaceSortCriterion.DISTANCE,
                            showLastVisit = state.placeSort.criterion == PlaceSortCriterion.LAST_VISIT,
                            onOpen = { onOpenPlace(item) },
                            onEdit = { onEditPlace(item) },
                            onHistory = { onPlaceVisits(item) },
                            onMap = { onPlaceMap(item) },
                            onDelete = { onDeletePlace(item) },
                        )
                        item.place.sourceApp?.takeIf { it.isNotBlank() }?.let { source ->
                            val label = when (source) {
                                "Google Timeline", "Google Maps" -> stringResource(R.string.place_origin_imported, source)
                                "Luoghi" -> stringResource(R.string.place_origin_local)
                                else -> stringResource(R.string.place_origin_recorded, source)
                            }
                            Text(label, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
    if (tagsOpen) {
        AlertDialog(
            onDismissRequest = { tagsOpen = false },
            title = { Text(stringResource(R.string.places_filters)) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = state.placesWithoutTags,
                            onClick = { onToggleTagFilter(HubTagFilter(noTags = !state.placesWithoutTags)) },
                            label = { Text(stringResource(R.string.places_no_tags)) },
                        )
                        availableTags.forEach { tag ->
                            FilterChip(
                                selected = tag.id in state.selectedPlaceTagIds,
                                onClick = {
                                    val selected = state.selectedPlaceTagIds
                                    onToggleTagFilter(HubTagFilter(include = if (tag.id in selected) selected - tag.id else selected + tag.id))
                                },
                                label = { Text(stringResource(R.string.places_tag_record_count, tag.name, tagCounts[tag.id] ?: 0)) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { tagsOpen = false }, modifier = Modifier.testTag("places-tag-filters-close")) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
    if (recentVisitsOpen) {
        AlertDialog(
            onDismissRequest = { recentVisitsOpen = false },
            title = { Text(stringResource(R.string.recent_visits)) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (state.visits.isEmpty()) {
                        Text(stringResource(R.string.history_empty_visits))
                    }
                    state.visits.take(3).forEach { visit ->
                        com.gernalix.luoghi.ui.visits.VisitTimelineItem(
                            visit = visit,
                            onClick = { recentVisitsOpen = false; onOpenVisits(visit.stableId) },
                            showAddress = false,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { recentVisitsOpen = false; onOpenVisits(null) }) {
                    Text(stringResource(R.string.view_all_history))
                }
            },
            dismissButton = {
                TextButton(onClick = { recentVisitsOpen = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
    if (whereWasIOpen) {
        WhereWasIDialog(state.visits, state.places, onDismiss = { whereWasIOpen = false })
    }
    if (diagnosticsOpen) {
        AlertDialog(
            onDismissRequest = { diagnosticsOpen = false },
            title = { Text(stringResource(R.string.checkin_diagnostics_title)) },
            text = { CheckInDiagnosticsContent(state.checkIn.recentAttempts) },
            confirmButton = {
                TextButton(onClick = { diagnosticsOpen = false }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
}

@Composable
private fun CheckInDiagnosticsContent(attempts: List<CheckInAttemptDiagnostic>) {
    val clipboard = LocalClipboard.current
    val clipboardScope = androidx.compose.runtime.rememberCoroutineScope()
    var outcomeFilter by remember { mutableStateOf("") }
    var placeFilter by remember { mutableStateOf("") }
    val filteredAttempts = filteredDiagnosticAttempts(attempts, outcomeFilter, placeFilter)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                com.gernalix.personalhub.core.ui.HubSearchField(
                    value = outcomeFilter,
                    onValueChange = { outcomeFilter = it },
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.checkin_diagnostics_outcome_filter),
                )
                com.gernalix.personalhub.core.ui.HubSearchField(
                    value = placeFilter,
                    onValueChange = { placeFilter = it },
                    modifier = Modifier.weight(1f),
                    label = stringResource(R.string.checkin_diagnostics_place_filter),
                )
            }
        filteredAttempts.take(5).forEach { diagnostic ->
                val attempt = diagnostic.attempt
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(
                                R.string.checkin_diagnostics_row_format,
                                attempt.outcome,
                                attempt.placeName ?: attempt.errorCode ?: stringResource(R.string.checkin_diagnostics_no_place),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            diagnosticDetail(attempt, diagnostic.candidates),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { clipboardScope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("plain text", diagnosticReport(diagnostic)))) } }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.checkin_diagnostics_copy))
                    }
                }
        }
    }
}

@Composable
private fun diagnosticDetail(
    attempt: com.gernalix.luoghi.data.CheckInAttemptWithPlaceName,
    candidates: List<CheckInAttemptCandidateEntity>,
): String {
    val accuracy = attempt.accuracyM?.let { stringResource(R.string.checkin_diagnostics_accuracy_format, it) }
    return listOfNotNull(
        com.gernalix.luoghi.ui.common.localizedTime(attempt.startedAt),
        accuracy,
        attempt.errorMessage,
        candidateSummary(candidates).takeIf { it.isNotBlank() },
    ).joinToString(" - ")
}

fun filteredDiagnosticAttempts(
    attempts: List<CheckInAttemptDiagnostic>,
    outcomeFilter: String,
    placeFilter: String,
): List<CheckInAttemptDiagnostic> {
    val outcomeNeedle = outcomeFilter.trim().lowercase()
    val placeNeedle = placeFilter.trim().lowercase()
    return attempts.filter { diagnostic ->
        val attempt = diagnostic.attempt
        val outcomeMatches = outcomeNeedle.isBlank() || attempt.outcome.lowercase().contains(outcomeNeedle)
        val placeValues = buildList {
            add(attempt.placeName.orEmpty())
            add(attempt.selectedPlaceId.orEmpty())
            add(attempt.matchedPlaceId.orEmpty())
            diagnostic.candidates.forEach { candidate ->
                add(candidate.placeNameSnapshot.orEmpty())
                add(candidate.placeId)
            }
        }
        val placeMatches = placeNeedle.isBlank() || placeValues.any { it.lowercase().contains(placeNeedle) }
        outcomeMatches && placeMatches
    }
}

fun diagnosticReport(diagnostic: CheckInAttemptDiagnostic): String {
    val attempt = diagnostic.attempt
    return buildString {
        appendLine("attempt=${attempt.id}")
        appendLine("outcome=${attempt.outcome}")
        appendLine("stage=${attempt.stage}")
        appendLine("startedAt=${attempt.startedAt}")
        appendLine("finishedAt=${attempt.finishedAt}")
        appendLine("place=${attempt.placeName ?: attempt.selectedPlaceId ?: attempt.matchedPlaceId ?: ""}")
        appendLine("lat=${attempt.lat ?: ""} lon=${attempt.lon ?: ""} accuracyM=${attempt.accuracyM ?: ""}")
        appendLine("error=${attempt.errorCode ?: ""} ${attempt.errorMessage ?: ""}".trim())
        appendLine("candidates=${candidateSummary(diagnostic.candidates)}")
    }
}

fun candidateSummary(candidates: List<CheckInAttemptCandidateEntity>): String =
    candidates.sortedWith(compareBy<CheckInAttemptCandidateEntity> { it.rank }.thenBy { it.distanceM }).joinToString("; ") { candidate ->
        val name = candidate.placeNameSnapshot?.takeIf { it.isNotBlank() } ?: candidate.placeId
        "$name distanceM=${candidate.distanceM} thresholdM=${candidate.thresholdM} rank=${candidate.rank} result=${candidate.result}"
    }

private fun sortLabel(criterion: PlaceSortCriterion): Int = when (criterion) {
    PlaceSortCriterion.DISTANCE -> R.string.sort_distance
    PlaceSortCriterion.LAST_VISIT -> R.string.sort_last_visit
    PlaceSortCriterion.TOTAL_TIME -> R.string.sort_total_time
    PlaceSortCriterion.VISIT_COUNT -> R.string.sort_visit_count
}

@Composable
private fun PlacesSortBar(
    sort: PlaceSortState,
    onSortPlaces: (PlaceSortCriterion, PlaceSortDirection) -> Unit,
    onRefreshLocation: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var helpOpen by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton(
                onClick = { menuOpen = true },
                modifier = Modifier.testTag("places-sort-menu"),
            ) {
                Text(stringResource(sortLabel(sort.criterion)))
                Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                PlaceSortCriterion.entries.forEach { criterion ->
                    DropdownMenuItem(
                        text = { Text(stringResource(sortLabel(criterion))) },
                        trailingIcon = if (criterion == sort.criterion) {
                            { Icon(Icons.Outlined.Check, contentDescription = null) }
                        } else null,
                        onClick = {
                            menuOpen = false
                            onSortPlaces(
                                criterion,
                                if (criterion == sort.criterion) sort.direction.toggle() else defaultDirection(criterion),
                            )
                        },
                    )
                }
                if (sort.criterion == PlaceSortCriterion.DISTANCE) {
                    androidx.compose.material3.HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sort_refresh_location)) },
                        onClick = { menuOpen = false; onRefreshLocation() },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.places_sort_about)) },
                    onClick = { menuOpen = false; helpOpen = true },
                )
            }
        }
        IconButton(
            onClick = { onSortPlaces(sort.criterion, sort.direction.toggle()) },
            modifier = Modifier.testTag("places-sort-direction"),
        ) {
            val ascending = sort.direction == PlaceSortDirection.ASC
            Icon(
                if (ascending) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward,
                contentDescription = stringResource(if (ascending) R.string.sort_ascending else R.string.sort_descending),
            )
        }
    }
    if (helpOpen) AlertDialog(
        onDismissRequest = { helpOpen = false },
        title = { Text(stringResource(R.string.places_sort_about)) },
        text = { Text(stringResource(R.string.places_sort_explanation)) },
        confirmButton = { TextButton(onClick = { helpOpen = false }) { Text(stringResource(android.R.string.ok)) } },
    )
}

private fun PlaceSortDirection.toggle(): PlaceSortDirection =
    if (this == PlaceSortDirection.ASC) PlaceSortDirection.DESC else PlaceSortDirection.ASC

private fun defaultDirection(criterion: PlaceSortCriterion): PlaceSortDirection =
    if (criterion == PlaceSortCriterion.DISTANCE) PlaceSortDirection.ASC else PlaceSortDirection.DESC

@Composable
fun CheckInPanel(
    checkIn: CheckInHomeState,
    onCheckAction: () -> Unit,
    onAmbiguousCheckIn: (String) -> Unit,
    onCancelAmbiguousCheckIn: () -> Unit,
    onManualCheckIn: () -> Unit,
    manualCheckInEnabled: Boolean,
) {
    val active = checkIn.activeVisit
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (active != null) colors.primaryContainer else colors.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(if (active != null) 16.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (active != null) 8.dp else 2.dp),
        ) {
            if (active != null) {
                Column(Modifier.semantics(mergeDescendants = true) {}) {
                    Text(
                        stringResource(R.string.checkin_since_format, localizedTime(active.sinceMs)),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(active.placeName, style = MaterialTheme.typography.headlineSmall)
                }
            } else {
                Text(
                    stringResource(R.string.checkin_not_checked_in),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (active == null || checkIn.message != CheckInMessage.CHECKED_IN ||
                checkIn.messagePlaceName != active.placeName
            ) {
                CheckInMessageText(checkIn)
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onManualCheckIn,
                    enabled = manualCheckInEnabled,
                    modifier = Modifier.testTag("places-manual-check-in"),
                ) { Text(stringResource(R.string.places_manual_checkin_compact)) }
                Button(
                    enabled = !checkIn.working,
                    onClick = onCheckAction,
                    modifier = Modifier.testTag(CHECKIN_BUTTON_TAG),
                ) {
                    Text(
                        when {
                            checkIn.working -> stringResource(R.string.checkin_working)
                            active == null -> stringResource(R.string.checkin_button)
                            else -> stringResource(R.string.checkout_button)
                        }
                    )
                }
            }
        }
    }
    if (checkIn.ambiguousCandidates.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { if (!checkIn.working) onCancelAmbiguousCheckIn() },
            title = { Text(stringResource(R.string.checkin_choose_place)) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp).testTag("places-checkin-choices"),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(checkIn.ambiguousCandidates, key = { it.place.uuid }) { candidate ->
                        OutlinedButton(
                            enabled = !checkIn.working,
                            onClick = { onAmbiguousCheckIn(candidate.place.uuid) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.checkin_candidate_format, candidate.place.nickname, candidate.distanceM))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(enabled = !checkIn.working, onClick = onCancelAmbiguousCheckIn) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun CheckInMessageText(checkIn: CheckInHomeState) {
    val message = checkIn.message ?: return
    val placeName = checkIn.messagePlaceName.orEmpty()
    Text(
        when (message) {
            CheckInMessage.LOCATION_PERMISSION_DENIED -> stringResource(R.string.checkin_permission_denied)
            CheckInMessage.LOCATION_UNAVAILABLE -> stringResource(R.string.checkin_location_unavailable)
            CheckInMessage.VISIT_ACTION_FAILED -> stringResource(R.string.checkin_action_failed)
            CheckInMessage.VISIT_OVERLAP -> stringResource(R.string.checkin_overlap)
            CheckInMessage.CHECKED_IN -> stringResource(R.string.checkin_message_checked_in_format, placeName)
            CheckInMessage.CHECKED_OUT -> stringResource(R.string.checkin_message_checked_out_format, placeName)
            CheckInMessage.UNKNOWN_PLACE -> stringResource(R.string.checkin_unknown_place)
            CheckInMessage.AMBIGUOUS_PLACE -> stringResource(R.string.checkin_ambiguous_place)
        },
        style = MaterialTheme.typography.bodyMedium,
    )
}
