package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceAliasEntity
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceLinkEntity
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.database.capsules.identity.PlaceCanonicalMerge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceCanonicalMergeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun preservesVisitIdentityAndGoogleLinksAndResolvesOldUuid() = runBlocking {
        val name = "place-merge-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try {
            val dao = db.placeDao()
            val a = PlaceEntity(uuid = UUID.randomUUID().toString(), nickname = "Lidl", lat = 55.67, lon = 12.56)
            val b = a.copy(uuid = UUID.randomUUID().toString(), nickname = "Lidl Supermarked", address = "Testvej 1", sourceApp = "Google Timeline")
            dao.upsertPlace(a)
            dao.upsertPlace(b)
            dao.insertAlias(PlaceAliasEntity(placeUuid = b.uuid, alias = "Local grocery"))
            dao.insertLink(PlaceLinkEntity(placeUuid = b.uuid, ownerApp = "Google Timeline", ownerType = "google_place_id", ownerId = "synthetic-id"))
            val session = UUID.randomUUID().toString()
            val events = listOf(
                PlaceEventEntity(sessionUuid = session, placeId = b.uuid, eventType = "CHECK_IN", timestamp = 1000L),
                PlaceEventEntity(sessionUuid = session, placeId = b.uuid, eventType = "CHECK_OUT", timestamp = 2000L),
            )
            events.forEach { dao.insertEvent(it) }
            val engine = PlaceCanonicalMerge(context)
            db.withTransaction {
                val sql = db.openHelper.writableDatabase
                assertNull(engine.conflict(sql, a.uuid, b.uuid))
                sql.execSQL("INSERT INTO sex_encounters(id,inizio,luogo_id,anale,orale,masturbazione,gruppo,cruising,sostanze,eiaculazione,created_at,updated_at) VALUES('fixture-encounter',1000,?,0,0,0,0,0,0,0,1000,1000)", arrayOf(b.uuid))
                engine.apply(sql, a.uuid, b.uuid, 3000L)
                sql.query("SELECT luogo_id,updated_at FROM sex_encounters WHERE id='fixture-encounter'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(a.uuid, it.getString(0))
                    assertEquals(3000L, it.getLong(1))
                }
                dao.recalculateStatsBaselines()
                CanonicalIdentityCapsule.validate(context, sql)
            }
            assertNull(dao.getPlace(b.uuid))
            assertEquals(mapOf(a.uuid to 1L), PlaceCheckInCounts.checkInTotalsForPlaces(
                db.openHelper.readableDatabase, setOf(a.uuid, b.uuid)))
            assertEquals("Testvej 1", dao.getPlace(a.uuid)?.address)
            assertEquals(1000L, dao.getPlace(a.uuid)?.firstCheckInAtPlace)
            assertEquals(setOf("Lidl Supermarked", "Local grocery"), dao.aliasesForPlace(a.uuid).map { it.alias }.toSet())
            assertEquals(a.uuid, dao.linksForOwner("Google Timeline", "google_place_id", "synthetic-id").single().placeUuid)
            assertEquals(events.map { it.eventUuid }.toSet(), dao.listEvents().map { it.eventUuid }.toSet())
            assertTrue(dao.listEvents().all { it.placeId == a.uuid && it.sessionUuid == session })
            assertEquals(a.uuid, db.openHelper.readableDatabase.query("SELECT canonical_id FROM hub_entity_aliases WHERE alias_canonical_id=?", arrayOf(b.uuid)).use {
                assertTrue(it.moveToFirst()); it.getString(0)
            })
            assertEquals(a.uuid, dao.searchForHub("Local grocery", 10).single().uuid)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun conflictingConfigurationDoesNotModifyPlaces() = runBlocking {
        val name = "place-merge-conflict-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try {
            val dao = db.placeDao()
            val a = PlaceEntity(uuid = UUID.randomUUID().toString(), nickname = "One", radiusM = 10.0)
            val b = a.copy(uuid = UUID.randomUUID().toString(), radiusM = 20.0)
            dao.upsertPlace(a)
            dao.upsertPlace(b)
            val engine = PlaceCanonicalMerge(context)
            db.withTransaction {
                assertEquals("radius", engine.conflict(db.openHelper.writableDatabase, a.uuid, b.uuid))
            }
            assertEquals(setOf(a.uuid, b.uuid), dao.listPlaces().map { it.uuid }.toSet())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
