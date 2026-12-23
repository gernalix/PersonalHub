package com.gernalix.personalhub

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AndroidSystemUpdateTrackerTest {
    private fun device(buildId: String = "CP3A.261005.005", patch: String = "2026-10-05") =
        AndroidSystemSnapshot(
            device = "Pixel 8a",
            androidVersion = "17",
            sdk = 37,
            buildId = buildId,
            incremental = "16271449",
            fingerprint = "google/akita/akita:17/$buildId/16271449:user/release-keys",
            securityPatch = patch,
        )

    @Test fun baselineUpdatesAndMainlineFailuresRemainDistinctAndIdempotent() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        try {
            val db = PersonalHubDatabase.get(context)
            assertEquals(2, recordAndroidSystemSnapshots(db, "pixel-id", device(), "2026-09-01"))
            assertEquals(0, recordAndroidSystemSnapshots(db, "pixel-id", device(), "2026-09-01"))
            // An unavailable Google Play system value must not erase the prior observation.
            assertEquals(0, recordAndroidSystemSnapshots(db, "pixel-id", device(), null))
            assertEquals(1, recordAndroidSystemSnapshots(db, "pixel-id", device(), "2026-10-01"))
            assertEquals(1, recordAndroidSystemSnapshots(
                db, "pixel-id", device(buildId = "CP3A.261105.002", patch = "2026-11-05"), "2026-10-01",
            ))
            assertEquals(0, recordAndroidSystemSnapshots(
                db, "pixel-id", device(buildId = "CP3A.261105.002", patch = "2026-11-05"), "2026-10-01",
            ))
            val events = MutationEventStore.recent(db.openHelper.readableDatabase)
                .filter { it.eventType.startsWith("android.") }
            assertEquals(4, events.size)
            assertEquals(1, events.count { it.eventType == "android.system.observed" })
            assertEquals(1, events.count { it.eventType == "android.system.updated" })
            assertEquals(1, events.count { it.eventType == "android.mainline.observed" })
            assertEquals(1, events.count { it.eventType == "android.mainline.updated" })
            assertEquals("2026-11-05", JSONObject(
                events.single { it.eventType == "android.system.updated" }.afterJson!!,
            ).getString("security_patch"))
            assertTrue(semanticHistoryRows(events).all { it.text.title.contains("Pixel 8a:") })
            val history = HistoryQueryCapsule.page(db.openHelper.readableDatabase,
                HistoryQueryCapsule.Filter(modules = setOf("settings")))
            assertTrue(history.groups.map { it.groupId }.containsAll(events.map { it.transactionId }))
            // The same exported database can be opened on a second device without inventing
            // a cross-device update for the original Pixel.
            assertEquals(1, recordAndroidSystemSnapshots(db, "other-device-id", device(), null))
            assertEquals(0, recordAndroidSystemSnapshots(db, "pixel-id",
                device(buildId = "CP3A.261105.002", patch = "2026-11-05"), "2026-10-01"))
        } finally {
            PersonalHubDatabase.resetForTests()
            context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        }
    }
}
