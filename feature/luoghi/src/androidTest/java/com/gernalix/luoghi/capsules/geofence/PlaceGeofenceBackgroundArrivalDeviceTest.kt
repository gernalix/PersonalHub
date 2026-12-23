package com.gernalix.luoghi.capsules.geofence

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.luoghi.capsules.location.FusedLocationCapsule
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.hub.GeofenceDiagnosticsAccess
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in isolated AVD test. The host supplies only synthetic fixes at 55,12 for the whole stay. */
@RunWith(AndroidJUnit4::class)
class PlaceGeofenceBackgroundArrivalDeviceTest {
    @Test fun noNativeEntryStillRunsTheRealDelayedWorkerAndKeepsOneArrival(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("backgroundArrivalFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.luoghi.test")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(DatabaseVault.ensureStartupReady(context))
        check(PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context))
        val profile = DatabaseProfiles.activeProfileId(context)
        val prefs = GeofencePreferences(context)
        check(prefs.enabled && prefs.automaticVisits && prefs.dwellMinutes == 5)
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val id = UUID.randomUUID().toString()
        val place = PlaceEntity(uuid = id, nickname = "QA Garden", lat = 55.0, lon = 12.0, radiusM = 40.0)
        try {
            dao.upsertPlace(place)
            dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = id))
            val now = System.currentTimeMillis()
            val manual = PlaceEventEntity(placeId = id, eventType = "CHECK_IN", timestamp = now - 900_000,
                source = "Luoghi manual")
            dao.insertEvent(manual)
            dao.insertEvent(PlaceEventEntity(placeId = id, eventType = "CHECK_OUT", timestamp = now - 600_000,
                source = AUTOMATIC_VISIT_SOURCE, sessionUuid = manual.sessionUuid))
            // No in-memory cohort. Simulate the last saved ACK of an earlier process.
            GeofenceDiagnosticJournal.coverage(context, profile, JSONObject().put("state", "ACK_LIMITED")
                .put("acknowledged", true).put("selected", JSONArray().put(JSONObject()
                    .put("place_uuid", id).put("transition_types", 7))))
            GeofenceDiagnosticJournal.resetCacheForTests()
            val fix = requireNotNull(FusedLocationCapsule(context).freshPreciseLocation())
            check(GeofenceLearning.confident(place, fix))
            // There is no registered native ENTER. No Activity is opened and the second
            // location is obtained by the production WorkManager worker, never injected here.
            PlaceGeofenceRegistrar.checkArrivalFromCoverage(context, profile, fix)
            assertEquals(fix.capturedAt, dao.geofenceConfig(id)?.lastEnterAt)
            assertEquals(2, dao.listEvents().size)
            withTimeout(450_000L) {
                while (dao.listEvents().size == 2) delay(1_000L)
            }
            val arrival = dao.listEvents().single { it.timestamp >= now }
            assertEquals("CHECK_IN", arrival.eventType)
            assertEquals(AUTOMATIC_VISIT_SOURCE, arrival.source)
            assertTrue(arrival.timestamp - fix.capturedAt >= 300_000L)
            val transitions = GeofenceDiagnosticsAccess.read(context, profile, "transition", now, Long.MAX_VALUE,
                id, null, 20).getJSONArray("rows")
            assertTrue((0 until transitions.length()).any {
                val row = transitions.getJSONObject(it)
                row.getString("source") == "ARRIVAL_FALLBACK" && row.getString("outcome").startsWith("AUTO_CHECK_IN")
            })
            val late = requireNotNull(FusedLocationCapsule(context).freshPreciseLocation())
            PlaceGeofenceReceiver.handleTransitions(context, listOf(id), PlaceGeofenceTransition.DWELL, late.capturedAt, late)
            val summary = GeofenceDiagnosticsAccess.read(context, profile, "visit", 0L, Long.MAX_VALUE, id, null, 20)
            assertEquals(1, summary.getInt("missed_check_ins"))
            assertEquals(1, summary.getInt("automatic_check_ins"))
            assertEquals(0, summary.getInt("manual_check_outs"))
            assertEquals(1, summary.getInt("automatic_check_outs"))
            assertEquals(3, summary.getJSONArray("rows").length())
            android.util.Log.i("ArrivalTest", "Background verification after ${arrival.timestamp - fix.capturedAt} ms")
        } finally {
            dao.deletePlaceByUuid(id)
        }
    }
}
