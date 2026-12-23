package com.gernalix.luoghi.capsules.geofence

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.R
import com.gernalix.luoghi.hub.PlacesGeofenceSettings
import com.gernalix.personalhub.core.database.DatabaseProfiles
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlacesGeofenceSettingsHealthTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun settingsShowFailureAndReplaceItWithConfirmedCoverageAfterRecovery() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val profile = DatabaseProfiles.activeProfileId(context)
        val store = GeofenceRegistrationHealth(context)
        store.record(profile, PlaceGeofenceResult.RegistrationFailed, 2, null, errorCode = 1000)
        compose.setContent { MaterialTheme { Column { PlacesGeofenceSettings() } } }
        val failure = context.getString(R.string.geofence_health_failed)
        compose.onNodeWithText(failure).assertExists()
        compose.onNodeWithText(context.getString(R.string.geofence_platform_error, 1000)).assertExists()
        compose.onNodeWithText(context.getString(R.string.geofence_health_accuracy)).assertExists()
        compose.onNodeWithText(context.getString(R.string.geofence_retry_registration)).assertExists()
        val success = context.getString(R.string.geofence_last_registration_counts, 2, 2)
        compose.onNodeWithText(success).assertDoesNotExist()
        store.record(profile, PlaceGeofenceResult.Success, 2, 2)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(success).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(success).assertExists()
        compose.onNodeWithText(failure).assertDoesNotExist()
    }
}
