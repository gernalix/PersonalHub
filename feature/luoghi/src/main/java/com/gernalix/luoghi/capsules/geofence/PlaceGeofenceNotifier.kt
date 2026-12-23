package com.gernalix.luoghi.capsules.geofence

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import org.json.JSONObject
import com.gernalix.personalhub.core.database.DatabaseProfiles
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.gernalix.luoghi.R
import com.gernalix.luoghi.data.PlaceGeofenceTransitionLogEntity
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform

internal object PlaceGeofenceNotifier {
    const val CHANNEL_ID = "places_geofence"
    private const val TAG = "places:geofence:question"
    private const val ID = 43191
    private const val AUTO_TAG = "places:geofence:visit"
    private const val AUTO_ID = 43193

    fun automaticKey(eventUuid: String) = "automatic:$eventUuid"

    fun available(context: Context): Boolean {
        if (!HubNotificationPlatform.canPost(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = HubNotificationPlatform.ensureChannel(context, CHANNEL_ID,
            context.getString(R.string.geofence_channel_name), NotificationManager.IMPORTANCE_HIGH)
        return channel != null && channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun show(context: Context, prompt: PlaceGeofenceTransitionLogEntity, name: String, profile: String, session: String?, remainingMs: Long,
        previousName: String? = null, choice: GeofenceChoice? = null,
    ): Boolean {
        val key = GeofenceDiagnosticJournal.promptKey(prompt.placeUuid, prompt.id, prompt.bucket)
        val attemptedAt = System.currentTimeMillis()
        val expiresAt = attemptedAt + remainingMs.coerceAtLeast(0)
        val info = JSONObject().put("place_uuid", prompt.placeUuid).put("place_name", name.take(160))
            .put("prompt_type", prompt.transition.removeSuffix("_PENDING"))
            .put("detected_at_ms", -prompt.bucket).put("expires_at_ms", expiresAt)
        GeofenceDiagnosticJournal.notification(context, profile, key, "POST_ATTEMPT", attemptedAt, info)
        fun action(yes: Boolean): PendingIntent {
            val intent = Intent(context, PlaceGeofenceReceiver::class.java).apply {
                action = PlaceGeofenceReceiver.ACTION_ANSWER
                data = Uri.Builder().scheme("places").authority("geofence-answer")
                    .appendPath(profile).appendPath(prompt.placeUuid).appendPath(prompt.id.toString())
                    .appendPath(prompt.bucket.toString()).appendPath(yes.toString()).build()
                putExtra(PlaceGeofenceRegistrar.PROFILE_ID, profile)
                putExtra("session", session)
            }
            return PendingIntent.getBroadcast(context, 0, intent, HubNotificationPlatform.pendingIntentFlags())
        }
        val dismiss = Intent(context, PlaceGeofenceReceiver::class.java).apply {
            action = PlaceGeofenceReceiver.ACTION_DISMISS
            data = Uri.Builder().scheme("places").authority("geofence-dismiss")
                .appendPath(profile).appendPath(prompt.placeUuid).appendPath(prompt.id.toString())
                .appendPath(prompt.bucket.toString()).build()
            putExtra(PlaceGeofenceRegistrar.PROFILE_ID, profile)
        }
        val metadata = Bundle().apply { putString("places_diagnostic_prompt", key); putString("places_diagnostic_profile", profile) }
        val question = if (prompt.transition == CHECK_OUT_PENDING) R.string.geofence_question_out else R.string.geofence_question_in
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (choice != null && choice.ids.size > 1) context.getString(R.string.geofence_choose_title)
                else context.getString(question, name.ifBlank { context.getString(R.string.unnamed_place) }))
            .apply {
                if (choice != null) {
                    setContentIntent(choice.pendingIntent(context))
                    setContentText(context.getString(R.string.geofence_choose_body))
                } else if (prompt.transition == SWITCH_PENDING) {
                    val explanation = context.getString(R.string.geofence_switch_explanation,
                        previousName?.takeIf { it.isNotBlank() } ?: context.getString(R.string.unnamed_place))
                    setContentText(explanation)
                    setStyle(NotificationCompat.BigTextStyle().bigText(explanation))
                }
            }
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addExtras(metadata)
            .setDeleteIntent(PendingIntent.getBroadcast(context, 0, dismiss, HubNotificationPlatform.pendingIntentFlags()))
            .setTimeoutAfter(remainingMs)
            .setOnlyAlertOnce(true)
            .apply {
                if (choice == null) {
                    addAction(0, context.getString(R.string.geofence_yes), action(true))
                    addAction(0, context.getString(R.string.geofence_no), action(false))
                }
            }
            .build()
        val posted = HubNotificationPlatform.postTagged(context, TAG, ID, notification)
        GeofenceDiagnosticJournal.notification(context, profile, key, if (posted) "POSTED" else "POST_FAILED",
            System.currentTimeMillis(), info)
        return posted
    }

    fun showAutomatic(context: Context, event: PlaceEventEntity, name: String, profile: String,
        timeoutMs: Long, durationMs: Long? = null): Boolean {
        cancelAutomatic(context, if (event.eventType == "CHECK_OUT") "CHECKOUT" else "NEXT_VISIT")
        val key = automaticKey(event.eventUuid)
        val attemptedAt = System.currentTimeMillis()
        val expiresAt = attemptedAt + timeoutMs
        val arrival = event.eventType == "CHECK_IN"
        val kind = if (arrival) "AUTO_CHECK_IN" else "AUTO_CHECK_OUT"
        val info = JSONObject().put("place_uuid", event.placeId).put("place_name", name.take(160))
            .put("prompt_type", kind).put("detected_at_ms", event.timestamp).put("expires_at_ms", expiresAt)
            .put("visit_recorded", true)
        GeofenceDiagnosticJournal.notification(context, profile, key, "POST_ATTEMPT", attemptedAt, info)
        val undo = Intent(context, PlaceGeofenceReceiver::class.java).apply {
            action = PlaceGeofenceReceiver.ACTION_AUTO_UNDO
            data = Uri.Builder().scheme("places").authority("geofence-undo")
                .appendPath(profile).appendPath(event.eventUuid).appendPath(automaticEventFingerprint(event))
                .appendPath(expiresAt.toString()).build()
            putExtra(PlaceGeofenceRegistrar.PROFILE_ID, profile)
        }
        val dismiss = Intent(context, PlaceGeofenceReceiver::class.java).apply {
            action = PlaceGeofenceReceiver.ACTION_AUTO_DISMISS
            data = Uri.Builder().scheme("places").authority("geofence-auto-dismiss")
                .appendPath(profile).appendPath(event.eventUuid).build()
            putExtra(PlaceGeofenceRegistrar.PROFILE_ID, profile)
        }
        val metadata = Bundle().apply {
            putString("places_diagnostic_prompt", key); putString("places_diagnostic_profile", profile)
        }
        val title = context.getString(if (arrival) R.string.geofence_notification_checkin_format else R.string.geofence_notification_checkout_format,
            name.ifBlank { context.getString(R.string.unnamed_place) })
        val text = if (!arrival && durationMs != null)
            context.getString(R.string.geofence_auto_checkout_duration, (durationMs / 60_000L).coerceAtLeast(0))
            else context.getString(R.string.geofence_auto_visit_body)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher).setContentTitle(title).setContentText(text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).addExtras(metadata).setTimeoutAfter(timeoutMs)
            .setDeleteIntent(PendingIntent.getBroadcast(context, 0, dismiss, HubNotificationPlatform.pendingIntentFlags()))
            .addAction(0, context.getString(R.string.undo),
                PendingIntent.getBroadcast(context, 0, undo, HubNotificationPlatform.pendingIntentFlags()))
            .build()
        val posted = HubNotificationPlatform.postTagged(context, AUTO_TAG, AUTO_ID, notification)
        GeofenceDiagnosticJournal.notification(context, profile, key, if (posted) "POSTED" else "POST_FAILED",
            System.currentTimeMillis(), info)
        return posted
    }

    private fun activeAutomatic(context: Context) = runCatching { context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications?.firstOrNull { it.tag == AUTO_TAG && it.id == AUTO_ID }?.notification?.extras }.getOrNull()

    suspend fun cancelInactiveAutomatic(context: Context, dao: PlaceDao) {
        val active = activeAutomatic(context) ?: return
        if (active.getString("places_diagnostic_profile") != DatabaseProfiles.activeProfileId(context)) return
        val key = active.getString("places_diagnostic_prompt")?.takeIf { it.startsWith("automatic:") } ?: return
        val uuid = key.removePrefix("automatic:")
        val event = dao.getEventByUuid(uuid)
        if (event == null || dao.getPlace(event.placeId)?.archived != false) {
            cancelAutomatic(context, "PLACE_INACTIVE", uuid)
        }
    }

    fun cancelAutomatic(context: Context, reason: String?, onlyEventUuid: String? = null) {
        val active = activeAutomatic(context)
        val profile = active?.getString("places_diagnostic_profile")
        val key = active?.getString("places_diagnostic_prompt")
        if (onlyEventUuid != null && (key != automaticKey(onlyEventUuid) ||
                profile != DatabaseProfiles.activeProfileId(context))) return
        if (profile != null && key != null && profile == DatabaseProfiles.activeProfileId(context) && reason != null) {
            GeofenceDiagnosticJournal.notification(context, profile, key, "CANCELLED", System.currentTimeMillis(),
                JSONObject().put("reason", reason))
        }
        HubNotificationPlatform.cancelTagged(context, AUTO_TAG, AUTO_ID)
    }

    fun cancel(context: Context, reason: String? = "APP_CANCELLED") {
        // Cancel readback is diagnostic only; explicit transaction outcomes are journaled by the receiver.
        val active = runCatching { context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications?.firstOrNull { it.tag == TAG && it.id == ID }?.notification?.extras }.getOrNull()
        val profile = active?.getString("places_diagnostic_profile")
        val key = active?.getString("places_diagnostic_prompt")
        if (profile != null && key != null && profile == DatabaseProfiles.activeProfileId(context) && reason != null) {
            GeofenceDiagnosticJournal.notification(context, profile, key, "CANCELLED", System.currentTimeMillis(),
                JSONObject().put("reason", reason))
        }
        HubNotificationPlatform.cancelTagged(context, TAG, ID)
    }
}
