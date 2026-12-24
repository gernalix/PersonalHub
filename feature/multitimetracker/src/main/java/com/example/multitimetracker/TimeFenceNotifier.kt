package com.example.multitimetracker

import androidx.core.net.toUri
import android.app.NotificationManager
import android.app.PendingIntent
import android.service.notification.StatusBarNotification
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.example.multitimetracker.model.TimedTagNotificationType
import com.gernalix.personalhub.core.alerts.AlertNotificationDispatcher
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import java.util.UUID

object TimeFenceNotifier {

    // IMPORTANT: Changing the channel id forces Android to re-create channel settings.
    // Users might have disabled "pop on screen" for older channels, which we cannot override.
    const val CHANNEL_ID = "time_fence_critical"
    private const val LEGACY_TIMED_SESSION_NORMAL_CHANNEL_ID = "timed_session_normal"
    private const val LEGACY_TIMED_SESSION_ALARM_CHANNEL_ID = "timed_session_alarm"
    private const val TIMED_SESSION_NORMAL_CHANNEL_ID = "timed_session_normal_v2"
    private const val TIMED_SESSION_ALARM_CHANNEL_ID = "timed_session_alarm_v2"
    private const val TIMED_SESSION_DEDUPE_WINDOW_MS = 5_000L
    private const val LEGACY_TAG_PREFIX = "timer.timed:"
    private const val PUBLICATION_TAG_PREFIX = "timer.timed.v2:"
    private const val EXTRA_OCCURRENCE = "com.example.multitimetracker.timed_occurrence"
    private val recentTimedSessionNotifications = LinkedHashMap<Pair<String, String>, Long>()

    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching { nm.canUseFullScreenIntent() }.getOrDefault(false)
    }

    fun openFullScreenIntentSettings(context: Context) {
        val packageUri = ("package:${context.packageName}").toUri()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = packageUri
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = packageUri
            }
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun cancelNotification(context: Context, notificationId: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (activeTimerNotifications(manager).none { it.tag == null && it.id == notificationId }) return
        HubNotificationPlatform.cancel(context, notificationId)
    }

    internal fun acknowledgeTimedSession(context: Context, intent: Intent) {
        withActivePublication(context, intent) { true }
    }

    /** Runs the action under the profile guard. A true result dismisses this publication. */
    internal fun withActivePublication(
        context: Context,
        intent: Intent,
        consume: () -> Boolean,
    ): Boolean {
        val profileId = intent.getStringExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID) ?: return false
        val id = intent.getIntExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, 0)
        if (!intent.hasExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID)) return false
        val scope = intent.data ?: return false
        // Older actions contain only profile and Int, which cannot prove a publication.
        val token = scope.pathSegments.getOrNull(3) ?: return false
        if (scope != publicationUri(profileId, id, token)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val tag = publicationTag(profileId, token)
        var matched = false
        DatabaseProfiles.runIfActiveProfile(context, profileId) {
            if (activeTimerNotifications(manager).none { it.id == id && it.tag == tag }) return@runIfActiveProfile
            if (consume()) HubNotificationPlatform.cancelTagged(context, tag, id)
            matched = true
        }
        return matched
    }

    internal fun pruneInactiveNotifications(context: Context) {
        val profileId = DatabaseProfiles.activeProfileId(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        DatabaseProfiles.runIfActiveProfile(context, profileId) {
            activeTimerNotifications(manager).forEach { posted ->
                val tag = posted.tag
                if (tag == null ||
                    (tag.startsWith(LEGACY_TAG_PREFIX) && tag != LEGACY_TAG_PREFIX + profileId) ||
                    (tag.startsWith(PUBLICATION_TAG_PREFIX) && !isPublicationForProfile(tag, profileId))
                ) {
                    // Cleanup is best effort, including after a committed switch.
                    runCatching { HubNotificationPlatform.cancelTagged(context, tag, posted.id) }
                }
            }
        }
    }

    fun ensureChannel(context: Context) {
        val alarmSound: Uri = android.provider.Settings.System.DEFAULT_ALARM_ALERT_URI
        val notificationSound: Uri = android.provider.Settings.System.DEFAULT_NOTIFICATION_URI
        val alarmAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val notificationAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        HubNotificationPlatform.ensureChannel(
            context = context,
            id = CHANNEL_ID,
            name = context.getString(R.string.time_fence_critical_channel_name),
            importance = NotificationManager.IMPORTANCE_HIGH,
            description = context.getString(R.string.time_fence_critical_channel_description),
        ) {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 250, 120, 250, 120, 450)
            enableLights(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            setSound(alarmSound, alarmAttrs)
        }

        HubNotificationPlatform.ensureChannel(
            context = context,
            id = TIMED_SESSION_NORMAL_CHANNEL_ID,
            name = context.getString(R.string.timed_session_channel_name),
            importance = NotificationManager.IMPORTANCE_HIGH,
            description = context.getString(R.string.timed_session_channel_description),
        ) {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 250, 120, 250)
            enableLights(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            setSound(notificationSound, notificationAttrs)
        }

        HubNotificationPlatform.ensureChannel(
            context = context,
            id = TIMED_SESSION_ALARM_CHANNEL_ID,
            name = context.getString(R.string.timed_session_alarm_channel_name),
            importance = NotificationManager.IMPORTANCE_HIGH,
            description = context.getString(R.string.timed_session_alarm_channel_description),
        ) {
            enableVibration(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setSound(alarmSound, alarmAttrs)
        }
    }

    internal fun canRequestTimedNotification(context: Context, type: TimedTagNotificationType): Boolean {
        if (!HubNotificationPlatform.canPost(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        ensureChannel(context)
        val channelId = if (type == TimedTagNotificationType.ALARM) TIMED_SESSION_ALARM_CHANNEL_ID else TIMED_SESSION_NORMAL_CHANNEL_ID
        val channel = manager.getNotificationChannel(channelId) ?: return false
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    internal fun notifyTimedSession(
        context: Context,
        notificationId: Int,
        title: String,
        message: String,
        notificationType: TimedTagNotificationType,
        occurrenceId: String,
        linkedUrl: String? = null,
        profileId: String = DatabaseProfiles.activeProfileId(context),
        historyMetadata: com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata =
            com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(module = "timer"),
        question: RandomTimerQuestion? = null,
    ) {
        if (DatabaseProfiles.activeProfileId(context) != profileId) return
        ensureChannel(context)
        if (!HubNotificationPlatform.canPost(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val isAlarm = notificationType == TimedTagNotificationType.ALARM
        val key = profileId to occurrenceId
        // Resolving Workflowy links may read the database. Keep it outside the profile lock.
        val directIntent = if (question == null) AlertNotificationDispatcher.resolveDirectContentIntent(context, message, linkedUrl) else null

        DatabaseProfiles.runIfActiveProfile(context, profileId) {
            val nowElapsed = SystemClock.elapsedRealtime()
            recentTimedSessionNotifications.entries.removeAll { nowElapsed - it.value > TIMED_SESSION_DEDUPE_WINDOW_MS }
            if (key in recentTimedSessionNotifications ||
                activeTimerNotifications(nm).any { posted ->
                    isPublicationForProfile(posted.tag, profileId) &&
                        posted.notification.extras.getString(EXTRA_OCCURRENCE) == occurrenceId
                }
            ) return@runIfActiveProfile

            val token = UUID.randomUUID().toString()
            val scope = publicationUri(profileId, notificationId, token)
            val tag = publicationTag(profileId, token)
            val fullIntent = Intent(context, TimeFenceFullScreenActivity::class.java).apply {
                data = scope
                if (question != null) {
                    putExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, question.sessionId)
                    putExtra(TimeFenceFullScreenActivity.EXTRA_RANDOM_DEADLINE, question.deadlineMs)
                }
                putExtra(TimeFenceFullScreenActivity.EXTRA_TITLE, title)
                putExtra(TimeFenceFullScreenActivity.EXTRA_MESSAGE, message)
                putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profileId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val piFlags = HubNotificationPlatform.pendingIntentFlags(base = 0)
            val fullScreenPi = PendingIntent.getActivity(context, notificationId, fullIntent, piFlags)
            val contentPi = directIntent?.let { external ->
                val tap = Intent(fullIntent).setAction(Intent.ACTION_VIEW)
                    .putExtra(TimeFenceFullScreenActivity.EXTRA_LINK_URI, external.dataString)
                    .putExtra(TimeFenceFullScreenActivity.EXTRA_LINK_PACKAGE, external.`package`)
                PendingIntent.getActivity(context, notificationId, tap, piFlags)
            } ?: fullScreenPi
            val acknowledgeIntent = Intent(context, TimeFenceTimerReceiver::class.java).apply {
                action = TimeFenceTimerReceiver.ACTION_ACK_TIMED_SESSION
                data = scope
                putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profileId)
            }
            val acknowledgePi = PendingIntent.getBroadcast(context, notificationId, acknowledgeIntent, piFlags)
            val channelId = if (isAlarm) TIMED_SESSION_ALARM_CHANNEL_ID else TIMED_SESSION_NORMAL_CHANNEL_ID
            val category = if (isAlarm) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setCategory(category)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(contentPi)
                .addExtras(android.os.Bundle().apply { putString(EXTRA_OCCURRENCE, occurrenceId) })
                .apply {
                    // Passing false changes priority, but still attaches the full-screen intent.
                    if (isAlarm && canUseFullScreenIntent(context)) setFullScreenIntent(fullScreenPi, true)
                }
                // The activity validates the active publication before opening or dismissing it.
                .setAutoCancel(false)
                .apply {
                    if (question == null) addAction(0, context.getString(R.string.ok), acknowledgePi)
                    else addAction(0, context.getString(R.string.random_timer_answer), contentPi)
                }
                .build()

            if (HubNotificationPlatform.postTagged(context, tag, notificationId, notification, historyMetadata)) {
                recentTimedSessionNotifications[key] = nowElapsed
            }
        }
    }

    private fun publicationUri(profileId: String, id: Int, token: String): Uri =
        Uri.Builder().scheme("mtt").authority("timed-notification").appendPath("v2")
            .appendPath(profileId).appendPath(id.toString()).appendPath(token).build()

    private fun publicationProfileTag(profileId: String) = PUBLICATION_TAG_PREFIX + Uri.encode(profileId)

    private fun publicationTag(profileId: String, token: String) = "${publicationProfileTag(profileId)}:$token"

    private fun isPublicationForProfile(tag: String?, profileId: String): Boolean =
        tag?.substringBeforeLast(':') == publicationProfileTag(profileId)

    private fun activeTimerNotifications(manager: NotificationManager): List<StatusBarNotification> =
        runCatching { manager.activeNotifications.filter { isTimerChannel(it.notification.channelId) } }
            .getOrDefault(emptyList())

    private fun isTimerChannel(channelId: String?): Boolean = when (channelId) {
        CHANNEL_ID,
        LEGACY_TIMED_SESSION_NORMAL_CHANNEL_ID,
        LEGACY_TIMED_SESSION_ALARM_CHANNEL_ID,
        TIMED_SESSION_NORMAL_CHANNEL_ID,
        TIMED_SESSION_ALARM_CHANNEL_ID -> true
        else -> false
    }
}
