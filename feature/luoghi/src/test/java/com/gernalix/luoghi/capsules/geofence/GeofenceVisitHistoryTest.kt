package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.hub.GeofenceDiagnosticsAccess
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeofenceVisitHistoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = PersonalHubDatabase.get(context)
    private val dao get() = db.placeDao()
    private val now = System.currentTimeMillis() - 1_000L

    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
    }
    @After fun cleanup() = setup()

    private suspend fun event(source: String, type: String = "CHECK_IN", time: Long = now): String {
        val row = PlaceEventEntity(placeId = "park", sessionUuid = "fixture", timestamp = time,
            eventType = type, source = source, lat = 12.34567, lon = 4.0, notes = "private note")
        dao.insertEvent(row)
        return row.eventUuid
    }

    @Test fun countEveryManualArrivalRegardlessOfExitAndIgnoreUnrelatedSources() = runBlocking {
        dao.upsertPlace(PlaceEntity(uuid = "park", nickname = "Ø Test"))
        val old = event("Luoghi manual", time = now - GeofenceDiagnosticJournal.RETENTION_MS - 1)
        event("Luoghi", time = now - 60)
        event(AUTOMATIC_VISIT_SOURCE, "CHECK_OUT", now - 50)
        val edited = event("Luoghi manual", time = now - 40)
        event("Luoghi manual", "CHECK_OUT", now - 30)
        event("Luoghi geofence", time = now - 20)
        event(AUTOMATIC_VISIT_SOURCE, time = now - 10)
        event("Google Timeline")
        event("private provider")
        suspend fun read(q: String?) = GeofenceDiagnosticsAccess.read(context, DatabaseProfiles.activeProfileId(context),
            "visit", 0L, Long.MAX_VALUE, q, null, 50)
        val page = read("ø test")
        assertEquals(2, page.getInt("missed_check_ins"))
        assertEquals(1, page.getInt("manual_check_outs"))
        assertEquals(1, page.getInt("automatic_check_outs"))
        assertEquals(1, page.getInt("automatic_check_ins"))
        assertFalse(page.toString().contains("private"))
        assertFalse(page.toString().contains("12.34567"))
        val rows = page.getJSONArray("rows")
        assertEquals(listOf("OTHER", "IMPORTED", "AUTOMATIC", "CONFIRMED", "MANUAL", "MANUAL", "AUTOMATIC", "MANUAL"),
            (0 until rows.length()).map { rows.getJSONObject(it).getString("origin") })
        assertEquals(listOf(5, 7), (0 until rows.length()).filter { rows.getJSONObject(it).getBoolean("missed_check_in") })
        assertEquals(0, read("another").getInt("missed_check_ins"))
        dao.deleteEventByUuid(edited)
        assertEquals(1, read("park").getInt("missed_check_ins"))
        assertTrue(dao.listEvents().any { it.eventUuid == old })
    }

    @Test fun pagesUseEventTimeAndIdWithAnInclusiveFilterAndStableTotals() = runBlocking {
        dao.upsertPlace(PlaceEntity(uuid = "park"))
        event(AUTOMATIC_VISIT_SOURCE)
        event("Luoghi manual", time = now - 1)
        event("Luoghi")
        event("Luoghi manual", time = now - 2)
        fun page(cursor: String?) = GeofenceVisitHistory.page(db.openHelper.readableDatabase,
            now - 1, now, null, cursor, 2, now)
        val first = page(null)
        val second = page(first.getString("next_before"))
        assertEquals(2, first.getInt("missed_check_ins"))
        assertEquals(2, second.getInt("missed_check_ins"))
        assertEquals(2, first.getJSONArray("rows").length())
        assertEquals(1, second.getJSONArray("rows").length())
        assertEquals(now - 1, second.getJSONArray("rows").getJSONObject(0).getLong("event_at_ms"))
        assertTrue(second.isNull("next_before"))
        assertTrue(runCatching { page("1:-1") }.isFailure)
        assertTrue(runCatching { GeofenceDiagnosticsAccess.read(context, "different-profile", "visit",
            0L, Long.MAX_VALUE, null, null, 10) }.isFailure)
    }
}
