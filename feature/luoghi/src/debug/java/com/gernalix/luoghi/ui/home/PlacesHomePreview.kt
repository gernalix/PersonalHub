package com.gernalix.luoghi.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.gernalix.luoghi.ActiveVisitUi
import com.gernalix.luoghi.CheckInHomeState
import com.gernalix.luoghi.HomeUiState
import com.gernalix.luoghi.capsules.places.PlaceListUiModel
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.personalhub.core.ui.HubTheme
import java.time.ZonedDateTime

@Preview(name = "Places • active visit", widthDp = 390, heightDp = 800)
@Composable
private fun VisitInProgress() = PlacesPreview(active = true)

@Preview(name = "Places • narrow, large text", widthDp = 320, heightDp = 800, fontScale = 1.3f)
@Composable
private fun LongVisitName() = PlacesPreview(active = true, narrow = true)

@Preview(name = "Places • checked out", widthDp = 390, heightDp = 800)
@Composable
private fun CheckedOut() = PlacesPreview(active = false)

@Composable
private fun PlacesPreview(active: Boolean, narrow: Boolean = false) {
    val now = ZonedDateTime.now()
    val morning = now.withHour(9).withMinute(15).withSecond(0)
    val start = (if (morning > now) morning.minusDays(1) else morning).toInstant().toEpochMilli()
    val first = if (narrow) "Glasshouse botanical garden" else "Glasshouse"
    val places = listOf(first, "Harbour library", "Pine studio").mapIndexed { index, name ->
        PlaceEntity(uuid = "preview-$index", nickname = name)
    }
    val visit = if (active) ActiveVisitUi(1, places.first().uuid, first, start) else null
    val state = HomeUiState(
        dataLoaded = true,
        places = places,
        placeItems = places.mapIndexed { index, place ->
            PlaceListUiModel(
                place = place,
                totalTimeMs = 3_600_000L,
                visitCount = 1,
                lastVisitAt = if (index == 0) start else now.minusDays(index.toLong()).toInstant().toEpochMilli(),
                activeStartedAt = visit?.takeIf { it.placeUuid == place.uuid }?.sinceMs,
                distanceMeters = null,
            )
        },
        checkIn = CheckInHomeState(activeVisit = visit),
    )
    HubTheme(darkTheme = narrow) {
        HomeScreen(
            state = state,
            onCheckAction = {}, onAmbiguousCheckIn = {}, onCancelAmbiguousCheckIn = {},
            onOpenPlace = {}, onEditPlace = {}, onPlaceVisits = {}, onPlaceMap = {}, onDeletePlace = {},
            onSortPlaces = { _, _ -> }, onPlaceQueryChange = {}, onRefreshLocation = {},
            onToggleTagFilter = {}, onExplore = {}, onGlobalMap = {}, onGlobalStats = {},
            onHistorySearch = {}, onOpenVisits = {}, onNewPlace = {}, onManualCheckIn = {},
            onImportTimeline = {}, onMergePlaces = {},
        )
    }
}
