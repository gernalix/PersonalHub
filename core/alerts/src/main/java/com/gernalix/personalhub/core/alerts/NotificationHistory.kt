package com.gernalix.personalhub.core.alerts

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.capsules.notificationhistory.NotificationHistoryEvent
import com.gernalix.personalhub.core.database.capsules.notificationhistory.NotificationHistoryJournal
import java.util.UUID

/** Supply only authoritative domain facts; do not infer schedule from Notification.when. */
data class NotificationHistoryMetadata(
    val module: String? = null,
    val scheduledAt: Long? = null,
    val entityKind: String? = null,
    val entityId: String? = null,
)

/** One correlation token per submission, even when Android reuses a tag/id for an update. */
object NotificationHistory {
    private const val EMISSION = "com.gernalix.personalhub.notification.EMISSION"
    private const val PROFILE = "com.gernalix.personalhub.notification.PROFILE"
    private const val MODULE = "com.gernalix.personalhub.notification.MODULE"

    internal fun moduleFor(channel: String?): String? = when {
        channel == "places_geofence" || channel == "places_departure_monitor" -> "places"
        channel == "time_fence_critical" || channel?.startsWith("timed_session_") == true -> "timer"
        channel == "personalhub_alerts_v1" -> "alerts"
        channel?.startsWith("soldi_") == true -> "soldi"
        channel == "sostanze_reminders" -> "substances"
        channel == "personalhub.shipments" -> "shipments"
        channel == "notification_archive_status" -> "notifications"
        else -> null
    }

    /** Detached snapshot before invoking Android. History is fail-open for notification delivery. */
    internal fun prepare(
        context: Context, tag: String?, id: Int, note: Notification,
        metadata: NotificationHistoryMetadata,
    ): NotificationHistoryEvent? = safely {
        val token = UUID.randomUUID().toString()
        val profile = DatabaseProfiles.activeProfileId(context)
        val module = metadata.module ?: moduleFor(note.channelId)
        val extras = note.extras ?: Bundle().also { note.extras = it }
        extras.putString(EMISSION, token)
        extras.putString(PROFILE, profile)
        extras.putString(MODULE, module)
        val now = System.currentTimeMillis()
        NotificationHistoryEvent(
            profile = profile, emissionId = token, event = "POST_ATTEMPT",
            occurredAt = now, notificationId = id, tag = tag,
            channel = note.channelId, module = module,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            message = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
            attemptedAt = now, scheduledAt = metadata.scheduledAt,
            entityKind = metadata.entityKind, entityId = metadata.entityId,
        ).also { NotificationHistoryJournal.record(context, it) }
    }

    internal fun result(context: Context, attempt: NotificationHistoryEvent?, event: String, detail: String? = null) {
        if (attempt != null) safely {
            NotificationHistoryJournal.record(context, attempt.copy(
                event = event, occurredAt = System.currentTimeMillis(), title = null, message = null, detail = detail))
        }
    }

    internal fun blockedReason(context: Context, note: Notification): String? = safely {
        val manager = context.getSystemService(NotificationManager::class.java)
        when {
            manager?.areNotificationsEnabled() == false -> "APP_DISABLED"
            manager?.getNotificationChannel(note.channelId)?.importance == NotificationManager.IMPORTANCE_NONE -> "CHANNEL_DISABLED"
            else -> null
        }
    }

    internal fun cancellation(context: Context, tag: String?, id: Int, error: Exception? = null) {
        safely {
            NotificationHistoryJournal.record(context, NotificationHistoryEvent(
                profile = DatabaseProfiles.activeProfileId(context), emissionId = null,
                event = if (error == null) "CANCEL_REQUESTED" else "CANCEL_FAILED",
                occurredAt = System.currentTimeMillis(), notificationId = id, tag = tag,
                detail = error?.javaClass?.simpleName))
        }
    }

    /**
     * Optional confirmation via the existing Android listener. Only correlated PH notifications
     * are eligible; no external app content enters personalhub.db. No callbacks are fabricated.
     */
    fun observed(context: Context, sbn: StatusBarNotification, kind: String, reason: Int?) {
        if (sbn.packageName != context.packageName) return
        safely {
            val note = sbn.notification
            val extras = note.extras ?: return@safely
            val token = extras.getString(EMISSION)?.takeIf { it.isNotBlank() } ?: return@safely
            val profile = extras.getString(PROFILE) ?: return@safely
            val event = when (kind) {
                "POSTED" -> "ANDROID_POSTED"
                "REMOVED" -> when (reason) {
                    NotificationListenerService.REASON_CLICK -> "CLICKED"
                    NotificationListenerService.REASON_CANCEL, NotificationListenerService.REASON_CANCEL_ALL -> "DISMISSED"
                    NotificationListenerService.REASON_TIMEOUT -> "EXPIRED"
                    else -> "ANDROID_REMOVED"
                }
                else -> return@safely // reconnect is not evidence of a fresh emission
            }
            NotificationHistoryJournal.record(context, NotificationHistoryEvent(
                profile = profile, emissionId = token, event = event,
                occurredAt = System.currentTimeMillis(), notificationId = sbn.id, tag = sbn.tag,
                channel = note.channelId, module = extras.getString(MODULE),
                detail = reason?.toString()))
        }
    }

    private inline fun <T> safely(block: () -> T): T? = try {
        block()
    } catch (error: Exception) {
        Log.w("PHNotificationHistory", "History capture failed: " + error.javaClass.simpleName)
        null
    }
}
