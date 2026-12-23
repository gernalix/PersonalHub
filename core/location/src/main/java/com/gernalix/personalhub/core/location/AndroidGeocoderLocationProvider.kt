package com.gernalix.personalhub.core.location

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine

/** Android's configured geocoding service may use the network. It needs no app Places key. */
class AndroidGeocoderLocationProvider(context: Context) : LocationSuggestionProvider {
    private val appContext = context.applicationContext
    override val source = LocationSuggestionSource.AndroidGeocoder
    override val isConfigured = try {
        Geocoder.isPresent()
    } catch (_: RuntimeException) {
        false
    }

    override suspend fun search(query: String): List<LocationSuggestion> {
        val text = query.trim()
        if (!isConfigured || text.isEmpty()) return emptyList()
        val geocoder = Geocoder(appContext)
        // Give the platform the same Copenhagen area hint as Places, without reading GPS.
        val addresses = if (Build.VERSION.SDK_INT >= 33) {
            suspendCancellableCoroutine<List<Address>> { continuation ->
                geocoder.getFromLocationName(
                    text, LIMIT, SOUTH, WEST, NORTH, EAST,
                    object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: List<Address>) {
                            continuation.resume(addresses)
                        }

                        override fun onError(errorMessage: String?) {
                            continuation.resumeWithException(IOException("Android address search unavailable"))
                        }
                    },
                )
            }
        } else {
            @Suppress("DEPRECATION")
            runInterruptible(Dispatchers.IO) {
                geocoder.getFromLocationName(text, LIMIT, SOUTH, WEST, NORTH, EAST).orEmpty()
            }
        }
        return addresses.mapNotNull { it.toSuggestion() }.distinctBy { it.id }.take(LIMIT)
    }

    override suspend fun resolve(suggestion: LocationSuggestion) = suggestion.resolveCoordinates(source)

    private fun Address.toSuggestion(): LocationSuggestion? {
        if (!hasLatitude() || !hasLongitude() || !validCoordinates(latitude, longitude)) return null
        val address = (0..maxAddressLineIndex).mapNotNull { getAddressLine(it)?.trim()?.ifBlank { null } }
            .joinToString(", ").ifBlank {
                val street = listOfNotNull(thoroughfare, subThoroughfare).joinToString(" ")
                val city = listOfNotNull(postalCode, locality).joinToString(" ")
                listOfNotNull(street.ifBlank { featureName }, city, countryName)
                    .map(String::trim).filter(String::isNotEmpty).distinct().joinToString(", ")
            }
        if (address.isBlank()) return null
        return LocationSuggestion(
            id = "android:$latitude,$longitude",
            primaryText = address.substringBefore(',').trim().ifEmpty { address },
            secondaryText = address.substringAfter(',', "").trim(),
            source = source,
            resolvedAddress = address,
            latitude = latitude,
            longitude = longitude,
        )
    }

    private companion object {
        const val LIMIT = 5
        const val SOUTH = 55.226
        const val WEST = 11.77
        const val NORTH = 56.126
        const val EAST = 13.37
    }
}
