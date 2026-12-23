package com.supercontacts.app.data.repository

import android.content.Context
import com.gernalix.personalhub.core.location.ExistingPlaceNotFoundException
import com.gernalix.personalhub.core.location.ExistingPlacesLocationProvider
import com.gernalix.personalhub.core.location.LocationSuggestion
import com.gernalix.personalhub.core.location.LocationSuggestionProvider
import com.gernalix.personalhub.core.location.LocationSuggestionSource
import kotlinx.coroutines.CancellationException

data class AddressSuggestion(
    val placeId: String,
    val primaryText: String,
    val secondaryText: String,
    val source: AddressSuggestionSource = AddressSuggestionSource.Luoghi,
)

data class ResolvedAddress(
    val placeId: String,
    val nickname: String,
    val address: String,
    val latitude: Double?,
    val longitude: Double?,
)

enum class AddressSuggestionSource {
    Luoghi,
}

class LuoghiUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * People adapter over the shared PersonalHub location-suggestion provider.
 *
 * The old ContentProvider mirror is intentionally gone: both People and Places now consume the
 * same canonical location engine/data source without a feature-to-feature dependency.
 */
class AddressAutocompleteRepository internal constructor(
    private val provider: LocationSuggestionProvider,
) {
    constructor(context: Context) : this(ExistingPlacesLocationProvider(context.applicationContext))

    suspend fun search(query: String): List<AddressSuggestion> =
        runCatching {
            provider.search(query).map { suggestion ->
                AddressSuggestion(
                    placeId = suggestion.id,
                    primaryText = suggestion.primaryText,
                    secondaryText = suggestion.secondaryText,
                )
            }
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            throw LuoghiUnavailableException("Unable to read available places.", error)
        }

    suspend fun resolve(suggestion: AddressSuggestion): ResolvedAddress =
        runCatching {
            provider.resolve(
                LocationSuggestion(
                    id = suggestion.placeId,
                    primaryText = suggestion.primaryText,
                    secondaryText = suggestion.secondaryText,
                    source = LocationSuggestionSource.ExistingPlace,
                )
            ).toPeopleResolvedAddress()
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            throw LuoghiUnavailableException("The selected place no longer exists in Places.", error)
        }

    suspend fun resolveStableId(stableId: String): ResolvedAddress? =
        try {
            provider.resolve(
                LocationSuggestion(
                    id = stableId,
                    primaryText = stableId,
                    secondaryText = "",
                    source = LocationSuggestionSource.ExistingPlace,
                )
            ).toPeopleResolvedAddress()
        } catch (_: ExistingPlaceNotFoundException) {
            null
        }

    private fun com.gernalix.personalhub.core.location.ResolvedLocation.toPeopleResolvedAddress() =
        ResolvedAddress(
            placeId = id,
            nickname = displayName,
            address = address,
            latitude = latitude,
            longitude = longitude,
        )
}
