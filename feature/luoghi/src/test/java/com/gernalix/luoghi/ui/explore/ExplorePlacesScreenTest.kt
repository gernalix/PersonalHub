package com.gernalix.luoghi.ui.explore

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.addressautocomplete.AddressAutocompleteSource
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestion
import com.gernalix.luoghi.capsules.addressautocomplete.ResolvedAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExplorePlacesScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    @Test fun newQueryCanSelectAnAddressBeforeTheOldResolutionFails() {
        val source = ControlledSource()
        open(source)
        startOriginalResolution(source)
        try {
            enterQuery("Replacement road")
            val replacement = waitForSuggestion("Replacement road")
            replacement.assertIsEnabled().performClick()
            waitForText("Resolved replacement")
            source.originalResult.completeExceptionally(IllegalStateException("obsolete provider failure"))
            compose.waitUntil(5_000) { source.originalFinished.isCompleted }
            compose.onNodeWithText(context.getString(R.string.places_explore_lookup_failed)).assertDoesNotExist()
            compose.onNodeWithTag("explore-open-osmand").assertExists()
        } finally {
            source.originalResult.complete(ResolvedAddress("Obsolete address", 55.0, 12.0))
        }
    }

    @Test fun retypingTheOriginalQueryCannotRestoreAnObsoleteReference() {
        val source = ControlledSource()
        open(source)
        startOriginalResolution(source)
        try {
            enterQuery("Replacement road")
            waitForSuggestion("Replacement road")
            enterQuery("Original road")
            waitForSuggestion("Original road")
            source.originalResult.complete(ResolvedAddress("Obsolete address", 55.0, 12.0))
            compose.waitUntil(5_000) {
                source.originalFinished.isCompleted && compose.onAllNodes(progress).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithTag("explore-open-osmand").assertDoesNotExist()
            compose.onNodeWithText("Obsolete address").assertDoesNotExist()
        } finally {
            source.originalResult.complete(ResolvedAddress("Obsolete address", 55.0, 12.0))
        }
    }

    @Test fun unusableCoordinatesKeepTheCurrentSuggestionAvailableForRetry() {
        val source = ControlledSource()
        open(source)
        startOriginalResolution(source)
        source.originalResult.complete(ResolvedAddress("Unusable address", null, 12.0))

        waitForText(context.getString(R.string.places_explore_lookup_failed))
        waitForSuggestion("Original road").assertIsEnabled()
        compose.onNodeWithText("Unusable address").assertDoesNotExist()
        compose.onNodeWithTag("explore-open-osmand").assertDoesNotExist()
    }

    private fun open(source: AddressAutocompleteSource) {
        compose.setContent { MaterialTheme { ExplorePlacesScreen(emptyList(), source, onBack = {}, onOpenPlace = {}) } }
    }

    private fun startOriginalResolution(source: ControlledSource) {
        enterQuery("Original road")
        waitForSuggestion("Original road").performClick()
        compose.waitUntil(5_000) { source.originalStarted.isCompleted }
    }

    private fun enterQuery(text: String) = compose.onNodeWithTag("explore-reference-search").performTextReplacement(text)

    private fun waitForSuggestion(query: String) = waitForText("$query · Fixture city")

    private fun waitForText(text: String): SemanticsNodeInteraction {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNodeWithText(text)
    }

    private class ControlledSource : AddressAutocompleteSource {
        override val isConfigured = true
        val originalStarted = CompletableDeferred<Unit>()
        val originalFinished = CompletableDeferred<Unit>()
        val originalResult = CompletableDeferred<ResolvedAddress>()

        override suspend fun search(query: String) = listOf(AddressSuggestion(query, query, "Fixture city"))

        override suspend fun resolve(suggestion: AddressSuggestion): ResolvedAddress {
            if (suggestion.placeId != "Original road") return ResolvedAddress("Resolved replacement", 56.0, 13.0)
            return withContext(NonCancellable) {
                originalStarted.complete(Unit)
                try {
                    originalResult.await()
                } finally {
                    originalFinished.complete(Unit)
                }
            }
        }

        override fun resetSession() = Unit
    }
}
