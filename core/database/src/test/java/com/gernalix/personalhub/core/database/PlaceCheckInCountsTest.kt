package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryInverse
import com.gernalix.personalhub.core.database.capsules.history.LocalInverseResult
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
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
class PlaceCheckInCountsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val db get() = PersonalHubDatabase.get(context)
    private val dao get() = db.placeDao()
    private val sql get() = db.openHelper.writableDatabase
    private val target get() = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
    private val visit = PlaceEventEntity(placeId = "A", eventType = "CHECK_IN", timestamp = 1000L)
    private fun totals() = PlaceCheckInCounts.checkInTotalsForPlaces(sql, setOf("A", "B", "missing"))

    @Before fun setup() = runBlocking {
        DatabaseGate.resume()
        clean()
        for (id in listOf("A", "B")) dao.upsertPlace(PlaceEntity(uuid = id, nickname = id))
    }

    @After fun clean() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun legacyProfileBackfillsOnceAndReopensWithoutCountingTwice() = runBlocking {
        PlaceCheckInCounts.triggers.keys.forEach { sql.execSQL("DROP TRIGGER $it") }
        sql.execSQL("DROP TABLE place_check_in_counts")
        dao.insertEvent(visit)
        dao.insertEvent(PlaceEventEntity(placeId = "A", eventType = "CHECK_OUT", timestamp = 2000L,
            sessionUuid = visit.sessionUuid))
        val before = dao.listEvents()
        val prefs = context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE)
        val version = requireNotNull(prefs.getString(PersonalHubDatabase.DB_NAME, null)).split(':')[1]
        val fingerprint = PersonalHubDatabase.schemaFingerprint { sql.query(it) }
        assertTrue(prefs.edit().putString(PersonalHubDatabase.DB_NAME,
            "v13-notification-history:$version:local:$fingerprint").commit())
        PersonalHubDatabase.resetForTests()
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
        repeat(2) {
            assertEquals(mapOf("A" to 1L, "B" to 0L), totals())
            assertEquals(before, dao.listEvents())
            assertEquals(30, sql.version)
            PersonalHubDatabase.resetForTests()
            assertTrue(DatabaseVault.validate(context, target) >= 0L)
        }
        // INSERT OR REPLACE must remove the old contribution after the cached reopen too.
        dao.insertEvent(before.single { it.eventType == "CHECK_IN" }.copy(placeId = "B"))
        assertEquals(mapOf("A" to 0L, "B" to 1L), totals())
    }

    @Test fun editsDeletesAndRollbacksChangeOnlyTheCorrespondingTotals() = runBlocking {
        assertEquals(mapOf("A" to 0L, "B" to 0L), totals())
        val row = visit.copy(id = dao.insertEvent(visit))
        dao.updateEvent(row.copy(notes = "edited"))
        assertEquals(mapOf("A" to 1L, "B" to 0L), totals())
        try {
            db.withTransaction {
                dao.updateEvent(row.copy(placeId = "B"))
                assertEquals(mapOf("A" to 0L, "B" to 1L), totals())
                error("rollback")
            }
        } catch (failure: IllegalStateException) {
            assertEquals("rollback", failure.message)
        }
        assertEquals(mapOf("A" to 1L, "B" to 0L), totals())
        dao.updateEvent(row.copy(eventType = "CHECK_OUT"))
        assertEquals(mapOf("A" to 0L, "B" to 0L), totals())
        dao.updateEvent(row.copy(placeId = "B"))
        assertEquals(mapOf("A" to 0L, "B" to 1L), totals())
        dao.deleteEventByUuid(row.eventUuid)
        assertEquals(mapOf("A" to 0L, "B" to 0L), totals())
        dao.insertEvent(PlaceEventEntity(placeId = "A", eventType = "CHECK_IN"))
        dao.deletePlaceByUuid("A")
        assertEquals(mapOf("B" to 0L), totals())
        assertFalse(PlaceCheckInCounts.TABLE in SyncJournal.tables(sql))
        sql.query("SELECT 1 FROM hub_local_changes WHERE table_name='place_check_in_counts'").use {
            assertFalse(it.moveToFirst())
        }
    }

    @Test fun countAloneDoesNotBlockHistoryUndoButALaterVisitStillDoes() = runBlocking {
        val creation = sql.query("SELECT transaction_id FROM hub_local_changes WHERE table_name='places' ORDER BY sequence DESC LIMIT 1").use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }
        assertFalse(HubActivityUndoEngine.hasForeignKeyReference(sql, "places", "uuid", "B"))
        assertTrue(LocalHistoryInverse.execute(sql, creation, previewOnly = true) is LocalInverseResult.Verified)
        assertEquals(0L, totals()["B"])
        val later = visit.copy(placeId = "B")
        dao.insertEvent(later)
        assertTrue(HubActivityUndoEngine.hasForeignKeyReference(sql, "places", "uuid", "B"))
        assertTrue(LocalHistoryInverse.execute(sql, creation) is LocalInverseResult.Conflict)
        assertEquals(1L, totals()["B"])
        assertEquals(later.eventUuid, dao.listEvents().single().eventUuid)
        dao.deleteEventByUuid(later.eventUuid)
        assertTrue(LocalHistoryInverse.execute(sql, creation) is LocalInverseResult.Verified)
        assertNull(dao.getPlace("B"))
        assertEquals(mapOf("A" to 0L), totals())
    }

    @Test fun profilesWithTheSamePlaceIdsKeepIndependentCounters() = runBlocking {
        dao.insertEvent(visit)
        val secondName = "counts-secondary.db"
        try {
            val other = PersonalHubDatabase.openTemporary(context, secondName)
            try {
                other.placeDao().upsertPlace(PlaceEntity(uuid = "A", nickname = "Other"))
                assertEquals(mapOf("A" to 0L), PlaceCheckInCounts.checkInTotalsForPlaces(
                    other.openHelper.readableDatabase, setOf("A", "B")))
            } finally { other.close() }
            assertEquals(1L, totals()["A"])
        } finally {
            context.deleteDatabase(secondName)
        }
    }
}
