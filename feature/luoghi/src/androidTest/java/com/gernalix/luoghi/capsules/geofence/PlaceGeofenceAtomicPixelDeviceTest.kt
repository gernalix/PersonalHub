package com.gernalix.luoghi.capsules.geofence

import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import android.database.sqlite.SQLiteException
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaceGeofenceAtomicPixelDeviceTest {
    @Test fun failedArrivalRollsBackAndNotificationActionConfirmsWithoutAnActivity() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.luoghi.test")
        check(Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")
        check(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic_visits", false).commit())

        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val id = UUID.randomUUID().toString()
        dao.upsertPlace(PlaceEntity(uuid = id, nickname = "QA synthetic place", lat = 55.0, lon = 12.0))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(
            placeUuid = id, enabled = true,
            enterAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
            exitAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
        ))
        val sql = db.openHelper.writableDatabase
        val notifications = requireNotNull(context.getSystemService(NotificationManager::class.java))
        val at = System.currentTimeMillis() - 3_000L
        suspend fun transition(type: PlaceGeofenceTransition, instant: Long) =
            PlaceGeofenceReceiver.handleTransition(context, id, type, instant)

        try {
            sql.execSQL("""
                CREATE TRIGGER qa_pixel_abort_geofence_marker BEFORE UPDATE OF last_enter_at ON place_geofence_configs
                BEGIN SELECT RAISE(ABORT, 'qa geofence marker failure'); END
            """.trimIndent())
            try {
                val failure = runCatching { transition(PlaceGeofenceTransition.ENTER, at) }.exceptionOrNull()
                assertTrue(failure is SQLiteException)
                assertNull(dao.geofenceConfig(id)?.lastEnterAt)
                assertTrue(dao.listEvents().none { it.placeId == id })
                assertTrue(dao.listGeofenceTransitionLogForBackup().none { it.placeUuid == id })
                assertNull(dao.pendingGeofencePrompt())
            } finally {
                sql.execSQL("DROP TRIGGER qa_pixel_abort_geofence_marker")
            }

            assertEquals(PlaceGeofenceResult.Success, transition(PlaceGeofenceTransition.ENTER, at))
            assertEquals(PlaceGeofenceResult.DuplicateTransition, transition(PlaceGeofenceTransition.ENTER, at + 100))
            assertTrue(notifications.activeNotifications.none { it.tag == "places:geofence:question" })
            assertEquals(PlaceGeofenceResult.Success, transition(PlaceGeofenceTransition.DWELL, at + 1_000))
            val question = notifications.activeNotifications.single { it.tag == "places:geofence:question" }.notification
            val yes = question.actions.single { it.title == context.getString(com.gernalix.luoghi.R.string.geofence_yes) }.actionIntent
            assertTrue(yes.isBroadcast)
            assertTrue(dao.listEvents().none { it.placeId == id })
            yes.send()
            withTimeout(10_000) {
                while (dao.pendingGeofencePrompt() != null) delay(50)
            }
            assertEquals(1, dao.listEvents().count { it.placeId == id })
            assertEquals(at + 1_000, PlaceRepository(context, db, dao).activeVisitEvent()?.timestamp)
        } finally {
            notifications.cancelAll()
        }
    }
}
