package com.gernalix.luoghi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceAliasEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceMergeService
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.luoghi.data.GoogleTimelineImport
import com.gernalix.luoghi.capsules.places.PlaceEditConflict
import com.gernalix.luoghi.capsules.places.PlaceEditRejected
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.File
import java.util.UUID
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
class PlaceMergeServiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }
    @After fun teardown() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }
    @Test fun mergeRollsBackVisitsAliasesAndCrossModuleReferencesAtSourceRemoval() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val target = PlaceEntity(uuid = "target", nickname = "Target", lat = 55.67, lon = 12.56)
        val source = target.copy(uuid = "source", nickname = "Source")
        dao.upsertPlace(target)
        dao.upsertPlace(source)
        val alias = PlaceAliasEntity(placeUuid = source.uuid, alias = "Synthetic alias")
        dao.insertAlias(alias)
        val visit = PlaceEventEntity(sessionUuid = "visit", placeId = source.uuid, eventType = "CHECK_IN", timestamp = 1000L)
        dao.insertEvent(visit)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""INSERT INTO sex_encounters(id,inizio,luogo_id,anale,orale,masturbazione,gruppo,cruising,
            sostanze,eiaculazione,created_at,updated_at) VALUES('fixture-encounter',1000,'source',0,0,0,0,0,0,0,1000,1000)""")
        fun encounterPlace() = sql.query("SELECT luogo_id FROM sex_encounters WHERE id='fixture-encounter'").use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }
        sql.execSQL("""CREATE TEMP TRIGGER reject_merge_removal BEFORE DELETE ON places WHEN OLD.uuid='source'
            BEGIN SELECT RAISE(ABORT, 'synthetic merge removal fault'); END""")
        val failure = runCatching { PlaceMergeService.merge(context, target, source) }.exceptionOrNull()
        assertTrue(failure.toString(), failure.toString().contains("synthetic merge removal fault"))
        assertEquals(setOf(target.uuid, source.uuid), dao.listPlaces().map { it.uuid }.toSet())
        assertEquals(visit.eventUuid, dao.listEvents().single().eventUuid)
        assertEquals(source.uuid, dao.listEvents().single().placeId)
        assertEquals(listOf(alias.alias), dao.aliasesForPlace(source.uuid).map { it.alias })
        assertEquals(source.uuid, encounterPlace())
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }

        sql.execSQL("DROP TRIGGER reject_merge_removal")
        assertEquals(1, PlaceMergeService.merge(context, target, source).merged)
        assertNull(dao.getPlace(source.uuid))
        assertEquals(visit.eventUuid, dao.listEvents().single().eventUuid)
        assertEquals(target.uuid, dao.listEvents().single().placeId)
        assertTrue(dao.aliasesForPlace(target.uuid).any { it.alias == alias.alias })
        assertEquals(target.uuid, encounterPlace())
        assertEquals("changed", PlaceMergeService.merge(context, target, source).conflict)
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun mergeRetainsAliasAndImportReusesCanonicalIdentity() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val a = PlaceEntity(uuid = UUID.randomUUID().toString(), nickname = "Lidl",
            address = "Testvej 1, 2200 København, Denmark", lat = 55.67, lon = 12.56, sourceApp = "Luoghi")
        val b = a.copy(uuid = UUID.randomUUID().toString(), nickname = "Local grocery", sourceApp = "Google Timeline")
        dao.upsertPlace(a)
        dao.upsertPlace(b)
        val result = PlaceMergeService.merge(context, a, b)
        assertEquals(1, result.merged)
        assertEquals(0, result.blocked)
        assertTrue(File(context.noBackupFilesDir, requireNotNull(result.backup)).length() > 0)
        assertNull(dao.getPlace(b.uuid))
        val json = """
            {"semanticSegments":[{"startTime":"2026-01-01T10:00:00Z","endTime":"2026-01-01T11:00:00Z","visit":{"topCandidate":{"placeId":"SyntheticGoogleId01","placeName":"Local grocery","placeAddress":"Testvej 1, 2200 København, Denmark","placeLocation":{"latLng":"55.67°, 12.56°"}}}}]}
        """.trimIndent()
        val first = GoogleTimelineImport.importFrom(context, json.byteInputStream())
        assertEquals(0, first.places)
        assertEquals(1, first.visits)
        assertEquals(a.uuid, dao.listPlaces().single().uuid)
        assertTrue(dao.listEvents().all { it.placeId == a.uuid })
        assertEquals(0, GoogleTimelineImport.importFrom(context, json.byteInputStream()).visits)
        assertEquals(2, dao.listEvents().size)
        val rejected = runCatching {
            PlaceRepository(context, db).savePlace(null, "Local grocery", a.address, a.lat, a.lon, null, null, "Luoghi")
        }.exceptionOrNull() as? PlaceEditRejected
        assertEquals(PlaceEditConflict.Duplicate, rejected?.conflict)
    }
}
