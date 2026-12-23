package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.service.notification.NotificationListenerService
import androidx.core.content.edit
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.notifications.R

/** User-controlled foreground mode on the existing listener; no second collector or polling. */
internal object CollectorContinuity {
    const val CHANNEL = "notification_archive_status"
    const val NOTIFICATION_ID = 780141
    fun preferences(context: Context) = context.getSharedPreferences("notification_status", Context.MODE_PRIVATE)
    fun enabled(context: Context) = ArchiveStore.get(context).continuityEnabled()
    fun granted(context: Context) = context.getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(ComponentName(context, CollectorService::class.java))

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        ArchiveStore.get(context).setContinuityEnabled(enabled)
        return applyCurrentChoice(context)
    }

    /** Apply an already persisted/restored choice without changing it or inventing grants. */
    fun applyCurrentChoice(context: Context): Boolean {
        val choice = enabled(context)
        if (choice) startIfGranted(context) else {
            // Removes only foreground mode; Android retains its listener binding.
            try { context.startService(Intent(context, CollectorService::class.java)) }
            catch (_: IllegalStateException) { failed(context) }
            catch (_: SecurityException) { failed(context) }
        }
        return choice
    }

    fun start(context: Context) {
        if (enabled(context)) startIfGranted(context)
    }

    private fun startIfGranted(context: Context) {
        if (!granted(context)) return
        try {
            context.startForegroundService(Intent(context, CollectorService::class.java))
            NotificationListenerService.requestRebind(ComponentName(context, CollectorService::class.java))
        } catch (_: IllegalStateException) { failed(context) }
        catch (_: SecurityException) { failed(context) }
    }

    fun failed(context: Context) {
        preferences(context).edit { putBoolean("continuity_error", true) }
    }

    fun apply(service: CollectorService): Boolean {
        if (!enabled(service) || !granted(service)) {
            service.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
            service.stopSelf() // releases started state, not Android's notification-listener binding
            return false
        }
        HubNotificationPlatform.ensureChannel(
            service, CHANNEL, service.getString(R.string.collector_channel), NotificationManager.IMPORTANCE_LOW,
        ) {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        val prefs = preferences(service)
        val text = when {
            prefs.getBoolean("capture_error", false) -> R.string.archive_error
            prefs.getBoolean("connected", false) -> R.string.collector_connected
            else -> R.string.listener_waiting
        }
        val open = PendingIntent.getActivity(service, NOTIFICATION_ID,
            Intent(service, NotificationsActivity::class.java), HubNotificationPlatform.pendingIntentFlags())
        val notification = Notification.Builder(service, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(service.getString(R.string.collector_title))
            .setContentText(service.getString(text)).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE).build()
        return try {
            HubNotificationPlatform.startForeground(
                service, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
            prefs.edit { putBoolean("continuity_error", false) }
            true
        } catch (_: IllegalStateException) { failed(service); service.stopSelf(); false }
        catch (_: SecurityException) { failed(service); service.stopSelf(); false }
    }
}

/** Credential-protected archive is opened only after unlock, never at locked boot. */
class CollectorRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            CollectorContinuity.start(context)
        }
    }
}
