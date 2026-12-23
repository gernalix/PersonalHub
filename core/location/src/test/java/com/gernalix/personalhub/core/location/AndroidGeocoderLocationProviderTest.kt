package com.gernalix.personalhub.core.location

import android.content.Context
import android.location.Address
import android.location.Geocoder
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [FixtureGeocoder::class])
class AndroidGeocoderLocationProviderTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun coordinatesAndAddressComeFromTheSameResultWithoutAnotherLookup() = runBlocking {
        val provider = AndroidGeocoderLocationProvider(context)
        assertTrue(provider.isConfigured)
        val hit = provider.search("Christians").single()
        assertEquals("Christiansborg", hit.primaryText)
        assertEquals("Copenhagen, Denmark", hit.secondaryText)
        assertEquals(LocationSuggestionSource.AndroidGeocoder, hit.source)
        val selected = provider.resolve(hit)
        assertEquals("Christiansborg, Copenhagen, Denmark", selected.address)
        assertEquals(55.676, selected.latitude!!, 0.0)
        assertEquals(12.58, selected.longitude!!, 0.0)
        assertTrue(runCatching { provider.resolve(hit.copy(latitude = null)) }.isFailure)
        assertTrue(runCatching { provider.resolve(hit.copy(longitude = 181.0)) }.isFailure)
        assertTrue(runCatching { provider.resolve(hit.copy(source = LocationSuggestionSource.Google)) }.isFailure)
    }

    @Test @Config(sdk = [32])
    fun legacyGeocoderAlsoDropsInvalidAndRepeatedResults() = runBlocking {
        val hit = AndroidGeocoderLocationProvider(context).search("Christians").single()
        assertEquals("Christiansborg, Copenhagen, Denmark", hit.resolvedAddress)
    }

    @Test fun missingAddressLinesUseStreetAndCityAndServiceErrorsStayDistinct() = runBlocking {
        val provider = AndroidGeocoderLocationProvider(context)
        val hit = provider.search("Street").single()
        assertEquals("Test Street 7, 1234 Test City", hit.resolvedAddress)
        assertTrue(provider.search("Unknown").isEmpty())
        val failure = runCatching { provider.search("Error") }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(failure!!.message.orEmpty().contains("raw provider message"))
    }
}

@Implements(Geocoder::class)
@Suppress("UNUSED_PARAMETER")
class FixtureGeocoder {
    companion object {
        @JvmStatic @Implementation fun isPresent() = true
    }

    @Implementation(minSdk = 33)
    fun getFromLocationName(
        query: String, limit: Int, south: Double, west: Double, north: Double, east: Double,
        listener: Geocoder.GeocodeListener,
    ) {
        if (query == "Error") listener.onError("raw provider message")
        else listener.onGeocode(results(query))
    }

    @Implementation(maxSdk = 32)
    fun getFromLocationName(
        query: String, limit: Int, south: Double, west: Double, north: Double, east: Double,
    ): List<Address> = results(query)

    private fun results(query: String): List<Address> {
        fun address() = Address(Locale.ENGLISH).apply {
            setAddressLine(0, "Christiansborg")
            setAddressLine(1, "Copenhagen, Denmark")
            latitude = 55.676
            longitude = 12.58
        }
        return when (query) {
            "Christians" -> listOf(
                address().apply { clearLatitude() },
                address().apply { longitude = Double.NaN },
                Address(Locale.ENGLISH).apply { latitude = 55.1; longitude = 12.3 },
                address(), address(),
            )
            "Street" -> listOf(Address(Locale.ENGLISH).apply {
                latitude = 55.1
                longitude = 12.3
                thoroughfare = "Test Street"
                subThoroughfare = "7"
                postalCode = "1234"
                locality = "Test City"
            })
            else -> emptyList()
        }
    }
}
