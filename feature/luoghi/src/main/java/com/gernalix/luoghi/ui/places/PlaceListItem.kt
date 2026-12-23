package com.gernalix.luoghi.ui.places

import com.gernalix.personalhub.core.ui.reviewSinceWhenCreate

import android.content.Intent
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.core.hubcontext.LocalHubValues
import com.gernalix.personalhub.contracts.database.HubEntityRef
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.places.PlaceListUiModel
import com.gernalix.luoghi.ui.common.localizedDayHeading
import com.gernalix.luoghi.ui.common.localizedDuration
import com.gernalix.luoghi.ui.common.localizedTime
import com.gernalix.luoghi.ui.common.rememberMinuteNow
import com.gernalix.luoghi.ui.common.visitCount
import com.gernalix.personalhub.core.ui.photo.HubPhoto
import com.gernalix.personalhub.core.ui.photo.HubSquarePhotoThumbnail
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.SinceWhenSourceDescriptor
import com.gernalix.personalhub.contracts.database.SinceWhenTimestampSource

@Composable
fun PlaceListItem(
    item: PlaceListUiModel,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onHistory: () -> Unit,
    onMap: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    showDistance: Boolean = false,
    showLastVisit: Boolean = false,
) {
    val place = item.place
    val context = LocalContext.current
    val displayName = place.nickname.ifBlank { stringResource(R.string.unnamed_place) }
    val address = place.address?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.address_not_set)
    val activeNow = rememberMinuteNow(item.activeStartedAt != null)
    val activeDuration = item.activeStartedAt?.let { localizedDuration((activeNow - it).coerceAtLeast(0L)) }
    val totalDuration = localizedDuration(item.totalTimeMs)
    val visits = visitCount(item.visitCount)
    val sinceWhenAddedToPh = stringResource(R.string.since_when_added_to_ph)
    val distance = if (!showDistance) null else item.distanceMeters?.let {
        stringResource(R.string.place_distance_format, com.gernalix.luoghi.ui.common.localizedDistance(it))
    } ?: if (showDistance) {
        val lat = place.lat
        val lon = place.lon
        stringResource(if (lat != null && lon != null && com.gernalix.luoghi.capsules.places.GeoSearch.validCoordinates(lat, lon)) {
            R.string.place_distance_unavailable
        } else {
            R.string.places_explore_missing_value
        })
    } else null
    val metadata = if (activeDuration != null) {
        stringResource(R.string.place_active_meta_format, activeDuration)
    } else if (showLastVisit) {
        val lastVisit = item.lastVisitAt?.let { localizedDayHeading(it) }
        val visitLabel = lastVisit?.let { stringResource(R.string.place_last_visit_compact, it) }
            ?: stringResource(R.string.place_never_visited)
        stringResource(R.string.place_last_visit_meta, visitLabel, visits)
    } else {
        stringResource(R.string.place_compact_meta, totalDuration, visits)
    }
    val arrival = item.activeStartedAt?.let { stringResource(R.string.checkin_since_format, localizedTime(it)) }
    val accessibleMetadata = listOfNotNull(metadata, arrival, distance).joinToString(" · ")
    val accessibility = stringResource(R.string.place_accessibility_format, displayName, address, accessibleMetadata)
    Card(
        onClick = onOpen,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .semantics(mergeDescendants = true) { contentDescription = accessibility },
        shape = RectangleShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val reference = place.photoUri?.takeIf(String::isNotBlank)
            if (reference != null) {
                HubSquarePhotoThumbnail(
                    photo = HubPhoto("place-${place.uuid}", place.uuid, reference, displayName),
                    size = 40.dp,
                    onClick = onOpen,
                )
            } else {
                Icon(
                    Icons.Outlined.LocationOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val owner = HubEntityRef("places","place",place.uuid)
                HubValueText(displayName, LocalHubValues.current.index.field(owner,"place.name"),
                    style = MaterialTheme.typography.bodyLarge, maxLines = 2)
                if (!place.address.isNullOrBlank()) {
                    HubAddressText(
                        address, LocalHubValues.current.index.fields(HubEntityRef("places", "place", place.uuid)), "address",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                    )
                }
                Text(
                    text = metadata,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (item.activeStartedAt != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                HubRecordTags(owner)
                HubValueDetails(LocalHubValues.current.index.fields(owner).filter { it.captionRes != 0 && it.field != "place.name" ||
                    it.field in setOf("address.neighbourhood", "place.type", "place.brand") })
                distance?.let { value ->
                    Text(
                        text = value,
                        modifier = Modifier.fillMaxWidth().testTag("place-distance"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            PlaceOverflowMenu(
                displayName = displayName,
                onEdit = onEdit,
                onHistory = onHistory,
                onMap = onMap,
                canOpenDirections = PlaceDirections.intent(place.address, place.lat, place.lon) != null,
                onDirections = {
                    PlaceDirections.intent(place.address, place.lat, place.lon)?.let { intent ->
                        try {
                            context.startActivity(intent)
                            if (place.address.isNullOrBlank()) {
                                Toast.makeText(context, R.string.place_directions_coordinates, Toast.LENGTH_LONG).show()
                            }
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, R.string.place_directions_unavailable, Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onDelete = onDelete.takeUnless { place.archived },
                onCreateSinceWhen = {
                    val source = SinceWhenSourceDescriptor(
                        entityType = "places/place",
                        entityId = place.uuid,
                        defaultCounterTitle = displayName,
                        timestampSources = listOf(SinceWhenTimestampSource(
                            "added_at",
                            sinceWhenAddedToPh,
                            place.createdAt,
                            true,
                        )),
                    )
                    context.reviewSinceWhenCreate(source)
                },
            )
        }
    }
}

@Composable
private fun PlaceOverflowMenu(
    displayName: String,
    onEdit: () -> Unit,
    onHistory: () -> Unit,
    onMap: () -> Unit,
    canOpenDirections: Boolean,
    onDirections: () -> Unit,
    onDelete: (() -> Unit)?,
    onCreateSinceWhen: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = stringResource(R.string.place_actions_format, displayName),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.edit_place)) },
                leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                onClick = {
                    expanded = false
                    onEdit()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.place_history)) },
                leadingIcon = { Icon(Icons.Outlined.History, contentDescription = null) },
                onClick = {
                    expanded = false
                    onHistory()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.map)) },
                leadingIcon = { Icon(Icons.Outlined.Map, contentDescription = null) },
                onClick = {
                    expanded = false
                    onMap()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(if (canOpenDirections) R.string.place_directions else R.string.place_directions_missing_location)) },
                enabled = canOpenDirections,
                leadingIcon = { Icon(Icons.Outlined.Map, contentDescription = null) },
                onClick = {
                    expanded = false
                    onDirections()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.since_when_create_counter)) },
                onClick = {
                    expanded = false
                    onCreateSinceWhen()
                },
            )
            if (onDelete != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                leadingIcon = {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = {
                    expanded = false
                    onDelete()
                },
            )
        }
    }
}
