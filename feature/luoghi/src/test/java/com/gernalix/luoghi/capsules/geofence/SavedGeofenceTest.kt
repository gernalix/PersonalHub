package com.gernalix.luoghi.capsules.geofence

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedGeofenceTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val dao get() = PersonalHubDatabase.get(context).placeDao()
    private val repo get() = PlaceRepository(context)
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val now = System.currentTimeMillis() - 10_000
    private val lone = LocationSample(55.6601982, 12.5727309, 4.0, now)
    private val crowded = LocationSample(55.68107, 12.572657, 5.0, now)
    private val store = "osm:n677512543"
    private val central = "saved-west"

    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        manager.cancelAll()
    }

    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        manager.cancelAll()
    }

    private suspend fun dwell(id: String, fix: LocationSample) =
        PlaceGeofenceReceiver.handleTransitions(context, listOf(id), PlaceGeofenceTransition.DWELL, fix.capturedAt, fix)

    private fun question(): GeofenceChoice {
        val notice = manager.activeNotifications.single { it.tag == "places:geofence:question" }.notification
        assertTrue(notice.actions.isNullOrEmpty())
        assertEquals("Are you at one of these places?", notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        val click = shadowOf(requireNotNull(notice.contentIntent)).savedIntent
        assertEquals(GeofenceChoiceActivity::class.java.name, click.component!!.className)
        return requireNotNull(GeofenceChoice.read(click))
    }

    @Test fun oldPublicSignalsNeverCreatePlacesEvenWithLegacyPermission() = runBlocking {
        context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("recognize_public_places", true).commit()
        val registrar = PlaceGeofenceRegistrar(context, dao)
        assertNull(registrar.registration(lone).request)
        dwell(store, lone)
        assertTrue(dao.listAllPlacesForBackup().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
        val saved = PlaceEntity(nickname = "Shop", lat = lone.latitude, lon = lone.longitude, radiusM = 45.0)
        dao.upsertPlace(saved)
        val request = requireNotNull(registrar.registration(lone).request)
        assertEquals(listOf(saved.uuid), request.geofences.map { it.requestId })
        PlaceGeofenceReceiver.handleTransitions(context, listOf(store, saved.uuid),
            PlaceGeofenceTransition.DWELL, now, lone)
        assertEquals(saved.uuid, repo.activeVisitEvent()?.placeId)
        assertEquals(AUTOMATIC_VISIT_SOURCE, repo.activeVisitEvent()?.source)
        assertEquals(1, dao.listPlaces().size)
        repo.archivePlace(saved.uuid)
        assertEquals(1, dao.listEvents().size)
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:visit" })
    }

    private suspend fun seedOverlap() {
        for (id in listOf(central, "saved-east")) {
            dao.upsertPlace(PlaceEntity(uuid = id, nickname = id, lat = crowded.latitude,
                lon = crowded.longitude, radiusM = 45.0))
            dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = id))
        }
    }

    @Test fun overlapOnlyOffersSavedPlaces() = runBlocking {
        seedOverlap()
        dwell(central, crowded)
        val choice = question()
        assertEquals(setOf(central, "saved-east"), choice.candidates(context, now + 1_000).map { it.uuid }.toSet())
        assertEquals(GeofenceChoice.Result.STALE, choice.choose(context, store, now + 1_000))
        assertEquals(GeofenceChoice.Result.CHOSEN, choice.choose(context, "saved-east", now + 1_000))
        assertEquals("saved-east", dao.listEvents().single().placeId)
        assertEquals(2, dao.listPlaces().size)
    }

    @Test fun noMatchDeclinesTheGroupAndAddSavesOneNewPlaceAndVisitAtomically() = runBlocking {
        seedOverlap()
        dwell(central, crowded)
        val choice = question()
        assertEquals(GeofenceChoice.Result.NONE, choice.choose(context, null, now + 1_000))
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(2, dao.listPlaces().size)
        assertTrue(dao.listEvents().isEmpty())
        dwell(choice.ids.first { it != central }, crowded.copy(capturedAt = now + 150_000))
        assertNull(dao.pendingGeofencePrompt())
        dwell(central, crowded.copy(capturedAt = now + 910_000))
        val add = question()
        val draft = com.gernalix.luoghi.capsules.places.PlaceMutation(
            null, "Independent Pharmacy", null, null, null, 45.0, null, tagNames = setOf("Personal"))
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_added_visit BEFORE INSERT ON place_events BEGIN SELECT RAISE(ABORT, 'Test failure'); END")
        val failure = runCatching { add.saveAndCheckIn(context, draft, now + 911_000) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("Test failure"))
        assertEquals(2, dao.listPlaces().size)
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(repo.listPlaceTags().isEmpty())
        assertNotNull(dao.pendingGeofencePrompt())
        sql.execSQL("DROP TRIGGER reject_added_visit")
        val id = add.saveAndCheckIn(context, draft, now + 912_000)
        assertEquals(id, dao.listPlaces().single { it.nickname == draft.nickname }.uuid)
        assertEquals(crowded.latitude, dao.getPlace(id)?.lat)
        assertEquals(setOf("Personal", "farmacia", "salute"), repo.tagsForPlace(id).map { it.name }.toSet())
        val visit = dao.listEvents().single()
        assertEquals(id, visit.placeId)
        assertEquals(now + 910_000, visit.timestamp)
        assertEquals(crowded.longitude, visit.lon)
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(runCatching { add.saveAndCheckIn(context, draft, now + 913_000) }.isFailure)
        assertEquals(1, dao.listEvents().size)
    }

    @Test fun savedRadii    @Test fun importedRadiiAreAdaptedOnceAndExplicitChoicesWinIncludingLegacyDefault() = runBlocking {
        val unknown = PlaceEntity(nickname = "Old place", radiusM = null)
        val small = PlaceEntity(nickname = "Pharmacy", radiusM = 75.0)
        val large = PlaceEntity(nickname = "Parco cittadino")
        val custom = PlaceEntity(nickname = "My park", radiusM = 42.0)
        listOf(unknown, small, large, custom).forEach { dao.upsertPlace(it) }
        repo.backfillAutoTags()
        assertNull(dao.getPlace(unknown.uuid)?.radiusM)
        assertEquals(20.0, dao.getPlace(small.uuid)?.radiusM)
        assertEquals(180.0, dao.getPlace(large.uuid)?.radiusM)
        assertEquals(42.0, dao.getPlace(custom.uuid)?.radiusM)
        repo.savePlace(small.uuid, small.nickname, null, null, null, 75.0, null, "Luoghi")
        repo.backfillAutoTags()
        assertEquals(75.0, dao.getPlace(small.uuid)?.radiusM)
        val initial = com.gernalix.luoghi.PlaceFormState()
        assertEquals("180", initial.withSuggestedRadius(180).radiusM)
        assertEquals("41", initial.copy(radiusM = "41", radiusEdited = true).withSuggestedRadius(180).radiusM)
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun expiryAndChangedSettingsRejectOldNotification() = runBlocking {
        seedOverlap()
        dwell(central, crowded)
        val offer = question()
        assertEquals(GeofenceChoice.Result.STALE, offer.choose(context, central, now + PROMPT_LIFETIME_MS))
        GeofencePreferences(context).setAutomaticVisits(false)
        assertEquals(GeofenceChoice.Result.STALE, offer.choose(context, central, now + 1_000))
        assertTrue(dao.listEvents().isEmpty())
        assertEquals(2, dao.listPlaces().size)
    }
}
