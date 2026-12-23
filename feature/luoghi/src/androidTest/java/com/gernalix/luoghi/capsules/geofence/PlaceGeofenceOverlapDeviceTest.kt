package com.gernalix.luoghi.capsules.geofence

import android.app.NotificationManager
import android.database.sqlite.SQLiteException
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
    private fun emulatorContext(): android.content.Context {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.luoghi.test")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(DatabaseVault.ensureStartupReady(context))
        return context
    }

    @Test fun failedArrivalMarkerRollsBackBeforeAnIdenticalRetry() = runBlocking {
        val context = emulatorContext()
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val id = UUID.randomUUID().toString()
        val at = System.currentTimeMillis() - 3_000L
        val sql = db.openHelper.writableDatabase
        suspend fun enter() = PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, at)
        try {
            dao.upsertPlace(PlaceEntity(uuid = id, nickname = "QA arrival", lat = 55.0, lon = 12.0))
            dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = id, enabled = true))
            sql.execSQL("""
                CREATE TRIGGER qa_abort_arrival BEFORE UPDATE OF last_enter_at ON place_geofence_configs
                BEGIN SELECT RAISE(ABORT, 'qa arrival failure'); END
            """.trimIndent())
            try {
                assertTrue(runCatching { enter() }.exceptionOrNull() is SQLiteException)
                assertNull(dao.geofenceConfig(id)?.lastEnterAt)
                assertTrue(dao.listEvents().none { it.placeId == id })
                assertTrue(dao.listGeofenceTransitionLogForBackup().none { it.placeUuid == id })
            } finally {
                sql.execSQL("DROP TRIGGER qa_abort_arrival")
            }
            assertEquals(PlaceGeofenceResult.Success, enter())
            assertEquals(at, dao.geofenceConfig(id)?.lastEnterAt)
            assertEquals(PlaceGeofenceResult.DuplicateTransition, enter())
        } finally {
            dao.deletePlaceByUuid(id)
        }
    }

    @Test fun frequentPlaceWinsAndNotificationUndoRestoresItsTotal() = runBlocking {
        val context = emulatorContext()
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName, android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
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
