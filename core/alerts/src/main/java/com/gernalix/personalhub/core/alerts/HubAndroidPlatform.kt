@file:android.annotation.SuppressLint("MissingPermission")

package com.gernalix.personalhub.core.alerts

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.AlarmManagerCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Shared Android notification/alarm plumbing for PersonalHub features.
 *
 * Feature modules keep ownership of domain rules, text, icons, receivers and channel semantics.
 * This layer owns only the platform mechanics that otherwise tend to drift between modules.
 */
object HubNotificationPlatform {
    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    fun pendingIntentFlags(base: Int = PendingIntent.FLAG_UPDATE_CURRENT): Int =
        base or PendingIntent.FLAG_IMMUTABLE

    fun ensureChannel(
        context: Context,
        id: String,
        name: CharSequence,
        importance: Int,
        description: String? = null,
        configure: NotificationChannel.() -> Unit = {},
    ): NotificationChannel? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        manager.getNotificationChannel(id)?.let { return it }
        val channel = NotificationChannel(id, name, importance).apply {
            this.description = description
            configure()
        }
        manager.createNotificationChannel(channel)
        return channel
    }

    fun post(
        context: Context, notificationId: Int, notification: Notification,
        metadata: NotificationHistoryMetadata = NotificationHistoryMetadata(),
    ): Boolean = postTagged(context, null, notificationId, notification, metadata)

    fun postTagged(
        context: Context, tag: String?, notificationId: Int, notification: Notification,
        metadata: NotificationHistoryMetadata = NotificationHistoryMetadata(),
    ): Boolean {
        val attempt = NotificationHistory.prepare(context, tag, notificationId, notification, metadata)
        if (!canPost(context)) {
            NotificationHistory.result(context, attempt, "POST_BLOCKED", "PERMISSION_DENIED")
            return false
        }
        val blocked = NotificationHistory.blockedReason(context, notification)
        return runCatching {
            NotificationManagerCompat.from(context).notify(tag, notificationId, notification)
            NotificationHistory.result(context, attempt, if (blocked == null) "POST_SUBMITTED" else "POST_BLOCKED", blocked)
            true // preserve existing caller contract: successful Android API call, not delivery
        }.getOrElse { error ->
            NotificationHistory.result(context, attempt, "POST_FAILED", error.javaClass.simpleName)
            false
        }
    }

    /** Reserve a durable attempt only after known local rejections have been ruled out. */
    fun postTaggedWithAttempt(
        context: Context, tag: String, notificationId: Int, notification: Notification,
        metadata: NotificationHistoryMetadata, recordAttempt: () -> Unit,
    ): Boolean {
        val history = NotificationHistory.prepare(context, tag, notificationId, notification, metadata)
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = notification.channelId?.let { manager?.getNotificationChannel(it) }
        val blocked = when {
            !canPost(context) -> "PERMISSION_DENIED"
            manager == null -> "SERVICE_UNAVAILABLE"
            !manager.areNotificationsEnabled() -> "APP_DISABLED"
            channel == null -> "CHANNEL_UNAVAILABLE"
            channel.importance == NotificationManager.IMPORTANCE_NONE ->
                "CHANNEL_DISABLED"
            else -> null
        }
        if (blocked != null) {
            NotificationHistory.result(context, history, "POST_BLOCKED", blocked)
            return false
        }
        val platform = requireNotNull(manager)
        recordAttempt()
        // A failure after handoff can be ambiguous. The domain keeps its durable attempt.
        return runCatching {
            platform.notify(tag, notificationId, notification)
            NotificationHistory.result(context, history, "POST_SUBMITTED")
            true
        }.getOrElse { error ->
            NotificationHistory.result(context, history, "POST_FAILED", error.javaClass.simpleName)
            false
        }
    }

    fun cancel(context: Context, notificationId: Int) {
        cancelTagged(context, null, notificationId)
    }

    fun cancelTagged(context: Context, tag: String?, notificationId: Int) {
        try {
            NotificationManagerCompat.from(context).cancel(tag, notificationId)
            NotificationHistory.cancellation(context, tag, notificationId)
        } catch (error: Exception) {
            NotificationHistory.cancellation(context, tag, notificationId, error)
            throw error
        }
    }

    fun startForeground(
        service: Service,
        notificationId: Int,
        notification: Notification,
        serviceType: Int,
    ) {
        val attempt = NotificationHistory.prepare(service, null, notificationId, notification, NotificationHistoryMetadata())
        try {
            ServiceCompat.startForeground(service, notificationId, notification, serviceType)
            NotificationHistory.result(service, attempt, "FOREGROUND_SUBMITTED")
        } catch (error: Exception) {
            NotificationHistory.result(service, attempt, "FOREGROUND_FAILED", error.javaClass.simpleName)
            throw error
        }
    }
}

enum class HubAlarmPrecision {
    INEXACT,
    ALLOW_WHILE_IDLE,
    EXACT,
}

object HubAlarmPlatform {
    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        return manager.canScheduleExactAlarms()
    }

    /**
     * Schedule an RTC_WAKEUP alarm with one consistent fallback policy.
     *
     * [showIntent] is required only when an exact alarm must use AlarmClock semantics, either
     * explicitly through [alarmStyle] or because exact-alarm permission is denied.
     */
    fun schedule(
        context: Context,
        triggerAtMs: Long,
        operation: PendingIntent,
        precision: HubAlarmPrecision,
        showIntent: PendingIntent? = null,
        alarmStyle: Boolean = false,
        exactFallbackWindowMs: Long = 30_000L,
    ): Boolean {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        return runCatching {
            when (precision) {
                HubAlarmPrecision.INEXACT -> {
                    manager.set(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
                }

                HubAlarmPrecision.ALLOW_WHILE_IDLE -> {
                    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, operation)
                }

                HubAlarmPrecision.EXACT -> {
                    val exactDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        !manager.canScheduleExactAlarms()
                    if (alarmStyle || exactDenied) {
                        val visibleIntent = requireNotNull(showIntent) {
                            "showIntent is required for AlarmClock scheduling"
                        }
                        AlarmManagerCompat.setAlarmClock(
                            manager,
                            triggerAtMs,
                            visibleIntent,
                            operation,
                        )
                    } else {
                        manager.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            triggerAtMs,
                            operation,
                        )
                    }
                }
            }
            true
        }.recoverCatching { error ->
            if (
                precision == HubAlarmPrecision.EXACT &&
                !alarmStyle &&
                showIntent != null &&
                error is SecurityException
            ) {
                AlarmManagerCompat.setAlarmClock(manager, triggerAtMs, showIntent, operation)
                true
            } else if (precision == HubAlarmPrecision.EXACT) {
                manager.setWindow(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMs,
                    exactFallbackWindowMs,
                    operation,
                )
                true
            } else {
                throw error
            }
        }.getOrDefault(false)
    }

    fun cancel(
        context: Context,
        operation: PendingIntent,
        cancelPendingIntent: Boolean = true,
    ) {
        context.getSystemService(AlarmManager::class.java)?.cancel(operation)
        if (cancelPendingIntent) operation.cancel()
    }
}
