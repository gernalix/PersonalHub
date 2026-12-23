package com.gernalix.personalhub.core.alerts

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HubAlertEngineTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager get() = context.getSystemService(AlarmManager::class.java)!!
    private val profile get() = DatabaseProfiles.activeProfileId(context)
    private val now = System.currentTimeMillis()
    private val journal = "test-alerts"

    @Test fun trackedReconciliationIsIdempotentAndOwnsOnlyTheCurrentProfileSlots() {
        val original = slot(profile, "reminder", now + 10_000)
        val moved = slot(profile, "reminder", now + 20_000)
        val other = slot("another-profile", "reminder", original.atMs)
        val unrelated = slot(profile, "other-provider", original.atMs)

        for (external in listOf(other, unrelated)) {
            val pending = PendingIntent.getBroadcast(context, 0, external.intent,
                HubNotificationPlatform.pendingIntentFlags(PendingIntent.FLAG_ONE_SHOT))
            manager.set(AlarmManager.RTC_WAKEUP, external.atMs, pending)
        }
        context.getSharedPreferences(journal, Context.MODE_PRIVATE).edit()
            .putStringSet("slots", setOf(other.identity)).commit()

        repeat(2) { assertTrue(reconcile(listOf(original, original))) }
        assertEquals(setOf(original.identity, other.identity, unrelated.identity), armed())
        assertEquals(3, shadowOf(manager).scheduledAlarms.size)

        assertFalse(HubAlertEngine.reconcileTracked(context, other.profile, now, journal, "slots", emptyList(), ::decode))
        assertTrue(reconcile(listOf(moved)))
        assertEquals(setOf(moved.identity, other.identity, unrelated.identity), armed())

        assertTrue(HubAlertEngine.retireTracked(context, profile, journal, "slots", ::decode))
        assertEquals(setOf(other.identity, unrelated.identity), armed())
        assertTrue(reconcile(listOf(moved)))
        assertEquals(setOf(moved.identity, other.identity, unrelated.identity), armed())
    }

    @Test fun nextWakeupDeduplicatesReceiptsAndNeverDispatchesForAnInactiveProfile() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val current = slot(profile, "batch", 0L)
        val future = HubAlertOccurrence("later", now + 90_000)
        val due = HubAlertOccurrence("due", now - 1)
        val events = listOf(due, due, future)
        val deliveries = mutableListOf<String>()
        val receipts = mutableSetOf<String>()
        fun run(slot: HubAlertSlot, at: Long, dispatch: Boolean) = HubAlertEngine.reconcileNext(
            context, slot, at, events, receipts, dispatch,
            post = { deliveries.add(it) },
            record = { receipts.addAll(it) },
        )

        assertFalse(run(slot("another-profile", "batch", 0L), now, true))
        assertTrue(run(current, now, false))
        assertEquals(now + 1_000, shadowOf(manager).scheduledAlarms.single().triggerAtTime)
        repeat(2) { assertTrue(run(current, now, true)) }
        assertEquals(listOf("due"), deliveries)
        assertEquals(future.atMs, shadowOf(manager).scheduledAlarms.single().triggerAtTime)
        assertTrue(run(current, future.atMs, true))
        assertEquals(setOf("due", "later"), receipts)
        assertTrue(armed().isEmpty())
    }

    private fun reconcile(desired: List<HubAlertSlot>) =
        HubAlertEngine.reconcileTracked(context, profile, now, journal, "slots", desired, ::decode)

    private fun armed() = shadowOf(manager).scheduledAlarms.map {
        shadowOf(requireNotNull(it.operation)).savedIntent.dataString
    }.toSet()

    private fun slot(profile: String, id: String, atMs: Long) = HubAlertSlot(
        profile, atMs, Intent("com.gernalix.alerts.test", Uri.parse("personalhub-alert-test://alarm/$profile/$id/$atMs"))
            .setPackage(context.packageName),
        HubAlarmPrecision.ALLOW_WHILE_IDLE, oneShot = true,
    )

    private fun decode(value: String): HubAlertSlot {
        val (profile, id, at) = Uri.parse(value).pathSegments
        return slot(profile, id, at.toLong())
    }
}
