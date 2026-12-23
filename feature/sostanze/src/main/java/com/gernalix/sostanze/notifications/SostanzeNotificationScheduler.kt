package com.gernalix.sostanze.notifications

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.alerts.HubAlertEngine
import com.gernalix.personalhub.core.alerts.HubAlertSlot
import com.gernalix.personalhub.core.alerts.HubAlarmPrecision
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.R
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val RANDOM_ALERT_ACTION_PREFIX = "com.gernalix.sostanze.RANDOM_ALERT."

internal data class SostanzeRandomAlarm(val profile: String, val substanceId: Long, val fireAtMs: Long) {
    private val scopedIdentity = "$profile.substance-$substanceId"
    val action: String = "$RANDOM_ALERT_ACTION_PREFIX$scopedIdentity.$fireAtMs"
    val notificationId: Int = scopedIdentity.hashCode() xor fireAtMs.hashCode()

    companion object {
        fun fromUri(uri: Uri?): SostanzeRandomAlarm? {
            if (uri?.scheme != HubDeepLinkContract.SCHEME || uri.authority != "sostanze") return null
            val parts = uri.pathSegments
            if (parts.size != 3 || parts[0] != "random-alert") return null
            val profile = parts[1].substringBeforeLast(".substance-", "")
            if (profile.isEmpty()) return null
            val id = parts[1].substringAfterLast(".substance-", "").toLongOrNull() ?: return null
            val fireAt = parts[2].toLongOrNull() ?: return null
            if (id <= 0L || fireAt <= 0L) return null
            return SostanzeRandomAlarm(profile, id, fireAt)
        }
    }
}

class SostanzeNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        if (intent.action == ACTION_PLANNED_ALERT) {
            if (SostanzePlannedAlarm.fromUri(uri) == null) return
        } else {
            val random = SostanzeRandomAlarm.fromUri(uri) ?: return
            if (intent.action != random.action) return
        }
        SostanzeNotificationWork.deliver(context, uri)
    }
}

/** Compatibility adapter for direct callers. The host receives system restore broadcasts. */
class SostanzeNotificationRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        SostanzeNotificationWork.refresh(context, restoreRandom = true)
    }
}

object SostanzeNotificationScheduler {
    const val CHANNEL_ID = "sostanze_reminders"
    private val randomAlerts = Mutex()

    fun ensureChannel(context: Context) {
        HubNotificationPlatform.ensureChannel(
            context = context,
            id = CHANNEL_ID,
            name = context.getString(R.string.notification_channel_name),
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        )
    }

