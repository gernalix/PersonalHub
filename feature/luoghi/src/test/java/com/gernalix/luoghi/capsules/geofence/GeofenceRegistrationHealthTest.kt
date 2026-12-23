package com.gernalix.luoghi.capsules.geofence

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseProfiles
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GeofenceRegistrationHealthTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val profile = DatabaseProfiles.activeProfileId(context)

    @Test fun failureInvalidatesOldCountAndSurvivesAStoreRecreation() {
        val store = GeofenceRegistrationHealth(context)
        store.record(profile, PlaceGeofenceResult.CapacityExceeded, 377, 99, checkedAt = 100L)
        assertEquals(99, store.read(profile)?.monitored)
        store.record(profile, PlaceGeofenceResult.RegistrationFailed, 377, 99, errorCode = 1000, checkedAt = 200L)
        val failed = GeofenceRegistrationHealth(context).read(profile)
        assertEquals(GeofenceHealthSnapshot(GeofenceHealthState.FAILED, 200L, 377, null, 1000), failed)
        store.record(profile, PlaceGeofenceResult.CapacityExceeded, 377, 99, checkedAt = 300L)
        assertEquals(GeofenceHealthSnapshot(GeofenceHealthState.LIMITED, 300L, 377, 99, null), store.read(profile))
    }

    @Test fun permissionFailureAndProfileIsolationNeverPublishAnUnconfirmedCount() {
        val store = GeofenceRegistrationHealth(context)
        store.record(profile, PlaceGeofenceResult.PermissionMissing, 12, 12, checkedAt = 100L)
        assertEquals(GeofenceHealthSnapshot(GeofenceHealthState.PERMISSION_MISSING, 100L, 12, null, null), store.read(profile))
        assertNull(store.read("another-profile"))
        store.record("another-profile", PlaceGeofenceResult.Success, 1, 1, checkedAt = 200L)
        assertEquals(100L, store.read(profile)?.checkedAt)
        store.clear("another-profile")
        assertNotNull(store.read(profile))
        store.clear(profile)
        assertNull(GeofenceRegistrationHealth(context).read(profile))
    }

    @Test fun enabledTransientFailuresRetryWithoutAnAttemptLimit() {
        for (result in listOf(PlaceGeofenceResult.RegistrationFailed, PlaceGeofenceResult.WaitingForLocation)) {
            assertTrue(shouldRetryGeofenceRegistration(result, enabled = true))
            assertFalse(shouldRetryGeofenceRegistration(result, enabled = false))
        }
        for (result in listOf(PlaceGeofenceResult.Success, PlaceGeofenceResult.CapacityExceeded, PlaceGeofenceResult.PermissionMissing)) {
            assertFalse(shouldRetryGeofenceRegistration(result, enabled = true))
        }
    }
}
