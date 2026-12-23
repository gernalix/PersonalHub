package com.gernalix.luoghi.capsules.addressautocomplete

import com.gernalix.personalhub.core.location.LocationSuggestion
import com.gernalix.personalhub.core.location.LocationSuggestionProvider
import com.gernalix.personalhub.core.location.LocationSuggestionSource
import com.gernalix.personalhub.core.location.ResolvedLocation
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressAutocompleteRepositoryTest {
    private val google = Provider(LocationSuggestionSource.Google)
    private val android = Provider(LocationSuggestionSource.AndroidGeocoder)
    private val repository = AddressAutocompleteRepository(google, android)

    @Test fun denialUsesDeviceCoordinatesAndStopsRejectedRequestsUntilNextSession() = runBlocking {
        google.lookup = { throw IOException("Request denied") }

        val hit = repository.search("  Christians  ").single()
        assertEquals(AddressSuggestionSource.AndroidGeocoder, hit.source)
        assertEquals("Christians", android.queries.single())
        assertEquals(ResolvedAddress("Christiansborg, Copenhagen", 55.67, 12.58), repository.resolve(hit))
        assertEquals(0, google.resolutions)
        assertEquals(1, android.resolutions)
        assertEquals(1, google.resets)
        repository.search("Christiansb")
        assertEquals(1, google.queries.size)

        repository.resetSession()
        google.lookup = { listOf(google.result) }
        val recovered = repository.search("Christiansborg").single()
        assertEquals(AddressSuggestionSource.Google, recovered.source)
        repository.resolve(recovered)
        assertEquals(1, google.resolutions)
        assertEquals(2, android.queries.size)
    }

    @Test fun validEmptyGoogleResponseIsNotSharedWithAnotherService() = runBlocking {
        google.lookup = { emptyList() }
        assertTrue(repository.search("No matching street").isEmpty())
        assertTrue(android.queries.isEmpty())
    }

    @Test fun missingKeyStillSearchesWhileShortInputsAndMissingServicesStayLocal() = runBlocking {
        google.isConfigured = false
        assertFalse(repository.isGoogleConfigured)
        assertTrue(repository.isConfigured)
        assertTrue(repository.search("  Ch ").isEmpty())
        assertEquals(AddressSuggestionSource.AndroidGeocoder, repository.search("Chr").single().source)
        android.isConfigured = false
        assertFalse(repository.isConfigured)
        assertTrue(repository.search("Christians").isEmpty())
        assertTrue(google.queries.isEmpty())
        assertEquals(listOf("Chr"), android.queries)
    }

    @Test fun slowGoogleRequestLeavesTimeForDeviceLookup() = runBlocking {
        google.lookup = { awaitCancellation() }
        val result = withTimeout(AddressAutocompletePolicy.SEARCH_TIMEOUT_MS) {
            repository.search("Christians")
        }
        assertEquals(AddressSuggestionSource.AndroidGeocoder, result.single().source)
    }

    @Test fun cancellationDoesNotStartAnotherRequestOrChangeTheSession() = runBlocking {
        google.lookup = { awaitCancellation() }
        val old = launch(start = CoroutineStart.UNDISPATCHED) { repository.search("Christians") }
        assertEquals(listOf("Christians"), google.queries)
        old.cancelAndJoin()
        assertTrue(old.isCancelled)
        assertTrue(android.queries.isEmpty())
        assertEquals(0, google.resets)
    }

    @Test fun failedServicesAreNotPresentedAsZeroMatches() = runBlocking {
        val denied = IOException("Denied")
        val offline = IOException("Offline")
        google.lookup = { throw denied }
        android.lookup = { throw offline }
        assertSame(offline, runCatching { repository.search("Christians") }.exceptionOrNull())
        android.isConfigured = false
        assertSame(denied, runCatching { repository.search("Christians") }.exceptionOrNull())
    }

    private class Provider(override val source: LocationSuggestionSource) : LocationSuggestionProvider {
        override var isConfigured = true
        val result = LocationSuggestion(
            "shared-id", "Christiansborg", "Copenhagen", source,
            "Christiansborg, Copenhagen", 55.67, 12.58,
        )
        val queries = mutableListOf<String>()
        var resolutions = 0
        var resets = 0
        var lookup: suspend () -> List<LocationSuggestion> = { listOf(result) }

        override suspend fun search(query: String): List<LocationSuggestion> {
            queries.add(query)
            return lookup()
        }

        override suspend fun resolve(suggestion: LocationSuggestion): ResolvedLocation {
            assertEquals(result, suggestion)
            resolutions++
            return ResolvedLocation(
                suggestion.id, suggestion.primaryText, requireNotNull(suggestion.resolvedAddress),
                suggestion.latitude, suggestion.longitude, source,
            )
        }

        override fun resetSession() { resets++ }
    }
}
