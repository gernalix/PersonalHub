package com.example.multitimetracker

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.api.TimerProfileRuntime
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.model.TimeFenceScope
import com.example.multitimetracker.model.TimeFenceTrigger
import com.example.multitimetracker.model.TimedTagNotificationType
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.CriticalDataCounts
import com.example.multitimetracker.persistence.CriticalDataGuard
import com.example.multitimetracker.persistence.DataIntegrityGate
import com.example.multitimetracker.util.CapsuleWriteApi
import com.example.multitimetracker.widget.QuickEventWidgetPrefs
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(CapsuleWriteApi::class)
class ProfileRuntimeIsolationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun resetProfiles() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("random_timer_runs", 0).edit().clear().commit()
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("quick_event_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("critical_data_guard", Context.MODE_PRIVATE).edit().clear().commit()
        setActive("personal")
    }

    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("random_timer_runs", 0).edit().clear().commit()
        context.getSharedPreferences("personalhub_profiles", 0).edit().clear().commit()
    }

    @Test
    fun emptyProfileDoesNotInheritTheOtherProfilesIntegrityBaseline() {
        val personalCounts = CriticalDataCounts(sessions = 5, tags = 2)
        CriticalDataGuard.rememberLastGood(context, personalCounts)
        // The fixture changes the active registry identity with a separately empty canonical database.
        setActive("work")
        assertNull(CriticalDataGuard.lastGood(context))
        val result = DataIntegrityGate.runCriticalChecks(context)
        assertTrue(result.technicalReport.orEmpty(), result.ok)
        assertEquals(0L, CriticalDataGuard.lastGood(context)?.sessions)

        setActive("personal")
        assertEquals(personalCounts, CriticalDataGuard.lastGood(context))
        val loss = DataIntegrityGate.runCriticalChecks(context)
        assertFalse(loss.ok)
        assertTrue(loss.technicalReport.orEmpty().contains("sessions: 5 -> 0"))
    }

    @Test
    fun alreadyCreatedEmptyProfileIgnoresUnattributedLegacyBaseline() {
        val legacy = context.getSharedPreferences("critical_data_guard", Context.MODE_PRIVATE)
        legacy.edit().putString("last_counts_json", CriticalDataCounts(sessions = 5).toJson().toString()).commit()
        setActive("work")
        val result = DataIntegrityGate.runCriticalChecks(context)
        assertTrue(result.technicalReport.orEmpty(), result.ok)
        assertEquals(0L, CriticalDataGuard.lastGood(context)?.sessions)
        assertFalse(legacy.contains("last_counts_json"))
    }

    @Test
    fun upgradeWithOnlyPersonalProfilePreservesLegacyLossDetection() {
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        val counts = CriticalDataCounts(sessions = 5)
        context.getSharedPreferences("critical_data_guard", Context.MODE_PRIVATE).edit()
            .putString("last_counts_json", counts.toJson().toString()).commit()
        assertEquals(counts, CriticalDataGuard.lastGood(context))
        val loss = DataIntegrityGate.runCriticalChecks(context)
        assertFalse(loss.ok)
        assertTrue(loss.technicalReport.orEmpty().contains("sessions: 5 -> 0"))
    }

    @Test
    fun uninitializedNonPersonalStoreDoesNotSeedPersonalLegacyRuns() {
        context.getSharedPreferences("random_timer_runs", 0).edit().putStringSet("ids", setOf("9"))
            .putInt("target_9", 15).commit()
        setActive("work")
        assertTrue(RandomTimerStore.randomSessionIds(context).isEmpty())
        assertNull(RandomTimerStore.targetMinutes(context, 9))
        // This fixture exercises the identity guard, not a physical database swap.
        setActive("personal")
        assertEquals(setOf(9L), RandomTimerStore.randomSessionIds(context))
        assertEquals(15, RandomTimerStore.targetMinutes(context, 9))
    }

    @Test
    fun widgetTargetCannotResolveAnIdenticalIdInAnotherProfile() {
        val target = QuickEventTarget.Template(42)
        QuickEventWidgetPrefs.save(context, 7, target)
        assertEquals(target, QuickEventWidgetPrefs.read(context, 7))

        setActive("work")
        assertNull(QuickEventWidgetPrefs.read(context, 7))
    }

    @Test
    fun timerAlarmAndNotificationIntentsAreAcceptedOnlyForTheirProfile() {
        val personal = Intent().putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, "personal")
        val work = Intent().putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, "work")
        assertTrue(TimeFenceTimerReceiver.isForActiveProfile(context, personal))
        assertFalse(TimeFenceTimerReceiver.isForActiveProfile(context, work))

        setActive("work")
        assertFalse(TimeFenceTimerReceiver.isForActiveProfile(context, personal))
        assertTrue(TimeFenceTimerReceiver.isForActiveProfile(context, work))
    }

    @Test
    fun queuedCompletionLeavesCurrentProfilesSessionOpen() = runBlocking {
        val start = System.currentTimeMillis() - 120_000
        val expectedEnd = start + 60_000
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Work session", start, null, emptySet(), expectedEnd)
        val alarm = timerIntent(TimeFenceTimerReceiver.ACTION_FIRE_TIMED_SESSION, "personal")
            .putExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, id)
        assertTrue(TimeFenceTimerReceiver.isForActiveProfile(context, alarm))
        setActive("work")

        TimeFenceTimerReceiver().dispatch(context, alarm)
        assertNull(core.readSessionById(id)?.endMs)

        alarm.putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, "work")
        TimeFenceTimerReceiver().dispatch(context, alarm)
        assertEquals(expectedEnd, core.readSessionById(id)?.endMs)
    }

    @Test
    fun queuedAcknowledgementCannotDismissCurrentProfilesNotification() = runBlocking {
        val action = timerIntent(TimeFenceTimerReceiver.ACTION_ACK_TIMED_SESSION, "personal")
            .putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, 410)
        assertTrue(TimeFenceTimerReceiver.isForActiveProfile(context, action))
        setActive("work")
        postNotification(410)
        val workAction = acknowledgementFrom(activeNotifications().single().notification)

        TimeFenceTimerReceiver().dispatch(context, action)
        assertEquals(listOf(410), activeNotificationIds())

        TimeFenceTimerReceiver().dispatch(context, workAction)
        assertTrue(activeNotificationIds().isEmpty())
    }

    @Test
    fun duplicateRandomOccurrenceCannotPostAfterDismissalAndDedupeWindow() = runBlocking {
        grantNotificationPermission()
        val due = System.currentTimeMillis() - 1_000
        val rule = randomRule(due)
        saveRules(listOf(rule))
        val alarm = randomAlarm(rule, due, 470)
        val receiver = TimeFenceTimerReceiver()
        receiver.dispatch(context, alarm) { _, _ ->
            receiver.dispatch(context, alarm) { _, _ -> null }
            null
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        val first = manager.activeNotifications.single()
        manager.cancel(first.tag, first.id)
        PersonalHubDatabase.closeInstance()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        receiver.dispatch(context, alarm) { _, _ -> error("A claimed occurrence reached link lookup") }
        assertTrue(manager.activeNotifications.isEmpty())
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT count(*) FROM mutation_events WHERE actor_source='timer_random_alarm'",
        ).use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
    }

    @Test
    fun bootSnapshotCannotCloseTheMountedProfilesSameLocalId() {
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Personal", now - 120_000, null, emptySet(), now - 60_000)
        saveRules(listOf(randomRule(now + 60_000)))
        TimeFenceRestoreReceiver.restoreActiveProfile(context) {
            // This fixture keeps the same synthetic connection to model the reused local ID.
            setActive("work")
            core.updateSessionTimes(id, now - 100_000, null)
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
                "UPDATE sessions SET title='Work', expected_end_ms=? WHERE id=?", arrayOf(now - 1_000, id),
            )
        }
        assertEquals("Work", core.readSessionById(id)?.title)
        assertNull(core.readSessionById(id)?.endMs)
    }

    @Test
    fun bootRestoreLeavesARealMountedProfileBehindTheRestartBarrier() {
        context.getSharedPreferences("personalhub_profiles", 0).edit().clear().commit()
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        val id = core.insertSession("Other profile", now - 120_000, null, emptySet(), now - 60_000)
        val other = DatabaseProfiles.create(context, "Other", com.gernalix.personalhub.core.database.DatabaseProfileInitMode.CLONE_CURRENT)
        core.updateSessionMeta(id, "Original profile", emptySet())
        saveRules(listOf(randomRule(now + 60_000)))
        withHostDirectorySync {
            assertFalse(TimeFenceRestoreReceiver.restoreActiveProfile(context) {
                assertTrue(DatabaseProfiles.switch(context, other.id))
            })
        }
        assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
        // Simulate the new process only after proving the old runtime returned without reading.
        DatabaseGate.resume()
        assertEquals("Other profile", core.readSessionById(id)?.title)
        assertNull(core.readSessionById(id)?.endMs)
        assertTrue(TimeFenceRestoreReceiver.restoreActiveProfile(context))
        assertEquals(now - 60_000, core.readSessionById(id)?.endMs)
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query("PRAGMA foreign_key_check").use {
            assertFalse(it.moveToFirst())
        }
    }

    @Test
    fun expiryDoesNotOverwriteAnInterleavedStop() {
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        val start = now - 120_000
        val id = core.insertSession("Timer", start, null, emptySet(), now - 60_000)
        val manualStop = start + 1_000
        TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = false, afterSelection = {
            core.updateSessionTimes(id, start, manualStop)
        })
        assertEquals(manualStop, core.readSessionById(id)?.endMs)
    }

    @Test
    fun expiryCommittedBeforeInterruptionCanRequestItsPendingNotification() {
        grantNotificationPermission()
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        val id = core.insertSession("", now - 120_000, null, emptySet(), now - 60_000)
        RandomTimerStore.saveRun(context, id, 1)
        org.junit.Assert.assertThrows(AssertionError::class.java) {
            TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true,
                beforeDispatch = { throw AssertionError("synthetic interruption before dispatch") })
        }
        assertEquals(now - 60_000, core.readSessionById(id)?.endMs)
        assertTrue(activeNotificationIds().isEmpty())
        PersonalHubDatabase.closeInstance()
        assertTrue(TimeFenceRestoreReceiver.restoreActiveProfile(context))
        assertEquals(listOf(id.toInt()), activeNotificationIds())
        val notice = activeNotifications().single().notification
        val tap = contentIntentAfterSystemUiClick(notice)
        assertEquals(id, tap.getLongExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, -1))
        assertEquals(now - 60_000, tap.getLongExtra(TimeFenceFullScreenActivity.EXTRA_RANDOM_DEADLINE, -1))
        assertEquals(notice.contentIntent, notice.actions.single().actionIntent)
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query("PRAGMA foreign_key_check").use {
            assertFalse(it.moveToFirst())
        }
    }

    @Test
    fun explicitQuestionRequiresTheSameProfileDeadlineAndUnansweredCompletion() {
        val deadline = System.currentTimeMillis() - 60_000
        val core = DefaultSessionCore(context)
        val id = core.insertSession("", deadline - 60_000, deadline, emptySet(), deadline)
        RandomTimerStore.saveRun(context, id, 1)
        val row = requireNotNull(core.readSessionById(id))
        val question = RandomTimerQuestion(id, deadline)
        RandomTimerStore.dismissResult(context, row)
        assertNull(RandomTimerStore.resultToPrompt(context, listOf(row)))
        assertNull(question.resolve(context, "work") { fail("Different profile") })
        assertNull(question.copy(deadlineMs = deadline + 1).resolve(context, "personal") { fail("Stale completion") })
        assertEquals(row, question.resolve(context, "personal") { RandomTimerStore.markAnswered(context, it.id) })
        assertNull(question.resolve(context, "personal") { fail("Already answered") })
    }

    @Test
    fun expiryRollsBackIfItsPendingReceiptCannotCommit() {
        grantNotificationPermission()
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        val id = core.insertSession("", now - 120_000, null, emptySet(), now - 60_000)
        RandomTimerStore.saveRun(context, id, 1)
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val revisions = com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
        val before = revisions.track(db, "*")
        db.execSQL("""
            CREATE TEMP TRIGGER reject_expiry_receipt BEFORE INSERT ON mutation_events
            WHEN NEW.actor_source='timer_expiry_runtime'
            BEGIN SELECT RAISE(ABORT,'synthetic receipt failure'); END
        """.trimIndent())
        try {
            val failure = org.junit.Assert.assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true)
            }
            assertTrue(requireNotNull(failure.message).contains("synthetic receipt failure"))
            assertNull(core.readSessionById(id)?.endMs)
            assertEquals(before, revisions.read(db, "*"))
            assertTrue(activeNotificationIds().isEmpty())
        } finally {
            db.execSQL("DROP TRIGGER reject_expiry_receipt")
        }
        assertTrue(TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true))
        assertEquals(now - 60_000, core.readSessionById(id)?.endMs)
        assertFalse(before == revisions.read(db, "*"))
        DatabaseGate.access {
            db.query("PRAGMA quick_check").use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test
    fun expiryRemainsPendingWhilePermissionIsCertainlyDenied() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        val id = core.insertSession("", now - 120_000, null, emptySet(), now - 60_000)
        RandomTimerStore.saveRun(context, id, 1)
        TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true)
        assertEquals(now - 60_000, core.readSessionById(id)?.endMs)
        assertTrue(activeNotificationIds().isEmpty())
        grantNotificationPermission()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true)
        assertEquals(listOf(id.toInt()), activeNotificationIds())
    }

    @Test
    fun pendingExpiryClaimDoesNotReplayAndLaterEditInvalidatesUnclaimedExpiry() {
        grantNotificationPermission()
        val now = System.currentTimeMillis()
        val core = DefaultSessionCore(context)
        fun expired(): Long {
            val id = core.insertSession("", now - 120_000, null, emptySet(), now - 60_000)
            RandomTimerStore.saveRun(context, id, 1)
            return id
        }
        val claimed = expired()
        org.junit.Assert.assertThrows(AssertionError::class.java) {
            TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true,
                beforeRequest = { throw AssertionError("synthetic interruption after durable claim") })
        }
        assertEquals(now - 60_000, core.readSessionById(claimed)?.endMs)
        val edited = expired()
        org.junit.Assert.assertThrows(AssertionError::class.java) {
            TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true,
                beforeDispatch = { throw AssertionError("synthetic interruption before claim") })
        }
        core.updateSessionMeta(edited, "Intervening edit", emptySet())
        core.updateSessionMeta(edited, "", emptySet())
        PersonalHubDatabase.closeInstance()
        repeat(2) { TimedSessionSupport.reconcileExpiredSessions(context, emptyList(), now, notify = true) }
        assertTrue(activeNotificationIds().isEmpty())
        val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
        db.query("SELECT event_type FROM mutation_events WHERE actor_source='timer_expiry_runtime' ORDER BY event_type").use {
            val events = buildList { while (it.moveToNext()) add(it.getString(0)) }
            assertEquals(listOf("timer.expiry.attempted", "timer.expiry.discarded", "timer.expiry.pending", "timer.expiry.pending"), events)
        }
        db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test
    fun randomAlertDoesNotPublishAfterProfileChangesDuringLinkLookup() = runBlocking {
        grantNotificationPermission()
        val due = System.currentTimeMillis() - 1_000
        val rule = randomRule(due)
        saveRules(listOf(rule))
        val alarm = randomAlarm(rule, due, 411)
        TimeFenceTimerReceiver().dispatch(context, alarm) { _, _ ->
            yield()
            setActive("work")
            null
        }
        assertTrue(activeNotificationIds().isEmpty())

        TimeFenceTimerReceiver().dispatch(context, randomAlarm(rule, due, 411, "work")) { _, _ -> null }
        assertEquals(listOf(411), activeNotificationIds())
    }

    @Test
    fun randomAlarmIsRejectedAfterTheRuleIsDisabledDeletedOrRescheduled() = runBlocking {
        grantNotificationPermission()
        val due = System.currentTimeMillis() - 1_000
        val rule = randomRule(due)
        val alarm = randomAlarm(rule, due, 421)
        val oldPlans = listOf(
            listOf(rule.copy(isEnabled = false)),
            listOf(rule.copy(isDeleted = true)),
            listOf(rule.copy(randomAlertsEnabled = false)),
            listOf(rule.copy(randomAlertScheduledAtMs = listOf(due + 60_000))),
            listOf(rule.copy(randomAlertIdentity = "replacement")),
            listOf(rule.copy(id = 9)),
        )
        for (rules in oldPlans) {
            saveRules(rules)
            TimeFenceTimerReceiver().dispatch(context, alarm) { _, _ -> error("Obsolete rule reached link lookup") }
            assertTrue(activeNotificationIds().isEmpty())
        }
    }

    @Test
    fun randomAlarmUsesTheSavedMessageAndRechecksAfterLinkLookup() = runBlocking {
        grantNotificationPermission()
        val due = System.currentTimeMillis() - 1_000
        val rule = randomRule(due).copy(message = "Current message")
        saveRules(listOf(rule))
        val alarm = randomAlarm(rule, due, 422)

        TimeFenceTimerReceiver().dispatch(context, alarm) { _, _ ->
            yield()
            saveRules(listOf(rule.copy(isEnabled = false)))
            null
        }
        assertTrue(activeNotificationIds().isEmpty())

        saveRules(listOf(rule))
        TimeFenceTimerReceiver().dispatch(context, alarm) { _, anchor ->
            assertEquals(CanonicalIdentityCapsule(context).canonicalId("snapshot.timeFenceRules", rule.id), anchor.canonicalId)
            null
        }
        val posted = activeNotifications().single().notification
        assertEquals("Current message", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun savingAPlanUpdatesPlatformAlarmsOnlyAfterItsCommit() {
        val due = System.currentTimeMillis() + 25_000
        val rule = randomRule(due)
        val manager = shadowOf(context.getSystemService(AlarmManager::class.java))
        val reconcile = { before: List<TimeFenceRule>, after: List<TimeFenceRule> ->
            assertEquals(after, SnapshotStore.load(context)?.timeFenceRules)
            TimeFenceTimerScheduler.reconcileCommittedRandomAlerts(context, before, after)
        }
        saveRules(listOf(rule), reconcile)
        val scheduled = manager.scheduledAlarms.single().operation
        val savedIntent = shadowOf(scheduled).savedIntent
        assertEquals(randomAlarm(rule, due, 0).data, savedIntent.data)

        val duplicate = runCatching { saveRules(listOf(rule, rule), reconcile) }
        assertTrue(duplicate.isFailure)
        assertEquals(listOf(scheduled), manager.scheduledAlarms.map { it.operation })

        saveRules(listOf(rule.copy(isEnabled = false)), reconcile)
        assertTrue(manager.scheduledAlarms.isEmpty())
    }

    @Test
    fun acknowledgementAcceptsSignedNotificationIds() = runBlocking {
        for (id in listOf(-1, 0)) {
            postNotification(id)
            assertEquals(listOf(id), activeNotificationIds())
            val action = acknowledgementFrom(activeNotifications().single().notification)
            TimeFenceTimerReceiver().dispatch(context, action)
            assertTrue(activeNotificationIds().isEmpty())
        }
    }

    @Test
    fun sessionExpiryKeepsDistinctLongIdsWithIdenticalLowBits() = runBlocking {
        grantNotificationPermission()
        val now = System.currentTimeMillis()
        val deadline = now - 60_000
        val start = deadline - 60_000
        val first = 10425L
        val second = first + (1L shl 32)
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        for (id in listOf(first, second)) {
            db.execSQL("""
                INSERT INTO sessions(id, title, start_ms, expected_end_ms, created_at_ms, updated_at_ms)
                VALUES (?, '', ?, ?, ?, ?)
            """.trimIndent(), arrayOf(id, start, deadline, now, now))
            RandomTimerStore.saveRun(context, id, 1)
        }

        for (id in listOf(first, second, second)) {
            TimeFenceTimerReceiver().dispatch(context,
                timerIntent(TimeFenceTimerReceiver.ACTION_FIRE_TIMED_SESSION, "personal")
                    .putExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, id))
        }
        assertEquals(listOf(first.toInt(), first.toInt()), activeNotificationIds())
        val targets = activeNotifications().map {
            contentIntentAfterSystemUiClick(it.notification).getLongExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, -1)
        }
        assertEquals(setOf(first, second), targets.toSet())
        db.query("SELECT COUNT(*) FROM mutation_events WHERE event_type='timer.expiry.requested'").use {
            assertTrue(it.moveToFirst())
            assertEquals(2, it.getInt(0))
        }
    }

    @Test
    fun distinctRandomOccurrencesWithTheSameNotificationIdBothPublish() = runBlocking {
        val due = System.currentTimeMillis() - 1_000
        val first = randomRule(due).copy(randomAlertIdentity = "Aa", message = "First")
        val second = first.copy(randomAlertIdentity = "BB", message = "Second")
        assertEquals(first.randomAlertIdentity.hashCode(), second.randomAlertIdentity.hashCode())

        val original = publishRandom(first, due)
        dispatchRandom(second, due)
        dispatchRandom(second, due)

        assertEquals(1, activeNotificationIds().distinct().size)
        assertEquals(listOf("First", "Second"), activeNotifications()
            .map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }.sorted())
        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(original))
        assertEquals("Second", activeNotifications().single().notification.extras
            .getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun staleAckCannotCancelTheNextPublication() = runBlocking {
        val due = System.currentTimeMillis() - 1_000
        val first = randomRule(due).copy(randomAlertIdentity = "Aa", message = "First")
        val second = first.copy(randomAlertIdentity = "BB", message = "Second")
        val original = publishRandom(first, due)
        val oldAck = Intent(acknowledgementFrom(original))
        TimeFenceTimerReceiver().dispatch(context, oldAck)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val current = publishRandom(second, due)

        TimeFenceTimerReceiver().dispatch(context, oldAck)
        assertEquals(current, activeNotifications().singleOrNull()?.notification)
        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(current))
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun alreadyOpenFullscreenCannotCancelTheNextPublication() = runBlocking {
        val due = System.currentTimeMillis() - 1_000
        val first = randomRule(due).copy(randomAlertIdentity = "Aa", message = "First")
        val second = first.copy(randomAlertIdentity = "BB", message = "Second")
        val original = publishRandom(first, due)
        val oldAck = Intent(acknowledgementFrom(original))
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java,
            shadowOf(original.contentIntent).savedIntent).create().use { activity ->
            assertFalse(activity.get().isFinishing)
            TimeFenceTimerReceiver().dispatch(context, oldAck)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
            val current = publishRandom(second, due)

            closeFullscreenAlert(activity.get())
            assertEquals(current, activeNotifications().singleOrNull()?.notification)
            TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(current))
            assertTrue(activeNotifications().isEmpty())
        }
    }

    @Test
    fun oldContentIntentNeitherRetargetsNorOpensItsRetiredLink() = runBlocking {
        registerFixtureBrowser()
        val due = System.currentTimeMillis() - 1_000
        val first = randomRule(due).copy(randomAlertIdentity = "Aa", message = "https://example.com/first")
        val second = first.copy(randomAlertIdentity = "BB", message = "https://example.com/second")
        val original = publishRandom(first, due)
        val oldContent = Intent(shadowOf(original.contentIntent).savedIntent)
        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(original))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val current = publishRandom(second, due)

        for (intent in listOf(oldContent, shadowOf(original.contentIntent).savedIntent)) {
            Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, intent).create().use {
                assertTrue(it.get().isFinishing)
                assertNull(shadowOf(it.get()).nextStartedActivity)
            }
        }
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java,
            shadowOf(current.contentIntent).savedIntent).create().use {
            assertEquals(second.message.toUri(), shadowOf(it.get()).nextStartedActivity?.data)
        }
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun legitimateLinkTapConsumesOnlyTheClickedPublication() = runBlocking {
        registerFixtureBrowser()
        val due = System.currentTimeMillis() - 1_000
        val first = randomRule(due).copy(randomAlertIdentity = "Aa", message = "https://example.com/clicked")
        val other = first.copy(randomAlertIdentity = "BB", message = "https://example.com/other")
        val clicked = publishRandom(first, due)
        val untouched = publishRandom(other, due)
        assertEquals(1, activeNotificationIds().distinct().size)

        val click = contentIntentAfterSystemUiClick(clicked)
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, click).create().use {
            assertEquals(first.message.toUri(), shadowOf(it.get()).nextStartedActivity?.data)
            assertTrue(it.get().isFinishing)
        }
        assertEquals(untouched, activeNotifications().single().notification)
    }

    @Test
    fun legitimatePlainTapOpensAndCloseConsumesOnlyTheClickedPublication() = runBlocking {
        val due = System.currentTimeMillis() - 1_000
        val first = randomRule(due).copy(randomAlertIdentity = "Aa", message = "Open this reminder")
        val other = first.copy(randomAlertIdentity = "BB", message = "Keep this reminder")
        val clicked = publishRandom(first, due)
        val untouched = publishRandom(other, due)
        assertEquals(1, activeNotificationIds().distinct().size)

        val click = contentIntentAfterSystemUiClick(clicked)
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, click).create().start().resume().use {
            assertFalse(it.get().isFinishing)
            assertNull(shadowOf(it.get()).nextStartedActivity)
            assertEquals(2, activeNotifications().size)
            closeFullscreenAlert(it.get())
            assertTrue(it.get().isFinishing)
        }
        assertEquals(untouched, activeNotifications().single().notification)
    }

    @Test
    fun equalIdsFromDifferentProfilesHaveIndependentNotificationsAndActions() = runBlocking {
        val id = 412
        postNotification(id, "Personal")
        val personal = activeNotifications().single().notification
        setActive("work")
        postNotification(id, "Work")
        val work = activeNotifications().single { titleOf(it.notification) == "Work" }.notification

        assertEquals(setOf("Personal", "Work"), activeNotifications().map { titleOf(it.notification) }.toSet())
        assertNull(personal.fullScreenIntent)
        assertNull(work.fullScreenIntent)
        assertEquals("Personal", shadowOf(personal.contentIntent).savedIntent.getStringExtra(TimeFenceFullScreenActivity.EXTRA_TITLE))
        assertEquals("Work", shadowOf(work.contentIntent).savedIntent.getStringExtra(TimeFenceFullScreenActivity.EXTRA_TITLE))
        val staleContent = shadowOf(personal.contentIntent).savedIntent
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, staleContent).create().use {
            assertTrue(it.get().isFinishing)
        }
        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(personal))
        assertEquals(2, activeNotifications().size)

        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(work))
        assertEquals(listOf("Personal"), activeNotifications().map { titleOf(it.notification) })
    }

    @Test
    fun suppressingADuplicateDoesNotRewriteThePublishedContentIntent() {
        val id = 413
        postNotification(id, "Original")
        val published = activeNotifications().single().notification
        postNotification(id, "Duplicate")
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        postNotification(id, "Duplicate after window")

        assertEquals("Original", titleOf(activeNotifications().single().notification))
        assertEquals("Original", shadowOf(published.contentIntent).savedIntent.getStringExtra(TimeFenceFullScreenActivity.EXTRA_TITLE))
    }

    @Test
    fun republishingTheSameOccurrenceDoesNotReuseItsAction() = runBlocking {
        val id = 424
        postNotification(id)
        val original = activeNotifications().single().notification
        val ack = Intent(acknowledgementFrom(original))
        TimeFenceTimerReceiver().dispatch(context, ack)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        postNotification(id)
        val current = activeNotifications().single().notification

        assertFalse(original.contentIntent == current.contentIntent)
        assertFalse(original.actions.single().actionIntent == current.actions.single().actionIntent)
        TimeFenceTimerReceiver().dispatch(context, ack)
        assertEquals(listOf(id), activeNotificationIds())
        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(current))
        assertTrue(activeNotificationIds().isEmpty())
    }

    @Test
    fun profileRuntimeRestorePrunesOldTimerNotificationsAndPreservesOtherAlerts() {
        postNotification(414, "Personal")
        postUnrelatedNotification(416)
        postPlainNotification(417, "timed_session_normal", "Legacy Timer")
        setActive("work")
        postNotification(415, "Work")

        val restored = withHostDirectorySync { TimerProfileRuntime.restoreActiveProfile(context) }
        assertTrue(DatabaseVault.error(context), restored)

        assertEquals(setOf("Other feature", "Work"), activeNotifications().map { titleOf(it.notification) }.toSet())
    }

    @Test
    fun legacyActionsWithoutPublicationProofLeaveNotificationsAlone() = runBlocking {
        val id = 418
        postUnrelatedNotification(id)
        postNotification(id, "Timer")
        val timer = activeNotifications().single { titleOf(it.notification) == "Timer" }.notification
        assertEquals(2, activeNotifications().size)

        val legacy = timerIntent(TimeFenceTimerReceiver.ACTION_ACK_TIMED_SESSION, "personal")
            .putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, id)
        TimeFenceTimerReceiver().dispatch(context, legacy)
        assertEquals(2, activeNotifications().size)

        TimeFenceTimerReceiver().dispatch(context, acknowledgementFrom(timer))
        assertEquals(listOf("Other feature"), activeNotifications().map { titleOf(it.notification) })
        postPlainNotification(419, "timed_session_normal", "Legacy Timer")
        legacy.putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, 419)
        TimeFenceTimerReceiver().dispatch(context, legacy)
        assertEquals(setOf("Other feature", "Legacy Timer"),
            activeNotifications().map { titleOf(it.notification) }.toSet())
    }

    @Test
    fun oldScopedUriCannotCancelOrOpenWithoutPublicationProof() = runBlocking {
        registerFixtureBrowser()
        val id = 423
        val uri = "mtt://timed-notification/personal/$id".toUri()
        postPlainNotification(id, "timed_session_normal_v2", "Legacy Timer", "timer.timed:personal")
        val ack = timerIntent(TimeFenceTimerReceiver.ACTION_ACK_TIMED_SESSION, "personal")
            .setData(uri)
            .putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, id)
        val open = Intent(ack).setAction(Intent.ACTION_VIEW)
            .putExtra(TimeFenceFullScreenActivity.EXTRA_LINK_URI, "https://example.com/retired")

        TimeFenceTimerReceiver().dispatch(context, ack)
        assertEquals(listOf(id), activeNotificationIds())
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, open).create().use {
            assertTrue(it.get().isFinishing)
            assertNull(shadowOf(it.get()).nextStartedActivity)
        }
    }

    @Test
    fun linkedContentOpensOnlyForTheOriginatingProfile() {
        val uri = "https://example.com/reminder".toUri()
        registerFixtureBrowser()
        grantNotificationPermission()
        TimeFenceNotifier.notifyTimedSession(
            context, 420, "Linked", uri.toString(), TimedTagNotificationType.NORMAL, occurrenceId = "fixture:420",
        )
        val content = shadowOf(activeNotifications().single().notification.contentIntent).savedIntent
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, content).create().use {
            assertTrue(it.get().isFinishing)
            assertEquals(uri, shadowOf(it.get()).nextStartedActivity?.data)
        }

        setActive("work")
        Robolectric.buildActivity(TimeFenceFullScreenActivity::class.java, content).create().use {
            assertTrue(it.get().isFinishing)
            assertNull(shadowOf(it.get()).nextStartedActivity)
        }
    }

    private fun registerFixtureBrowser() {
        val manager = shadowOf(context.packageManager)
        val browser = ComponentName("browser.test", "Viewer")
        manager.addOrUpdateActivity(ActivityInfo().apply {
            packageName = browser.packageName
            name = browser.className
            exported = true
        })
        manager.addIntentFilterForActivity(browser, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("https")
        })
    }

    private suspend fun publishRandom(rule: TimeFenceRule, due: Long): Notification {
        dispatchRandom(rule, due)
        return activeNotifications().single { it.notification.extras
            .getCharSequence(Notification.EXTRA_TEXT).toString() == rule.message }.notification
    }

    private suspend fun dispatchRandom(rule: TimeFenceRule, due: Long) {
        grantNotificationPermission()
        saveRules(listOf(rule))
        val alarm = randomAlarm(rule, due, 0).apply { removeExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID) }
        TimeFenceTimerReceiver().dispatch(context, alarm) { _, _ -> null }
    }

    private fun timerIntent(action: String, profileId: String): Intent =
        Intent(action).putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profileId)

    private fun randomRule(due: Long) = TimeFenceRule(
        id = 8,
        message = "Original message",
        trigger = TimeFenceTrigger.ON_START,
        scope = TimeFenceScope.ALWAYS,
        tagIds = emptySet(),
        randomAlertsEnabled = true,
        randomAlertsCount = 1,
        randomAlertIdentity = "original",
        randomAlertScheduledAtMs = listOf(due),
    )

    private fun randomAlarm(rule: TimeFenceRule, due: Long, id: Int, profileId: String = "personal"): Intent =
        timerIntent(TimeFenceTimerReceiver.ACTION_RANDOM_ALERT, profileId)
            .setData("mtt://random-alert/$profileId/${rule.randomAlertIdentity}/$due".toUri())
            .putExtra(TimeFenceTimerReceiver.EXTRA_ALERT_RULE_ID, rule.id)
            .putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, id)
            .putExtra("extra_random_alert_text", "Stale intent text")

    private fun saveRules(
        rules: List<TimeFenceRule>,
        onCommit: ((List<TimeFenceRule>, List<TimeFenceRule>) -> Unit)? = null,
    ) {
        SnapshotStore.save(
            context, emptyList(), emptyList(), emptyList(), emptyList(), timeFenceRules = rules,
            installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(),
            activeTagStart = emptyList(), tagParents = emptyList(),
            onTimeFenceRulesCommitted = onCommit,
        )
    }

    private fun grantNotificationPermission() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    // Robolectric cannot open directories through Android Os. Exercise the real
    // publication and restore paths with directory sync on the host filesystem.
    private fun <T> withHostDirectorySync(block: () -> T): T {
        val setter = DatabaseVault.javaClass.methods.single { it.name.startsWith("setDirectorySyncForTests") }
        val sync: (File) -> Unit = { directory ->
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
        setter.invoke(DatabaseVault, sync)
        return try {
            block()
        } finally {
            setter.invoke(DatabaseVault, null)
        }
    }

    private fun postNotification(id: Int, title: String = "Title") {
        grantNotificationPermission()
        TimeFenceNotifier.notifyTimedSession(
            context, id, title, "Message", TimedTagNotificationType.NORMAL, occurrenceId = "fixture:$id",
        )
    }

    private fun postUnrelatedNotification(id: Int) =
        postPlainNotification(id, "other_feature", "Other feature")

    private fun postPlainNotification(id: Int, channel: String, title: String, tag: String? = null) {
        grantNotificationPermission()
        val manager = context.getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel(channel, channel, NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(tag, id, Notification.Builder(context, channel).setContentTitle(title)
            .setSmallIcon(android.R.drawable.ic_dialog_info).build())
    }

    private fun activeNotifications() = context.getSystemService(NotificationManager::class.java)!!.activeNotifications

    private fun contentIntentAfterSystemUiClick(notification: Notification): Intent {
        val manager = context.getSystemService(NotificationManager::class.java)!!
        val posted = manager.activeNotifications.single { it.notification.contentIntent == notification.contentIntent }
        val intent = Intent(shadowOf(notification.contentIntent).savedIntent)
        // SystemUI may remove an auto-cancel notification before Activity.onCreate.
        if (notification.flags and Notification.FLAG_AUTO_CANCEL != 0) manager.cancel(posted.tag, posted.id)
        return intent
    }

    private fun closeFullscreenAlert(activity: TimeFenceFullScreenActivity) {
        activity.javaClass.getDeclaredMethod("closeAlert").apply { isAccessible = true }.invoke(activity)
    }

    private fun activeNotificationIds(): List<Int> = activeNotifications().map { it.id }

    private fun titleOf(notification: Notification) = notification.extras.getString(Notification.EXTRA_TITLE)

    private fun acknowledgementFrom(notification: Notification) =
        shadowOf(notification.actions.single().actionIntent).savedIntent

    private fun setActive(profileId: String) {
        val profiles = JSONArray()
            .put(JSONObject().put("id", "personal").put("name", "Personal"))
            .put(JSONObject().put("id", "work").put("name", "Work"))
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit()
            .putString("profiles_json", profiles.toString())
            .putString("active_profile", profileId)
            .commit()
        assertEquals(profileId, DatabaseProfiles.activeProfileId(context))
    }
}
