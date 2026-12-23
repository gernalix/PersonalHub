package com.gernalix.luoghi.capsules.geofence

import android.app.NotificationManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.PlaceCheckInCounts
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android SQLite and notification action, with synthetic signals in the library test app. */
@RunWith(AndroidJUnit4::class)
class PlaceGeofenceOverlapDeviceTest {
    @Test fun frequentPlaceWinsAndNotificationUndoRestoresItsTotal() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.luoghi.test")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(DatabaseVault.ensureStartupReady(context))
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val repo = PlaceRepository(context, db, dao)
        val notifications = requireNotNull(context.getSystemService(NotificationManager::class.java))
        val near = UUID.randomUUID().toString()
        val frequent = UUID.randomUUID().toString()
        val ids = setOf(near, frequent)
        val at = System.currentTimeMillis() - 1_000L
        fun totals() = PlaceCheckInCounts.checkInTotalsForPlaces(db.openHelper.readableDatabase, ids)
        fun notices() = notifications.activeNotifications.filter { it.tag == "places:geofence:visit" }
        try {
            for ((id, latitude) in listOf(near to 55.0, frequent to 55.0001)) {
                dao.upsertPlace(PlaceEntity(uuid = id, nickname = id, lat = latitude, lon = 12.0, radiusM = 100.0))
                dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = id))
            }
            assertEquals(HistoryMutationResult.Success, repo.recordManualVisit(frequent, at - 90_000L, at - 60_000L))
            assertEquals(mapOf(near to 0L, frequent to 1L), totals())
            PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.DWELL, at,
                LocationSample(55.0, 12.0, 5.0, capturedAt = at))
            assertEquals(frequent, repo.activeVisitEvent()?.placeId)
            assertNull(dao.pendingGeofencePrompt())
            assertEquals(mapOf(near to 0L, frequent to 2L), totals())
            withTimeout(10_000L) { while (notices().isEmpty()) delay(50) }
            val undo = notices().single().notification.actions.single().actionIntent
            assertTrue(undo.isBroadcast)
            undo.send()
            withTimeout(10_000L) {
                while (repo.activeVisitEvent() != null || notices().isNotEmpty()) delay(50)
            }
            assertEquals(mapOf(near to 0L, frequent to 1L), totals())
            assertEquals(2, dao.listEvents().count { it.placeId in ids })
        } finally {
            for (id in ids) dao.deletePlaceByUuid(id)
        }
    }
}
