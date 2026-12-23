package com.gernalix.personalhub.core.alerts

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationHistoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    @Test fun submissionsHaveUniqueIdsEvenForSameAndroidIdentityAndAreWrittenWithoutListener() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val channel = "places_geofence"
        HubNotificationPlatform.ensureChannel(context, channel, "Fixture", NotificationManager.IMPORTANCE_HIGH)
        fun notification() = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Synthetic").setContentText("Fixture").build()
        val first = notification()
        val second = notification()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        assertTrue(HubNotificationPlatform.postTagged(context, "fixture", 42, first,
            NotificationHistoryMetadata(scheduledAt = 120, entityKind = "places/place", entityId = "fixture")))
        assertTrue(HubNotificationPlatform.postTagged(context, "fixture", 42, second))
        val deadline = System.nanoTime() + 10_000_000_000L
        fun count(sql: String): Long = db.query(sql).use { it.moveToFirst(); it.getLong(0) }
        while (count("SELECT count(*) FROM notification_history WHERE event='POST_SUBMITTED' AND notification_tag='fixture'") < 2 &&
            System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(2L, count("SELECT count(*) FROM notification_history WHERE event='POST_SUBMITTED' AND notification_tag='fixture'"))
        assertEquals(2L, count("SELECT count(DISTINCT emission_id) FROM notification_history WHERE event='POST_ATTEMPT' AND notification_tag='fixture'"))
        assertEquals(1L, count("SELECT count(*) FROM notification_history WHERE event='POST_ATTEMPT' AND scheduled_at=120 AND entity_id='fixture'"))
        assertEquals("places", NotificationHistory.moduleFor(channel))
    }

    @Test fun ownAndroidCallbacksCorrelateAndForeignNotificationsNeverEnterMainDatabase() {
        val note = Notification.Builder(context, "places_geofence")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Synthetic own").build()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val attempt = requireNotNull(NotificationHistory.prepare(context, "observe", 81, note, NotificationHistoryMetadata()))
        NotificationHistory.result(context, attempt, "POST_SUBMITTED")
        fun sbn(pkg: String) = android.service.notification.StatusBarNotification(
            pkg, pkg, 81, "observe", 1000, 0, 0, note, android.os.Process.myUserHandle(), 100L)
        val own = sbn(context.packageName)
        NotificationHistory.observed(context, own, "POSTED", null)
        NotificationHistory.observed(context, own, "REMOVED",
            android.service.notification.NotificationListenerService.REASON_CLICK)
        NotificationHistory.observed(context, own, "REMOVED",
            android.service.notification.NotificationListenerService.REASON_CANCEL)
        NotificationHistory.observed(context, own, "REMOVED",
            android.service.notification.NotificationListenerService.REASON_TIMEOUT)
        repeat(3) { NotificationHistory.observed(context, own, "OBSERVED", null) }
        NotificationHistory.observed(context, sbn("unrelated.fixture"), "POSTED", null)
        // The last valid event acts as a FIFO barrier for the ignored callbacks above.
        NotificationHistory.result(context, attempt, "TEST_BARRIER")
        val deadline = System.nanoTime() + 10_000_000_000L
        fun count(sql: String): Long = db.query(sql, arrayOf(attempt.emissionId)).use { it.moveToFirst(); it.getLong(0) }
        while (count("SELECT count(*) FROM notification_history WHERE emission_id=? AND event='TEST_BARRIER'") != 1L &&
            System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(7L, count("SELECT count(*) FROM notification_history WHERE emission_id=?"))
        for (event in listOf("ANDROID_POSTED", "CLICKED", "DISMISSED", "EXPIRED"))
            assertEquals(1L, count("SELECT count(*) FROM notification_history WHERE emission_id=? AND event='$event'"))
    }

    @Test fun durableAttemptRunsOnlyWhenThePlatformCanHandOff() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val channel = "fixture-durable"
        val note = Notification.Builder(app, channel).setSmallIcon(android.R.drawable.ic_dialog_info).build()
        var attempts = 0
        fun post(target: Context) = HubNotificationPlatform.postTaggedWithAttempt(
            target, "durable", 83, note, NotificationHistoryMetadata(),
        ) { attempts++ }

        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(post(app))
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(post(app)) // Missing channel.
        val noManager = object : android.content.ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }
        HubNotificationPlatform.ensureChannel(app, channel, "Fixture", NotificationManager.IMPORTANCE_DEFAULT)
        assertFalse(post(noManager))
        assertEquals(0, attempts)

        assertTrue(post(app))
        assertEquals(1, attempts)
    }

    @Test fun permissionDenialRecordsAttemptButNeverClaimsSubmission() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val note = Notification.Builder(context, "places_geofence")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Blocked fixture").build()
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        assertFalse(HubNotificationPlatform.postTagged(context, "blocked-fixture", 82, note))
        val deadline = System.nanoTime() + 10_000_000_000L
        fun count(sql: String): Long = db.query(sql).use { it.moveToFirst(); it.getLong(0) }
        while (count("SELECT count(*) FROM notification_history WHERE event='POST_BLOCKED' AND notification_tag='blocked-fixture'") < 1 &&
            System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(1L, count("SELECT count(*) FROM notification_history WHERE event='POST_BLOCKED' AND detail='PERMISSION_DENIED' AND notification_tag='blocked-fixture'"))
        assertEquals(1L, count("SELECT count(*) FROM notification_history WHERE event='POST_ATTEMPT' AND notification_tag='blocked-fixture'"))
        assertEquals(0L, count("SELECT count(*) FROM notification_history WHERE event='POST_SUBMITTED' AND notification_tag='blocked-fixture'"))
    }

}
