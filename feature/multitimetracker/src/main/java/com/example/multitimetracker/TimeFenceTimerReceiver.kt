package com.example.multitimetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.multitimetracker.model.TimedTagNotificationType
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.example.multitimetracker.widget.QuickSessionWidgetProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.WorkflowyHubBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(CapsuleWriteApi::class)
class TimeFenceTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_FIRE_TIMED_SESSION && action != ACTION_ACK_TIMED_SESSION && action != ACTION_RANDOM_ALERT) return
        if (!isForActiveProfile(context, intent)) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                dispatch(appContext, intent)
            } finally {
                pendingResult.finish()
            }
        }
    }

    internal suspend fun dispatch(
        context: Context,
        intent: Intent,
        notificationUrl: suspend (Context, HubEntityRef) -> String? = WorkflowyHubBridge::notificationUrl,
    ) {
        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID) ?: return
        if (profileId != DatabaseProfiles.activeProfileId(context)) return
        when (intent.action) {
            ACTION_FIRE_TIMED_SESSION -> handleTimedSession(context, intent, profileId)
            ACTION_ACK_TIMED_SESSION -> TimeFenceNotifier.acknowledgeTimedSession(context, intent)
            ACTION_RANDOM_ALERT -> handleRandomAlert(context, intent, profileId, notificationUrl)
        }
    }

    private fun handleTimedSession(context: Context, intent: Intent, profileId: String) {
        val sessionId = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
        if (sessionId <= 0L) return
        val tags = DatabaseGate.accessIfOpen {
            if (!isForActiveProfile(context, intent)) null else SnapshotStore.load(context)?.tags.orEmpty()
        } ?: return
        if (TimedSessionSupport.reconcileExpiredSessions(
                context, tags, System.currentTimeMillis(), notify = true, profileId = profileId, sessionId = sessionId,
            )) {
            context.sendBroadcast(
                Intent(QuickSessionWidgetProvider.ACTION_SNAPSHOT_CHANGED).setPackage(context.packageName)
            )
        }
    }

    private suspend fun handleRandomAlert(
        context: Context,
        intent: Intent,
        profileId: String,
        notificationUrl: suspend (Context, HubEntityRef) -> String?,
    ) {
        val uri = intent.data ?: return
        if (uri.scheme != "mtt" || uri.host != "random-alert") return
        val parts = uri.pathSegments
        if (parts.size != 3 || parts[0] != profileId) return
        val identity = parts[1]
        val fireAtMs = parts[2].toLongOrNull()?.takeIf { it > 0 && it <= System.currentTimeMillis() } ?: return
        val ruleId = intent.getLongExtra(EXTRA_ALERT_RULE_ID, -1L)
        if (ruleId <= 0L) return
        val transactionId = UUID.nameUUIDFromBytes(
            JSONArray().put("timer.random").put(profileId).put(ruleId).put(identity).put(fireAtMs).toString().toByteArray(Charsets.UTF_8),
        ).toString()
        val anchor = DatabaseGate.accessIfOpen {
            if (!isForActiveProfile(context, intent) ||
                SnapshotStore.savedRandomAlertMessage(context, ruleId, identity, fireAtMs) == null
            ) return@accessIfOpen null
            val database = PersonalHubDatabase.get(context)
            if (MutationEventStore.byTransaction(database.openHelper.readableDatabase, transactionId).isNotEmpty()) {
                return@accessIfOpen null
            }
            val canonicalId = runCatching {
                CanonicalIdentityCapsule(context).canonicalId("snapshot.timeFenceRules", ruleId)
            }.getOrDefault(ruleId.toString())
            database to canonicalId
        } ?: return
        val (database, canonicalId) = anchor
        val linkedUrl = try {
            notificationUrl(context, HubEntityRef("timer", "alert", canonicalId))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (!TimeFenceNotifier.canRequestTimedNotification(context, TimedTagNotificationType.NORMAL)) return
        val message = DatabaseGate.accessIfOpen {
            if (!isForActiveProfile(context, intent) || PersonalHubDatabase.get(context) !== database) return@accessIfOpen null
            val db = database.openHelper.writableDatabase
            if (MutationEventStore.byTransaction(db, transactionId).isNotEmpty()) return@accessIfOpen null
            val saved = SnapshotStore.savedRandomAlertMessage(context, ruleId, identity, fireAtMs) ?: return@accessIfOpen null
            MutationEventStore.append(db, MutationEventDraft(
                transactionId = transactionId, module = "timer", eventType = "timer.random.attempted",
                entityType = "alert", entityId = ruleId.toString(), actorType = "system", actorSource = "timer_random_alarm",
                beforeJson = """{"state":"pending"}""", afterJson = """{"state":"attempted"}""",
                contextJson = JSONObject().put("profile", profileId).put("identity", identity)
                    .put("scheduled_ms", fireAtMs).toString(),
            ))
            saved
        } ?: return
        val id = intent.getIntExtra(EXTRA_NOTIFICATION_ID, identity.hashCode() xor fireAtMs.hashCode())
        TimeFenceNotifier.notifyTimedSession(
            context = context,
            notificationId = id,
            title = context.getString(R.string.random_alert_timer_title),
            message = message,
            notificationType = TimedTagNotificationType.NORMAL,
            occurrenceId = "random:$transactionId",
            linkedUrl = linkedUrl,
            profileId = profileId,
            historyMetadata = com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                module = "timer", scheduledAt = fireAtMs,
                entityKind = "timer/alert", entityId = canonicalId),
        )
    }

    companion object {
        internal fun isForActiveProfile(context: Context, intent: Intent): Boolean =
            intent.getStringExtra(EXTRA_PROFILE_ID) == DatabaseProfiles.activeProfileId(context)

        const val ACTION_FIRE_TIMED_SESSION = "com.example.multitimetracker.ACTION_TIMED_SESSION"
        const val ACTION_ACK_TIMED_SESSION = "com.example.multitimetracker.ACTION_ACK_TIMED_SESSION"
        const val ACTION_RANDOM_ALERT = "com.example.multitimetracker.ACTION_RANDOM_ALERT"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        const val EXTRA_ALERT_RULE_ID = "extra_alert_rule_id"
    }
}
