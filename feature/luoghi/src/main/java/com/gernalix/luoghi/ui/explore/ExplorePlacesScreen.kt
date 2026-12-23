package com.gernalix.luoghi.ui.explore

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.gernalix.luoghi.R
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.capsules.addressautocomplete.*
import com.gernalix.luoghi.capsules.explore.PlacesProximity
import com.gernalix.luoghi.capsules.mapviewer.MapViewerCapsule
import com.gernalix.luoghi.capsules.mapviewer.OsmAndReference
import com.gernalix.luoghi.capsules.mapviewer.OsmAndMapPlan
import java.util.Locale
import com.gernalix.luoghi.capsules.places.PlaceSearch
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.ui.common.localizedDistance
import com.gernalix.personalhub.core.ui.HubSearchField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToLong

/** Uses existing address lookup; selecting a temporary reference performs no database writes. */
@Composable
fun ExplorePlacesScreen(places: List<PlaceEntity>, onBack: () -> Unit, onOpenPlace: (PlaceEntity) -> Unit) {
    val context = LocalContext.current
    val source = remember(context) { AddressAutocompleteRepository(context) }
    ExplorePlacesScreen(places, source, onBack, onOpenPlace)
}

@Composable
internal fun ExplorePlacesScreen(
    places: List<PlaceEntity>,
    source: AddressAutocompleteSource,
    onBack: () -> Unit,
    onOpenPlace: (PlaceEntity) -> Unit,
) {
    val context = LocalContext.current
    val unnamedPlace = stringResource(R.string.unnamed_place)
    var query by rememberSaveable { mutableStateOf("") }
    var latitude by rememberSaveable { mutableStateOf<Double?>(null) }
    var longitude by rememberSaveable { mutableStateOf<Double?>(null) }
    var label by rememberSaveable { mutableStateOf("") }
    var referenceId by rememberSaveable { mutableStateOf<String?>(null) }
    var suggestions by remember { mutableStateOf(emptyList<AddressSuggestion>()) }
    var error by remember { mutableStateOf(false) }
    var lookup by remember(source) { mutableStateOf<ReferenceLookup?>(ReferenceLookup(query)) }
    val pending = lookup
    val resolving = pending?.suggestion != null
    val reference = if (validCoordinates(latitude, longitude)) OsmAndReference(latitude!!, longitude!!, label, referenceId) else null
    val ordered = remember(places, reference) { reference?.let { PlacesProximity.ordered(places, it) }.orEmpty() }
    val firstMissingId = remember(ordered) { ordered.firstOrNull { it.distanceMeters == null }?.place?.uuid }
    val saved = remember(places, query, reference) {
        if (reference != null || query.isBlank()) emptyList() else places.filter {
            PlaceSearch.matches(it, emptyList(), query)
        }.sortedWith(compareBy<PlaceEntity> { it.nickname.lowercase(Locale.ROOT) }.thenBy { it.uuid }).take(10)
    }
    LaunchedEffect(pending) {
        if (pending == null || reference != null) return@LaunchedEffect
        val selected = pending.suggestion
        try {
            if (selected == null) {
                if (!AddressAutocompletePolicy.shouldSearch(pending.query, source.isConfigured)) return@LaunchedEffect
                delay(AddressAutocompletePolicy.DEBOUNCE_MS)
                val results = withTimeoutOrNull(AddressAutocompletePolicy.SEARCH_TIMEOUT_MS) { source.search(pending.query) }
                if (lookup === pending) {
                    suggestions = results.orEmpty()
                    error = results == null
                }
            } else {
                val resolved = withTimeoutOrNull(AddressAutocompletePolicy.RESOLVE_TIMEOUT_MS) { source.resolve(selected) }
                if (lookup === pending) {
                    if (resolved != null && validCoordinates(resolved.latitude, resolved.longitude)) {
                        latitude = resolved.latitude
                        longitude = resolved.longitude
                        label = resolved.address
                        query = resolved.address
                        referenceId = null
                        suggestions = emptyList()
                    } else {
                        error = true
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (lookup === pending) error = true
        } finally {
            if (selected != null && lookup === pending) lookup = null
        }
    }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp).testTag("places-explore-list"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.places_action_back)) }
                Text(stringResource(R.string.places_explore_title), style = MaterialTheme.typography.headlineSmall)
            }
        }
        item {
            HubSearchField(value = query, onValueChange = {
                if (lookup?.suggestion != null) source.resetSession()
                lookup = ReferenceLookup(it)
                query = it
                latitude = null
                longitude = null
                referenceId = null
                suggestions = emptyList()
                error = false
            }, label = stringResource(R.string.places_explore_reference_hint), modifier = Modifier.fillMaxWidth().testTag("explore-reference-search"))
        }
        items(saved, key = { "saved:${it.uuid}" }) { place ->
            TextButton(enabled = !resolving && validCoordinates(place.lat, place.lon), onClick = {
                lookup = null
                latitude = place.lat; longitude = place.lon; label = place.nickname.ifBlank { unnamedPlace }; referenceId = place.uuid
                query = label; suggestions = emptyList()
                error = false
            }, modifier = Modifier.fillMaxWidth()) { Text(place.nickname.ifBlank { unnamedPlace } + (place.address?.let { " · $it" } ?: "")) }
        }
        suggestions.firstOrNull()?.let { first ->
            item { com.gernalix.luoghi.ui.place.AddressResultsCredit(first.source) }
        }
        items(suggestions, key = { "address:${it.placeId}" }) { suggestion ->
            TextButton(enabled = !resolving, onClick = {
                lookup = ReferenceLookup(query, suggestion)
                error = false
            }, modifier = Modifier.fillMaxWidth()) {
                Text(listOf(suggestion.primaryText, suggestion.secondaryText).filter(String::isNotBlank).joinToString(" · "))
            }
        }
        if (resolving) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (error) item { Text(stringResource(R.string.places_explore_lookup_failed), color = MaterialTheme.colorScheme.error) }
        if (reference == null) item {
            Text(stringResource(R.string.places_explore_reference_help))
        } else {
            item {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.places_explore_distance_help))
                Button(onClick = { context.startActivity(MapViewerCapsule.exploreMapIntent(context, reference)) }, modifier = Modifier.testTag("explore-open-osmand")) {
                    Text(stringResource(R.string.places_explore_open_map))
                }
            }
            items(ordered, key = { "nearby:${it.place.uuid}" }) { nearby ->
                if (nearby.distanceMeters == null && firstMissingId == nearby.place.uuid) {
                    Text(stringResource(R.string.places_explore_missing_heading), style = MaterialTheme.typography.titleMedium)
                }
                OutlinedCard(onClick = { onOpenPlace(nearby.place) }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(nearby.place.nickname.ifBlank { unnamedPlace })
                        Text(nearby.distanceMeters?.roundToLong()?.let { localizedDistance(it) } ?: stringResource(R.string.places_explore_missing_value),
                            modifier = Modifier.fillMaxWidth().testTag("explore-place-distance-${nearby.place.uuid}"))
                    }
                }
            }
        }
    }
}

// Each edit or selection creates a distinct request, even when the query text repeats.
private class ReferenceLookup(val query: String, val suggestion: AddressSuggestion? = null)

private fun validCoordinates(latitude: Double?, longitude: Double?): Boolean =
    latitude != null && longitude != null && OsmAndMapPlan.valid(latitude, longitude)
