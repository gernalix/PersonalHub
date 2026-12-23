package com.gernalix.personalhub.shipments

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.gernalix.personalhub.core.alerts.HubAlertEngine
import com.gernalix.personalhub.core.alerts.HubAlertOccurrence
import com.gernalix.personalhub.core.alerts.HubAlertSlot
import com.gernalix.personalhub.core.alerts.UnifiedAlertRow
import com.gernalix.personalhub.core.alerts.HubAlarmPrecision
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors

internal data class ShipmentReminder(
    val key: String,
    val shipment: Shipment,
    val at: Instant,
    val until: Instant,
    val title: String,
)

internal fun shipmentReminders(state: ShipmentsState, now: Instant, zone: ZoneId): List<ShipmentReminder> = buildList {
    fun ShipmentEvent.available() = source == null || messageKeys.any { it !in state.unavailable }
    for (row in state.shipments) {
        if (!row.reminders || row.status?.closed == true) continue
        val current = row.events.find { it.id == row.statusEventId }
        if ("status" !in row.manualFields && current?.available() == false) continue
        fun addAt(kind: String, version: String, at: Instant, until: Instant, title: String) {
            val key = "${row.id}/$kind/$version"
            if (now < until && key !in state.notified && key !in state.attemptedReminders) add(ShipmentReminder(key, row, at, until, title))
        }
        if (row.status in setOf(null, ShipmentStatus.ARRIVING, ShipmentStatus.OUT_FOR_DELIVERY)) row.eta?.let { date ->
            val source = row.events.find { it.id == row.etaEventId }
            if ("eta" in row.manualFields || source?.available() == true) {
                addAt("eta", date.toString(), date.atTime(9, 0).atZone(zone).toInstant(),
                    date.plusDays(1).atStartOfDay(zone).toInstant(), "Delivery scheduled today")
            }
        }
        if (row.status == ShipmentStatus.PICKUP && current != null) {
            val end = row.deadline?.plusDays(1)?.atStartOfDay(zone)?.toInstant()
            val pickupUntil = minOf(end ?: Instant.MAX, current.date.plusSeconds(48 * 3600))
            addAt("pickup", current.id, current.date, pickupUntil, "Parcel ready for pickup")
            if (end != null) {
                val source = row.events.find { it.id == row.deadlineEventId }
                if ("deadline" in row.manualFields || source?.available() == true) {
                    val at48 = end.minusSeconds(48 * 3600)
                    val at24 = end.minusSeconds(24 * 3600)
                    // Keep one upcoming warning between thresholds, including after reboot or late sync.
                    addAt("48h", row.deadline.toString(), at48, at24, "Pick up within 48 hours")
                    addAt("24h", row.deadline.toString(), at24, end, "Pick up within 24 hours")
                }
            }
        }
    }
}

internal object ShipmentAlarms {
    private const val CHANNEL = "personalhub.shipments"
    private const val NOTIFICATION_ID = 1
    private const val ACTION_DUE = "com.gernalix.personalhub.shipments.DUE"
    private const val TAG_PREFIX = "shipment/"
    private val zone = ZoneId.of("Europe/Copenhagen")

    fun reconcile(context: Context, expectedProfile: String? = null, deliver: Boolean = false): Boolean =
        DatabaseGate.access {
            val profile = DatabaseProfiles.activeProfileId(context)
            if (expectedProfile != null && expectedProfile != profile) return@access false
            val store = ShipmentStore(context)
            val rows = store.read()
            val now = Instant.now()
            val valid = shipmentReminders(rows.copy(notified = emptySet(), attemptedReminders = emptySet()), now, zone)
            val byKey = valid.associateBy(ShipmentReminder::key)
            val prefix = "$TAG_PREFIX$profile/"
            val active = context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
            val confirmed = mutableSetOf<String>()
            active.forEach { notification ->
                val tag = notification.tag
                if (tag?.startsWith(TAG_PREFIX) == true && notification.id == NOTIFICATION_ID &&
                    notification.notification.channelId == CHANNEL
                ) {
                    val key = tag.removePrefix(prefix)
                    if (!tag.startsWith(prefix) || key !in byKey) {
                        HubNotificationPlatform.cancelTagged(context, tag, notification.id)
                    } else if (key !in rows.notified || key in rows.attemptedReminders) {
                        confirmed += key
                    }
                }
            }
            val saved = if (confirmed.isEmpty()) rows else store.update(profile) { it.withReminderReceipts(confirmed) }
            HubAlertEngine.reconcileNext(
                context, slot(context, profile), now.toEpochMilli(),
                valid.map { HubAlertOccurrence(it.key, it.at.toEpochMilli()) },
                saved.notified + saved.attemptedReminders, deliver,
                post = { key -> send(context, profile, byKey.getValue(key), store) },
                record = { keys -> store.update(profile) { it.withReminderReceipts(keys) } },
            )
        }

