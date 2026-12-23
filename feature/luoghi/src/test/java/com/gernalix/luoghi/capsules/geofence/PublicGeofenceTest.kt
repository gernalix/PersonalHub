package com.gernalix.luoghi.capsules.geofence

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.PlaceCollection
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.luoghi.data.savedUuid
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import com.google.android.gms.location.Geofence
import kotlinx.coroutines.flow.first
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
class PublicGeofenceTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val dao get() = PersonalHubDatabase.get(context).placeDao()
    private val repo get() = PlaceRepository(context)
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val now = System.currentTimeMillis() - 10_000
    private val lone = LocationSample(55.6601982, 12.5727309, 4.0, now)
    private val crowded = LocationSample(55.68107, 12.572657, 5.0, now)
    private val store = "osm:n677512543"
    private val central = "osm:n290439211"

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

    @Test fun catalogRegistersNearbyWithoutSavingAndUnambiguousDwellPromotesOnce() = runBlocking {
        val plan = PlaceGeofenceRegistrar(context, dao).registration(lone)
        val fences = requireNotNull(plan.request).geofences
        assertTrue(fences.size in 2..100)
        assertTrue(fences.any { it.requestId == PlaceGeofenceRegistrar.RENEWAL_FENCE })
        assertEquals(Geofence.GEOFENCE_TRANSITION_DWELL, fences.single { it.requestId == store }.transitionTypes)
        assertTrue(dao.listPlaces().isEmpty())
        PlaceGeofenceReceiver.handleTransitions(context, listOf(store), PlaceGeofenceTransition.ENTER, now - 500_000L, lone)
        assertTrue(dao.listEvents().isEmpty())
        dwell(store, lone)
        val place = dao.listPlaces().single()
        assertEquals(requireNotNull(PublicPlaceCatalog.get(context).find(store)).savedUuid, place.uuid)
        assertEquals("Netto", place.nickname)
        assertEquals(lone.latitude, place.lat!!, 0.00001)
        assertTrue(place.address!!.startsWith("Axel Heides Gade 7C"))
        assertEquals(setOf("netto", "alimentari", "negozio"), repo.tagsForPlace(place.uuid).map { it.name }.toSet())
        assertTrue(dao.observeGeoMetadata().first().single().rawJson.contains("opening_hours"))
        assertEquals(place.uuid, repo.activeVisitEvent()?.placeId)
        assertEquals(AUTOMATIC_VISIT_SOURCE, repo.activeVisitEvent()?.source)
        assertEquals(now, repo.activeVisitEvent()?.timestamp)
        assertTrue(manager.activeNotifications.any { it.tag == "places:geofence:visit" })
        dwell(store, lone.copy(capturedAt = now + 1_000))
        assertEquals(1, dao.listEvents().size)
        val renewed = requireNotNull(PlaceGeofenceRegistrar(context, dao).registration(lone).request).geofences
        assertFalse(renewed.any { it.requestId == store })
        assertTrue(renewed.any { it.requestId == place.uuid })
    }

    @Test fun publicDwellRequiresPermissionPreferenceAndARecentFix() = runBlocking {
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        dwell(store, lone)
        assertTrue(dao.listPlaces().isEmpty())
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val prefs = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("recognize_public_places", false).commit()
        dwell(store, lone)
        assertTrue(dao.listPlaces().isEmpty())
        prefs.edit().putBoolean("recognize_public_places", true).commit()
        dwell(store, lone.copy(accuracyM = 150.0))
        dwell(store, crowded)
        PlaceGeofenceReceiver.handleDeliveredTransitions(context, listOf(store), PlaceGeofenceTransition.DWELL,
            now + 122_000L, lone, com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)) { now + 122_000L }
        assertTrue(dao.listPlaces().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun historicalUuidSuppressesPublicRegistrationAndArrivalEvenAfterRenameOrMove() = runBlocking {
        val venue = requireNotNull(PublicPlaceCatalog.get(context).find(store))
        val historical = PlaceEntity(uuid = venue.savedUuid, nickname = "Private name", lat = null, lon = null)
        dao.upsertPlace(historical)
        repo.changeCollection(historical.uuid, PlaceCollection.HISTORICAL)
        assertTrue(PublicPlaceGeofences.forRegistration(context, dao, lone, 0).none { it.id == store })
        assertTrue(PublicPlaceGeofences.forArrival(context, dao, lone).none { it.id == store })
        dwell(store, lone)
        assertEquals(1, dao.listAllPlacesForBackup().size)
        assertTrue(dao.listPlaces().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun demotionWithdrawsAutomaticNotificationWithoutAlteringVisit() = runBlocking {
        dwell(store, lone)
        val place = dao.listPlaces().single()
        val events = dao.listEvents()
        assertTrue(manager.activeNotifications.any { it.tag == "places:geofence:visit" })
        repo.changeCollection(place.uuid, PlaceCollection.HISTORICAL)
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:visit" })
        dwell(place.uuid, lone.copy(capturedAt = now + 1000))
        assertEquals(events, dao.listEvents())
    }

    @Test fun archivedOrDisabledPersonalCopyCannotBeRediscovered() = runBlocking {
        val old = PlaceEntity(nickname = "Netto", lat = lone.latitude, lon = lone.longitude)
        dao.upsertPlace(old)
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = old.uuid, enabled = false))
        dwell(store, lone)
        assertEquals(1, dao.listPlaces().size)
        dao.setPlaceArchived(old.uuid, true, now)
        dwell(store, lone.copy(capturedAt = now + 30_000))
        assertTrue(dao.listPlaces().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun oneFenceFindsAllPublicAndSavedOverlapsAndPersistsOnlyExplicitSelection() = runBlocking {
        val existing = PlaceEntity(nickname = "Personal", lat = crowded.latitude, lon = crowded.longitude)
        dao.upsertPlace(existing)
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = existing.uuid))
        dwell(central, crowded)
        val choice = question()
        val all = choice.candidates(context, now + 500)
        assertTrue(all.size > 2)
        assertTrue(all.any { it.uuid == existing.uuid })
        assertTrue(all.any { it.uuid == central })
        assertEquals(choice.ids, all.map { it.uuid })
        assertTrue(dao.listEvents().isEmpty())
        assertEquals(1, dao.listPlaces().size)
        assertEquals(GeofenceChoice.Result.STALE, choice.choose(context, store, now + 600))
        assertEquals(GeofenceChoice.Result.STALE, choice.copy(profile = "different").choose(context, central, now + 700))
        assertEquals(GeofenceChoice.Result.CHOSEN, choice.choose(context, central, now + 1_000))
        assertEquals(GeofenceChoice.Result.STALE, choice.choose(context, existing.uuid, now + 2_000))
        assertEquals(2, dao.listPlaces().size)
        val selected = dao.listEvents().single()
        assertEquals("Netto", dao.getPlace(selected.placeId)?.nickname)
        assertEquals(now, selected.timestamp)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun savedPlaceWithHistoryWinsOverUnvisitedCatalogEntriesWithoutPromotingThem() = runBlocking {
        val existing = PlaceEntity(nickname = "Known", lat = crowded.latitude, lon = crowded.longitude)
        dao.upsertPlace(existing)
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = existing.uuid))
        repo.recordManualVisit(existing.uuid, now - 300_000L, now - 200_000L)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(central, existing.uuid),
            PlaceGeofenceTransition.DWELL, now, crowded)
        assertEquals(existing.uuid, repo.activeVisitEvent()?.placeId)
        assertEquals(AUTOMATIC_VISIT_SOURCE, repo.activeVisitEvent()?.source)
        assertEquals(1, dao.listPlaces().size)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun noMatchDeclinesTheGroupAndAddSavesOneNewPlaceAndVisitAtomically() = runBlocking {
        dwell(central, crowded)
        val choice = question()
        assertEquals(GeofenceChoice.Result.NONE, choice.choose(context, null, now + 1_000))
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue(dao.listPlaces().isEmpty())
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
        assertTrue(dao.listPlaces().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(repo.listPlaceTags().isEmpty())
        assertNotNull(dao.pendingGeofencePrompt())
        sql.execSQL("DROP TRIGGER reject_added_visit")
        val id = add.saveAndCheckIn(context, draft, now + 912_000)
        assertEquals(id, dao.listPlaces().single().uuid)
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

    @Test fun radiusUsesMappedSizeAndRejectsAStoreOutsideTheParkCircle() = runBlocking {
        val park = requireNotNull(PublicPlaceCatalog.get(context).find("osm:w218537939"))
        assertEquals("Fælledparken", park.name)
        assertTrue(park.radiusM > 600)
        val here = LocationSample(park.latitude, park.longitude, 4.0, now)
        val street = here.copy(longitude = here.longitude + 500.0 / 62_660.0)
        val circle = PublicPlaceGeofences.asCandidate(park)
        assertTrue(GeofenceLearning.confident(circle, street))
        assertTrue(PublicPlaceGeofences.forArrival(context, dao, here).any { it.id == park.id })
        assertTrue(PublicPlaceGeofences.forArrival(context, dao, street).none { it.id == park.id })
        dwell(park.id, street)
        assertTrue(dao.listEvents().isEmpty())
        val id = repo.savePlace(com.gernalix.luoghi.capsules.places.PlaceMutation(
            null, park.title, null, park.latitude, park.longitude, null, null, publicPlaceId = park.id))
        val saved = requireNotNull(dao.getPlace(id))
        assertEquals(park.radiusM.toDouble(), saved.radiusM)
        assertEquals(listOf(saved), repo.insideMappedPlaces(listOf(saved), here))
        assertTrue(repo.insideMappedPlaces(listOf(saved), street).isEmpty())
        dwell(id, street.copy(capturedAt = now + 500L))
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun importedRadiiAreAdaptedOnceAndExplicitChoicesWinIncludingLegacyDefault() = runBlocking {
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
        dwell(central, crowded)
        val offer = question()
        assertEquals(GeofenceChoice.Result.STALE, offer.choose(context, central, now + PROMPT_LIFETIME_MS))
        GeofencePreferences(context).setRecognizePublicPlaces(false)
        assertEquals(GeofenceChoice.Result.STALE, offer.choose(context, central, now + 1_000))
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(dao.listPlaces().isEmpty())
    }
}
