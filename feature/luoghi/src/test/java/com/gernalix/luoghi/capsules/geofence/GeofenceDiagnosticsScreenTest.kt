package com.gernalix.luoghi.capsules.geofence

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.hub.GeofenceDiagnosticsScreen
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import com.gernalix.personalhub.core.database.DatabaseProfiles
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GeofenceDiagnosticsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        GeofenceDiagnosticJournal.resetCacheForTests()
        File(context.noBackupFilesDir, "places-geofence-diagnostics").deleteRecursively()
    }
    @After fun cleanup() = setup()

    private fun await(text: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun savedManualArrivalIsVisibleWithoutATransitionOrNotification() {
        val dao = PersonalHubDatabase.get(context).placeDao()
        runBlocking {
            dao.upsertPlace(PlaceEntity(uuid = "p", nickname = "Test garden"))
            dao.insertEvent(PlaceEventEntity(placeId = "p", eventType = "CHECK_IN", source = "Luoghi manual"))
            dao.insertEvent(PlaceEventEntity(placeId = "p", eventType = "CHECK_OUT", source = AUTOMATIC_VISIT_SOURCE))
        }
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { GeofenceDiagnosticsScreen() } }
        }
        compose.onNodeWithText("Visits").performScrollTo().performClick()
        await("Missed check-ins 1")
        await("Check-in · Manual")
        await("Check-out · Automatic")
        compose.onNodeWithText("Missed by geofencing").assertExists()
    }

    @Test fun tabsExposeAcknowledgedCoverageTransitionAndNotificationOutcome() {
        val profile = DatabaseProfiles.activeProfileId(context)
        val journal = GeofenceDiagnosticJournal
        val now = System.currentTimeMillis()
        journal.coverage(context, profile, JSONObject().put("state", "ACK_LIMITED").put("acknowledged", true)
            .put("reason", "RECONCILE").put("eligible", 377).put("slot_count", 100)
            .put("selected", JSONArray(listOf(JSONObject().put("place_uuid", "fixture")
                .put("place_name", "Synthetic destination").put("radius_m", 75).put("reason", "NEAREST_EDGE_RANK")))))
        journal.transition(context, profile, "fixture", "Synthetic destination", "DWELL", "PROMPT_BLOCKED_COOLDOWN",
            now - 1_000L, now, "NATIVE", 5.0, 10.0, processed = now + 500L)
        val payload = JSONObject().put("place_uuid", "fixture").put("place_name", "Synthetic destination")
            .put("prompt_type", "CHECK_IN").put("detected_at_ms", now - 2_000L).put("expires_at_ms", now + 30_000L)
        journal.notification(context, profile, "fixture:1:-1", "POST_ATTEMPT", now, payload)
        journal.notification(context, profile, "fixture:1:-1", "POSTED", now + 1_000L, payload)
        journal.notification(context, profile, "fixture:1:-1", "RESPONSE", now + 2_000L,
            JSONObject().put("answer", "NO").put("applied", true).put("outcome", "DECLINED_CHECK_IN"))
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { GeofenceDiagnosticsScreen() } }
        }
        await("Platform registration acknowledged")
        compose.onNodeWithText("Selected places (1)").performScrollTo().performClick()
        await("Synthetic destination")
        compose.onNodeWithText("Transitions", substring = false).performScrollTo().performClick()
        await("Prompt blocked cooldown")
        await("Event processed:")
        compose.onNodeWithText("Notifications", substring = false).performScrollTo().performClick()
        await("Check in · No")
        compose.onNodeWithText("Check in · No").assertExists()
        compose.onNodeWithText("Visits").performScrollTo().performClick()
        await("Missed check-ins 0")
    }
}
