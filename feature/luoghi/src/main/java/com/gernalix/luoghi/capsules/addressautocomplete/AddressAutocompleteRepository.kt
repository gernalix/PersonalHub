package com.gernalix.luoghi.capsules.addressautocomplete

import android.content.Context
import com.gernalix.luoghi.capsules.googlecredentials.GoogleCredentialKind
import com.gernalix.luoghi.capsules.googlecredentials.GoogleCredentialStore
import com.gernalix.personalhub.core.location.AndroidGeocoderLocationProvider
import com.gernalix.personalhub.core.location.CopenhagenAddressProvider
import com.gernalix.personalhub.core.location.PublicPlaceProvider
import com.gernalix.personalhub.core.location.GooglePlacesLocationProvider
import com.gernalix.personalhub.core.location.LocationSuggestion
import com.gernalix.personalhub.core.location.LocationSuggestionProvider
import com.gernalix.personalhub.core.location.LocationSuggestionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

data class AddressSuggestion(
    val placeId: String,
    val primaryText: String,
    val secondaryText: String,
    val source: AddressSuggestionSource = AddressSuggestionSource.Google,
    val resolvedAddress: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val suggestedRadiusM: Int? = null,
)

data class ResolvedAddress(
    val address: String,
    val latitude: Double?,
    val longitude: Double?,
)

enum class AddressSuggestionSource {
    Local,
    Google,
    AndroidGeocoder,
    Copenhagen,
    PublicPlace,
}

interface AddressAutocompleteSource {
    val isConfigured: Boolean
    suspend fun search(query: String): List<AddressSuggestion>
    suspend fun resolve(suggestion: AddressSuggestion): ResolvedAddress
    fun resetSession()
}

class AddressAutocompleteRepository internal constructor(
    private val google: LocationSuggestionProvider,
    private val geocoder: LocationSuggestionProvider,
    private val directory: LocationSuggestionProvider? = null,
    private val publicPlaces: LocationSuggestionProvider? = null,
    private val googleAllowed: () -> Boolean = { true },
) : AddressAutocompleteSource {
    constructor(context: Context, allowGoogle: Boolean? = null) : this(
        google = GooglePlacesLocationProvider(
            context = context.applicationContext,
            apiKey = runCatching {
                GoogleCredentialStore(context.applicationContext, GoogleCredentialKind.PLACES).resolve()
            }.getOrDefault(""),
        ),
        geocoder = AndroidGeocoderLocationProvider(context),
        directory = CopenhagenAddressProvider(context),
        publicPlaces = PublicPlaceProvider(context),
        googleAllowed = googlePreference(context.applicationContext, allowGoogle),
    )

    @Volatile private var useGeocoder = false

    val isGoogleConfigured: Boolean get() = google.isConfigured
    override val isConfigured: Boolean get() = directory != null || publicPlaces != null ||
        geocoder.isConfigured || (isGoogleConfigured && googleAllowed())

    override suspend fun search(query: String): List<AddressSuggestion> {
        val text = query.trim()
        if (!AddressAutocompletePolicy.shouldSearch(text, isConfigured)) return emptyList()
        return predictions(text).take(AddressAutocompletePolicy.MAX_SUGGESTIONS).map { suggestion ->
            AddressSuggestion(
                placeId = suggestion.id,
                primaryText = suggestion.primaryText,
                secondaryText = suggestion.secondaryText,
                source = when (suggestion.source) {
                    LocationSuggestionSource.Google -> AddressSuggestionSource.Google
                    LocationSuggestionSource.AndroidGeocoder -> AddressSuggestionSource.AndroidGeocoder
                    LocationSuggestionSource.Copenhagen -> AddressSuggestionSource.Copenhagen
                    LocationSuggestionSource.PublicPlace -> AddressSuggestionSource.PublicPlace
                    LocationSuggestionSource.ExistingPlace -> error("Unexpected saved place in address search")
                },
                resolvedAddress = suggestion.resolvedAddress,
                latitude = suggestion.latitude,
                longitude = suggestion.longitude,
                suggestedRadiusM = suggestion.suggestedRadiusM,
            )
        }
    }

    private suspend fun predictions(text: String): List<LocationSuggestion> {
        val streets = directory?.search(text).orEmpty()
        val names = publicPlaces?.search(text).orEmpty()
        if (streets.isNotEmpty() || names.isNotEmpty()) {
            val byName = names.firstOrNull()?.primaryText?.equals(text, ignoreCase = true) == true
            return when {
                streets.isEmpty() -> names
                names.isEmpty() -> streets
                byName -> names.take(4) + streets
                else -> streets.take(4) + names + streets.drop(4)
            }
        }
        if (!isGoogleConfigured || !googleAllowed() || useGeocoder) {
            return if (geocoder.isConfigured) geocoder.search(text) else emptyList()
        }
        if (!geocoder.isConfigured) return google.search(text)

        val predictions = try {
            withTimeoutOrNull(AddressAutocompletePolicy.GOOGLE_TIMEOUT_MS) { google.search(text) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (predictions != null) return predictions
        currentCoroutineContext().ensureActive()
        google.resetSession()
        val alternatives = geocoder.search(text)
        currentCoroutineContext().ensureActive()
        useGeocoder = true
        return alternatives
    }

    override suspend fun resolve(suggestion: AddressSuggestion): ResolvedAddress {
        val provider = when (suggestion.source) {
            AddressSuggestionSource.Google -> google
            AddressSuggestionSource.AndroidGeocoder -> geocoder
            AddressSuggestionSource.Copenhagen -> requireNotNull(directory)
            AddressSuggestionSource.PublicPlace -> requireNotNull(publicPlaces)
            AddressSuggestionSource.Local -> error("Saved places resolve separately")
        }
        val resolved = provider.resolve(
            LocationSuggestion(
                id = suggestion.placeId,
                primaryText = suggestion.primaryText,
                secondaryText = suggestion.secondaryText,
                source = provider.source,
                resolvedAddress = suggestion.resolvedAddress,
                latitude = suggestion.latitude,
                longitude = suggestion.longitude,
            )
        )
        return ResolvedAddress(resolved.address, resolved.latitude, resolved.longitude)
    }

    override fun resetSession() {
        useGeocoder = false
        google.resetSession()
        geocoder.resetSession()
    }

    companion object {
        const val GOOGLE_ENABLED = "google_places_for_unmatched_searches"

        private fun googlePreference(context: Context, optIn: Boolean?): () -> Boolean {
            val prefs = context.getSharedPreferences("places_geocoding", Context.MODE_PRIVATE)
            return { optIn ?: prefs.getBoolean(GOOGLE_ENABLED, false) }
        }
    }
}