    fun retire(context: Context) = DatabaseGate.access {
        val profile = DatabaseProfiles.activeProfileId(context)
        HubAlertEngine.cancel(context, slot(context, profile))
        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.activeNotifications?.filter { it.tag?.startsWith("$TAG_PREFIX$profile/") == true }
            ?.forEach { HubNotificationPlatform.cancelTagged(context, it.tag, it.id) }
        Unit
    }

    private fun tag(profile: String, key: String) = "$TAG_PREFIX$profile/$key"

    private fun slot(context: Context, profile: String): HubAlertSlot {
        val intent = Intent(context, ShipmentAlarmReceiver::class.java).setAction(ACTION_DUE)
            .setData(Uri.Builder().scheme("personalhub-shipment-alarm").authority("due").appendPath(profile).build())
        return HubAlertSlot(profile, 0L, intent, HubAlarmPrecision.ALLOW_WHILE_IDLE)
    }

    fun upcoming(context: Context, profile: String, nowMs: Long): List<UnifiedAlertRow> = DatabaseGate.access {
        if (profile != DatabaseProfiles.activeProfileId(context)) return@access emptyList()
        shipmentReminders(ShipmentStore(context).read(), Instant.ofEpochMilli(nowMs), zone).map {
            UnifiedAlertRow(it.key, it.shipment.title, it.title, it.at.toEpochMilli(),
                editor(context, profile, it.shipment.id), opensEditor = true)
        }
    }

    private fun editor(context: Context, profile: String, id: String) =
        Intent(context, ShipmentsActivity::class.java).setData(
            Uri.Builder().scheme("personalhub-shipment").authority("open").appendPath(profile).appendPath(id).build(),
        )

    fun alarmProfile(intent: Intent): String? = intent.data?.lastPathSegment?.takeIf { intent.action == ACTION_DUE }

    private fun send(context: Context, profile: String, reminder: ShipmentReminder, store: ShipmentStore): Boolean {
        HubNotificationPlatform.ensureChannel(context, CHANNEL, "Shipments", NotificationManager.IMPORTANCE_DEFAULT)
        val tap = PendingIntent.getActivity(context, 0, editor(context, profile, reminder.shipment.id),
            HubNotificationPlatform.pendingIntentFlags())
        val note = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_shipment)
            .setContentTitle(reminder.title)
            .setContentText(reminder.shipment.title)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(tap).build()
        // A missing active notification cannot distinguish an interrupted submit from dismissal.
        return HubNotificationPlatform.postTaggedWithAttempt(context, tag(profile, reminder.key), NOTIFICATION_ID, note,
            com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                module = "shipments", scheduledAt = reminder.at.toEpochMilli(),
                entityKind = "shipments/shipment", entityId = reminder.shipment.id)) {
            store.recordReminderAttempt(profile, reminder.key)
        }
    }
}

class ShipmentAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val profile = ShipmentAlarms.alarmProfile(intent) ?: return
        val pending = goAsync()
        executor.execute {
            try {
                ShipmentAlarms.reconcile(context.applicationContext, expectedProfile = profile, deliver = true)
            } catch (_: Exception) {
                Log.w("ShipmentAlarm", "Could not restore shipment reminders")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val executor = Executors.newSingleThreadExecutor()
    }
}
