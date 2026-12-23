package com.gernalix.luoghi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceTransition
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.flow.first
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
class PlaceCollectionTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dao get() = PersonalHubDatabase.get(context).placeDao()
    private val repo get() = PlaceRepository(context)

    @Before @After fun reset() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
    }

    @Test fun archiveAndRestoreKeepThePlaceAndAllItsVisitsWithoutImportSettings() = runBlocking {
        val place = PlaceEntity(nickname = "Library", lat = 36.4, lon = -30.0, notes = "Keep", photoUri = "local")
        dao.upsertPlace(place)
        dao.insertAlias(PlaceAliasEntity(placeUuid = place.uuid, alias = "Local library"))
        dao.insertEvent(PlaceEventEntity(placeId = place.uuid, eventType = "CHECK_IN", timestamp = 42))
        val before = dao.listEvents()
        repo.saveGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = place.uuid, enabled = false))
        repo.archivePlace(place.uuid)
        assertTrue(repo.places.first().isEmpty())
        assertEquals(PlaceCollection.ARCHIVE, repo.allPlaces.first().single().collection())
        PersonalHubDatabase.resetForTests()
        repo.changeCollection(place.uuid, PlaceCollection.SAVED)
        dao.restoreGeofenceDefaults(100L)
        assertEquals(place, repo.places.first().single())
        assertEquals(before, dao.listEvents())
        assertEquals("Local library", dao.aliasesForPlace(place.uuid).single().alias)
        assertTrue(dao.enabledGeofenceConfigs().isEmpty())
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM hub_preferences WHERE namespace GLOB 'places.collection.v1:*'"
        ).use { assertFalse(it.moveToFirst()) }
    }

    @Test fun disabledLegacyRuleAndOptOutSurviveRecoveryAndPromotion() = runBlocking {
        val old = PlaceEntity(nickname = "Archive", lat = 36.4, lon = -30.0)
        val missing = old.copy(uuid = "opt-out")
        listOf(old, missing).forEach {
            dao.upsertPlace(it)
            repo.changeCollection(it.uuid, PlaceCollection.ARCHIVE)
        }
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = old.uuid, enabled = false))
        dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(placeUuid = missing.uuid,
            transition = "USER_OPT_OUT", bucket = 0))
        PersonalHubDatabase.resetForTests()
        dao.restoreGeofenceDefaults(100L)
        assertFalse(requireNotNull(dao.geofenceConfig(old.uuid)).enabled)
        assertNull(dao.geofenceConfig(missing.uuid))
        listOf(old, missing).forEach { repo.changeCollection(it.uuid, PlaceCollection.SAVED) }
        dao.restoreGeofenceDefaults(101L)
        listOf(old, missing).forEach { assertFalse(requireNotNull(dao.geofenceConfig(it.uuid)).enabled) }
        assertTrue(dao.enabledGeofenceConfigs().isEmpty())
    }

    @Test fun evenOneEventPreventsDestructiveDeletionRegardlessOfSourceOrCheckInCounts() = runBlocking {
        for (type in listOf("CHECK_IN", "CHECK_OUT")) {
            val place = PlaceEntity(nickname = type, sourceApp = "Google Timeline")
            dao.upsertPlace(place)
            dao.insertEvent(PlaceEventEntity(placeId = place.uuid, eventType = type, timestamp = 42, source = "Google Timeline"))
            val before = dao.listEvents()
            assertEquals(PlaceDeleteResult.ArchivedBecauseReferenced, repo.deletePlace(place.uuid))
            assertTrue(requireNotNull(dao.getPlace(place.uuid)).archived)
            assertEquals(before, dao.listEvents())
        }
    }

    @Test fun providerDeleteUsesTheSameVisitProtection() = runBlocking {
        val provider = org.robolectric.Robolectric.setupContentProvider(
            com.gernalix.luoghi.provider.PlacesProvider::class.java,
            com.gernalix.luoghi.provider.PlacesContract.AUTHORITY,
        )
        val place = PlaceEntity(nickname = "Visited once")
        dao.upsertPlace(place)
        dao.insertEvent(PlaceEventEntity(placeId = place.uuid, eventType = "CHECK_IN", timestamp = 42))
        val before = dao.listEvents()
        val uri = com.gernalix.luoghi.provider.PlacesContract.Places.CONTENT_URI.buildUpon().appendPath(place.uuid).build()
        assertEquals(1, provider.delete(uri, null, null))
        assertTrue(requireNotNull(dao.getPlace(place.uuid)).archived)
        assertEquals(before, dao.listEvents())
    }

    @Test fun archivedRulesCannotProcessStaleEventsOrScheduleFences() = runBlocking {
        val place = PlaceEntity(nickname = "Test", lat = 36.4, lon = -30.0)
        dao.upsertPlace(place)
        val rule = PlaceGeofenceConfigEntity(placeUuid = place.uuid)
        dao.upsertGeofenceConfig(rule)
        dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(placeUuid = place.uuid,
            transition = "CHECK_IN_PENDING", bucket = -System.currentTimeMillis()))
        repo.changeCollection(place.uuid, PlaceCollection.ARCHIVE)
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(repo.saveGeofenceConfig(rule) < 0L)
        val fix = LocationSample(36.4, -30.0, 4.0)
        assertTrue(repo.recordGeofenceVisit(place.uuid, PlaceGeofenceTransition.DWELL, fix.capturedAt, fix)
            is com.gernalix.luoghi.capsules.checkin.HistoryMutationResult.Failure)
        assertNull(repo.recordAutomaticGeofenceVisit(place.uuid, PlaceGeofenceTransition.DWELL, fix.capturedAt, fix))
        assertTrue(dao.listEvents().isEmpty())
        PersonalHubDatabase.resetForTests()
        val plan = PlaceGeofenceRegistrar(context, dao).registration(fix)
        assertTrue(plan.request?.geofences.orEmpty().none { it.requestId == place.uuid })
        assertTrue(dao.enabledGeofenceConfigs().isEmpty())
        assertTrue(requireNotNull(dao.geofenceConfig(place.uuid)).enabled)
    }
}
