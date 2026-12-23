package com.gernalix.personalhub.core.alerts

import androidx.core.net.toUri
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.core.hubcontext.WorkflowyLinkPolicy

object AlertNotificationDispatcher {
    const val CHANNEL_ID = "personalhub_alerts_v1"

    fun post(
        context: Context,
        notificationId: Int,
        fire: AlertFire,
        emitTaskerBroadcast: Boolean = false,
        linkedUrl: String? = null,
    ): Boolean {
        val posted = postNotification(
            context = context,
            notificationId = notificationId,
            title = fire.title,
            message = fire.message,
            linkedUrl = linkedUrl,
            metadata = NotificationHistoryMetadata(
                module = if (fire.domain == AlertDomain.PLACE) "places" else "timer",
                entityKind = if (fire.domain == AlertDomain.PLACE) "places/place" else "timer/session",
                entityId = fire.entityId,
            ),
        )
        if (posted && emitTaskerBroadcast) AlertTaskerBridge.emit(context, fire)
        return posted
    }

    fun postNotification(
        context: Context,
        notificationId: Int,
        title: String,
        message: String,
        linkedUrl: String? = null,
        metadata: NotificationHistoryMetadata = NotificationHistoryMetadata(),
    ): Boolean {
        ensureChannel(context)
        val contentIntent = contentPendingIntent(
            context = context,
            notificationId = notificationId,
            message = message,
            linkedUrl = linkedUrl,
            fallbackIntent = launchAppIntent(context),
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        return HubNotificationPlatform.post(context, notificationId, notification, metadata)
    }

    /**
     * Shared tap policy used by Timer and Places notifications.
     *
     * If [message] is exactly one supported link, the PendingIntent opens that URI directly.
     * Otherwise [fallbackIntent] is used.
     */
    fun contentPendingIntent(
        context: Context,
        notificationId: Int,
        message: String,
        fallbackIntent: Intent? = null,
        linkedUrl: String? = null,
    ): PendingIntent {
        val chosen = resolveDirectContentIntent(context, message, linkedUrl)
            ?: fallbackIntent
            ?: launchAppIntent(context)

        return PendingIntent.getActivity(
            context,
            notificationId,
            chosen,
            HubNotificationPlatform.pendingIntentFlags(),
        )
    }

    fun resolveDirectContentIntent(context: Context, message: String, linkedUrl: String?): Intent? =
        linkedUrl?.let { directUriIntentOrNull(context, it.toUri()) }
            ?: directLinkIntentOrNull(context, message)

    fun directLinkIntentOrNull(context: Context, message: String): Intent? {
        val link = AlertLinkPolicy.linkOnlyUriOrNull(message) ?: return null
        return directUriIntentOrNull(context, link)
    }

    private fun directUriIntentOrNull(context: Context, link: android.net.Uri): Intent? {
        if (WorkflowyLinkPolicy.normalize(link.toString()) != null &&
            !WorkflowyIntegrationSettings.isEnabled(context)) return null
        val base = Intent(Intent.ACTION_VIEW, link).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val workflowyLink = link.scheme.equals("workflowy", ignoreCase = true) ||
            (link.scheme.equals("https", ignoreCase = true) &&
                link.host.equals("workflowy.com", ignoreCase = true))
        if (workflowyLink) {
            val workflowyIntent = Intent(base).setPackage(WORKFLOWY_PACKAGE)
            if (workflowyIntent.resolveActivity(context.packageManager) != null) {
                return workflowyIntent
            }
        }
        return base.takeIf { it.resolveActivity(context.packageManager) != null }
    }

    private fun launchAppIntent(context: Context): Intent =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: Intent(Intent.ACTION_MAIN).setPackage(context.packageName)

    private const val WORKFLOWY_PACKAGE = "com.workflowy.android"

    private fun ensureChannel(context: Context) {
        HubNotificationPlatform.ensureChannel(
            context = context,
            id = CHANNEL_ID,
            name = "PersonalHub alerts",
            importance = NotificationManager.IMPORTANCE_HIGH,
            description = "Timer and Places alerts",
        ) {
            enableVibration(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
        }
    }
}

/**
 * Optional Tasker bridge. PH has no Tasker dependency: the explicit broadcast is inert unless the
 * user has Tasker installed and creates a profile for ACTION_ALERT_FIRED.
 */
object AlertTaskerBridge {
    const val ACTION_ALERT_FIRED = "com.gernalix.personalhub.ALERT_FIRED"
    private const val TASKER_PACKAGE = "net.dinglisch.android.taskerm"

    fun emit(context: Context, fire: AlertFire) {
        context.sendBroadcast(
            Intent(ACTION_ALERT_FIRED).setPackage(TASKER_PACKAGE).apply {
                putExtra("rule_id", fire.ruleId)
                putExtra("domain", fire.domain.name)
                putExtra("trigger", fire.trigger.name)
                putExtra("entity_id", fire.entityId)
                putExtra("tag_ids", fire.tagIds.toTypedArray())
                putExtra("tags", fire.tagNames.toTypedArray())
                putExtra("title", fire.title)
                putExtra("message", fire.message)
                putExtra("fired_at_ms", fire.firedAtMs)
            }
        )
    }
}
