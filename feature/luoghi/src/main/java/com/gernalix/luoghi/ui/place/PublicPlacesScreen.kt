package com.gernalix.luoghi.ui.place

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestion
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource
import com.gernalix.luoghi.capsules.places.PlaceAutoTags
import com.gernalix.personalhub.core.location.PlaceCatalogFile
import com.gernalix.personalhub.core.location.PublicPlace
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import com.gernalix.personalhub.core.ui.HubSearchField
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun PublicPlace.asAddressSuggestion() = AddressSuggestion(
    id, title, details, AddressSuggestionSource.PublicPlace,
    address.ifBlank { "$title, $details" }, latitude, longitude, suggestedRadiusM = radiusM,
)

@Composable
internal fun AddressResultsCredit(source: AddressSuggestionSource) {
    when (source) {
        AddressSuggestionSource.Copenhagen, AddressSuggestionSource.PublicPlace -> {
            val credit = stringResource(R.string.public_credit)
            Text(remember(credit) { AnnotatedString.fromHtml(credit) },
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AddressSuggestionSource.AndroidGeocoder ->
            Text(stringResource(R.string.address_suggestions_android), style = MaterialTheme.typography.bodySmall)
        else -> Unit
    }
}

private data class Directory(
    val entries: List<PublicPlace>,
    val placesDate: String,
    val streetsDate: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PublicPlacesScreen(onBack: () -> Unit, onAdd: (PublicPlace) -> Unit) {
    val app = LocalContext.current.applicationContext
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val directory by produceState<Directory?>(null, app) {
        value = withContext(Dispatchers.IO) {
            val catalog = PublicPlaceCatalog.get(app)
            val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
            fun stamp(file: PlaceCatalogFile) = date.format(Date(file.effectiveDate(app)))
            Directory(catalog.places.sortedBy { it.title.lowercase() },
                stamp(PlaceCatalogFile.PLACES), stamp(PlaceCatalogFile.ADDRESSES))
        }
    }
    val entries = directory?.entries
    // Cache only normalized, public tag text for this screen. Keep typing off the UI thread.
    val keywords = remember(entries) { java.util.concurrent.ConcurrentHashMap<String, String>() }
    val results by produceState<List<PublicPlace>?>(null, query, entries) {
        val all = entries ?: return@produceState
        if (query.isBlank()) {
            value = all
        } else {
            value = null
            val terms = PublicPlaceCatalog.words(query)
            delay(170)
            value = withContext(Dispatchers.Default) {
                all.filter { place ->
                    ensureActive()
                    place.matches(terms) {
                        keywords.getOrPut(place.osmId) {
                            PublicPlaceCatalog.words(PlaceAutoTags.from(place).joinToString(" ")).joinToString(" ")
                        }
                    }
                }
            }
        }
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.public_heading)) }, navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.navigate_back))
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HubSearchField(value = query, onValueChange = { query = it },
                placeholder = stringResource(R.string.public_query), showSearchIcon = true,
                modifier = Modifier.fillMaxWidth().testTag("places-public-search"))
            directory?.let { data ->
                Text(stringResource(R.string.public_total, results?.size ?: data.entries.size),
                    style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.public_catalog_date, data.placesDate, data.streetsDate),
                    style = MaterialTheme.typography.labelSmall)
            }
            AddressResultsCredit(AddressSuggestionSource.PublicPlace)
            val current = results
            when {
                current == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                current.isEmpty() -> Text(stringResource(R.string.public_empty))
                else -> key(query) {
                    LazyColumn(Modifier.weight(1f)) {
                        items(current, key = { it.id }) { place ->
                            ListItem(
                                headlineContent = { Text(place.displayName) },
                                supportingContent = {
                                    Text(place.type.replace('_', ' ') + " · " + place.details)
                                },
                                modifier = Modifier.clickable { selected = place.id }.testTag("public-${place.id}"),
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
    val place = remember(entries, selected) { selected?.let { id -> entries?.find { it.id == id } } }
    if (place != null) PublicPlaceDetails(place, onDismiss = { selected = null }) {
        selected = null
        onAdd(place)
    }
}

@Composable
private fun PublicPlaceDetails(place: PublicPlace, onDismiss: () -> Unit, onAdd: () -> Unit) {
    val attributes = remember(place) {
        val data = JSONObject(place.attributes)
        data.keys().asSequence().sorted().map { key ->
            key.replace('_', ' ').replaceFirstChar { it.uppercase() } + " · " + data.optString(key)
        }.toList()
    }
    HubInputAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(place.displayName) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (place.missingSince != 0L) Text(stringResource(R.string.public_missing),
                    color = MaterialTheme.colorScheme.error)
                if (place.address.isNotBlank()) Text(place.address)
                Text(place.category.replace('_', ' ') + " · " + place.type.replace('_', ' '))
                Text(stringResource(R.string.public_coords, place.latitude, place.longitude))
                Text(stringResource(if (place.extentM > 0) R.string.public_radius_outline else R.string.public_radius_type,
                    place.radiusM), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.public_tags), style = MaterialTheme.typography.titleSmall)
                Text(remember(place) { PlaceAutoTags.from(place).joinToString(" · ") },
                    color = MaterialTheme.colorScheme.primary)
                HorizontalDivider()
                attributes.forEach { Text(it) }
                Text("OpenStreetMap · ${place.osmId}", style = MaterialTheme.typography.labelSmall)
                AddressResultsCredit(AddressSuggestionSource.PublicPlace)
            }
        },
        confirmButton = { TextButton(onClick = onAdd) { Text(stringResource(R.string.public_add)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}
