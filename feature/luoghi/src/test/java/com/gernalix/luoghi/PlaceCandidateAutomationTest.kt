package com.gernalix.luoghi

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import com.gernalix.luoghi.capsules.checkin.CheckInCapsule
import com.gernalix.luoghi.capsules.checkin.CheckInRejected
import com.gernalix.luoghi.capsules.checkin.HistoryMutationResult
import com.gernalix.luoghi.capsules.checkin.HistoryValidationError
import com.gernalix.luoghi.capsules.checkin.PlaceEventTypes
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.geofence.*
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceDeleteResult
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.alerts.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceCandidateAutomationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val location = LocationSample(55.67, 12.56, 5.0)
    @Before fun setUp() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic_visits", false).commit()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }
    @After fun tearDown() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }
    private fun db() = PersonalHubDatabase.get(context)
    private fun repository() = PlaceRepository(context)
    private fun capsule() = CheckInCapsule(repository(), PlaceAlertEngine(context, emitTaskerBroadcast = false))
    private suspend fun places(count: Int): List<String> = (1..count).map { index ->
        val id = "candidate-$index"
        db().placeDao().upsertPlace(PlaceEntity(uuid = id, nickname = "Place $index", lat = 55.67, lon = 12.56))
        id
    }
    private suspend fun rule(placeId: String, trigger: AlertTrigger = AlertTrigger.PLACE_BOTH): String =
        PlaceAlertRepository(context).create(PlaceAlertDraft("Alert $placeId", trigger, AlertTargetKind.ENTITY, placeId = placeId))

    @Test fun savedVisitUsesCommitHookAndSurvivesAnEnqueueFailure() = runBlocking {
        val place = places(1).single()
        val preferences = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
        preferences.edit().putString("tree_uri", "content://personalhub-test/tree").commit()
        val commitRequests = ConcurrentLinkedQueue<ExistingWorkPolicy>()
        HubAutoExport.setSchedulerForTests(object : HubAutoExport.Scheduler {
            override fun cancelLegacyWork(context: Context) = Unit
            override fun enqueuePeriodicRecovery(context: Context) = Unit
            override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) {
                val fromTransactionCommit = Thread.currentThread().stackTrace.any {
                    it.className == DatabaseGate::class.java.name && it.methodName == "end"
                }
                // Notification history can queue its own backup after a standalone write.
                if (!fromTransactionCommit) return
                commitRequests += policy
                error("simulated enqueue failure")
            }
        })
        try {
            assertEquals(HistoryMutationResult.Success, repository().recordManualCheckIn(place, 10_000L))
            assertEquals(place, repository().activeVisitEvent()?.placeId)
            assertEquals(listOf(ExistingWorkPolicy.KEEP), commitRequests.toList())
            assertEquals("SCHEDULING", DatabaseVault.autoExportStatus(context).lastError)
        } finally {
            preferences.edit().clear().commit()
            HubAutoExport.resetSchedulerForTests()
        }
    }

    @Test fun eightCandidatesFireOnceEachButRecordOnlyChosenVisitAndSurviveDatabaseReopen() = runBlocking {
        val ids = places(8)
        val selected = ids.last()
        val tagEngine = SharedTagEngine(db())
        val tag = tagEngine.getOrCreate(HubTagNamespaces.PLACES, "shared")
        ids.forEach { tagEngine.assign(HubEntityRef("places", "place", it), listOf(tag.id)) }
        val rules = ids.map { rule(it) } + PlaceAlertRepository(context).create(
            PlaceAlertDraft("Shared tag", AlertTrigger.PLACE_BOTH, AlertTargetKind.TAGS, placeTagIds = setOf(tag.id)),
        )
        val checkedIn = capsule().checkIn(selected, location, geofencePlaceUuids = ids + ids)
        assertEquals(1, db().placeDao().listEvents().size)
        assertEquals(selected, db().placeDao().getEvent(checkedIn)!!.placeId)
        assertEquals(listOf(selected) + ids.dropLast(1), repository().geofencePlacesForEvent(checkedIn))
        assertEquals(9, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        rules.forEach { assertNotNull(db().alertDao().getRule(it)!!.lastFiredAt) }
        context.getSystemService(NotificationManager::class.java).cancelAll()
        PersonalHubDatabase.resetForTests() // real file-backed reopen, no in-memory cohort
        assertTrue(capsule().checkOutActiveVisit(checkedIn, LocationSample(0.0, 0.0, 5.0)))
        val events = db().placeDao().listEvents()
        val checkedOut = events.single { it.eventType == PlaceEventTypes.CHECK_OUT }
        assertEquals(ids.toSet(), repository().geofencePlacesForEvent(checkedOut.id).toSet())
        assertEquals(2, events.size)
        assertEquals(setOf(selected), events.map { it.placeId }.toSet())
        assertEquals(1, events.map { it.sessionUuid }.distinct().size)
        assertEquals(9, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
    }

    @Test fun delayedCheckoutDoesNotCloseAReplacementVisitAtTheSamePlace() = runBlocking {
        val place = places(1).single()
        val capsule = capsule()
        val now = System.currentTimeMillis()
        val dao = db().placeDao()
        assertEquals(HistoryMutationResult.Success, capsule.manualCheckIn(place, now - 5_000))
        val first = requireNotNull(repository().activeVisitEvent())
        assertEquals(HistoryMutationResult.Success, capsule.manualCheckOut(place, now - 4_000))
        assertEquals(HistoryMutationResult.Success, capsule.manualCheckIn(place, now - 3_000))
        val replacement = requireNotNull(repository().activeVisitEvent())

        assertFalse(capsule.checkOutActiveVisit(first.id, null))
        assertEquals(replacement, repository().activeVisitEvent())
        assertEquals(3, dao.listEvents().size)

        assertTrue(capsule.checkOutActiveVisit(replacement.id, null))
        assertNull(repository().activeVisitEvent())
        assertEquals(2, dao.eventsForSession(replacement.sessionUuid).size)
    }

    @Test fun aNewerCheckoutAtTheSamePlaceCannotHideAnOlderOpenSession() = runBlocking {
        val place = places(1).single()
        val dao = db().placeDao()
        val now = System.currentTimeMillis()
        val openSession = "open-session"
        val closedSession = "closed-session"
        val openId = dao.insertEvent(PlaceEventEntity(
            sessionUuid = openSession, placeId = place, eventType = PlaceEventTypes.CHECK_IN,
            timestamp = now - 9_000,
        ))
        dao.insertEvent(PlaceEventEntity(
            sessionUuid = closedSession, placeId = place, eventType = PlaceEventTypes.CHECK_IN,
            timestamp = now - 7_000,
        ))
        dao.insertEvent(PlaceEventEntity(
            sessionUuid = closedSession, placeId = place, eventType = PlaceEventTypes.CHECK_OUT,
            timestamp = now - 6_000,
        ))
        val closed = dao.eventsForSession(closedSession)

        assertTrue(capsule().checkOutActiveVisit(openId, null))
        assertEquals(PlaceEventTypes.CHECK_OUT, dao.eventsForSession(openSession).last().eventType)
        assertEquals(closed, dao.eventsForSession(closedSession))
        assertEquals(4, dao.listEvents().size)
    }

    @Test fun anInvertedClosedSessionDoesNotCountAsAnOpenVisit() = runBlocking {
        val place = places(1).single()
        val dao = db().placeDao()
        val session = "inverted-closed-session"
        val checkIn = dao.insertEvent(PlaceEventEntity(
            sessionUuid = session, placeId = place, eventType = PlaceEventTypes.CHECK_IN, timestamp = 2_000,
        ))
        dao.insertEvent(PlaceEventEntity(
            sessionUuid = session, placeId = place, eventType = PlaceEventTypes.CHECK_OUT, timestamp = 1_000,
        ))

        assertFalse(capsule().checkOutActiveVisit(checkIn, null))
        assertEquals(2, dao.eventsForSession(session).size)
    }

    @Test fun legacyVisitsOnlyPairWithTheirOwnUnkeyedCheckout() = runBlocking {
        val place = places(1).single()
        val dao = db().placeDao()
        val legacy = dao.insertEvent(PlaceEventEntity(
            sessionUuid = "", placeId = place, eventType = PlaceEventTypes.CHECK_IN, timestamp = 1_000,
        ))
        dao.insertEvent(PlaceEventEntity(
            sessionUuid = "separate-session", placeId = place, eventType = PlaceEventTypes.CHECK_OUT, timestamp = 2_000,
        ))

        assertEquals(legacy, repository().activeVisitEvent()?.id)
        assertTrue(capsule().checkOutActiveVisit(legacy, null))
        assertNull(repository().activeVisitEvent())
        assertEquals(
            listOf(PlaceEventTypes.CHECK_IN, PlaceEventTypes.CHECK_OUT),
            dao.eventsForSession("").map { it.eventType },
        )
        assertEquals(1, dao.eventsForSession("separate-session").size)
    }

    @Test fun allTagsMustBelongToOneCandidateAndAnyTagRuleFiresOnlyOnce() = runBlocking {
        val ids = places(2)
        val tags = SharedTagEngine(db())
        val first = tags.getOrCreate(HubTagNamespaces.PLACES, "first")
        val second = tags.getOrCreate(HubTagNamespaces.PLACES, "second")
        tags.assign(HubEntityRef("places", "place", ids[0]), listOf(first.id))
        tags.assign(HubEntityRef("places", "place", ids[1]), listOf(second.id))
        val alerts = PlaceAlertRepository(context)
        val allRule = alerts.create(PlaceAlertDraft("All", AlertTrigger.PLACE_BOTH, AlertTargetKind.TAGS,
            placeTagIds = setOf(first.id, second.id), matchMode = AlertMatchMode.ALL))
        alerts.create(PlaceAlertDraft("Any", AlertTrigger.PLACE_BOTH, AlertTargetKind.TAGS,
            placeTagIds = setOf(first.id, second.id), matchMode = AlertMatchMode.ANY))
        val engine = PlaceAlertEngine(context, emitTaskerBroadcast = false)
        assertEquals(1, engine.onPlaceEvents(ids + ids + "missing", AlertTrigger.PLACE_CHECK_IN, 1000L))
        assertNull(db().alertDao().getRule(allRule)!!.lastFiredAt)
        tags.assign(HubEntityRef("places", "place", ids[1]), listOf(first.id))
        assertEquals(2, engine.onPlaceEvents(ids, AlertTrigger.PLACE_CHECK_OUT, 2000L))
    }

    @Test fun groupMatchingKeepsOneTimeAndCooldownSemantics() = runBlocking {
        val ids = places(2)
        val alerts = PlaceAlertRepository(context)
        val once = alerts.create(PlaceAlertDraft("Once", AlertTrigger.PLACE_BOTH, AlertTargetKind.ENTITY,
            placeId = ids[0], scope = AlertScope.ONE_TIME))
        val cooldown = alerts.create(PlaceAlertDraft("Cooldown", AlertTrigger.PLACE_BOTH, AlertTargetKind.ENTITY,
            placeId = ids[1], cooldownMs = 1000L))
        val engine = PlaceAlertEngine(context, emitTaskerBroadcast = false)
        assertEquals(2, engine.onPlaceEvents(ids + ids, AlertTrigger.PLACE_CHECK_IN, 1000L))
        assertFalse(db().alertDao().getRule(once)!!.enabled)
        assertEquals(0, engine.onPlaceEvents(ids, AlertTrigger.PLACE_CHECK_OUT, 1500L))
        assertEquals(1, engine.onPlaceEvents(ids, AlertTrigger.PLACE_CHECK_OUT, 2000L))
        assertEquals(2000L, db().alertDao().getRule(cooldown)!!.lastFiredAt)
    }

    @Test fun deniedNotificationsDoNotConsumeOneTimeAlert() = runBlocking {
        val selected = places(1).single()
        val id = PlaceAlertRepository(context).create(PlaceAlertDraft("Once", AlertTrigger.PLACE_BOTH,
            AlertTargetKind.ENTITY, placeId = selected, scope = AlertScope.ONE_TIME))
        val engine = PlaceAlertEngine(context, emitTaskerBroadcast = false)
        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(0, engine.onPlaceEvents(listOf(selected), AlertTrigger.PLACE_CHECK_IN))
        assertTrue(db().alertDao().getRule(id)!!.enabled)
        assertNull(db().alertDao().getRule(id)!!.lastFiredAt)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(1, engine.onPlaceEvents(listOf(selected), AlertTrigger.PLACE_CHECK_IN))
        assertFalse(db().alertDao().getRule(id)!!.enabled)
    }

    @Test fun missingCandidateRollsBackVisitAndAllCohortLinksTogether() = runBlocking {
        val selected = places(1).single()
        val result = runCatching { capsule().checkIn(selected, location, geofencePlaceUuids = listOf(selected, "missing")) }
        assertTrue(result.isFailure)
        assertTrue(db().placeDao().listEvents().isEmpty())
        assertTrue(db().placeDao().listLinksForBackup().isEmpty())
    }

    @Test fun aVisitOpenedBeforeCandidateSelectionPreventsASecondCheckIn() = runBlocking {
        val ids = places(3)
        val candidates = ids.drop(1)
        val capsule = capsule()
        val dao = db().placeDao()
        val now = System.currentTimeMillis()
        rule(candidates.first())
        assertEquals(HistoryMutationResult.Success, capsule.manualCheckIn(ids.first(), now - 5_000))
        val active = requireNotNull(repository().activeVisitEvent())
        val priorAudit = dao.listHistoryAuditLogForBackup()
        val blocked = runCatching {
            capsule.checkIn(candidates.first(), location, geofencePlaceUuids = candidates)
        }
        assertEquals(listOf(active), dao.listEvents())
        assertEquals(HistoryValidationError.OVERLAP, (blocked.exceptionOrNull() as? CheckInRejected)?.reason)
        assertTrue(dao.listLinksForBackup().isEmpty())
        assertEquals(priorAudit, dao.listHistoryAuditLogForBackup())
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())

        assertEquals(HistoryMutationResult.Success, capsule.manualCheckOut(active.placeId, now - 4_000))
        val event = capsule.checkIn(candidates.first(), location, geofencePlaceUuids = candidates)
        assertEquals(candidates, repository().geofencePlacesForEvent(event))
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun anOpenVisitRollsBackTheNewPlaceCheckInWithoutLosingTheAttempt() = runBlocking {
        val activePlace = places(1).single()
        val capsule = capsule()
        val dao = db().placeDao()
        val attempt = capsule.beginAttempt()
        val now = System.currentTimeMillis()
        assertEquals(HistoryMutationResult.Success, capsule.manualCheckIn(activePlace, now - 5_000))
        val active = requireNotNull(repository().activeVisitEvent())
        val draft = PlaceMutation(
            uuid = null, nickname = "Check-in draft", address = null, lat = null, lon = null,
            radiusM = null, notes = "Keep these notes", photoUri = "content://fixture/new-place",
            tagNames = setOf("Keep this tag"),
        )
        val blocked = runCatching { capsule.checkInNewPlace(draft, location, attempt.id) }
        assertEquals(listOf(active), dao.listEvents())
        assertEquals(HistoryValidationError.OVERLAP, (blocked.exceptionOrNull() as? CheckInRejected)?.reason)
        assertEquals(listOf(activePlace), dao.listPlaces().map { it.uuid })
        assertTrue(repository().listPlaceTags().isEmpty())
        assertEquals(attempt, dao.checkInAttempt(attempt.id))

        assertEquals(HistoryMutationResult.Success, capsule.manualCheckOut(activePlace, now - 4_000))
        val saved = capsule.checkInNewPlace(draft, location, attempt.id)
        val place = requireNotNull(dao.getPlace(saved))
        assertEquals(draft.notes, place.notes)
        assertEquals(draft.photoUri, place.photoUri)
        assertEquals(setOf("Keep this tag", "check in draft"), repository().tagsForPlace(saved).map { it.name }.toSet())
        assertEquals(saved, repository().activeVisitEvent()?.placeId)
        assertEquals(saved, dao.checkInAttempt(attempt.id)?.matchedPlaceId)
    }

    @Test fun unrelatedInvalidHistoryDoesNotPreventANewCheckIn() = runBlocking {
        val (historicalPlace, currentPlace) = places(2)
        val dao = db().placeDao()
        val session = "older-inverted-visit"
        dao.insertEvent(PlaceEventEntity(
            sessionUuid = session, placeId = historicalPlace,
            eventType = PlaceEventTypes.CHECK_IN, timestamp = 2_000L,
        ))
        dao.insertEvent(PlaceEventEntity(
            sessionUuid = session, placeId = historicalPlace,
            eventType = PlaceEventTypes.CHECK_OUT, timestamp = 1_000L,
        ))
        val original = dao.eventsForSession(session)

        val id = capsule().checkIn(currentPlace, location)

        assertEquals(currentPlace, dao.getEvent(id)?.placeId)
        assertEquals(original, dao.eventsForSession(session))
    }

    @Test fun manualCheckoutUsesOriginalGroupAfterReopenAndUndoRedo() = runBlocking {
        val ids = places(2)
        ids.forEach { rule(it, AlertTrigger.PLACE_CHECK_OUT) }
        val eventId = capsule().checkIn(ids[0], location, geofencePlaceUuids = ids)
        val checkedIn = db().placeDao().getEvent(eventId)!!
        assertEquals(HistoryMutationResult.Success, repository().deleteHistorySession(checkedIn.sessionUuid))
        assertEquals(HistoryMutationResult.Success, repository().undoLatestHistoryAction())
        assertEquals(HistoryMutationResult.Success, repository().redoLatestHistoryAction())
        assertTrue(db().placeDao().listEvents().isEmpty())
        assertEquals(HistoryMutationResult.Success, repository().undoLatestHistoryAction())
        PersonalHubDatabase.resetForTests()
        assertEquals(HistoryMutationResult.Success, capsule().manualCheckOut(ids[0], checkedIn.timestamp + 1000L))
        assertEquals(2, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        assertEquals(2, db().placeDao().listEvents().size)
    }

    @Test fun linkedCandidateDeletionArchivesItAndRetainsOriginalExitRules() = runBlocking {
        val ids = places(2)
        rule(ids[1], AlertTrigger.PLACE_CHECK_OUT)
        capsule().checkIn(ids[0], location, geofencePlaceUuids = ids)
        assertEquals(PlaceDeleteResult.ArchivedBecauseReferenced, repository().deletePlace(ids[1]))
        assertTrue(db().placeDao().getPlace(ids[1])!!.archived)
        capsule().checkOut(ids[0], null)
        assertEquals(1, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        assertEquals(setOf(ids[0]), db().placeDao().listEvents().map { it.placeId }.toSet())
    }
    @Test fun laterSoloVisitDoesNotInheritPreviousCandidatesOrOtherOwnerLinks() = runBlocking {
        val ids = places(3)
        repository().createLink(ids[2], "Finance", "transaction", "unrelated")
        capsule().checkIn(ids[0], location, geofencePlaceUuids = ids.take(2))
        capsule().checkOut(ids[0], null)
        val solo = capsule().checkIn(ids[0], location)
        assertEquals(listOf(ids[0]), repository().geofencePlacesForEvent(solo))
        assertEquals(listOf(ids[0]), repository().geofencePlacesForActiveVisit(ids[0]))
    }

    private suspend fun automaticConfigs(ids: List<String>) {
        ids.forEach { db().placeDao().upsertGeofenceConfig(PlaceGeofenceConfigEntity(
            placeUuid = it, enabled = true, enterEnabled = true, exitEnabled = true,
            enterAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
            exitAction = PlaceGeofenceAction.AUTOMATIC_VISIT.name,
        )) }
    }

    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private fun choiceIntent() = shadowOf(requireNotNull(manager.activeNotifications.single()
        .notification.contentIntent)).savedIntent
    private fun answerIntent(yes: Boolean) = shadowOf(manager.activeNotifications.single().notification
        .actions[if (yes) 0 else 1].actionIntent).savedIntent
    private val away = LocationSample(55.69, 12.56, 10.0)

    @Test fun developerJournalCorrelatesActualPromptResponseAndSuppression() = runBlocking {
        val ids = places(2)
        automaticConfigs(ids)
        val at = System.currentTimeMillis() - 3_000L
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.DWELL, at, location)
        val notification = manager.activeNotifications.single().notification
        assertNotNull(notification.deleteIntent)
        val profile = com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)
        val journal = GeofenceDiagnosticJournal
        fun rows(kind: String) = journal.page(context, profile, kind, 0L, Long.MAX_VALUE, null, null, 50).getJSONArray("rows")
        val pending = rows("notification").getJSONObject(0)
        assertEquals("PENDING", pending.getString("status"))
        assertEquals(ids.first(), pending.getString("place_uuid"))
        assertTrue(pending.getLong("notification_latency_ms") >= 0)
        val outcomes = rows("transition")
        val decisions = (0 until outcomes.length()).map { outcomes.getJSONObject(it).getString("outcome") }
        assertTrue(decisions.contains("ANOTHER_CANDIDATE_SELECTED"))
        assertTrue(decisions.contains("PROMPT_CREATED_CHECK_IN"))
        val question = requireNotNull(GeofenceChoice.read(choiceIntent()))
        assertEquals(GeofenceChoice.Result.NONE, question.choose(context, null, at + 1_000L))
        journal.resetCacheForTests()
        assertEquals("NO", rows("notification").getJSONObject(0).getString("status"))
        assertEquals(0, db().placeDao().listEvents().size)
    }

    @Test fun developerJournalRecordsDismissalWithoutCreatingVisitOrFalseNo() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val at = System.currentTimeMillis() - 3_000L
        PlaceGeofenceReceiver.handleTransitions(context, listOf(id), PlaceGeofenceTransition.DWELL, at, location)
        val dismiss = shadowOf(requireNotNull(manager.activeNotifications.single().notification.deleteIntent)).savedIntent
        assertEquals(PlaceGeofenceReceiver.ACTION_DISMISS, dismiss.action)
        PlaceGeofenceReceiver.recordDismissal(context, dismiss, System.currentTimeMillis())
        val profile = com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)
        fun status() = GeofenceDiagnosticJournal.page(context, profile, "notification", 0L, Long.MAX_VALUE, null, null, 50)
            .getJSONArray("rows").getJSONObject(0).getString("status")
        assertEquals("DISMISSED", status())
        assertTrue(db().placeDao().listEvents().isEmpty())
        PlaceGeofenceReceiver.handleTransitions(context, listOf(id), PlaceGeofenceTransition.EXIT, at + 1_000L, away)
        assertEquals("DISMISSED", status())
        assertTrue(db().placeDao().listEvents().isEmpty())
    }

    @Test fun overlapOffersOneQuestionAndOnlyAnExplicitAnswerCreatesTheVisit() = runBlocking {
        val ids = places(2)
        automaticConfigs(ids)
        val results = PlaceGeofenceReceiver.handleTransitions(context, ids.reversed() + ids, PlaceGeofenceTransition.DWELL, 10_000L)
        assertEquals(ids.toSet(), results.keys)
        assertTrue(results.values.all { it == PlaceGeofenceResult.Success })
        assertTrue(db().placeDao().listEvents().isEmpty())
        val offer = choiceIntent()
        assertEquals(GeofenceChoiceActivity::class.java.name, offer.component!!.className)
        assertTrue(manager.activeNotifications.single().notification.actions.isNullOrEmpty())
        PlaceGeofenceReceiver.handleTransitions(context, listOf(ids[1]), PlaceGeofenceTransition.DWELL, 150_000L)
        assertEquals(offer.data, choiceIntent().data)
        // Reopen the persisted database as a background receiver would after process death.
        PersonalHubDatabase.resetForTests()
        val question = requireNotNull(GeofenceChoice.read(offer))
        assertEquals(ids.toSet(), question.ids.toSet())
        assertEquals(GeofenceChoice.Result.CHOSEN, question.choose(context, ids.last(), 151_000L))
        assertEquals(GeofenceChoice.Result.STALE, question.choose(context, ids.first(), 152_000L))
        val visit = db().placeDao().listEvents().single()
        assertEquals(ids.last(), visit.placeId)
        assertEquals(10_000L, visit.timestamp)
        assertEquals(151_000L, db().placeDao().listGeofenceTransitionLogForBackup().single { it.transition.startsWith("CONFIRMED_") }.createdAt)
        PlaceGeofenceReceiver.handleTransition(context, ids[1], PlaceGeofenceTransition.DWELL, 300_000L)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun distantDwellRecoversAMissedExitOnlyAfterExplicitConfirmation() = runBlocking {
        val ids = places(2)
        val dao = db().placeDao()
        dao.upsertPlace(requireNotNull(dao.getPlace(ids[1])).copy(lat = 55.69))
        automaticConfigs(ids)
        repository().recordManualCheckIn(ids[0], 5_000L)
        // A nearby/uncertain observation must not close the active visit.
        PlaceGeofenceReceiver.handleTransitions(context, listOf(ids[1]), PlaceGeofenceTransition.DWELL, 10_000L,
            away.copy(accuracyM = 150.0))
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue(dao.listGeofenceTransitionLogForBackup().any { it.transition == "DWELL_BLOCKED_ACTIVE" })
        val at = 200_000L
        PlaceGeofenceReceiver.handleTransitions(context, listOf(ids[1]), PlaceGeofenceTransition.DWELL, at, away)
        assertEquals("SWITCH_PENDING", dao.pendingGeofencePrompt()?.transition)
        assertEquals(1, dao.listEvents().size)
        val yes = answerIntent(true)
        PersonalHubDatabase.resetForTests()
        PlaceGeofenceReceiver.answer(context, yes, at + 1_000L)
        PlaceGeofenceReceiver.answer(context, yes, at + 2_000L)
        val events = db().placeDao().listEvents()
        assertEquals(3, events.size)
        assertEquals(ids[1], repository().activeVisitEvent()?.placeId)
        val checkout = events.single { it.eventType == PlaceEventTypes.CHECK_OUT }
        assertEquals(ids[0], checkout.placeId)
        assertEquals(at, checkout.timestamp)
        assertTrue(checkout.notes.orEmpty().contains("Departure time unknown"))
        assertEquals(at, events.single { it.placeId == ids[1] }.timestamp)
        assertNull(db().placeDao().pendingGeofencePrompt())
    }

    @Test fun overlappingDwellStillSuppressesSwitchAndDoesNotMutateHistory() = runBlocking {
        val ids = places(2)
        automaticConfigs(ids)
        repository().recordManualCheckIn(ids[0], 5_000L)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(ids[1]), PlaceGeofenceTransition.DWELL, 10_000L, location)
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(1, db().placeDao().listEvents().size)
        assertEquals(ids[0], repository().activeVisitEvent()?.placeId)
    }

    @Test fun departedDestinationInvalidatesRecoveryAnswer() = runBlocking {
        val ids = places(2)
        val dao = db().placeDao()
        dao.upsertPlace(requireNotNull(dao.getPlace(ids[1])).copy(lat = 55.69))
        automaticConfigs(ids)
        repository().recordManualCheckIn(ids[0], 5_000L)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(ids[1]), PlaceGeofenceTransition.DWELL, 10_000L, away)
        val yes = answerIntent(true)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(ids[1]), PlaceGeofenceTransition.EXIT, 20_000L, location)
        PlaceGeofenceReceiver.answer(context, yes, 21_000L)
        assertEquals(1, dao.listEvents().size)
        assertNull(dao.pendingGeofencePrompt())
    }

    @Test fun adaptiveExitUsesCurrentVisitIdentityAndExistingPromptWithoutDuplicateOrAutomaticCheckout() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val dao = db().placeDao()
        repository().recordManualCheckIn(id, 5_000L)
        val active = requireNotNull(repository().activeVisitEvent())
        val profile = com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)
        val sample = away.copy(capturedAt = 20_000L)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, "obsolete", profile, PlaceGeofenceTransition.EXIT, sample, 20_000L)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, "other", PlaceGeofenceTransition.EXIT, sample, 20_000L)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.EXIT, sample, 60_000L)
        assertNull(dao.pendingGeofencePrompt())
        GeofencePreferences(context).setQuickDeparture(false)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.EXIT, sample, 20_000L)
        assertNull(dao.pendingGeofencePrompt())
        GeofencePreferences(context).setQuickDeparture(true)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.EXIT, sample, 20_000L)
        assertEquals("CHECK_OUT_PENDING", dao.pendingGeofencePrompt()?.transition)
        assertEquals(1, dao.listEvents().size)
        val yes = answerIntent(true)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(id), PlaceGeofenceTransition.EXIT, 21_000L, away)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.EXIT, sample.copy(capturedAt = 22_000L), 22_000L)
        assertEquals(yes.data, answerIntent(true).data)
        assertEquals(1, dao.listGeofenceTransitionLogForBackup().count { it.transition == "EXIT_ADAPTIVE" })
        PlaceGeofenceReceiver.answer(context, yes, 23_000L)
        assertNull(repository().activeVisitEvent())
        assertEquals(listOf(20_000L, 5_000L), dao.listEvents().map { it.timestamp })
    }

    @Test fun adaptiveReentryCancelsStaleCheckoutAndRespectsExitOptOut() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val dao = db().placeDao()
        repository().recordManualCheckIn(id, 5_000L)
        val active = requireNotNull(repository().activeVisitEvent())
        val profile = com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)
        val config = requireNotNull(dao.geofenceConfig(id))
        dao.upsertGeofenceConfig(config.copy(exitEnabled = false))
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.EXIT, away.copy(capturedAt = 20_000L), 20_000L)
        assertNull(dao.pendingGeofencePrompt())
        dao.upsertGeofenceConfig(config)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.EXIT, away.copy(capturedAt = 25_000L), 25_000L)
        val stale = answerIntent(true)
        PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile, PlaceGeofenceTransition.ENTER, location.copy(capturedAt = 35_000L), 35_000L)
        assertNull(dao.pendingGeofencePrompt())
        PlaceGeofenceReceiver.answer(context, stale, 36_000L)
        assertEquals(1, dao.listEvents().size)
        assertEquals(active.eventUuid, repository().activeVisitEvent()?.eventUuid)
    }

    @Test fun firstConfidentInsideFixWithdrawsNativeCheckoutAfterMonitorStarts() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val dao = db().placeDao()
        repository().recordManualCheckIn(id, 5_000L)
        val active = requireNotNull(repository().activeVisitEvent())
        val profile = com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(id), PlaceGeofenceTransition.EXIT, 20_000L, away)
        val pending = requireNotNull(dao.pendingGeofencePrompt())
        val previousAction = answerIntent(true)

        val evidence = AdaptiveDepartureEvidence(location.latitude, location.longitude, 75.0, active.timestamp)
        suspend fun considerInsideFix(at: Long, accuracyM: Double = 5.0) {
            val sample = location.copy(capturedAt = at, accuracyM = accuracyM)
            if (evidence.observe(sample, 30_000L) == AdaptiveDepartureEvidence.Decision.INSIDE) {
                PlaceGeofenceReceiver.handleAdaptiveBoundary(context, id, active.eventUuid, profile,
                    PlaceGeofenceTransition.ENTER, sample, 30_000L)
            }
        }

        considerInsideFix(19_000L)
        considerInsideFix(24_000L, accuracyM = 100.0)
        assertEquals(pending, dao.pendingGeofencePrompt())

        considerInsideFix(28_000L)
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(manager.activeNotifications.isEmpty())
        PlaceGeofenceReceiver.answer(context, previousAction, 31_000L)
        assertEquals(active.eventUuid, repository().activeVisitEvent()?.eventUuid)
        assertEquals(1, dao.listEvents().size)
    }

    @Test fun reentryOlderThanLatestExitCannotWithdrawCheckout() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val dao = db().placeDao()
        repository().recordManualCheckIn(id, 5_000L)
        val ids = listOf(id)
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 20_000L, away)
        val pending = requireNotNull(dao.pendingGeofencePrompt())
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 40_000L, away)

        assertEquals(PlaceGeofenceResult.DuplicateTransition,
            PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.ENTER, 20_000L, location)[id])
        assertEquals(pending, dao.pendingGeofencePrompt())
        assertEquals(PlaceGeofenceResult.DuplicateTransition,
            PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.ENTER, 35_000L, location)[id])
        assertEquals(pending, dao.pendingGeofencePrompt())
        assertEquals(1, manager.activeNotifications.size)

        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.ENTER, 45_000L, location)[id])
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(1, dao.listEvents().size)
    }

    @Test fun reentryOlderThanLatestExitCannotWithdrawDistantArrival() = runBlocking {
        val (previous, destination) = places(2)
        val dao = db().placeDao()
        dao.upsertPlace(requireNotNull(dao.getPlace(destination)).copy(lat = away.latitude))
        automaticConfigs(listOf(previous, destination))
        repository().recordManualCheckIn(previous, 5_000L)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(destination), PlaceGeofenceTransition.DWELL, 20_000L, away)
        val pending = requireNotNull(dao.pendingGeofencePrompt())
        assertEquals("SWITCH_PENDING", pending.transition)
        PlaceGeofenceReceiver.handleTransitions(context, listOf(previous), PlaceGeofenceTransition.EXIT, 40_000L, away)

        assertEquals(PlaceGeofenceResult.DuplicateTransition,
            PlaceGeofenceReceiver.handleTransitions(context, listOf(previous), PlaceGeofenceTransition.ENTER, 35_000L, location)[previous])
        assertEquals(pending, dao.pendingGeofencePrompt())
        assertEquals(1, manager.activeNotifications.size)

        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransitions(context, listOf(previous), PlaceGeofenceTransition.ENTER, 45_000L, location)[previous])
        assertNull(dao.pendingGeofencePrompt())
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(1, dao.listEvents().size)
    }

    @Test fun unreliableExitReentryAndLateResponsesLeaveTheConfirmedVisitOpen() = runBlocking {
        val ids = places(2)
        automaticConfigs(ids)
        repository().recordManualCheckIn(ids[1], 5000)
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 10_000, location)
        assertTrue(manager.activeNotifications.isEmpty())
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 11_000, away)
        val stale = answerIntent(true)
        PlaceGeofenceReceiver.handleTransition(context, ids[1], PlaceGeofenceTransition.ENTER, 160_000)
        assertTrue(manager.activeNotifications.isEmpty())
        PlaceGeofenceReceiver.answer(context, stale, 161_000)
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 180_000, away)
        PlaceGeofenceReceiver.answer(context, answerIntent(false), 181_000)
        assertEquals(1, db().placeDao().listEvents().size)
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 320_000, away)
        assertTrue(manager.activeNotifications.isEmpty())
        PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.EXIT, 900_000, away)
        PlaceGeofenceReceiver.answer(context, answerIntent(true), 905_000)
        assertNull(repository().activeVisitEvent())
        assertEquals(listOf(900_000L, 5000L), db().placeDao().listEvents().map { it.timestamp })
    }

    @Test fun concurrentAnswersCommitOneCanonicalVisit() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.DWELL, 100_000)
        val yes = answerIntent(true)
        coroutineScope {
            List(8) { offset -> launch(Dispatchers.IO) { PlaceGeofenceReceiver.answer(context, yes, 101_000L + offset) } }
        }
        assertEquals(1, db().placeDao().listEvents().size)
        assertEquals(1, db().placeDao().listGeofenceTransitionLogForBackup().count { it.transition == "CONFIRMED_CHECK_IN" })
        assertNull(db().placeDao().pendingGeofencePrompt())
    }

    @Test fun declinedDwellsAndStaleOrReplayedAnswersCannotCreateAVisit() = runBlocking {
        val ids = places(2)
        automaticConfigs(ids)
        PlaceGeofenceReceiver.handleTransition(context, ids[0], PlaceGeofenceTransition.DWELL, 10_000L)
        val stale = answerIntent(true)
        PlaceGeofenceReceiver.answer(context, answerIntent(false), 11_000)
        PlaceGeofenceReceiver.answer(context, stale, 12_000)
        PlaceGeofenceReceiver.handleTransition(context, ids[1], PlaceGeofenceTransition.DWELL, 15_000)
        assertTrue(manager.activeNotifications.isEmpty())
        PlaceGeofenceReceiver.handleTransition(context, ids[1], PlaceGeofenceTransition.DWELL, 700_000)
        val yes = answerIntent(true)
        PlaceGeofenceReceiver.answer(context, stale, 702_000)
        assertEquals(yes.data, answerIntent(true).data)
        PlaceGeofenceReceiver.answer(context, yes, 700_000 + 31 * 60_000L)
        assertTrue(db().placeDao().listEvents().isEmpty())
    }

    @Test fun disablingGlobalOffersWithdrawsTheQuestionAndPreservesBothPlaceModes() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val at = System.currentTimeMillis() - 1000
        PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.DWELL, at)
        val stale = answerIntent(true)
        val settings = GeofencePreferences(context)
        assertEquals(5, settings.dwellMinutes)
        settings.update(false, 10)
        assertTrue(manager.activeNotifications.isEmpty())
        PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.DWELL, at + 150_000)
        assertTrue(manager.activeNotifications.isEmpty())
        settings.update(true, 10)
        PlaceGeofenceReceiver.answer(context, stale, at + 2000)
        assertEquals(10, settings.dwellMinutes)
        assertEquals(PlaceGeofenceAction.AUTOMATIC_VISIT.name, db().placeDao().geofenceConfig(id)?.enterAction)
        assertTrue(db().placeDao().listEvents().isEmpty())
    }

    @Test fun blockedAndroidNotificationsDoNotProduceActionableCandidates() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.DWELL, 12_000)
        assertTrue(manager.activeNotifications.isEmpty())
        assertNull(db().placeDao().pendingGeofencePrompt())
        assertTrue(db().placeDao().listEvents().isEmpty())
    }

    @Test fun failingToMarkAnArrivalRollsBackVisitAndDedupeBeforeRetry() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val db = db()
        val dao = db.placeDao()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""
            CREATE TRIGGER qa_abort_geofence_marker BEFORE UPDATE OF last_enter_at ON place_geofence_configs
            BEGIN SELECT RAISE(ABORT, 'qa geofence marker failure'); END
        """.trimIndent())
        try {
            val result = runCatching {
                PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, 10_000L)
            }
            assertTrue(result.exceptionOrNull() is SQLiteException)
            assertTrue(dao.listEvents().isEmpty())
            assertTrue(dao.listGeofenceTransitionLogForBackup().isEmpty())
            assertNull(dao.geofenceConfig(id)?.lastEnterAt)
            assertEquals(0, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        } finally {
            sql.execSQL("DROP TRIGGER qa_abort_geofence_marker")
        }
        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, 10_000L))
        assertTrue(dao.listEvents().isEmpty())
        assertEquals(1, dao.listGeofenceTransitionLogForBackup().size)
    }

    @Test fun editingGeofenceSettingsPreservesDedupeAcrossTheOldBucketBoundary() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val dao = db().placeDao()
        val staleConfig = requireNotNull(dao.geofenceConfig(id))
        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, 119_900L))
        repository().saveGeofenceConfig(staleConfig.copy(exitAction = PlaceGeofenceAction.NOTIFY.name))
        assertEquals(119_900L, dao.geofenceConfig(id)?.lastEnterAt)
        assertEquals(PlaceGeofenceResult.DuplicateTransition,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, 120_100L))
        assertEquals(1, dao.listGeofenceTransitionLogForBackup().size)
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun passThroughAndOutOfOrderExitNeverOfferOrRecordAVisit() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        val dao = db().placeDao()
        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, 20_000L))
        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.EXIT, 25_000L))
        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.ENTER, 30_000L))
        assertEquals(PlaceGeofenceResult.DuplicateTransition,
            PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.EXIT, 28_000L))
        assertTrue(dao.listEvents().isEmpty())
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(3, dao.listGeofenceTransitionLogForBackup().size)
        assertNull(repository().activeVisitEvent())
    }

    @Test fun dwellSharingItsEnterFixOffersOneCheckInUnlessAnExitSupersedesIt() = runBlocking {
        val (stayed, left) = places(2)
        automaticConfigs(listOf(stayed, left))
        val dao = db().placeDao()
        val enterFixAt = 10_000L
        val dwellDeliveredAt = 310_000L
        for (place in listOf(stayed, left)) {
            assertEquals(PlaceGeofenceResult.Success,
                PlaceGeofenceReceiver.handleTransition(context, place, PlaceGeofenceTransition.ENTER, enterFixAt))
        }
        assertEquals(PlaceGeofenceResult.Success,
            PlaceGeofenceReceiver.handleTransition(context, left, PlaceGeofenceTransition.EXIT, enterFixAt + 1_000L))
        val fix = LocationSample(55.65, 12.52, 10.0, enterFixAt)
        val first = PlaceGeofenceReceiver.handleTransitions(
            context, listOf(stayed, left), PlaceGeofenceTransition.DWELL, enterFixAt, fix)
        assertEquals(PlaceGeofenceResult.Success, first[stayed])
        assertEquals(PlaceGeofenceResult.DuplicateTransition, first[left])
        val replay = PlaceGeofenceReceiver.handleTransitions(
            context, listOf(stayed), PlaceGeofenceTransition.DWELL, enterFixAt, fix)
        assertEquals(PlaceGeofenceResult.DuplicateTransition, replay[stayed])
        assertEquals(stayed, dao.pendingGeofencePrompt()?.placeUuid)
        assertEquals(1, manager.activeNotifications.size)
        assertTrue(dao.listEvents().isEmpty())
        PlaceGeofenceReceiver.answer(context, answerIntent(true), dwellDeliveredAt + 2_000L)
        assertEquals(stayed, dao.listEvents().single().placeId)
    }

    @Test fun editingAnEnabledPlaceRefreshesItsGeofenceAfterTheGeometryChanges() = runBlocking {
        val dao = db().placeDao()
        val office = repository().savePlace(null, "Ufficio QA", null, 55.65, 12.52, 120.0, null, null)
        automaticConfigs(listOf(office))
        val application = shadowOf(context as Application)
        fun refreshes() = application.broadcastIntents.count { it.action == PlaceGeofenceReceiver.ACTION_RESTORE }
        val originalCount = refreshes()
        val registrar = PlaceGeofenceRegistrar(context, dao)

        repository().savePlace(office, "Ufficio QA rinominato", null, 55.65, 12.52, 120.0, null, null)
        assertEquals(originalCount, refreshes())
        assertEquals(120f, registrar.registration().request!!.geofences.single().radius, 0f)

        repository().savePlace(office, "Ufficio QA rinominato", null, 55.66, 12.54, 260.0, null, null)
        assertEquals(originalCount + 1, refreshes())
        val fence = registrar.registration().request!!.geofences.single()
        assertEquals(office, fence.requestId)
        assertEquals(55.66, fence.latitude, 0.000001)
        assertEquals(12.54, fence.longitude, 0.000001)
        assertEquals(260f, fence.radius, 0f)
    }

    @Test fun defaultsRecoverLegacyRowsWithoutOverridingAnExplicitOptOut() = runBlocking {
        val dao = db().placeDao()
        val repo = repository()
        val created = repo.savePlace(null, "New place", null, 55.65, 12.52, null, null, null)
        assertTrue(requireNotNull(dao.geofenceConfig(created)).enabled)
        val (missing, ambiguous, optedOut, directional, archived) = places(5)
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = ambiguous, enabled = false, lastEnterAt = 3))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = directional, enterEnabled = false))
        repo.saveGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = optedOut, enabled = false))
        dao.setPlaceArchived(archived, true, 4)
        val registrar = PlaceGeofenceRegistrar(context, dao)

        val registered = registrar.registration().request!!.geofences.associateBy { it.requestId }
        assertEquals(setOf(created, missing, ambiguous, directional), registered.keys)
        assertEquals(3L, dao.geofenceConfig(ambiguous)?.lastEnterAt)
        assertEquals(0, registered.getValue(directional).transitionTypes and
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_DWELL)
        assertFalse(requireNotNull(dao.geofenceConfig(optedOut)).enabled)
        val snapshot = dao.listGeofenceConfigsForBackup()
        registrar.registration()
        assertEquals(snapshot, dao.listGeofenceConfigsForBackup())

        repo.saveGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = optedOut, enabled = true))
        assertTrue(registrar.registration().request!!.geofences.any { it.requestId == optedOut })
        GeofencePreferences(context).update(false, 5)
        assertNull(registrar.registration().request)
        assertTrue(requireNotNull(dao.geofenceConfig(optedOut)).enabled)
    }

    @Test fun registrationUsesDwellAndKeepsTheActivePlaceWithinThePlatformLimit() = runBlocking {
        val ids = places(102)
        automaticConfigs(ids)
        val dao = db().placeDao()
        val far = ids[100]
        dao.upsertPlace(requireNotNull(dao.getPlace(far)).copy(lat = 56.0))
        repository().recordManualCheckIn(ids.last(), 5_000)
        val registrar = PlaceGeofenceRegistrar(context, dao)
        assertEquals(PlaceGeofenceResult.WaitingForLocation, registrar.registration().result)
        val plan = registrar.registration(location)
        val request = requireNotNull(plan.request)
        assertEquals(PlaceGeofenceResult.CapacityExceeded, plan.result)
        assertEquals(com.google.android.gms.location.GeofencingRequest.INITIAL_TRIGGER_DWELL, request.initialTrigger)
        assertEquals(100, request.geofences.size)
        val snapshot = plan.diagnosticPlan
        val selected = snapshot.getJSONArray("selected")
        assertEquals(99, selected.length())
        assertEquals(request.geofences.map { it.requestId }.filter { it != PlaceGeofenceRegistrar.RENEWAL_FENCE }.toSet(),
            (0 until selected.length()).map { selected.getJSONObject(it).getString("place_uuid") }.toSet())
        assertEquals("ACTIVE_VISIT", selected.getJSONObject(0).getString("reason"))
        assertEquals(100, snapshot.getInt("slot_count"))
        assertEquals(3, snapshot.getInt("excluded_count"))
        assertEquals(PlaceGeofenceRegistrar.RENEWAL_FENCE, snapshot.getJSONObject("technical_fence").getString("id"))
        assertEquals(ids.last(), request.geofences.first().requestId)
        val boundary = request.geofences.single { it.requestId == PlaceGeofenceRegistrar.RENEWAL_FENCE }
        assertEquals(com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT, boundary.transitionTypes)
        assertTrue(request.geofences.filterNot { it == boundary }.all { it.loiteringDelay == 300_000 })
        assertTrue(request.geofences.none { it.requestId == far })
        val moved = registrar.registration(LocationSample(56.0, 12.56, 10.0))
        assertTrue(moved.request!!.geofences.any { it.requestId == far })
        assertEquals(ids.last(), moved.request.geofences.first().requestId)

        GeofencePreferences(context).update(true, 10)
        assertEquals(600_000, registrar.registration().request!!.geofences.first().loiteringDelay)
        GeofencePreferences(context).update(false, 10)
        assertNull(registrar.registration().request)
        assertEquals(102, dao.enabledGeofenceConfigs().size)
    }

    @Test fun reliableOrdinaryFixRecoversCoverageWithoutTechnicalExit() = runBlocking {
        // The field failure: target ~1.8 km from the last technical anchor, radius
        // capped at 1 km. Ordinary location callbacks continued but macro EXIT was absent.
        val now = 1_000_000L
        val anchor = location.copy(capturedAt = now - 60_000L, accuracyM = 42.0)
        val moved = anchor.copy(latitude = anchor.latitude + 1_800.0 / 111_195.0,
            capturedAt = now - 1_000L, accuracyM = 11.0)
        assertTrue(GeofenceCoverage.shouldRecenterForFix(anchor, 1_000.0, moved, now, false))
        val ids = places(102)
        automaticConfigs(ids)
        val dao = db().placeDao()
        val destination = ids.last()
        dao.upsertPlace(requireNotNull(dao.getPlace(destination)).copy(lat = moved.latitude, lon = moved.longitude))
        val registrar = PlaceGeofenceRegistrar(context, dao)
        val original = registrar.registration(anchor).request!!.geofences
        assertTrue(original.none { it.requestId == destination })
        val recovered = registrar.registration(moved, original.mapTo(hashSetOf()) { it.requestId }).request!!.geofences
        assertEquals(100, recovered.size)
        assertTrue(recovered.any { it.requestId == destination })
    }

    @Test fun passiveCoverageUsesFreshDisplacementNotStationaryJitterOrOldFixes() {
        val now = 1_000_000L
        val anchor = location.copy(capturedAt = now - 30_000L, accuracyM = 10.0)
        fun sample(distance: Double, accuracy: Double = 10.0, time: Long = now - 1_000L) =
            anchor.copy(latitude = anchor.latitude + distance / 111_195.0, accuracyM = accuracy, capturedAt = time)
        fun eligible(fix: LocationSample, native: Boolean = false) =
            GeofenceCoverage.shouldRecenterForFix(anchor, 1_000.0, fix, now, native)
        assertFalse(eligible(sample(25.0)))
        assertFalse(eligible(sample(900.0, accuracy = 100.0)))
        assertTrue(eligible(sample(900.0)))
        assertFalse(eligible(sample(1_800.0, time = now - 121_000L)))
        assertFalse(eligible(sample(1_800.0, time = anchor.capturedAt)))
        assertFalse(eligible(sample(1_800.0, accuracy = 301.0)))
        assertFalse(eligible(sample(1_800.0, time = now + 1L)))
        assertTrue(GeofenceCoverage.shouldRecenterForFix(null, null, sample(0.0), now, false))
        // The existing macro path may have older callbacks: it still asks the
        // worker to acquire a fresh anchor, rather than treating an old fix as fresh.
        assertTrue(GeofenceCoverage.shouldRecenterForFix(
            anchor.copy(capturedAt = now - 600_000L), 1_000.0,
            sample(1_800.0, time = now - 180_000L), now, true))
    }

    @Test fun passiveCoveragePendingIntentIsExplicitAndProfileScoped() {
        val a = PlaceGeofenceRegistrar.passiveCoverageIntent(context, "profile-a")
        val b = PlaceGeofenceRegistrar.passiveCoverageIntent(context, "profile-b")
        assertNotEquals(a, b)
        val intent = shadowOf(a).savedIntent
        assertEquals(PlaceGeofenceReceiver::class.java.name, intent.component?.className)
        assertEquals(PlaceGeofenceReceiver.ACTION_COVERAGE_FIX, intent.action)
        assertEquals("profile-a", intent.getStringExtra(PlaceGeofenceRegistrar.PROFILE_ID))
        assertEquals(listOf("profile-a", "position"), intent.data?.pathSegments)
        a.cancel()
        b.cancel()
    }

    @Test fun renewalRadiusIsBoundedAndMakesRoomForLocationUncertainty() {
        assertEquals(1_000f, GeofenceCoverage.coverageRadiusM(2_000.0, 10.0))
        assertEquals(490f, GeofenceCoverage.coverageRadiusM(800.0, 10.0))
        assertEquals(200f, GeofenceCoverage.coverageRadiusM(100.0, 150.0))
        assertEquals(290f, GeofenceCoverage.coverageRadiusM(800.0, 210.0))
    }

    @Test fun contradictorySignalsWithIdenticalFixTimesWithdrawTheOffer() = runBlocking {
        val id = places(1).single()
        automaticConfigs(listOf(id))
        PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.DWELL, 400_000)
        val yes = answerIntent(true)
        PlaceGeofenceReceiver.handleTransition(context, id, PlaceGeofenceTransition.EXIT, 400_000)
        PlaceGeofenceReceiver.answer(context, yes, 401_000)
        assertNull(db().placeDao().pendingGeofencePrompt())
        assertTrue(db().placeDao().listEvents().isEmpty())
    }

    @Test fun backgroundDetectionRequiresPreciseAsWellAsBackgroundLocation() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(context as Application).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertFalse(PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context))
        shadowOf(context as Application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(PlaceGeofenceRegistrar.hasBackgroundLocationPermission(context))
    }

    @Test fun archivedOrUnlocatedAreasCannotMakeAValidSingleArrivalAmbiguous() = runBlocking {
        val ids = places(3)
        automaticConfigs(ids)
        db().placeDao().setPlaceArchived(ids[1], true, 1L)
        db().placeDao().upsertPlace(db().placeDao().getPlace(ids[2])!!.copy(lat = null, lon = null))
        val result = PlaceGeofenceReceiver.handleTransitions(context, ids, PlaceGeofenceTransition.DWELL, 10_000L)
        assertEquals(mapOf(ids[0] to PlaceGeofenceResult.Success), result)
        assertEquals(ids[0], db().placeDao().pendingGeofencePrompt()?.placeUuid)
        assertTrue(db().placeDao().listEvents().isEmpty())
        assertEquals(PlaceGeofenceResult.PlaceMissing,
            PlaceGeofenceReceiver.handleTransition(context, ids[1], PlaceGeofenceTransition.ENTER, 10_000L))
        assertEquals(PlaceGeofenceResult.CoordinatesMissing,
            PlaceGeofenceReceiver.handleTransition(context, ids[2], PlaceGeofenceTransition.ENTER, 10_000L))
    }

}
