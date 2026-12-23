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
    private val timeline = """
        {"semanticSegments":[{"startTime":"2026-01-01T10:00:00Z","endTime":"2026-01-01T11:00:00Z",
        "visit":{"topCandidate":{"placeId":"SyntheticGoogleId01","placeName":"Bibliotek",
        "placeLocation":{"latLng":"36.4°, -30.0°"}}}}]}
    """.trimIndent()
    private val maps = """[{"header":"Maps","title":"Searched for Synthetic archive","titleUrl":"https://www.google.com/maps/search/?api=1&query=36.500000%2C-30.0&query_place_id=ChIJERERERERERERIiIiIiIiIiI"}]"""

    @Before @After fun reset() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
    }

    private suspend fun read(body: String) = GoogleTimelineImport.importFrom(context, body.byteInputStream())

    @Test fun bothImportsKeepIdentityTagsAndHistoryAcrossRestartAndExplicitMoves() = runBlocking {
        assertEquals(1, read(timeline).visits)
        assertEquals(1, read(maps).places)
        val snapshot = repo.collectionSnapshot.first()
        val ids = snapshot.places.map { it.uuid }.toSet()
        assertEquals(2, ids.size)
        assertEquals(ids, snapshot.historicalIds)
        assertTrue(repo.places.first().isEmpty())
        val original = snapshot.places.single { it.sourceApp == "Google Timeline" }
        val events = dao.listEvents()
        assertEquals(2, events.size)
        assertEquals(1, events.map { it.sessionUuid }.distinct().size)
        val links = dao.linksForPlace(original.uuid)
        assertTrue(links.isNotEmpty())
        assertNull(read(timeline).backupFile)
        assertNull(read(maps).backupFile)
        repo.backfillAutoTags()
        assertTrue(repo.tagsForPlace(original.uuid).any { it.name == "biblioteca" })
        repo.setPlaceTags(original.uuid, listOf("Trip", "biblioteca"))
        PersonalHubDatabase.resetForTests()
        dao.restoreGeofenceDefaults(10L)
        ids.forEach { assertNull(dao.geofenceConfig(it)) }
        assertEquals(ids, repo.collectionSnapshot.first().historicalIds)
        val before = requireNotNull(dao.getPlace(original.uuid))
        repo.changeCollection(original.uuid, PlaceCollection.SAVED)
        val rule = requireNotNull(dao.activeGeofenceConfig(original.uuid))
        assertTrue(rule.enabled)
        assertEquals(0, read(timeline).places)
        assertEquals(before.copy(archived = false), dao.listPlaces().single())
        assertEquals(rule, dao.activeGeofenceConfig(original.uuid))
        repo.changeCollection(original.uuid, PlaceCollection.ARCHIVE)
        assertFalse(original.uuid in repo.collectionSnapshot.first().historicalIds)
        assertTrue(dao.listPlaces().isEmpty())
        repo.changeCollection(original.uuid, PlaceCollection.HISTORICAL)
        assertEquals(ids, repo.collectionSnapshot.first().historicalIds)
        assertEquals(ids, dao.listAllPlacesForBackup().map { it.uuid }.toSet())
        assertEquals(before, dao.getPlace(original.uuid))
        assertEquals(rule, dao.geofenceConfig(original.uuid))
        assertNull(dao.activeGeofenceConfig(original.uuid))
        assertEquals(events, dao.listEvents())
        assertEquals(links, dao.linksForPlace(original.uuid))
        assertEquals(setOf("Trip", "biblioteca"), repo.tagsForPlace(original.uuid).map { it.name }.toSet())
    }

    @Test fun importedAliasNeverDowngradesSavedPlaceOrResurrectsAnArchive() = runBlocking {
        val place = PlaceEntity(nickname = "Library", lat = 36.4, lon = -30.0, notes = "Keep", photoUri = "local")
        dao.upsertPlace(place)
        dao.insertAlias(PlaceAliasEntity(placeUuid = place.uuid, alias = "Bibliotek"))
        repo.saveGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = place.uuid, enabled = false))
        val disabled = dao.geofenceConfig(place.uuid)
        assertEquals(0, read(timeline).places)
        assertEquals(place, dao.listPlaces().single().copy(firstCheckInAtPlace = place.firstCheckInAtPlace))
        repo.archivePlace(place.uuid)
        assertEquals(0, read(timeline.replace("SyntheticGoogleId01", "SyntheticGoogleId02")).places)
        assertTrue(dao.listPlaces().isEmpty())
        assertTrue(repo.collectionSnapshot.first().historicalIds.isEmpty())
        assertEquals(1, dao.listAllPlacesForBackup().size)
        repo.changeCollection(place.uuid, PlaceCollection.SAVED)
        dao.restoreGeofenceDefaults(100L)
        assertEquals(disabled, dao.geofenceConfig(place.uuid))
        assertTrue(dao.enabledGeofenceConfigs().isEmpty())
    }

    @Test fun disabledLegacyRuleAndOptOutSurviveRecoveryAndPromotion() = runBlocking {
        val old = PlaceEntity(nickname = "Historical", lat = 36.4, lon = -30.0)
        val missing = old.copy(uuid = "opt-out")
        listOf(old, missing).forEach {
            dao.upsertPlace(it)
            repo.changeCollection(it.uuid, PlaceCollection.HISTORICAL)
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

    @Test fun archivedRulesCannotProcessStaleEventsOrScheduleFences() = runBlocking {
        val place = PlaceEntity(nickname = "Test", lat = 36.4, lon = -30.0)
        dao.upsertPlace(place)
        val rule = PlaceGeofenceConfigEntity(placeUuid = place.uuid)
        dao.upsertGeofenceConfig(rule)
        dao.insertGeofenceTransitionLog(PlaceGeofenceTransitionLogEntity(placeUuid = place.uuid,
            transition = "CHECK_IN_PENDING", bucket = -System.currentTimeMillis()))
        repo.changeCollection(place.uuid, PlaceCollection.HISTORICAL)
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(repo.saveGeofenceConfig(rule) < 0L)
        val fix = LocationSample(36.4, -30.0, 4.0)
        assertTrue(repo.recordGeofenceVisit(place.uuid, PlaceGeofenceTransition.DWELL, fix.capturedAt, fix)
            is com.gernalix.luoghi.capsules.checkin.HistoryMutationResult.Failure)
        assertNull(repo.recordAutomaticGeofenceVisit(place.uuid, PlaceGeofenceTransition.DWELL, fix.capturedAt, fix))
        assertTrue(repo.insideMappedPlaces(listOf(requireNotNull(dao.getPlace(place.uuid))), fix).isEmpty())
        assertTrue(dao.listEvents().isEmpty())
        PersonalHubDatabase.resetForTests()
        val plan = PlaceGeofenceRegistrar(context, dao).registration(fix)
        assertTrue(plan.request?.geofences.orEmpty().none { it.requestId == place.uuid })
        assertTrue(dao.enabledGeofenceConfigs().isEmpty())
        assertTrue(requireNotNull(dao.geofenceConfig(place.uuid)).enabled)
    }
}
