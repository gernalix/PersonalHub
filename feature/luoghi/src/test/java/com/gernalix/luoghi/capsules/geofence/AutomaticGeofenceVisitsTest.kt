package com.gernalix.luoghi.capsules.geofence

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
class AutomaticGeofenceVisitsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val db get() = PersonalHubDatabase.get(context)
    private val dao get() = db.placeDao()
    private val repo get() = PlaceRepository(context)
    private val center = LocationSample(55.67, 12.56, 5.0)
    private val outside = LocationSample(55.68, 12.56, 5.0)
    private val profile get() = DatabaseProfiles.activeProfileId(context)
    private val start = System.currentTimeMillis() - 4 * 60 * 60_000L

    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
    }
    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        manager.cancelAll()
    }

    private suspend fun place(id: String, lat: Double = center.latitude, radius: Double = 100.0) {
        dao.upsertPlace(PlaceEntity(uuid = id, nickname = id, lat = lat, lon = center.longitude, radiusM = radius))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = id))
    }
    private suspend fun signal(ids: List<String>, type: PlaceGeofenceTransition, at: Long, sample: LocationSample) =
        PlaceGeofenceReceiver.handleTransitions(context, ids, type, at, sample.copy(capturedAt = at))
    private fun autoNotice() = manager.activeNotifications.single { it.tag == "places:geofence:visit" }.notification
    private fun undoIntent(): Intent = shadowOf(autoNotice().actions.single().actionIntent).savedIntent
    private fun question(): GeofenceChoice {
        val notice = manager.activeNotifications.single { it.tag == "places:geofence:question" }.notification
        assertEquals("Are you at one of these places?", notice.extras.getCharSequence("android.title").toString())
        assertTrue(notice.actions.isNullOrEmpty())
        return requireNotNull(GeofenceChoice.read(shadowOf(notice.contentIntent).savedIntent))
    }
    private fun notificationRows() = GeofenceDiagnosticJournal.page(context, profile, "notification",
        0L, Long.MAX_VALUE, null, null, 50).getJSONArray("rows")
    private fun statusFor(eventUuid: String): String {
        val rows = notificationRows()
        return (0 until rows.length()).map { rows.getJSONObject(it) }
            .single { it.getString("prompt_key") == PlaceGeofenceNotifier.automaticKey(eventUuid) }.getString("status")
    }

    @Test fun automaticArrivalExitAndUndoAreIdentityBoundAndReentryReleasesExitHold() = runBlocking {
        assertTrue(GeofencePreferences(context).automaticVisits)
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        val arrival = dao.listEvents().single()
        assertEquals("CHECK_IN", arrival.eventType)
        assertEquals(AUTOMATIC_VISIT_SOURCE, arrival.source)
        assertNull(dao.pendingGeofencePrompt())
        assertEquals("Undo", autoNotice().actions.single().title.toString())
        val oldArrivalUndo = undoIntent()
        assertEquals("RECORDED", statusFor(arrival.eventUuid))

        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 5_000, outside)
        val checkout = dao.listEvents().first()
        assertEquals("CHECK_OUT", checkout.eventType)
        assertEquals(arrival.sessionUuid, checkout.sessionUuid)
        assertNull(repo.activeVisitEvent())
        assertFalse(PlaceGeofenceReceiver.undoAutomatic(context, oldArrivalUndo, start + 6_000))
        assertEquals(2, dao.listEvents().size)
        assertEquals("CANCELLED", statusFor(arrival.eventUuid))

        val checkoutUndo = undoIntent()
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, checkoutUndo, start + 7_000))
        assertFalse(PlaceGeofenceReceiver.undoAutomatic(context, checkoutUndo, start + 7_001))
        assertEquals(arrival.eventUuid, repo.activeVisitEvent()?.eventUuid)
        assertEquals("UNDONE", statusFor(checkout.eventUuid))
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:visit" })

        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 15_000, outside)
        assertEquals(1, dao.listEvents().size)
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start + 30_000, center)
        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 50_000, outside)
        assertEquals(2, dao.listEvents().size)
        assertNull(repo.activeVisitEvent())
    }

    @Test fun automaticRegistrationRequestsAnInitialEntryAndDwell() = runBlocking {
        place("A")
        val request = requireNotNull(PlaceGeofenceRegistrar(context, dao).registration().request)
        assertEquals(com.google.android.gms.location.GeofencingRequest.INITIAL_TRIGGER_ENTER or
            com.google.android.gms.location.GeofencingRequest.INITIAL_TRIGGER_DWELL, request.initialTrigger)
    }

    private fun grantLocation() = shadowOf(context as Application).grantPermissions(
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    @Test fun nativeEntryNearTheEdgeCanStartVerificationButStillNeedsAClearSecondFix() = runBlocking {
        place("A", radius = 100.0)
        val edge = center.copy(latitude = center.latitude + 86.0 / 111_195, accuracyM = 27.0, capturedAt = start)
        val enter = signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, edge)
        val due = start + 5 * 60_000L
        var probes = 0
        PlaceGeofenceReceiver.scheduleArrivalVerification(context, profile, edge, start, enter) { ids, time ->
            assertEquals(listOf("A"), ids)
            assertEquals(due, time)
            probes++
        }
        assertEquals(1, probes)
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start,
            { edge.copy(capturedAt = due) }, { due })
        assertNull(repo.activeVisitEvent())
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start,
            { center.copy(capturedAt = due + 2_000) }, { due + 2_000 })
        assertEquals(AUTOMATIC_VISIT_SOURCE, repo.activeVisitEvent()?.source)
    }

    @Test fun outsideOrStaleNativeEntryDoesNotStartVerification() = runBlocking {
        place("A")
        val results = signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, outside)
        for ((fix, at) in listOf(outside to start, center to start + 120_001L,
            center.copy(accuracyM = null) to start, center.copy(accuracyM = 200.0) to start)) {
            PlaceGeofenceReceiver.scheduleArrivalVerification(context, profile, fix.copy(capturedAt = start),
                at, results) { _, _ -> error("Unreliable start") }
        }
        assertNull(repo.activeVisitEvent())
    }

    @Test fun aFreshCoverageFixWithoutEnterVerifiesTheMostVisitedPlaceOnceInTheBackground() = runBlocking {
        grantLocation()
        place("A", center.latitude + 17.0 / 111_195, 40.0)
        place("B", center.latitude + 13.0 / 111_195, 75.0)
        manualVisitsAt("A", 1)
        val at = start + 20 * 60_000L
        val due = at + 5 * 60_000L
        val ids = listOf("B", "A")
        val initial = center.copy(accuracyM = 12.5, capturedAt = at)
        val queued = mutableListOf<List<String>>()
        PlaceGeofenceReceiver.observeArrival(context, profile, initial, "COVERAGE", ids, at + 2_000) { candidates, time ->
            queued.add(candidates)
            assertEquals(due, time)
        }
        assertEquals(ids.toSet(), queued.single().toSet())
        assertNull(repo.activeVisitEvent())
        PlaceGeofenceReceiver.observeArrival(context, profile, initial.copy(capturedAt = at + 151_000),
            "PASSIVE", ids, at + 151_000) { _, _ -> error("Repeated fix must not reset dwell") }
        val row = GeofenceDiagnosticJournal.page(context, profile, "transition", 0L, Long.MAX_VALUE,
            null, null, 2).getJSONArray("rows").getJSONObject(0)
        assertEquals("COVERAGE", row.getString("source"))
        assertEquals("ARRIVAL_OBSERVATION", row.getString("transition"))
        PlaceGeofenceReceiver.verifyArrival(context, ids, profile, at, { error("Too soon") }, { due - 1 })
        PlaceGeofenceReceiver.verifyArrival(context, ids, profile, at, { center.copy(capturedAt = due) }, { due })
        val arrival = requireNotNull(repo.activeVisitEvent())
        assertEquals("A", arrival.placeId)
        assertEquals(AUTOMATIC_VISIT_SOURCE, arrival.source)
        signal(ids, PlaceGeofenceTransition.DWELL, due + 180_000L, center)
        assertEquals(arrival.eventUuid, repo.activeVisitEvent()?.eventUuid)
        assertEquals(3, dao.listEvents().size)
    }

    @Test fun passiveEvidenceMustRespectExitManualVisitProfileSettingsAndStaleOrUncertainFixes() = runBlocking {
        grantLocation()
        place("A", radius = 40.0)
        place("B", radius = 40.0)
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = "B", enterEnabled = false))
        val ids = listOf("A", "B")
        val fix = center.copy(capturedAt = start)
        suspend fun ignore(sample: LocationSample, sourceProfile: String = profile) =
            PlaceGeofenceReceiver.observeArrival(context, sourceProfile, sample, "PASSIVE", ids, start) { _, _ ->
                error("Unexpected check")
            }
        ignore(fix, "wrong")
        ignore(fix.copy(accuracyM = 55.0))
        ignore(fix.copy(capturedAt = start - 30_001L))
        ignore(fix.copy(capturedAt = start + 1L))
        val settings = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        settings.edit().putBoolean("automatic_visits", false).commit()
        ignore(fix)
        settings.edit().putBoolean("automatic_visits", true).commit()
        assertNull(dao.geofenceConfig("A")?.lastEnterAt)
        var calls = 0
        PlaceGeofenceReceiver.observeArrival(context, profile, fix, "PASSIVE", ids, start) { candidates, _ ->
            calls++
            assertEquals(listOf("A"), candidates)
        }
        assertEquals(1, calls)
        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 60_000, outside)
        val due = start + 5 * 60_000L
        PlaceGeofenceReceiver.verifyArrival(context, ids, profile, start, { error("Already left") }, { due })
        assertNull(repo.activeVisitEvent())
        val at = due + 60_000
        PlaceGeofenceReceiver.observeArrival(context, profile, fix.copy(capturedAt = at), "PASSIVE", ids, at) { _, _ -> calls++ }
        assertEquals(2, calls)
        assertEquals(HistoryMutationResult.Success, repo.recordManualCheckIn("A", at + 89_000L))
        PlaceGeofenceReceiver.verifyArrival(context, ids, profile, at, { error("Manual visit already active") },
            { at + 5 * 60_000L })
        assertEquals("Luoghi manual", dao.listEvents().single().source)
    }

    @Test fun arrivalVerificationRecordsAfterDwellAndLaterNativeDwellDoesNotDuplicate() = runBlocking {
        place("A", radius = 40.0)
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        suspend fun verifyAt(now: Long) = PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start,
            { center.copy(capturedAt = now) }, { now })

        verifyAt(due - 1)
        assertTrue(dao.listEvents().isEmpty())
        verifyAt(due)
        val arrival = dao.listEvents().single()
        assertEquals(due, arrival.timestamp)
        assertEquals("RECORDED", statusFor(arrival.eventUuid))
        val row = GeofenceDiagnosticJournal.page(context, profile, "transition", 0L, Long.MAX_VALUE, "A", null, 10)
            .getJSONArray("rows").getJSONObject(0)
        assertEquals("ARRIVAL_FALLBACK", row.getString("source"))
        assertEquals("AUTO_CHECK_IN_UNAMBIGUOUS_DWELL", row.getString("outcome"))

        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due + 9 * 60_000L, center)
        assertEquals(listOf(arrival.eventUuid), dao.listEvents().map { it.eventUuid })
    }

    @Test fun arrivalVerificationRejectsStaleAndUncertainFixesWithoutConsumingNativeDwell() = runBlocking {
        place("A", radius = 40.0)
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        suspend fun verify(sample: LocationSample) =
            PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start, { sample }, { due })
        verify(center.copy(capturedAt = due - 1))
        verify(center.copy(capturedAt = due, accuracyM = 45.0))
        verify(outside.copy(capturedAt = due))
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due + 9 * 60_000L, center)
        assertEquals("A", dao.listEvents().single().placeId)
    }

    @Test fun exitAndReentryDuringLocationProbeInvalidateTheOriginalArrival() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start, {
            signal(listOf("A"), PlaceGeofenceTransition.EXIT, due - 2_000, outside)
            signal(listOf("A"), PlaceGeofenceTransition.ENTER, due - 1_000, center)
            center.copy(capturedAt = due)
        }, { due })
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun arrivalVerificationCannotCommitAfterTheActiveProfileChangesDuringItsProbe() = runBlocking {
        val source = profile
        val target = "synthetic-other"
        val profiles = context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE)
        val stored = JSONArray(requireNotNull(profiles.getString("profiles_json", null)))
        profiles.edit().putString("profiles_json",
            stored.put(JSONObject().put("id", target).put("name", "Synthetic other")).toString()).commit()
        place("A")
        val sourceDao = dao
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), source, start, {
            // Change the identity while location is suspended. The storage swap belongs to the host.
            assertTrue(profiles.edit().putString("active_profile", target).commit())
            center.copy(capturedAt = due)
        }, { due })
        assertEquals(target, profile)
        assertTrue(sourceDao.listEvents().isEmpty())
        assertNull(sourceDao.pendingGeofencePrompt())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun alreadyDeliveredNativeDwellSkipsTheArrivalProbe() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due, center)
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start, { error("Unexpected location probe") }, { due })
        assertEquals(1, dao.listEvents().size)
    }

    @Test fun unusableNativeDwellDoesNotInvalidateTheDurableArrivalVerification() = runBlocking {
        place("A", radius = 40.0)
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due, outside.copy(accuracyM = null))
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
        assertEquals(start, dao.geofenceConfig("A")?.lastEnterAt)

        // The worker can run after the previous process has released the database.
        PersonalHubDatabase.resetForTests()
        val verified = due + 4_000L
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start,
            { center.copy(capturedAt = verified) }, { verified })
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due, center)
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, verified + 3_000L, center)
        assertEquals(verified, dao.listEvents().single().timestamp)
        assertEquals(AUTOMATIC_VISIT_SOURCE, dao.listEvents().single().source)
    }

    @Test fun confidentOutsideDwellEvidenceStillVetoesTheEarlierArrivalVerification() = runBlocking {
        place("A", radius = 40.0)
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due, outside)
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start,
            { error("Reliable outside evidence invalidated the earlier arrival") }, { due + 4_000L })
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
    }

    private suspend fun earlyNativeDwell(automatic: Boolean, waitForNative: Boolean = true): ArrivalState {
        place("A")
        check(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic_visits", automatic).putInt("dwell_minutes", 1).commit())
        var captured: ArrivalState? = null
        suspend fun deliver(type: PlaceGeofenceTransition, fixOffset: Long, deliveryOffset: Long) {
            val received = start + deliveryOffset
            PlaceGeofenceReceiver.handleDeliveredTransitions(context, listOf("A"), type, received,
                center.copy(capturedAt = start + fixOffset), profile, defer = { ids, enteredAt, due, state ->
                    assertNull(captured)
                    assertEquals(listOf("A"), ids)
                    assertEquals(start, enteredAt)
                    assertEquals(start + 60_000L, due)
                    assertEquals(automatic, state.automatic)
                    captured = state
                }) { received }
        }
        deliver(PlaceGeofenceTransition.ENTER, 0L, 500L)
        deliver(PlaceGeofenceTransition.DWELL, 35_000L, 35_170L)
        assertTrue("An early DWELL cannot create a visit", dao.listEvents().isEmpty())
        assertNull("An early DWELL cannot offer a check-in", dao.pendingGeofencePrompt())
        assertEquals(start, dao.activeGeofenceConfig("A")?.lastEnterAt)
        assertTrue(manager.activeNotifications.isEmpty())
        val state = requireNotNull(captured)
        if (!waitForNative) return state
        // A genuine on-time notification may reuse the ENTER fix.
        deliver(PlaceGeofenceTransition.DWELL, 0L, 60_000L)
        if (automatic) {
            assertEquals("A", dao.listEvents().single().placeId)
            assertNull(dao.pendingGeofencePrompt())
        } else {
            assertEquals("A", dao.pendingGeofencePrompt()?.placeUuid)
            assertTrue(dao.listEvents().isEmpty())
        }
        verifyAfterDwell(state) { error("On-time DWELL already consumed the entry") }
        return state
    }

    private suspend fun verifyAfterDwell(state: ArrivalState, offset: Long = 60_000L, fix: suspend () -> LocationSample?) {
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start, fix, { start + offset }, state)
    }

    @Test fun earlyNativeDwellCannotPromptBeforeTheConfiguredMinute() = runBlocking {
        earlyNativeDwell(automatic = false)
        Unit
    }

    @Test fun earlyNativeDwellCannotRecordABriefPassAsAVisit() = runBlocking {
        earlyNativeDwell(automatic = true)
        Unit
    }

    @Test fun delayedConfirmationNeedsAFreshFixAndIsOfferedOnlyOnce() = runBlocking {
        val state = earlyNativeDwell(automatic = false, waitForNative = false)
        verifyAfterDwell(state, 59_999L) { error("Too soon") }
        verifyAfterDwell(state) { center.copy(capturedAt = start + 35_000L) }
        assertNull(dao.pendingGeofencePrompt())
        verifyAfterDwell(state) { center.copy(capturedAt = start + 60_000L) }
        val offer = requireNotNull(dao.pendingGeofencePrompt())
        assertEquals("A", offer.placeUuid)
        assertTrue(dao.listEvents().isEmpty())
        verifyAfterDwell(state) { error("Already offered") }
        assertEquals(offer.id, dao.pendingGeofencePrompt()?.id)
    }

    @Test fun earlyNativeDwellCannotSurviveExitOrAChangedMode() = runBlocking {
        val state = earlyNativeDwell(automatic = false, waitForNative = false)
        val prefs = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        check(prefs.edit().putBoolean("automatic_visits", true).commit())
        verifyAfterDwell(state) { error("The question must never become an automatic check-in") }
        check(prefs.edit().putBoolean("automatic_visits", false).commit())
        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 49_000, outside)
        verifyAfterDwell(state) { error("Already left") }
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun earlyAutomaticArrivalRevalidatesTheVisitWhenTheFixReturns() = runBlocking {
        val state = earlyNativeDwell(automatic = true, waitForNative = false)
        verifyAfterDwell(state) {
            signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 59_000L, outside)
            center.copy(capturedAt = start + 60_000L)
        }
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun nativeDeliveryAndAppQueueTimeBothCountAgainstAutomaticArrivalFreshness() = runBlocking {
        place("A")
        val received = start + 90_000L
        val processed = start + 121_000L
        PlaceGeofenceReceiver.handleDeliveredTransitions(context, listOf("A"), PlaceGeofenceTransition.DWELL,
            received, center.copy(capturedAt = start), profile) { processed }
        assertTrue(dao.listEvents().isEmpty())
        assertEquals(CHECK_IN_PENDING, dao.pendingGeofencePrompt()?.transition)
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:visit" })
        val row = GeofenceDiagnosticJournal.page(context, profile, "transition", 0L, Long.MAX_VALUE,
            "A", null, 10).getJSONArray("rows").getJSONObject(0)
        assertEquals(start, row.getLong("detected_at_ms"))
        assertEquals(received, row.getLong("received_at_ms"))
        assertEquals(processed, row.getLong("processed_at_ms"))
    }

    @Test fun appQueueCannotTurnAnOverdueExitIntoAnAutomaticCheckout() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        val exit = start + 60_000L
        PlaceGeofenceReceiver.handleDeliveredTransitions(context, listOf("A"), PlaceGeofenceTransition.EXIT,
            exit + 10_000L, outside.copy(capturedAt = exit), profile) { exit + 121_000L }
        assertEquals("CHECK_IN", dao.listEvents().single().eventType)
        assertNotNull(repo.activeVisitEvent())
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun arrivalVerificationRevalidatesTheFixAfterWaitingForMutationAccess() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.ENTER, start, center)
        val due = start + 5 * 60_000L
        var readings = 0
        PlaceGeofenceReceiver.verifyArrival(context, listOf("A"), profile, start,
            { center.copy(capturedAt = due) }, { if (++readings < 3) due else due + 31_000L })
        assertTrue(dao.listEvents().isEmpty())
        assertNull(dao.pendingGeofencePrompt())
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, due + 32_000L, center)
        assertEquals("CHECK_IN", dao.listEvents().single().eventType)
    }

    @Test fun anOlderMacroExitDoesNotReplaceNewerAcknowledgedCoverageInAColdProcess() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertTrue(PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context))
        GeofenceRegistrationHealth(context).clear(profile)
        GeofenceDiagnosticJournal.coverage(context, profile,
            JSONObject().put("state", "ACK_LIMITED").put("acknowledged", true)
                .put("technical_fence", JSONObject()
                    .put("latitude", center.latitude).put("longitude", center.longitude)
                    .put("radius_m", 200).put("anchor_captured_at_ms", start + 60_000L)))
        GeofenceDiagnosticJournal.resetCacheForTests()
        assertFalse(PlaceGeofenceRegistrar.considerCoverageFix(context, profile,
            outside.copy(capturedAt = start), start + 90_000L, "NATIVE", nativeBoundary = true))
        val rows = GeofenceDiagnosticJournal.page(context, profile, "transition", 0L, Long.MAX_VALUE,
            null, null, 10).getJSONArray("rows")
        assertEquals("The old callback must not attempt a registration refresh", 0, rows.length())
    }

    @Test fun outsideDwellCannotRetireALegitimatePendingSwitch() = runBlocking {
        place("A")
        place("B", lat = outside.latitude)
        place("C", lat = outside.latitude)
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        val switchAt = start + 300_000L
        signal(listOf("B", "C"), PlaceGeofenceTransition.DWELL, switchAt, outside)
        val prompt = requireNotNull(dao.pendingGeofencePrompt())
        assertEquals(SWITCH_PENDING, prompt.transition)
        val answer = question()
        assertEquals(setOf("B", "C"), answer.ids.toSet())

        signal(listOf("A"), PlaceGeofenceTransition.DWELL, switchAt + 1_000L, outside)
        assertEquals(prompt.id, dao.pendingGeofencePrompt()?.id)
        assertEquals(GeofenceChoice.Result.CHOSEN, answer.choose(context, "C", switchAt + 2_000L))
        assertEquals("C", repo.activeVisitEvent()?.placeId)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun threeDistinctCorrectionsSuppressOnlyTheLocalZoneAndManualArrivalResetsIt() = runBlocking {
        place("A")
        for (i in 0..2) {
            val t = start + i * 10 * 60_000L
            signal(listOf("A"), PlaceGeofenceTransition.DWELL, t, center)
            val event = dao.listEvents().single()
            val undo = undoIntent()
            assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undo, t + 1_000))
            assertFalse(PlaceGeofenceReceiver.undoAutomatic(context, undo, t + 1_100))
            assertTrue(dao.listEvents().isEmpty())
            assertEquals("UNDONE", statusFor(event.eventUuid))
            // A second callback from the same stay may not reopen the cancelled visit.
            signal(listOf("A"), PlaceGeofenceTransition.DWELL, t + 150_000, center)
            assertTrue(dao.listEvents().isEmpty())
            signal(listOf("A"), PlaceGeofenceTransition.EXIT, t + 180_000, outside)
        }
        PersonalHubDatabase.resetForTests()
        val rule = db.withTransaction { GeofenceLearning(db).zones().single() }
        assertEquals(3, rule.cancellations)
        assertEquals(25, rule.radiusM)
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start + 30 * 60_000L, center)
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(dao.listGeofenceTransitionLogForBackup().any { it.transition == "LEARNED_EXCLUSION" })
        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 32 * 60_000L, outside)
        val otherPart = center.copy(latitude = center.latitude + 0.0005)
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start + 40 * 60_000L, otherPart)
        assertEquals("A", repo.activeVisitEvent()?.placeId)
        assertEquals(HistoryMutationResult.Success, repo.closeCanonicalVisit("A", start + 41 * 60_000L))
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:visit" })
        assertEquals(HistoryMutationResult.Success, repo.recordManualCheckIn("A", start + 50 * 60_000L, center))
        assertTrue(db.withTransaction { GeofenceLearning(db).zones().isEmpty() })
    }

    // Distances/accuracy derived from the field incident; coordinates and IDs
    // are synthetic. Named stores still require confirmation when ambiguous.
    private suspend fun importedOverlap() {
        place("generic", center.latitude + 51.96 / 111_195.0, 75.0)
        place("store", center.latitude + 53.69 / 111_195.0, 75.0)
        place("other", center.latitude + 60.43 / 111_195.0, 75.0)
        dao.upsertPlace(requireNotNull(dao.getPlace("generic")).copy(nickname = "Luogo Google Maps", sourceApp = "Google Timeline"))
        dao.upsertPlace(requireNotNull(dao.getPlace("store")).copy(nickname = "Named store", sourceApp = "Luoghi"))
        dao.upsertPlace(requireNotNull(dao.getPlace("other")).copy(nickname = "Named restaurant", sourceApp = "Google Timeline"))
    }

    @Test fun slightlyCloserImportedPlaceholderDoesNotWinAmbiguousPrompt() = runBlocking {
        importedOverlap()
        signal(listOf("generic", "store", "other"), PlaceGeofenceTransition.DWELL, start, center.copy(accuracyM = 20.371))
        assertEquals("store", dao.pendingGeofencePrompt()?.placeUuid)
        assertTrue("A name alone is not reliable proof of identity", dao.listEvents().isEmpty())
        val rows = GeofenceDiagnosticJournal.page(context, profile, "transition", 0L, Long.MAX_VALUE,
            null, null, 50).getJSONArray("rows")
        val outcomes = (0 until rows.length()).map { rows.getJSONObject(it) }.associate {
            it.getString("place_uuid") to it.getString("outcome")
        }
        assertEquals("PLACEHOLDER_DEPRIORITIZED", outcomes["generic"])
        assertEquals("PROMPT_CREATED_CHECK_IN", outcomes["store"])
        assertEquals("ANOTHER_CANDIDATE_SELECTED", outcomes["other"])
        assertEquals(3, dao.listPlaces().size)
    }

    @Test fun namedCandidateInLaterCallbackReplacesObsoleteGenericQuestion() = runBlocking {
        importedOverlap()
        val fix = center.copy(accuracyM = 20.371)
        signal(listOf("generic"), PlaceGeofenceTransition.DWELL, start, fix)
        assertEquals("generic", dao.pendingGeofencePrompt()?.placeUuid)
        val old = question()
        assertEquals(listOf("store", "other", "generic"), old.ids)
        signal(listOf("store", "other"), PlaceGeofenceTransition.DWELL, start + 1_000L, fix)
        assertEquals("store", dao.pendingGeofencePrompt()?.placeUuid)
        assertEquals(GeofenceChoice.Result.STALE, old.choose(context, "generic", start + 2_000L))
        assertEquals("store", dao.pendingGeofencePrompt()?.placeUuid)
        assertTrue(dao.listEvents().isEmpty())
        val rows = notificationRows()
        val events = (0 until rows.length()).map { rows.getJSONObject(it) }
        assertTrue(events.any {
            it.optString("place_uuid") == "generic" && it.optString("status") == "CANCELLED" &&
                it.getJSONArray("events").let { a -> (0 until a.length()).any { i ->
                    a.getJSONObject(i).optString("reason") == "BETTER_NAMED_CANDIDATE"
                } }
        })
    }

    @Test fun standaloneImportedPlaceholderStillHasAUsableGeofence() = runBlocking {
        place("generic")
        dao.upsertPlace(requireNotNull(dao.getPlace("generic")).copy(nickname = "Google Maps place", sourceApp = "Google Maps"))
        signal(listOf("generic"), PlaceGeofenceTransition.DWELL, start, center)
        assertEquals("generic", repo.activeVisitEvent()?.placeId)
        assertEquals(AUTOMATIC_VISIT_SOURCE, repo.activeVisitEvent()?.source)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun overlappingUnregisteredPlacePreventsGuessAndManualCheckInWithdrawsTheQuestion() = runBlocking {
        place("A")
        place("B")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        assertTrue(dao.listEvents().isEmpty())
        val old = question()
        assertEquals(setOf("A", "B"), old.ids.toSet())
        assertNotNull(dao.pendingGeofencePrompt())
        assertEquals(HistoryMutationResult.Success, repo.recordManualCheckIn("B", start + 10_000, center))
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:question" })
        assertEquals(GeofenceChoice.Result.STALE, old.choose(context, "A", start + 11_000))
        assertEquals("B", repo.activeVisitEvent()?.placeId)
        assertEquals(1, dao.listEvents().size)
    }

    private suspend fun manualVisitsAt(id: String, count: Int) {
        repeat(count) { index ->
            val at = start + index * 45 * 60_000L
            assertEquals(HistoryMutationResult.Success, repo.recordManualCheckIn(id, at, center))
            assertEquals(HistoryMutationResult.Success, repo.closeCanonicalVisit(id, at + 5 * 60_000L))
        }
    }

    @Test fun verifiedArrivalUsesMostVisitedPlaceOnceAmongCloserOverlappingPlaces() = runBlocking {
        place("frequent", center.latitude + 20.0 / 111_195, 40.0)
        place("nearest", center.latitude + 8.0 / 111_195, 75.0)
        place("other", center.latitude + 15.0 / 111_195, 75.0)
        place("import", center.latitude + 15.0 / 111_195, 75.0)
        dao.upsertPlace(requireNotNull(dao.getPlace("import")).copy(
            nickname = "Google Maps place", sourceApp = "Google Maps"))
        manualVisitsAt("frequent", 3)
        val ids = listOf("nearest", "other", "import", "frequent")
        val entered = start + 140 * 60_000L
        val due = entered + 5 * 60_000L
        val fix = center.copy(accuracyM = 12.0, capturedAt = due)
        signal(ids, PlaceGeofenceTransition.ENTER, entered, center)
        assertNull(repo.activeVisitEvent())
        PlaceGeofenceReceiver.verifyArrival(context, ids, profile, entered, { fix }, { due })

        val arrival = repo.activeVisitEvent()
        assertEquals("frequent", arrival?.placeId)
        assertEquals(due, arrival?.timestamp)
        assertEquals(AUTOMATIC_VISIT_SOURCE, arrival?.source)
        assertNull(dao.pendingGeofencePrompt())
        val undo = undoIntent()
        val row = GeofenceDiagnosticJournal.page(context, profile, "transition", 0L, Long.MAX_VALUE,
            "frequent", null, 10).getJSONArray("rows").getJSONObject(0)
        assertEquals("ARRIVAL_FALLBACK", row.getString("source"))
        assertEquals("AUTO_CHECK_IN_MOST_VISITED", row.getString("outcome"))

        val late = due + 4 * 60_000L
        signal(ids.reversed(), PlaceGeofenceTransition.DWELL, late, fix)
        assertEquals(arrival?.eventUuid, repo.activeVisitEvent()?.eventUuid)
        assertEquals(7, dao.listEvents().size)
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undo, late + 1_000))
        assertNull(repo.activeVisitEvent())
        assertEquals(6, dao.listEvents().size)
    }

    @Test fun delayedDwellAfterUndoDoesNotCheckInAtTheRunnerUp() = runBlocking {
        place("near")
        place("frequent", center.latitude + 0.0001)
        val ids = listOf("near", "frequent")
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("frequent", start, start + 10_000))
        val at = start + 60_000
        signal(ids, PlaceGeofenceTransition.DWELL, at, center)
        assertEquals("frequent", repo.activeVisitEvent()?.placeId)
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undoIntent(), at + 1_000))
        signal(listOf("near"), PlaceGeofenceTransition.DWELL, at + 150_000, center)
        assertNull(repo.activeVisitEvent())
        assertEquals(2, dao.listEvents().size)
    }

    @Test fun onePastVisitWithoutGpsBeatsACloserUnvisitedPlaceAndUndoRestoresTheCount() = runBlocking {
        place("closer")
        place("winner", center.latitude + 0.0001)
        val ids = listOf("closer", "winner")
        val learning = GeofenceLearning(db)
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("winner", start, start + 10_000))
        val at = start + 60_000
        signal(ids, PlaceGeofenceTransition.DWELL, at, center)
        assertEquals("winner", repo.activeVisitEvent()?.placeId)
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undoIntent(), at + 1_000))
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("closer", at + 2_000, at + 5_000))
        assertNull(learning.mostVisitedPlaceId(ids.toSet()))
    }

    @Test fun mixedSourcesAndOneVisitLeadOverrideProximityAndCallbackOrder() = runBlocking {
        place("near")
        place("frequent", center.latitude + 0.0002)
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("frequent", start, start + 10_000,
            source = "Google Timeline"))
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("frequent", start + 20_000, start + 30_000,
            source = AUTOMATIC_VISIT_SOURCE))
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("near", start + 40_000, start + 50_000))
        signal(listOf("near", "frequent"), PlaceGeofenceTransition.DWELL, start + 60_000, center)
        assertEquals("frequent", repo.activeVisitEvent()?.placeId)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun tiedLeadersStillAskAndAnExplicitChoiceCountsForTheNextArrival() = runBlocking {
        place("A")
        place("B")
        place("C")
        val ids = listOf("C", "B", "A")
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("A", start, start + 10_000))
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("B", start + 20_000, start + 30_000))
        val at = start + 60_000
        signal(ids, PlaceGeofenceTransition.DWELL, at, center)
        assertNull(repo.activeVisitEvent())
        val choice = question()
        assertEquals(ids.toSet(), choice.ids.toSet())
        assertEquals(GeofenceChoice.Result.CHOSEN, choice.choose(context, "B", at + 1_000))
        assertEquals(HistoryMutationResult.Success, repo.closeCanonicalVisit("B", at + 2_000))
        signal(ids.reversed(), PlaceGeofenceTransition.DWELL, at + 180_000, center)
        assertEquals("B", repo.activeVisitEvent()?.placeId)
        assertEquals(AUTOMATIC_VISIT_SOURCE, repo.activeVisitEvent()?.source)
    }

    @Test fun secondBatchCanConfirmTheLeaderAndRetireTheEarlierOverlapQuestion() = runBlocking {
        place("A")
        place("B")
        manualVisitsAt("B", 1)
        val at = start + 10 * 60_000L
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, at, center)
        assertNull(repo.activeVisitEvent())
        val old = question()
        assertEquals("B", old.ids.first())
        signal(listOf("B"), PlaceGeofenceTransition.DWELL, at + 1_000, center)
        assertEquals("B", repo.activeVisitEvent()?.placeId)
        assertNull(dao.pendingGeofencePrompt())
        assertEquals(GeofenceChoice.Result.STALE, old.choose(context, "A", at + 2_000))
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:question" })
    }

    @Test fun uncertainLeaderCannotAuthorizeAVisitToEitherPlace() = runBlocking {
        place("A")
        place("B", center.latitude + 32.0 / 111_195, 40.0)
        manualVisitsAt("B", 1)
        signal(listOf("A", "B"), PlaceGeofenceTransition.DWELL, start + 10 * 60_000L, center.copy(accuracyM = 12.0))
        assertNull(repo.activeVisitEvent())
        assertEquals("B", question().ids.first())
    }

    @Test fun optedOutPlaceCannotWinEvenWithMoreCheckIns() = runBlocking {
        place("A")
        place("B")
        place("C")
        manualVisitsAt("B", 2)
        assertEquals(HistoryMutationResult.Success, repo.recordManualVisit("C", start + 60 * 60_000L, start + 61 * 60_000L))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = "B", enterEnabled = false))
        signal(listOf("A", "B", "C"), PlaceGeofenceTransition.DWELL, start + 90 * 60_000L, center)
        assertEquals("C", repo.activeVisitEvent()?.placeId)
    }

    @Test fun confirmationModeRanksByCountAndRespectsAnExplicitDifferentChoice() = runBlocking {
        place("A")
        place("B")
        manualVisitsAt("B", 3)
        context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("automatic_visits", false).commit()
        val at = start + 140 * 60_000L
        signal(listOf("A", "B"), PlaceGeofenceTransition.DWELL, at, center)
        assertNull(repo.activeVisitEvent())
        val choice = question()
        assertEquals(listOf("B", "A"), choice.ids)
        assertNotNull(dao.pendingGeofencePrompt())
        assertEquals(GeofenceChoice.Result.CHOSEN, choice.choose(context, "A", at + 1_000L))
        assertEquals("A", repo.activeVisitEvent()?.placeId)
        assertEquals(at, repo.activeVisitEvent()?.timestamp)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun swipeIsNotUndoAndManualCheckoutWithdrawsTheAutomaticArrivalNotice() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        val event = dao.listEvents().single()
        val dismiss = shadowOf(autoNotice().deleteIntent).savedIntent
        PlaceGeofenceReceiver.recordAutomaticDismissal(context, dismiss, System.currentTimeMillis())
        assertEquals("DISMISSED", statusFor(event.eventUuid))
        assertEquals(event.eventUuid, repo.activeVisitEvent()?.eventUuid)
        assertTrue(db.withTransaction { GeofenceLearning(db).zones().isEmpty() })
        assertEquals(HistoryMutationResult.Success, repo.closeCanonicalVisit("A", start + 10_000L))
        assertTrue(manager.activeNotifications.none { it.tag == "places:geofence:visit" })
    }

    @Test fun uncertainArrivalIsNotAutomaticAndReplayedOrEditedEventCannotBeUndone() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center.copy(accuracyM = 120.0))
        assertTrue(dao.listEvents().isEmpty())
        assertNotNull(dao.pendingGeofencePrompt())
        signal(listOf("A"), PlaceGeofenceTransition.EXIT, start + 150_000L, outside)
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start + 300_000L, center)
        val event = dao.listEvents().single()
        val undo = undoIntent()
        dao.updateEvent(event.copy(notes = "Explicit edit"))
        assertFalse(PlaceGeofenceReceiver.undoAutomatic(context, undo, start + 301_000L))
        assertEquals("Explicit edit", dao.listEvents().single().notes)
        assertTrue(db.withTransaction { GeofenceLearning(db).zones().isEmpty() })
    }

    @Test fun restoringACorrectionDoesNotReenableTheStaleNotificationUndo() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        val original = dao.listEvents().single()
        val undo = undoIntent()
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undo, start + 1_000))
        assertEquals(HistoryMutationResult.Success, repo.undoLatestHistoryAction())
        assertEquals(original.eventUuid, repo.activeVisitEvent()?.eventUuid)
        assertFalse(PlaceGeofenceReceiver.undoAutomatic(context, undo, start + 2_000))
        assertTrue(db.withTransaction { GeofenceLearning(db).zones().isEmpty() })
        assertEquals(HistoryMutationResult.Success, repo.redoLatestHistoryAction())
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun confidentDistantArrivalClosesPriorVisitButUndoNeverDeletesItsIndependentDeparture() = runBlocking {
        place("A")
        place("B", lat = outside.latitude)
        assertEquals(HistoryMutationResult.Success, repo.recordManualCheckIn("A", start - 60_000L, center))
        signal(listOf("B"), PlaceGeofenceTransition.DWELL, start, outside)
        val visits = dao.listEvents()
        assertEquals(3, visits.size)
        val checkout = visits.single { it.placeId == "A" && it.eventType == "CHECK_OUT" }
        assertTrue(checkout.notes.orEmpty().contains("Departure time unknown"))
        assertEquals("B", repo.activeVisitEvent()?.placeId)
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undoIntent(), start + 1_000L))
        assertEquals(2, dao.listEvents().size)
        assertNotNull(dao.getEvent(checkout.id))
        assertNull(repo.activeVisitEvent())
    }

    @Test fun learnedZoneCanBeResizedAndForgottenWithoutDeletingVisitHistory() = runBlocking {
        place("A")
        signal(listOf("A"), PlaceGeofenceTransition.DWELL, start, center)
        assertTrue(PlaceGeofenceReceiver.undoAutomatic(context, undoIntent(), start + 1_000))
        db.withTransaction {
            val learning = GeofenceLearning(db)
            val zone = learning.zones().single()
            assertTrue(learning.updateZone(zone.id, 40))
            assertEquals(40, learning.zones().single().radiusM)
            assertTrue(learning.updateZone(zone.id, null))
            assertTrue(learning.zones().isEmpty())
        }
        assertTrue(dao.listHistoryAuditLogForBackup().any { it.source == GEOFENCE_UNDO_SOURCE })
    }
}
