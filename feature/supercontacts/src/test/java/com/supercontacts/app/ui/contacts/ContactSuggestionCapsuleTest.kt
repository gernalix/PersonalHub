package com.supercontacts.app.ui.contacts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.location.ExistingPlaceNotFoundException
import com.gernalix.personalhub.core.location.LocationSuggestion
import com.gernalix.personalhub.core.location.LocationSuggestionProvider
import com.gernalix.personalhub.core.location.LocationSuggestionSource
import com.gernalix.personalhub.core.location.ResolvedLocation
import com.supercontacts.app.data.repository.AddressAutocompleteRepository
import com.supercontacts.app.data.repository.ContactsRepository
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class ContactSuggestionCapsuleTest {
    @Test fun aLateResponseFromThePreviousContactCannotReplaceTheCurrentPlace() = runTest {
        val previous = CompletableDeferred<ResolvedLocation>()
        withCapsule(resolve = { id ->
            if (id == "previous") withContext(NonCancellable) { previous.await() } else place(id)
        }) { capsule ->
            capsule.resolveLinkedPlace("previous")
            runCurrent()
            try {
                capsule.resolveLinkedPlace("current")
                runCurrent()
                assertEquals("current", capsule.state.value.linkedPlace?.placeId)
            } finally {
                previous.complete(place("previous"))
            }
            runCurrent()
            assertEquals("current", capsule.state.value.linkedPlaceId)
            assertEquals("current", capsule.state.value.linkedPlace?.placeId)
        }
    }

    @Test fun removingALinkClearsItsStateAndIgnoresALateFailure() = runTest {
        val pending = CompletableDeferred<ResolvedLocation>()
        withCapsule(resolve = { withContext(NonCancellable) { pending.await() } }) { capsule ->
            capsule.resolveLinkedPlace("old link")
            runCurrent()
            capsule.resolveLinkedPlace(null)
            pending.completeExceptionally(IllegalStateException("stale storage failure"))
            runCurrent()
            assertNull(capsule.state.value.linkedPlaceId)
            assertNull(capsule.state.value.linkedPlace)
            assertNull(capsule.state.value.linkedPlaceMessage)
        }
    }

    @Test fun aMissingPlaceAndUnreadableStorageHaveDistinctMessagesWithoutChangingSuggestions() = runTest {
        withCapsule(resolve = { id ->
            if (id == "deleted") throw ExistingPlaceNotFoundException()
            error("fixture storage failure")
        }) { capsule ->
            capsule.searchAddressSuggestions("example")
            advanceTimeBy(300)
            runCurrent()
            val suggestionMessage = requireNotNull(capsule.state.value.addressAutocompleteMessage)

            capsule.resolveLinkedPlace("deleted")
            runCurrent()
            assertTrue(requireNotNull(capsule.state.value.linkedPlaceMessage).contains("was deleted"))
            assertEquals(suggestionMessage, capsule.state.value.addressAutocompleteMessage)

            capsule.resolveLinkedPlace("unreadable")
            runCurrent()
            assertEquals("Places is not available.", capsule.state.value.linkedPlaceMessage)
            assertEquals(suggestionMessage, capsule.state.value.addressAutocompleteMessage)
        }
    }

    private suspend fun TestScope.withCapsule(
        resolve: suspend (String) -> ResolvedLocation,
        block: suspend (ContactSuggestionCapsule) -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "linked-place-${UUID.randomUUID()}.db"
        val database = PersonalHubDatabase.openTemporary(context, name)
        try {
            val provider = object : LocationSuggestionProvider {
                override val source = LocationSuggestionSource.ExistingPlace
                override val isConfigured = true
                override suspend fun search(query: String): List<LocationSuggestion> = emptyList()
                override suspend fun resolve(suggestion: LocationSuggestion): ResolvedLocation = resolve(suggestion.id)
            }
            block(ContactSuggestionCapsule(
                ContactsRepository(database),
                AddressAutocompleteRepository(provider),
                ContactOperationStatusCapsule(),
                this,
            ))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun place(id: String) = ResolvedLocation(id, id, "Fixture address", 55.0, 12.0, LocationSuggestionSource.ExistingPlace)
}
