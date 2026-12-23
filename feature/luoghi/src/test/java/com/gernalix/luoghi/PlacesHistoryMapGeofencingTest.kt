package com.gernalix.luoghi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import com.gernalix.luoghi.capsules.checkin.CheckInCapsule
import com.gernalix.luoghi.capsules.checkin.CheckInMatchDecision
import com.gernalix.luoghi.capsules.checkin.CheckInAttemptOutcomes
import com.gernalix.luoghi.capsules.checkin.CheckInPolicy
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.checkin.HistoryValidationError
import com.gernalix.luoghi.capsules.checkin.PlaceEventTypes
import com.gernalix.luoghi.capsules.checkin.WhereWasIQuery
import com.gernalix.luoghi.capsules.checkin.WhereWasIResult
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceAction
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceTransition
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.PlaceListLocation
import com.gernalix.luoghi.capsules.places.PlaceListUiMapper
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.capsules.places.PlaceSortCriterion
import com.gernalix.luoghi.capsules.places.PlaceSortDirection
import com.gernalix.luoghi.capsules.places.PlaceSortState
import com.gernalix.luoghi.capsules.visits.VisitMapper
import com.gernalix.luoghi.data.CheckInAttemptCandidateEntity
import com.gernalix.luoghi.data.CheckInAttemptDiagnostic
import com.gernalix.luoghi.data.CheckInAttemptWithPlaceName
import com.gernalix.luoghi.data.PlaceDeleteResult
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.luoghi.ui.home.diagnosticReport
import com.gernalix.luoghi.ui.home.filteredDiagnosticAttempts
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlacesHistoryMapGeofencingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic_visits", false).commit()
    }

    @After
    fun tearDown() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
    }

    @Test
    fun overlappingNearbyPlacesAlwaysRequireExplicitSelection() {
        val near = place("near", "Near", 0.0, 0.0, radiusM = 2_000.0)
        val far = place("far", "Far", 0.0, 0.015, radiusM = 2_000.0)
        val decision = CheckInPolicy.choosePlace(
            places = listOf(near, far),
            location = LocationSample(0.0, 0.0, accuracyM = 4.0),
        )
        assertTrue(decision is CheckInMatchDecision.Ambiguous)
        assertEquals(listOf("near", "far"), (decision as CheckInMatchDecision.Ambiguous).candidates.map { it.place.uuid })
    }

    @Test
    fun whereWasIHandlesInsideBoundariesBetweenAndMissingSides() {
        val home = place("home", "Home")
        val office = place("office", "Office")
        val visits = VisitMapper.map(
            events = listOf(
                event("home", PlaceEventTypes.CHECK_IN, 1_000L, "a"),
                event("home", PlaceEventTypes.CHECK_OUT, 2_000L, "a"),
                event("office", PlaceEventTypes.CHECK_IN, 4_000L, "b"),
                event("office", PlaceEventTypes.CHECK_OUT, 5_000L, "b"),
            ),
            places = listOf(home, office),
            nowMs = 6_000L,
        )

        assertTrue(WhereWasIQuery.at(visits, listOf(home, office), 1_500L) is WhereWasIResult.Inside)
        assertTrue(WhereWasIQuery.at(visits, listOf(home, office), 1_000L) is WhereWasIResult.Inside)
        assertTrue(WhereWasIQuery.at(visits, listOf(home, office), 2_000L) is WhereWasIResult.Inside)
        assertTrue(WhereWasIQuery.at(visits, listOf(home, office), 3_000L) is WhereWasIResult.Between)
        assertTrue(WhereWasIQuery.at(visits, listOf(home, office), 6_000L) is WhereWasIResult.OnlyPrevious)
        assertTrue(WhereWasIQuery.at(visits, listOf(home, office), 500L) is WhereWasIResult.OnlyNext)
        assertTrue(WhereWasIQuery.at(emptyList(), listOf(home, office), 3_000L) is WhereWasIResult.NoData)
    }

    @Test
    fun checkInDoesNotHideOverlappingPlacesBeyondTheFirstFive() {
        val places = (1..8).map { place("place-$it", "Place $it", 0.0, 0.0) }
        val decision = CheckInPolicy.choosePlace(places, LocationSample(0.0, 0.0, accuracyM = 0.0))
        assertEquals(8, (decision as CheckInMatchDecision.Ambiguous).candidates.size)
    }

    @Test
    fun whereWasIDoesNotTreatAnOldUnclosedVisitAsPermanentOrPredictFuture() {
        val places = listOf(place("home", "Home"), place("office", "Office"))
        val visits = VisitMapper.map(listOf(
            event("home", PlaceEventTypes.CHECK_IN, 1_000L, "old"),
            event("office", PlaceEventTypes.CHECK_IN, 3_000L, "current"),
        ), places, 5_000L)
        val current = WhereWasIQuery.at(visits, places, 4_000L) as WhereWasIResult.Inside
        assertEquals("office", current.place.uuid)
        assertTrue(WhereWasIQuery.at(visits, places, 6_000L) !is WhereWasIResult.Inside)
        assertTrue(WhereWasIQuery.at(visits, places, 6_000L, observedAtMs = 6_500L) is WhereWasIResult.Inside)
        assertTrue(WhereWasIQuery.at(visits, places, 7_000L, observedAtMs = 6_500L) !is WhereWasIResult.Inside)
    }

    @Test
    fun whereWasIReportsConflictingRecordedLocationsInsteadOfChoosingOne() {
        val places = listOf(place("home", "Home"), place("office", "Office"))
        val visits = VisitMapper.map(listOf(
            event("home", PlaceEventTypes.CHECK_IN, 1_000L, "a"),
            event("home", PlaceEventTypes.CHECK_OUT, 4_000L, "a"),
            event("office", PlaceEventTypes.CHECK_IN, 2_000L, "b"),
            event("office", PlaceEventTypes.CHECK_OUT, 5_000L, "b"),
        ), places, 6_000L)
        val result = WhereWasIQuery.at(visits, places, 3_000L) as WhereWasIResult.Overlapping
        assertEquals(setOf("home", "office"), result.places.map { it.uuid }.toSet())
    }

    @Test
    fun sortKeepsUnknownDistanceAndNeverVisitedAfterKnownValuesInBothDirections() {
        val near = place("near", "Near", 0.0, 0.0)
        val far = place("far", "Far", 0.0, 0.02)
        val unknown = place("unknown", "Unknown", lat = null, lon = null)
        val visits = VisitMapper.map(
            events = listOf(
                event("near", PlaceEventTypes.CHECK_IN, 1_000L, "a"),
                event("near", PlaceEventTypes.CHECK_OUT, 2_000L, "a"),
                event("far", PlaceEventTypes.CHECK_IN, 3_000L, "b"),
                event("far", PlaceEventTypes.CHECK_OUT, 7_000L, "b"),
            ),
            places = listOf(near, far, unknown),
            nowMs = 8_000L,
        )

        val byDistanceAsc = PlaceListUiMapper.map(
            places = listOf(unknown, far, near),
            stats = emptyList(),
            visits = visits,
            sort = PlaceSortState(PlaceSortCriterion.DISTANCE, PlaceSortDirection.ASC),
            currentLocation = PlaceListLocation(0.0, 0.0),
        )
        assertEquals(listOf("near", "far", "unknown"), byDistanceAsc.map { it.place.uuid })

        val byLastVisitAsc = PlaceListUiMapper.map(
            places = listOf(unknown, far, near),
            stats = emptyList(),
            visits = visits,
            sort = PlaceSortState(PlaceSortCriterion.LAST_VISIT, PlaceSortDirection.ASC),
        )
        assertEquals(listOf("near", "far", "unknown"), byLastVisitAsc.map { it.place.uuid })
    }

    @Test
    fun allFourSortCriteriaChangeOrderAndReverseKnownValues() {
        val a = place("a", "Alpha", 0.0, 0.0)
        val b = place("b", "Beta", 0.0, 0.01)
        val c = place("c", "Gamma", null, null)
        val places = listOf(c, b, a)
        val visits = VisitMapper.map(listOf(
            event("a", PlaceEventTypes.CHECK_IN, 1_000L, "a1"), event("a", PlaceEventTypes.CHECK_OUT, 2_000L, "a1"),
            event("a", PlaceEventTypes.CHECK_IN, 4_000L, "a2"), event("a", PlaceEventTypes.CHECK_OUT, 5_000L, "a2"),
            event("b", PlaceEventTypes.CHECK_IN, 6_000L, "b1"), event("b", PlaceEventTypes.CHECK_OUT, 9_000L, "b1"),
        ), places, 10_000L)
        val stats = listOf(a to 2_000L, b to 3_000L, c to 0L).map { (place, time) ->
            com.gernalix.luoghi.capsules.stats.PlaceStatsUi(place, time, null, null)
        }
        val expected = mapOf(
            PlaceSortCriterion.DISTANCE to (listOf("a", "b", "c") to listOf("b", "a", "c")),
            PlaceSortCriterion.LAST_VISIT to (listOf("a", "b", "c") to listOf("b", "a", "c")),
            PlaceSortCriterion.TOTAL_TIME to (listOf("c", "a", "b") to listOf("b", "a", "c")),
            PlaceSortCriterion.VISIT_COUNT to (listOf("c", "b", "a") to listOf("a", "b", "c")),
        )
        expected.forEach { (criterion, orders) ->
            listOf(PlaceSortDirection.ASC to orders.first, PlaceSortDirection.DESC to orders.second).forEach { (direction, order) ->
                assertEquals("$criterion $direction", order, PlaceListUiMapper.map(places, stats, visits,
                    PlaceSortState(criterion, direction), PlaceListLocation(0.0, 0.0)).map { it.place.uuid })
            }
        }
    }

    @Test
    fun legacyNotifyAndAutomaticConfigsBothRequireConfirmation() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        dao.upsertPlace(place("home", "Home", 45.0, 9.0))
        dao.upsertGeofenceConfig(
            PlaceGeofenceConfigEntity(
                placeUuid = "home",
                enabled = true,
                enterEnabled = true,
                exitEnabled = true,
                enterAction = PlaceGeofenceAction.NOTIFY.name,
                exitAction = PlaceGeofenceAction.NOTIFY.name,
            )
        )
        assertEquals(
            PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, "home", PlaceGeofenceTransition.ENTER, 10_000L),
        )
        assertEquals(0, dao.listEvents().size)

        dao.upsertGeofenceConfig(
            PlaceGeofenceConfigEntity(
                placeUuid = "home",
                enabled = true,
                enterEnabled = true,
                exitEnabled = true,
                enterAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
                exitAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
            )
        )
        assertEquals(
            PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, "home", PlaceGeofenceTransition.ENTER, 200_000L),
        )
        assertEquals(
            PlaceGeofenceResult.DuplicateTransition,
            PlaceGeofenceReceiver.handleTransition(context, "home", PlaceGeofenceTransition.ENTER, 201_000L),
        )
        assertEquals(
            PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, "home", PlaceGeofenceTransition.EXIT, 500_000L),
        )
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test
    fun existingVisitSuppressesProposalsForAnotherPlace() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        dao.upsertPlace(place("home", "Home", 45.0, 9.0))
        dao.upsertPlace(place("office", "Office", 45.1, 9.1))
        dao.upsertGeofenceConfig(
            PlaceGeofenceConfigEntity(
                placeUuid = "office",
                enabled = true,
                enterEnabled = true,
                exitEnabled = true,
                enterAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
                exitAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
            )
        )
        dao.insertEvent(event("home", PlaceEventTypes.CHECK_IN, 100_000L, "home-session"))

        assertEquals(
            PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, "office", PlaceGeofenceTransition.DWELL, 200_000L),
        )
        assertEquals(listOf("home"), dao.listEvents().map { it.placeId })
    }

    @Test
    fun unrelatedHistoricalOverlapDoesNotPoisonIndependentMutations() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val repository = com.gernalix.luoghi.data.PlaceRepository(context)
        dao.upsertPlace(place("legacy-a", "Legacy A"))
        dao.upsertPlace(place("legacy-b", "Legacy B"))
        dao.upsertPlace(place("candidate", "Candidate"))
        dao.upsertPlace(place("active", "Active"))
        dao.upsertPlace(place("edit", "Edit"))
        dao.upsertPlace(place("geofence", "Geofence", 45.0, 9.0))
        seedVisit(dao, "legacy-a", 1_000L, 5_000L, "legacy-a-session")
        seedVisit(dao, "legacy-b", 3_000L, 7_000L, "legacy-b-session")
        seedVisit(dao, "edit", 20_000L, 22_000L, "edit-session")
        val unrelatedBefore = legacyEvents(dao)

        assertEquals(
            HistoryMutationResult.Success,
            repository.recordManualVisit("candidate", 10_000L, 12_000L, source = "QA"),
        )

        assertEquals(
            HistoryMutationResult.Success,
            repository.recordManualCheckIn("active", 30_000L, source = "QA"),
        )
        assertEquals(
            HistoryMutationResult.Success,
            repository.closeCanonicalVisit("active", 32_000L, source = "QA"),
        )

        val editCheckOut = dao.eventsForSession("edit-session").first { it.eventType == PlaceEventTypes.CHECK_OUT }
        assertEquals(
            HistoryMutationResult.Success,
            repository.editHistoryEvent(editCheckOut.id, 23_000L, notes = null, source = "QA"),
        )

        assertEquals(
            HistoryMutationResult.Failure(HistoryValidationError.OVERLAP),
            repository.recordManualVisit("candidate", 11_000L, 13_000L, source = "QA"),
        )
        assertEquals(
            HistoryMutationResult.Failure(HistoryValidationError.OVERLAP),
            repository.editHistoryEvent(editCheckOut.id, 31_000L, notes = null, source = "QA"),
        )
        assertEquals(unrelatedBefore, legacyEvents(dao))

        val legacyBCheckOut = dao.eventsForSession("legacy-b-session").first { it.eventType == PlaceEventTypes.CHECK_OUT }
        assertEquals(
            HistoryMutationResult.Success,
            repository.editHistoryEvent(legacyBCheckOut.id, 6_000L, notes = null, source = "QA"),
        )
    }

    @Test
    fun confirmedGeofenceMutationsAllowUnrelatedHistoricalOverlapButRejectIntroducedOverlap() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        dao.upsertPlace(place("legacy-a", "Legacy A"))
        dao.upsertPlace(place("legacy-b", "Legacy B"))
        dao.upsertPlace(place("conflict", "Conflict"))
        dao.upsertPlace(place("geofence", "Geofence", 45.0, 9.0))
        seedVisit(dao, "legacy-a", 1_000L, 5_000L, "legacy-a-session")
        seedVisit(dao, "legacy-b", 3_000L, 7_000L, "legacy-b-session")
        dao.upsertGeofenceConfig(
            PlaceGeofenceConfigEntity(
                placeUuid = "geofence",
                enabled = true,
                enterEnabled = true,
                exitEnabled = true,
                enterAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
                exitAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
            )
        )

        assertEquals(
            HistoryMutationResult.Success,
            PlaceRepository(context).recordGeofenceVisit("geofence", PlaceGeofenceTransition.DWELL, 10_000L),
        )
        assertEquals(
            HistoryMutationResult.Success,
            PlaceRepository(context).recordGeofenceVisit("geofence", PlaceGeofenceTransition.EXIT, 12_000L),
        )
        seedVisit(dao, "conflict", 200_000L, 300_000L, "conflict-session")
        assertEquals(
            HistoryMutationResult.Failure(HistoryValidationError.OVERLAP),
            PlaceRepository(context).recordGeofenceVisit("geofence", PlaceGeofenceTransition.DWELL, 220_000L),
        )
    }

    @Test
    fun confirmedExitCanShortenAnAlreadyOverlappingImportedVisit() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        dao.upsertPlace(place("imported", "Imported"))
        dao.upsertPlace(place("geofence", "Geofence", 45.0, 9.0))
        seedVisit(dao, "imported", 3_000L, 12_000L, "imported-session")
        val imported = dao.eventsForSession("imported-session")
        dao.insertEvent(event("geofence", PlaceEventTypes.CHECK_IN, 5_000L, "active-session"))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(
            placeUuid = "geofence", enabled = true, exitEnabled = true,
            exitAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
        ))

        assertEquals(
            HistoryMutationResult.Success,
            PlaceRepository(context).recordGeofenceVisit("geofence", PlaceGeofenceTransition.EXIT, 8_000L),
        )
        assertEquals(listOf(5_000L, 8_000L), dao.eventsForSession("active-session").map { it.timestamp })
        assertEquals(imported, dao.eventsForSession("imported-session"))
    }

    @Test
    fun checkoutCanReduceTheNumberOfOpenImportedVisits() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        val repository = PlaceRepository(context)
        for (index in 1..3) {
            val placeId = "place-$index"
            dao.upsertPlace(place(placeId, placeId))
            dao.insertEvent(event(placeId, PlaceEventTypes.CHECK_IN, index * 1_000L, "open-$index"))
        }

        assertEquals(HistoryMutationResult.Success, repository.closeCanonicalVisit("place-3", 4_000L))
        assertEquals(listOf(3_000L, 4_000L), dao.eventsForSession("open-3").map { it.timestamp })
        assertEquals("open-2", repository.activeVisitEvent()?.sessionUuid)
        assertEquals(1, dao.eventsForSession("open-1").size)
        assertEquals(1, dao.eventsForSession("open-2").size)
    }

    @Test
    fun closingAnUnkeyedVisitAllowsTheNextCheckIn() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        val repository = PlaceRepository(context)
        dao.upsertPlace(place("home", "Home"))
        dao.insertEvent(event("home", PlaceEventTypes.CHECK_IN, 1_000L, ""))

        assertEquals(HistoryMutationResult.Success, repository.closeCanonicalVisit("home", 2_000L))
        val closed = dao.eventsForSession("")
        assertEquals(listOf(1_000L, 2_000L), closed.map { it.timestamp })
        assertEquals(HistoryMutationResult.Success, repository.recordManualCheckIn("home", 3_000L))
        assertEquals(3_000L, repository.activeVisitEvent()?.timestamp)
        assertEquals(closed, dao.eventsForSession(""))
    }

    @Test
    fun checkoutCannotExtendAnOpenVisitIntoAnotherSession() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        val repository = PlaceRepository(context)
        val now = System.currentTimeMillis()
        dao.upsertPlace(place("active", "Active"))
        dao.upsertPlace(place("future", "Future"))
        dao.insertEvent(event("active", PlaceEventTypes.CHECK_IN, now - 5_000L, "active-session"))
        seedVisit(dao, "future", now + 60_000L, now + 180_000L, "future-session")
        val before = dao.listEvents()

        assertEquals(
            HistoryMutationResult.Failure(HistoryValidationError.OVERLAP),
            repository.closeCanonicalVisit("active", now + 120_000L),
        )
        assertEquals(before, dao.listEvents())
        assertEquals(HistoryMutationResult.Success, repository.closeCanonicalVisit("active", now))
    }

    @Test
    fun editingAnUnkeyedCheckoutPreservesItsPair() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        val repository = PlaceRepository(context)
        dao.upsertPlace(place("home", "Home"))
        seedVisit(dao, "home", 1_000L, 2_000L, "")
        val original = dao.eventsForSession("")
        val checkOut = original.last()

        assertEquals(
            HistoryMutationResult.Failure(HistoryValidationError.CHECKOUT_BEFORE_CHECKIN),
            repository.editHistoryEvent(checkOut.id, 500L, notes = null),
        )
        assertEquals(original, dao.eventsForSession(""))
        assertEquals(HistoryMutationResult.Success, repository.editHistoryEvent(checkOut.id, 2_500L, notes = null))
        assertEquals(listOf(1_000L, 2_500L), dao.eventsForSession("").map { it.timestamp })
    }

    @Test
    fun unkeyedCheckoutAtAnExistingTimestampUsesInsertOrder() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        val repository = PlaceRepository(context)
        for (placeId in listOf("home", "duplicate", "later")) {
            dao.upsertPlace(place(placeId, placeId))
        }
        dao.insertEvent(event("home", PlaceEventTypes.CHECK_IN, 1_000L, ""))
        dao.insertEvent(event("duplicate", PlaceEventTypes.CHECK_IN, 2_000L, ""))
        seedVisit(dao, "later", 3_000L, 4_000L, "later-session")

        assertEquals(HistoryMutationResult.Success, repository.closeCanonicalVisit("home", 2_000L))
        assertEquals(null, repository.activeVisitEvent())
        val rows = dao.eventsForSession("")
        assertEquals(listOf(1_000L, 2_000L, 2_000L), rows.map { it.timestamp })
        assertEquals(PlaceEventTypes.CHECK_OUT, rows.last().eventType)
        assertEquals("home", rows.last().placeId)
    }

    @Test
    fun geofenceReconcileReturnsPermissionMissingWhenBackgroundLocationIsUnavailable() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        dao.upsertPlace(place("home", "Home", 45.0, 9.0))
        dao.upsertGeofenceConfig(
            PlaceGeofenceConfigEntity(
                placeUuid = "home",
                enabled = true,
                enterEnabled = true,
                exitEnabled = true,
                enterAction = PlaceGeofenceAction.NOTIFY.name,
                exitAction = PlaceGeofenceAction.NOTIFY.name,
            )
        )

        assertEquals(
            PlaceGeofenceResult.PermissionMissing,
            PlaceGeofenceRegistrar(context, dao).reconcile(),
        )
    }

    @Test
    @Config(instrumentedPackages = ["com.gernalix.luoghi.capsules.geometadata"])
    fun aNewPlaceAndItsCheckInCommitTogether() = runBlocking {
        // The check-in must still succeed if reverse-geocoding work cannot be scheduled.
        assertFalse(WorkManager.isInitialized())
        val database = PersonalHubDatabase.get(context)
        val dao = database.placeDao()
        val repository = PlaceRepository(context, database)
        val checkIns = CheckInCapsule(repository)
        val attempt = checkIns.beginAttempt()
        val location = LocationSample(55.67, 12.56, accuracyM = 4.0)
        val draft = PlaceMutation(
            uuid = null,
            nickname = "New location fixture",
            address = null,
            lat = null,
            lon = null,
            radiusM = null,
            notes = null,
            photoUri = "content://fixture/place-photo",
            tagNames = setOf("Fixture tag"),
        )
        val sqlite = database.openHelper.writableDatabase
        sqlite.execSQL(
            """
            CREATE TRIGGER reject_fixture_check_in BEFORE INSERT ON place_events
            BEGIN SELECT RAISE(ABORT, 'Fixture check-in rejected'); END
            """.trimIndent(),
        )
        val failure = runCatching { checkIns.checkInNewPlace(draft, location, attempt.id) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("Fixture check-in rejected"))
        assertTrue(dao.listPlaces().isEmpty())
        assertTrue(repository.listPlaceTags().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(dao.listHistoryAuditLogForBackup().isEmpty())
        assertEquals(attempt, dao.checkInAttempt(attempt.id))

        sqlite.execSQL("DROP TRIGGER reject_fixture_check_in")
        val id = checkIns.checkInNewPlace(draft, location, attempt.id)
        val place = dao.listPlaces().single()
        val event = dao.listEvents().single()
        assertEquals(id, place.uuid)
        assertEquals(draft.photoUri, place.photoUri)
        assertEquals(setOf("Fixture tag", "new location fixture"), repository.tagsForPlace(id).map { it.name }.toSet())
        assertEquals(location.latitude, place.lat)
        assertEquals(location.longitude, place.lon)
        assertEquals(CheckInPolicy.DEFAULT_RADIUS_M, place.radiusM)
        assertEquals(id, event.placeId)
        assertEquals(PlaceEventTypes.CHECK_IN, event.eventType)
        assertEquals(location.accuracyM, event.accuracyM)
        assertEquals(event.timestamp, place.firstCheckInAtPlace)
        assertEquals(event.eventUuid, dao.listHistoryAuditLogForBackup().single().entityId)
        val finished = requireNotNull(dao.checkInAttempt(attempt.id))
        assertEquals(CheckInAttemptOutcomes.SUCCESS, finished.outcome)
        assertEquals(id, finished.selectedPlaceId)
    }

    @Test
    fun checkInAttemptJournalRecordsCandidatesAndDoesNotCreateVisitForFailure() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val repository = com.gernalix.luoghi.data.PlaceRepository(context)
        dao.upsertPlace(place("near", "Near", 0.0, 0.0, radiusM = 100.0))
        dao.upsertPlace(place("far", "Far", 0.0, 0.00005, radiusM = 100.0))

        val attempt = repository.beginCheckInAttempt()
        val attemptLocation = LocationSample(0.0, 0.0, accuracyM = 4.0)
        val candidates = CheckInPolicy.choosePlace(
            dao.listPlaces(),
            attemptLocation,
        ) as CheckInMatchDecision.Ambiguous
        repository.updateCheckInAttemptLocation(attempt.id, attemptLocation)
        repository.replaceCheckInAttemptCandidates(
            attempt.id,
            candidates.candidates.mapIndexed { index, candidate ->
                CheckInAttemptCandidateEntity(
                    attemptId = attempt.id,
                    placeId = candidate.place.uuid,
                    placeNameSnapshot = candidate.place.nickname,
                    distanceM = candidate.distanceM,
                    thresholdM = CheckInPolicy.matchThresholdM(candidate.place, attemptLocation),
                    rank = index + 1,
                    result = "AMBIGUOUS",
                )
            },
        )
        repository.finishCheckInAttempt(
            attempt.id,
            CheckInAttemptOutcomes.AMBIGUOUS,
            stage = "AMBIGUOUS",
            errorCode = "AMBIGUOUS_MATCH",
            errorMessage = "Multiple places matched",
        )

        assertEquals(1, dao.countCheckInAttemptsByOutcome(CheckInAttemptOutcomes.AMBIGUOUS))
        assertEquals(2, dao.countCheckInAttemptCandidates(attempt.id))
        val savedCandidates = dao.checkInAttemptCandidates(attempt.id)
        assertEquals(listOf("Near", "Far"), savedCandidates.map { it.placeNameSnapshot })
        val diagnostic = CheckInAttemptDiagnostic(
            attempt = CheckInAttemptWithPlaceName(
                id = attempt.id,
                startedAt = attempt.startedAt,
                finishedAt = attempt.finishedAt,
                source = attempt.source,
                stage = "AMBIGUOUS",
                outcome = CheckInAttemptOutcomes.AMBIGUOUS,
                lat = 0.0,
                lon = 0.0,
                accuracyM = 4.0,
                selectedPlaceId = null,
                matchedPlaceId = null,
                placeName = null,
                errorCode = "AMBIGUOUS_MATCH",
                errorMessage = "Multiple places matched",
            ),
            candidates = savedCandidates,
        )
        assertEquals(listOf(diagnostic), filteredDiagnosticAttempts(listOf(diagnostic), "ambiguous", "far"))
        val report = diagnosticReport(diagnostic)
        assertTrue(report.contains("Far distanceM="))
        assertTrue(report.contains("thresholdM=104.0"))
        assertTrue(report.contains("rank=2"))
        assertTrue(report.contains("result=AMBIGUOUS"))
        assertEquals(PlaceDeleteResult.Deleted, repository.deletePlace("far"))
        val afterDelete = dao.checkInAttemptCandidates(attempt.id)
        assertEquals(2, afterDelete.size)
        assertEquals("Far", afterDelete.first { it.placeId == "far" }.placeNameSnapshot)
        assertEquals(0, dao.listEvents().size)
    }

    @Test
    fun checkInAttemptJournalRecordsSuccessAlongsideRealVisit() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val repository = com.gernalix.luoghi.data.PlaceRepository(context)
        dao.upsertPlace(place("home", "Home", 0.0, 0.0))

        val attempt = repository.beginCheckInAttempt()
        val location = LocationSample(0.0, 0.0, accuracyM = 3.0)
        repository.updateCheckInAttemptLocation(attempt.id, location)
        assertEquals(HistoryMutationResult.Success, repository.recordManualCheckIn("home", location = location))
        repository.finishCheckInAttempt(
            attempt.id,
            CheckInAttemptOutcomes.SUCCESS,
            stage = "MATCHED_CHECKED_IN",
            selectedPlaceId = "home",
            matchedPlaceId = "home",
        )

        assertEquals(1, dao.countCheckInAttemptsByOutcome(CheckInAttemptOutcomes.SUCCESS))
        assertEquals(listOf(PlaceEventTypes.CHECK_IN), dao.listEvents().map { it.eventType })
    }

    @Test
    fun checkInAttemptRecoveryMarksOnlyInProgressRowsOnce() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val repository = com.gernalix.luoghi.data.PlaceRepository(context)
        val pending = repository.beginCheckInAttempt()
        repository.markCheckInAttemptStage(
            pending.id,
            stage = "NO_MATCH_FORM_OPEN",
            errorCode = "NO_MATCH",
            errorMessage = "No saved place matched",
        )

        assertEquals(1, repository.recoverInterruptedCheckInAttempts())
        assertEquals(0, repository.recoverInterruptedCheckInAttempts())
        assertEquals(1, dao.countCheckInAttemptsByOutcome(CheckInAttemptOutcomes.INTERRUPTED))
        val recovered = requireNotNull(dao.checkInAttempt(pending.id))
        assertEquals("NO_MATCH_INTERRUPTED", recovered.stage)
        assertEquals("NO_MATCH", recovered.errorCode)
        assertEquals(0, dao.listEvents().size)
    }

    private fun place(
        uuid: String,
        nickname: String,
        lat: Double? = 0.0,
        lon: Double? = 0.0,
        radiusM: Double? = 75.0,
    ) = PlaceEntity(uuid = uuid, nickname = nickname, lat = lat, lon = lon, radiusM = radiusM)

    private fun event(placeId: String, eventType: String, timestamp: Long, sessionUuid: String) =
        PlaceEventEntity(placeId = placeId, eventType = eventType, timestamp = timestamp, sessionUuid = sessionUuid)

    private suspend fun seedVisit(
        dao: com.gernalix.luoghi.data.PlaceDao,
        placeId: String,
        checkInAt: Long,
        checkOutAt: Long,
        sessionUuid: String,
    ) {
        dao.insertEvent(event(placeId, PlaceEventTypes.CHECK_IN, checkInAt, sessionUuid))
        dao.insertEvent(event(placeId, PlaceEventTypes.CHECK_OUT, checkOutAt, sessionUuid))
    }

    private suspend fun legacyEvents(
        dao: com.gernalix.luoghi.data.PlaceDao,
    ): Map<String, List<PlaceEventEntity>> =
        listOf("legacy-a-session", "legacy-b-session").associateWith { sessionUuid ->
            dao.eventsForSession(sessionUuid).map { it.copy(id = 0) }
        }
}
