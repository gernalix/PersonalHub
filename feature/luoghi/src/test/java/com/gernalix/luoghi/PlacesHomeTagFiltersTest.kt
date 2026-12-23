package com.gernalix.luoghi

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.gernalix.luoghi.capsules.places.PlaceListUiModel
import com.gernalix.luoghi.data.PlaceCollection
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.ui.home.HomeScreen
import com.gernalix.personalhub.contracts.database.HubTagEntity
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.hubcontext.HubTagFilter
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlacesHomeTagFiltersTest {
    @get:Rule val compose = createComposeRule()

    @Test fun countUsesVisiblePlacesAndClearIsOneAction() {
        val actions = mutableListOf<HubTagFilter>()
        val selected = mutableListOf<PlaceCollection>()
        val tag = HubTagEntity(id = "x", namespace = HubTagNamespaces.PLACES, name = "Travel",
            normalizedName = "travel", createdAt = 0, updatedAt = 0)
        val place = PlaceEntity(uuid = "p", nickname = "Test garden", sourceApp = "Luoghi")
        compose.setContent {
            MaterialTheme {
                HomeScreen(
                    state = HomeUiState(dataLoaded = true,
                        placeItems = listOf(PlaceListUiModel(place, 0, 0, null, null, null)),
                        placeTags = listOf(tag), placeTagIds = mapOf("p" to setOf("x"), "hidden" to setOf("x")),
                        selectedPlaceTagIds = setOf("x")),
                    onCollection = { selected += it },
                    onCheckAction = {}, onAmbiguousCheckIn = {}, onCancelAmbiguousCheckIn = {},
                    onOpenPlace = {}, onEditPlace = {}, onPlaceVisits = {}, onPlaceMap = {}, onDeletePlace = {},
                    onSortPlaces = { _, _ -> }, onPlaceQueryChange = {}, onRefreshLocation = {},
                    onToggleTagFilter = { actions += it }, onExplore = {}, onGlobalMap = {},
                    onGlobalStats = {}, onHistorySearch = {}, onOpenVisits = {}, onNewPlace = {},
                    onManualCheckIn = {}, onMergePlaces = {},
                )
            }
        }
        val list = compose.onNodeWithTag("places-home-list")
        list.performScrollToNode(hasText("Archive"))
        compose.onNodeWithText("Saved").assertIsSelected()
        compose.onNodeWithText("Historical").assertDoesNotExist()
        compose.onNodeWithTag("places-public").assertDoesNotExist()
        compose.onNodeWithText("Archive").performClick()
        compose.runOnIdle { assertEquals(listOf(PlaceCollection.ARCHIVE), selected) }
        list.performScrollToNode(hasTestTag("places-clear-tag-filters"))
        compose.onNodeWithTag("places-clear-tag-filters").performClick()
        compose.runOnIdle { assertEquals(listOf(HubTagFilter()), actions) }
        compose.onNodeWithTag("places-tag-filters-open").performClick()
        compose.onNodeWithText("Travel (1)").assertExists()
        compose.onNodeWithText("No tags").performClick()
        compose.runOnIdle { assertEquals(HubTagFilter(noTags = true), actions.last()) }
        compose.onNodeWithTag("places-tag-filters-close").performClick()
        compose.onNodeWithTag("places-home-menu").performClick()
        compose.onNodeWithTag("places-import-google-timeline").assertDoesNotExist()
        compose.onNodeWithTag("places-merge").assertExists()
    }
}
