package com.gernalix.sostanze.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.InteractionRuleEntity
import com.gernalix.sostanze.data.InteractionTargetKinds
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.domain.NotificationPlan
import com.gernalix.sostanze.domain.startOfDayMs
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SostanzeNotificationWorkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val date = LocalDate.of(2027, 2, 7)
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2027-02-07T09:00:00Z").toEpochMilli()

    @Test fun intakeCancelsTodaysMissedDoseAndKeepsTheNextRegimenDay() = database { db, repository ->
        val id = create(repository, "Synthetic regimen", prn = false)
        val source = SostanzeNotificationPlans(db)
        val due = date.plusDays(1).startOfDayMs(zone)
        val first = NotificationPlan(SostanzeNotificationPlans.MISSED, id, due)
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        assertEquals(listOf(first), scheduled())
        assertTrue(shadowOf(alarmManager()).scheduledAlarms.single().isAllowWhileIdle())
        assertEquals("Synthetic regimen", source.currentLabel(first, due, zone))

        val recordedAt = now + 60_000
        assertTrue(repository.recordIntake(id, recordedAt) is IntakeOutcome.Recorded)
        assertNull(source.currentLabel(first, due, zone))
        assertTrue(SostanzeNotificationWork.reconcile(context, recordedAt, zone))
        val next = first.copy(scheduledForMs = date.plusDays(2).startOfDayMs(zone))
        assertEquals(listOf(next), scheduled())
        assertEquals(listOf(next.scheduledForMs), db.dao().allNotificationState().map { it.scheduledForMs })
    }

    @Test fun refillRestoreDropsLegacyAlarmAndUsesCurrentNameUntilPrescriptionChanges() = database { db, repository ->
        val id = create(repository, "Original name")
        val dateOfPrescription = date.minusDays(8)
        val refill = PrescriptionEntity(
            substanceId = id, prescriptionEpochDay = dateOfPrescription.toEpochDay(),
            quantityPrescribed = 4.0, refillEveryMonths = 1, alertRefill = true,
            packageDoseCount = 4, remainingDoses = 4, doseMg = 1.0,
        )
        val prescriptionId = repository.savePrescription(refill)
        val due = dateOfPrescription.plusMonths(1).startOfDayMs(zone)
        val plan = NotificationPlan(SostanzeNotificationPlans.REFILL, id, due)
        val unrelated = NotificationPlan("private-test-marker", -1L, due)
        repository.saveNotifications(listOf(plan, unrelated))
        scheduleLegacy(plan)

        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        assertEquals(listOf(plan), scheduled())
        val source = SostanzeNotificationPlans(db)
        val old = requireNotNull(repository.substanceById(id))
        repository.saveSubstance(old.copy(name = "Current name"))
        assertEquals("Current name", source.currentLabel(plan, due, zone))

        repository.savePrescription(refill.copy(id = prescriptionId, alertRefill = false))
        assertNull(source.currentLabel(plan, due, zone))
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        assertTrue(scheduled().isEmpty())
        assertEquals(listOf(unrelated.kind), db.dao().allNotificationState().map { it.kind })

        repository.savePrescription(refill.copy(id = prescriptionId))
        val copenhagen = ZoneId.of("Europe/Copenhagen")
        assertTrue(SostanzeNotificationWork.reconcile(context, now, copenhagen))
        val localRefill = plan.copy(scheduledForMs = dateOfPrescription.plusMonths(1).startOfDayMs(copenhagen))
        assertEquals(listOf(localRefill), scheduled())
        assertNull(source.currentLabel(plan, due, copenhagen))
        repository.archiveSubstance(id)
        assertNull(source.currentLabel(localRefill, due, copenhagen))
        assertTrue(SostanzeNotificationWork.reconcile(context, now, copenhagen))
        assertTrue(scheduled().isEmpty())
    }

    @Test fun overlappingInteractionsOnlyAnnounceTheLastBlockEnding() = database { db, repository ->
        val source1 = create(repository, "First source")
        val source2 = create(repository, "Additional source")
        val target = create(repository, "Interaction target")
        repository.saveInteractionRule(
            InteractionRuleEntity(sourceSubstanceId = source1, avoidAfterHours = 2.0, avoidBeforeHours = 0.0),
            InteractionTargetKinds.SPECIFIC, target,
        )
        repository.saveInteractionRule(
            InteractionRuleEntity(sourceSubstanceId = source2, avoidAfterHours = 3.0, avoidBeforeHours = 0.0),
            InteractionTargetKinds.SPECIFIC, target,
        )
        assertTrue(repository.recordIntake(source1, now) is IntakeOutcome.Recorded)
        val old = NotificationPlan(SostanzeNotificationPlans.INTERACTION, target, now + 7_200_000)
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        assertEquals(listOf(old), scheduled())

        val extraAt = now + 3_600_000
        assertTrue(repository.recordIntake(source2, extraAt) is IntakeOutcome.Recorded)
        val latest = old.copy(scheduledForMs = extraAt + 10_800_000)
        val source = SostanzeNotificationPlans(db)
        assertNull(source.currentLabel(old, old.scheduledForMs, zone))
        assertTrue(SostanzeNotificationWork.reconcile(context, extraAt, zone))
        assertEquals(listOf(latest), scheduled())
        assertEquals("Interaction target", source.currentLabel(latest, latest.scheduledForMs, zone))
    }

    @Test fun interactionDeliveryExpiresButAllowsBoundedAndroidDelay() = database { db, repository ->
        val plan = planInteraction(repository)
        val plans = SostanzeNotificationPlans(db)
        val due = plan.scheduledForMs
        val grace = SostanzeNotificationPlans.INTERACTION_GRACE_MS

        assertNull(plans.currentLabel(plan, due - 1, zone))
        assertEquals("Interaction target", plans.currentLabel(plan, due, zone))
        assertEquals("Interaction target", plans.currentLabel(plan, due + grace, zone))
        assertNull(plans.currentLabel(plan, due + grace + 1, zone))
        assertNull(plans.currentLabel(plan, due + 24 * 60 * 60_000L, zone))
    }

    @Test fun reconciliationCancelsExpiredInteractionAndRejectsLateQueuedDelivery() = database { db, repository ->
        val plan = planInteraction(repository)
        val profile = DatabaseProfiles.activeProfileId(context)
        val alarm = SostanzePlannedAlarm(profile, plan)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = context.getSystemService(NotificationManager::class.java)

        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        assertEquals(listOf(plan), scheduled())
        val expired = plan.scheduledForMs + SostanzeNotificationPlans.INTERACTION_GRACE_MS + 1
        assertTrue(SostanzeNotificationWork.reconcile(context, expired, zone))
        assertTrue(scheduled().isEmpty())
        assertTrue(db.dao().allNotificationState().isEmpty())
        assertFalse(SostanzeNotificationWork.deliverPlanned(context, alarm, expired, zone))
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun recentDueInteractionSurvivesRefreshAndIsClaimedOnlyOnce() = database { db, repository ->
        val plan = planInteraction(repository)
        val profile = DatabaseProfiles.activeProfileId(context)
        val alarm = SostanzePlannedAlarm(profile, plan)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val due = plan.scheduledForMs + 60_000L

        // A URI alone (e.g. an old OS broadcast) does not authorize delivery.
        assertFalse(SostanzeNotificationWork.deliverPlanned(context, alarm, due, zone))
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        assertTrue(SostanzeNotificationWork.reconcile(context, due, zone))
        assertNull(db.dao().allNotificationState().single().sentAtMs)
        assertEquals(listOf(plan), scheduled())

        val outcomes = coroutineScope {
            List(2) { async(Dispatchers.IO) {
                SostanzeNotificationWork.deliverPlanned(context, alarm, due, zone)
            } }.map { it.await() }
        }
        assertEquals(1, outcomes.count { it })
        assertEquals(due, db.dao().allNotificationState().single().sentAtMs)
        assertEquals(due, db.dao().allNotificationState().single().sentAtUtc)
        assertEquals("Interaction block ended", notifications.activeNotifications.single()
            .notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        notifications.cancelAll()

        assertTrue(SostanzeNotificationWork.reconcile(context, due + 1, zone))
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone)) // clock rollback
        assertTrue(scheduled().isEmpty())
        assertFalse(SostanzeNotificationWork.deliverPlanned(context, alarm, due + 2, zone))
        assertTrue(notifications.activeNotifications.isEmpty())
        assertEquals(due, db.dao().allNotificationState().single().sentAtMs)
    }

    @Test fun fiftyThreeSimultaneousInteractionEndsProduceOneNotification() = database { db, repository ->
        val source = create(repository, "Cohort source")
        repeat(53) {
            val target = create(repository, "Synthetic target $it")
            repository.saveInteractionRule(
                InteractionRuleEntity(sourceSubstanceId = source, avoidAfterHours = 2.0, avoidBeforeHours = 0.0),
                InteractionTargetKinds.SPECIFIC, target,
            )
        }
        assertTrue(repository.recordIntake(source, now) is IntakeOutcome.Recorded)
        val due = now + 7_200_000L
        val delivered = due + 100_000L
        val profile = DatabaseProfiles.activeProfileId(context)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = context.getSystemService(NotificationManager::class.java)

        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        val plans = scheduled()
        assertEquals(53, plans.size)
        assertTrue(plans.all { it.scheduledForMs == due })
        assertTrue(SostanzeNotificationWork.reconcile(context, delivered, zone))

        // Simulate distinct workers for one batch, plus replays of each URI.
        val outcomes = coroutineScope {
            plans.map { plan -> async(Dispatchers.IO) {
                SostanzeNotificationWork.deliverPlanned(context, SostanzePlannedAlarm(profile, plan), delivered, zone)
            } }.map { it.await() }
        }
        assertEquals(1, outcomes.count { it })
        val notification = notifications.activeNotifications.single().notification
        assertEquals("Interaction blocks ended", notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("53 substances are no longer blocked", notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        val expandedText = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(expandedText.contains("Synthetic target 0"))
        assertTrue(expandedText.contains("more — open Substances"))
        assertEquals(53, db.dao().allNotificationState().count { it.sentAtMs == delivered })
        assertTrue(scheduled().isEmpty())
        notifications.cancelAll()
        assertTrue(SostanzeNotificationWork.reconcile(context, delivered + 1, zone))
        for (plan in plans) {
            assertFalse(SostanzeNotificationWork.deliverPlanned(context, SostanzePlannedAlarm(profile, plan), delivered + 1, zone))
        }
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun cohortDoesNotClaimInvalidMembersOrDistinctDeadlines() = database { db, repository ->
        val source = create(repository, "Cohort source")
        val first = create(repository, "First valid member")
        val second = create(repository, "Second valid member")
        val archived = create(repository, "Archived member")
        val later = create(repository, "Separate deadline")
        for (target in listOf(first, second, archived, later)) {
            repository.saveInteractionRule(
                InteractionRuleEntity(sourceSubstanceId = source, avoidAfterHours = if (target == later) 3.0 else 2.0, avoidBeforeHours = 0.0),
                InteractionTargetKinds.SPECIFIC, target,
            )
        }
        assertTrue(repository.recordIntake(source, now) is IntakeOutcome.Recorded)
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        val planned = scheduled()
        val profile = DatabaseProfiles.activeProfileId(context)
        val due = now + 7_200_000L
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = context.getSystemService(NotificationManager::class.java)
        repository.archiveSubstance(archived)
        assertTrue(SostanzeNotificationWork.deliverPlanned(context,
            SostanzePlannedAlarm(profile, planned.single { it.entityId == first }), due, zone))
        assertEquals(setOf(first, second), db.dao().allNotificationState().filter { it.sentAtMs != null }.map { it.entityId }.toSet())
        assertEquals("2 substances are no longer blocked", notifications.activeNotifications.single()
            .notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(SostanzeNotificationWork.reconcile(context, due, zone))
        val next = planned.single { it.entityId == later }
        assertEquals(listOf(next), scheduled())
        assertFalse(SostanzeNotificationWork.deliverPlanned(context,
            SostanzePlannedAlarm(profile, next), due, zone))
        assertTrue(SostanzeNotificationWork.deliverPlanned(context,
            SostanzePlannedAlarm(profile, next), next.scheduledForMs, zone))
        assertEquals(2, notifications.activeNotifications.size)
    }

    @Test fun cancelledInteractionCannotBeRevivedByQueuedUri() = database { db, repository ->
        val plan = planInteraction(repository)
        val alarm = SostanzePlannedAlarm(DatabaseProfiles.activeProfileId(context), plan)
        assertTrue(SostanzeNotificationWork.reconcile(context, now, zone))
        val rule = db.dao().allInteractionRules().single()
        repository.deleteInteractionRule(rule.id)
        assertTrue(SostanzeNotificationWork.reconcile(context, now + 60_000L, zone))
        assertTrue(scheduled().isEmpty())
        assertFalse(SostanzeNotificationWork.deliverPlanned(context, alarm, plan.scheduledForMs, zone))
        assertTrue(db.dao().allNotificationState().isEmpty())
    }

    private suspend fun planInteraction(repository: SostanzeRepository): NotificationPlan {
        val source = create(repository, "Interaction source")
        val target = create(repository, "Interaction target")
        repository.saveInteractionRule(
            InteractionRuleEntity(sourceSubstanceId = source, avoidAfterHours = 2.0, avoidBeforeHours = 0.0),
            InteractionTargetKinds.SPECIFIC, target,
        )
        assertTrue(repository.recordIntake(source, now) is IntakeOutcome.Recorded)
        return NotificationPlan(SostanzeNotificationPlans.INTERACTION, target, now + 7_200_000L)
    }

    @Test fun queuedRandomAlarmChecksCurrentScheduleAndSubstanceBeforePosting() = database { _, repository ->
        val id = create(repository, "Previous name")
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val profile = DatabaseProfiles.activeProfileId(context)
        val start = System.currentTimeMillis() + 60_000L

        SostanzeNotificationScheduler.saveRandomAlertConfig(
            context, id, "Previous name", true, 1, SostanzeRandomAlertWindow.HOUR, start,
        ) { 5_000L }
        val scheduled = shadowOf(alarmManager()).scheduledAlarms.single()
        assertTrue(scheduled.isAllowWhileIdle())
        val operation = requireNotNull(scheduled.operation)
        val intent = shadowOf(operation).savedIntent
        val first = SostanzeRandomAlarm(profile, id, start + 5_000L)
        assertEquals(first, SostanzeRandomAlarm.fromUri(intent.data))
        assertEquals(first.action, intent.action)

        SostanzeNotificationScheduler.postRandomIfCurrent(context, first, start)
        SostanzeNotificationScheduler.postRandomIfCurrent(context, first.copy(profile = "another-profile"), first.fireAtMs)
        assertTrue(notifications.activeNotifications.isEmpty())

        val old = requireNotNull(repository.substanceById(id))
        repository.saveSubstance(old.copy(name = "Current name"))
        SostanzeNotificationScheduler.postRandomIfCurrent(context, first, first.fireAtMs)
        assertEquals("Current name", notifications.activeNotifications.single()
            .notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        notifications.cancelAll()

        SostanzeNotificationScheduler.saveRandomAlertConfig(
            context, id, "Current name", true, 1, SostanzeRandomAlertWindow.HOUR, first.fireAtMs + 1,
        ) { 10_000L }
        val second = first.copy(fireAtMs = first.fireAtMs + 10_001L)
        SostanzeNotificationScheduler.postRandomIfCurrent(context, first, second.fireAtMs)
        assertTrue(notifications.activeNotifications.isEmpty())

        SostanzeNotificationScheduler.saveRandomAlertConfig(
            context, id, "Current name", false, 1, SostanzeRandomAlertWindow.HOUR, second.fireAtMs + 1,
        )
        SostanzeNotificationScheduler.postRandomIfCurrent(context, second, second.fireAtMs + 1)
        assertTrue(notifications.activeNotifications.isEmpty())

        SostanzeNotificationScheduler.saveRandomAlertConfig(
            context, id, "Current name", true, 1, SostanzeRandomAlertWindow.HOUR, second.fireAtMs,
        ) { 5_000L }
        repository.archiveSubstance(id)
        val third = second.copy(fireAtMs = second.fireAtMs + 5_000L)
        SostanzeNotificationScheduler.postRandomIfCurrent(context, third, third.fireAtMs)
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun disableWinsOverAConcurrentRestoreThatWasAlreadyReplanning() = database { _, repository ->
        val id = create(repository, "Test reminder")
        val startsAt = System.currentTimeMillis() + 60_000L
        val window = SostanzeRandomAlertWindow.HOUR
        val scheduler = SostanzeNotificationScheduler
        scheduler.saveRandomAlertConfig(context, id, "Test reminder", true, 1, window, startsAt) { 500L }
        scheduler.retireRandomAlerts(context)

        val restoreReadConfig = CountDownLatch(1)
        val allowRestoreToFinish = CountDownLatch(1)
        val disableStarted = CountDownLatch(1)
        coroutineScope {
            val restore = async(Dispatchers.IO) {
                scheduler.restoreRandomAlerts(context, startsAt + 1_000L) {
                    restoreReadConfig.countDown()
                    check(allowRestoreToFinish.await(5, TimeUnit.SECONDS))
                    10_000L
                }
            }
            try {
                assertTrue(restoreReadConfig.await(5, TimeUnit.SECONDS))
                val disable = async(Dispatchers.IO) {
                    disableStarted.countDown()
                    scheduler.saveRandomAlertConfig(context, id, "Test reminder", false, 1, window, startsAt + 1_001L)
                }
                assertTrue(disableStarted.await(5, TimeUnit.SECONDS))
                assertNull(withTimeoutOrNull(300L) { disable.await() })
                allowRestoreToFinish.countDown()
                restore.await()
                disable.await()
            } finally {
                allowRestoreToFinish.countDown()
            }
        }

        val saved = SostanzeRandomAlertStore.read(context, id)
        assertFalse(saved.enabled)
        assertTrue(saved.scheduledAtMs.isEmpty())
        assertTrue(shadowOf(alarmManager()).scheduledAlarms.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun alarmBroadcastsForTheSameOccurrenceKeepOneExpeditedJob() {
        WorkManager.initialize(context, Configuration.Builder().setExecutor { }.build())
        val manager = WorkManager.getInstance(context)
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val profile = DatabaseProfiles.activeProfileId(context)
        val alarm = SostanzePlannedAlarm(profile, NotificationPlan(SostanzeNotificationPlans.MISSED, 1, now))
        val uri = alarm.uri()
        val workName = "sostanze-deliver:$uri"
        val intent = Intent(context, SostanzeNotificationReceiver::class.java)
            .setAction(ACTION_PLANNED_ALERT)
            .setData(uri)
        val receiver = SostanzeNotificationReceiver()
        fun workId() = manager.getWorkInfosForUniqueWork(workName).get(5, TimeUnit.SECONDS).single().id

        try {
            receiver.onReceive(context, intent)
            val first = workId()
            val job = scheduler.allPendingJobs.single()
            assertTrue(job.isExpedited)

            receiver.onReceive(context, intent)
            assertEquals(first, workId())
            assertEquals(job.id, scheduler.allPendingJobs.single().id)
        } finally {
            manager.cancelUniqueWork(workName).result.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun refreshBurstKeepsOnlyTheLatestRequestWithoutDiscardingSystemRestore() {
        WorkManager.initialize(context, Configuration.Builder().setExecutor { }.build())
        val manager = WorkManager.getInstance(context)
        val restoreName = "sostanze-refresh-notifications"
        val reconcileName = "sostanze-reconcile-notifications"
        fun unfinished(name: String) = manager.getWorkInfosForUniqueWork(name)
            .get(5, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        try {
            SostanzeNotificationWork.refresh(context, restoreRandom = true).result.get(5, TimeUnit.SECONDS)
            val restoreId = unfinished(restoreName).single().id
            SostanzeNotificationWork.refresh(context).result.get(5, TimeUnit.SECONDS)
            val firstRefreshId = unfinished(reconcileName).single().id

            val requests = List(24) { SostanzeNotificationWork.refresh(context) }
            requests.forEach { it.result.get(5, TimeUnit.SECONDS) }
            val latestRefreshId = unfinished(reconcileName).single().id
            assertTrue(firstRefreshId != latestRefreshId)
            assertEquals(restoreId, unfinished(restoreName).single().id)

            SostanzeNotificationWork.refresh(context, restoreRandom = true).result.get(5, TimeUnit.SECONDS)
            assertTrue(restoreId != unfinished(restoreName).single().id)
            assertEquals(latestRefreshId, unfinished(reconcileName).single().id)
        } finally {
            manager.cancelUniqueWork(restoreName).result.get(5, TimeUnit.SECONDS)
            manager.cancelUniqueWork(reconcileName).result.get(5, TimeUnit.SECONDS)
        }
    }

    private fun alarmManager(): AlarmManager = requireNotNull(context.getSystemService(AlarmManager::class.java))

    private fun scheduled(): List<NotificationPlan> = shadowOf(alarmManager()).scheduledAlarms.map { alarm ->
        val intent = shadowOf(requireNotNull(alarm.operation)).savedIntent
        requireNotNull(SostanzePlannedAlarm.fromUri(intent.data)).plan
    }

    private fun scheduleLegacy(plan: NotificationPlan) {
        val identity = "${plan.kind}:${plan.entityId}:${plan.scheduledForMs}"
        val intent = Intent(context, SostanzeNotificationReceiver::class.java)
            .setAction("com.gernalix.sostanze.NOTIFY.$identity")
            .setData(HubDeepLinkContract.featureUri("sostanze", "notification", identity))
        val pending = PendingIntent.getBroadcast(context, identity.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE)
        alarmManager().set(AlarmManager.RTC_WAKEUP, plan.scheduledForMs, pending)
    }

    private suspend fun create(repository: SostanzeRepository, name: String, prn: Boolean = true): Long =
        (repository.saveSubstance(SubstanceEntity(
            name = name, type = SubstanceTypes.FARMACO,
            stockCurrent = 10.0, stockUnit = "mg", dosePerIntake = 1.0, doseUnit = "mg",
            dailyFrequency = 1, startEpochDay = date.minusDays(1).toEpochDay(), forever = true, prn = prn,
        )) as SubstanceSaveOutcome.Saved).id

    private fun database(block: suspend (PersonalHubDatabase, SostanzeRepository) -> Unit) = runBlocking {
        PersonalHubDatabase.resetForTests()
        val db = PersonalHubDatabase.get(context)
        try {
            block(db, SostanzeRepository(db))
        } finally {
            PersonalHubDatabase.resetForTests()
            context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        }
    }
}