    internal fun postPlanned(context: Context, alarm: SostanzePlannedAlarm, label: String) {
        val (title, text) = plannedMessage(alarm.plan.kind) ?: return
        post(context, context.getString(title), context.getString(text, label), 0, tag = alarm.uri().toString(),
            metadata = com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                module = "substances", scheduledAt = alarm.plan.scheduledForMs,
                entityKind = "substances/planned-" + alarm.plan.kind, entityId = alarm.plan.entityId.toString()))
    }

    internal fun postInteractionCohort(context: Context, alarm: SostanzePlannedAlarm, labels: List<String>) {
        require(alarm.plan.kind == SostanzeNotificationPlans.INTERACTION && labels.size > 1)
        val count = context.resources.getQuantityString(R.plurals.notification_interaction_cohort_count, labels.size, labels.size)
        val tag = HubDeepLinkContract.featureUri("sostanze", "interaction-cohort", alarm.profile,
            alarm.plan.scheduledForMs.toString()).toString()
        post(context, context.getString(R.string.notification_interaction_cohort_title), count, 0,
            tag = tag,
            metadata = com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                module = "substances", scheduledAt = alarm.plan.scheduledForMs,
                entityKind = "substances/planned-interaction-cohort"),
            expandedText = cohortPreview(context, count, labels))
    }

    private fun cohortPreview(context: Context, count: String, labels: List<String>): String {
        // Android can truncate notification text; leave room for a count of omitted names,
        // never a partially displayed substance label. The tap opens Substances.
        val preview = StringBuilder(count)
        var included = 0
        for (label in labels) {
            val separator = if (included == 0) "\n" else ", "
            if (preview.length + separator.length + label.length > 850) break
            preview.append(separator).append(label)
            included++
        }
        if (included < labels.size) {
            preview.append("\n").append(context.getString(R.string.notification_interaction_cohort_more, labels.size - included))
        }
        return preview.toString()
    }

    internal fun plannedMessage(kind: String): Pair<Int, Int>? = when (kind) {
        SostanzeNotificationPlans.INTERACTION -> R.string.notification_interaction_end to R.string.notification_available_again
        SostanzeNotificationPlans.REFILL -> R.string.notification_refill to R.string.notification_refill_text
        SostanzeNotificationPlans.MISSED -> R.string.notification_missed_dose to R.string.notification_missed_text
        else -> null
    }

    internal suspend fun postRandomIfCurrent(
        context: Context,
        alarm: SostanzeRandomAlarm,
        nowMs: Long = System.currentTimeMillis(),
    ) = randomAlerts.withLock {
        if (alarm.fireAtMs > nowMs || alarm.profile != DatabaseProfiles.activeProfileId(context)) return@withLock
        val substance = PersonalHubDatabase.get(context).dao().substanceById(alarm.substanceId)
            ?.takeUnless { it.archived } ?: return@withLock
        val config = SostanzeRandomAlertStore.read(context, alarm.substanceId)
        if (!config.enabled || config.count <= 0 || alarm.fireAtMs !in config.scheduledAtMs) return@withLock
        if (alarm.profile != DatabaseProfiles.activeProfileId(context)) return@withLock
        post(context, context.getString(R.string.random_alert_sostanze_title), substance.name, alarm.notificationId,
            metadata = com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                module = "substances", scheduledAt = alarm.fireAtMs,
                entityKind = "substances/substance", entityId = alarm.substanceId.toString()))
    }

    internal fun post(
        context: Context, title: String, text: String, id: Int, tag: String? = null,
        metadata: com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata =
            com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(),
        expandedText: String? = null,
    ) {
        if (!HubNotificationPlatform.canPost(context)) return
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    id,
                    Intent(context, com.gernalix.sostanze.MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    HubNotificationPlatform.pendingIntentFlags(),
                )
            )
            .apply {
                if (expandedText != null) setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
            }
            .build()
        HubNotificationPlatform.postTagged(context, tag, id, notification, metadata)
    }

    suspend fun saveRandomAlertConfig(
        context: Context,
        substanceId: Long,
        label: String,
        enabled: Boolean,
        count: Int,
        window: SostanzeRandomAlertWindow,
        nowMs: Long = System.currentTimeMillis(),
        nextOffsetMs: (Long) -> Long = { maxMs -> Random.nextLong(1L, maxMs + 1L) },
    ): Unit = withContext(Dispatchers.IO) {
        randomAlerts.withLock {
            DatabaseGate.access {
                val profile = DatabaseProfiles.activeProfileId(context)
                val old = SostanzeRandomAlertStore.read(context, substanceId, label)
                val scheduled = if (enabled && count > 0) {
                    planSostanzeRandomAlertInstants(nowMs, count, window, nextOffsetMs)
                } else {
                    emptyList()
                }
                val config = SostanzeRandomAlertConfig(
                    substanceId = substanceId,
                    label = label,
                    enabled = enabled,
                    count = count.coerceAtLeast(0),
                    window = window,
                    scheduledAtMs = scheduled,
                )
                // Commit the new source of truth before retiring its old alarms.
                SostanzeRandomAlertStore.write(context, config)
                val desired = scheduled.filter { it > System.currentTimeMillis() }
                // Retire removed Random slots even if Android has already queued them.
                (old.scheduledAtMs - scheduled.toSet()).forEach { cancelRandomAlert(context, old.identity, it, profile) }
                HubAlertEngine.reconcileSlots(context, profile, nowMs, emptyList(),
                    desired.map { slot(context, config.identity, it, profile) })
            }
        }
    }

    suspend fun retireRandomAlerts(context: Context): Unit = randomAlerts.withLock {
        val profile = DatabaseProfiles.activeProfileId(context)
        SostanzeRandomAlertStore.all(context).forEach { config ->
            config.scheduledAtMs.forEach { cancelRandomAlert(context, config.identity, it, profile) }
        }
    }

    suspend fun restoreRandomAlerts(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        replanExpired: Boolean = true,
        nextOffsetMs: (Long) -> Long = { maxMs -> Random.nextLong(1L, maxMs + 1L) },
    ): Unit = randomAlerts.withLock {
        val profile = DatabaseProfiles.activeProfileId(context)
        SostanzeRandomAlertStore.legacySchedules(context).forEach { (identity, fireAt) ->
            cancelRandomAlert(context, identity, fireAt, profile = null)
        }
        SostanzeRandomAlertStore.all(context)
            .filter { it.enabled && it.count > 0 }
            .forEach { config ->
                val future = config.scheduledAtMs.filter { it > nowMs }
                if (future.isEmpty() && !replanExpired) return@forEach
                val scheduled = future.ifEmpty {
                    planSostanzeRandomAlertInstants(nowMs, config.count, config.window, nextOffsetMs)
                }
                if (scheduled != config.scheduledAtMs) {
                    SostanzeRandomAlertStore.write(context, config.copy(scheduledAtMs = scheduled))
                }
                HubAlertEngine.reconcileSlots(context, profile, nowMs, emptyList(),
                    scheduled.filter { it > System.currentTimeMillis() }.map { slot(context, config.identity, it, profile) })
            }
    }

    private fun cancelRandomAlert(context: Context, identity: String, fireAtMs: Long, profile: String?) {
        HubAlertEngine.cancel(context, slot(context, identity, fireAtMs, profile))
    }

    private fun slot(context: Context, identity: String, fireAtMs: Long, profile: String?): HubAlertSlot {
        val scopedIdentity = profile?.let { "$it.$identity" } ?: identity
        val intent = Intent(context, SostanzeNotificationReceiver::class.java)
            .setAction("$RANDOM_ALERT_ACTION_PREFIX$scopedIdentity.$fireAtMs")
            .setData(HubDeepLinkContract.featureUri("sostanze", "random-alert", scopedIdentity, fireAtMs.toString()))
        return HubAlertSlot(profile.orEmpty(), fireAtMs, intent, HubAlarmPrecision.ALLOW_WHILE_IDLE,
            requestCode = scopedIdentity.hashCode() xor fireAtMs.hashCode())
    }
}
