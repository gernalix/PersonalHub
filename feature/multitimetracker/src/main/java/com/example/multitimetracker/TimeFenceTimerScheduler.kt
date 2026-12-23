package com.example.multitimetracker

import androidx.core.net.toUri
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.example.multitimetracker.capsules.alerts.core.randomAlertIdentity
import com.example.multitimetracker.model.TimeFenceRule
import com.gernalix.personalhub.core.alerts.HubAlarmPlatform
import com.gernalix.personalhub.core.alerts.HubAlarmPrecision
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles

object TimeFenceTimerScheduler {
    fun canScheduleExactAlarms(context: Context): Boolean =
        HubAlarmPlatform.canScheduleExact(context)

    fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val packageUri = ("package:${context.packageName}").toUri()
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = packageUri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = packageUri
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
    }

    // Keep cancellation, PendingIntent creation and registration indivisible.
    // A concurrent refresh could otherwise cancel the new token before setAlarmClock,
    // leaving Android with an orphaned alarm that later cancellation cannot address.
    @Synchronized
    fun scheduleTimedSession(
        context: Context,
        sessionId: Long,
        fireAtMs: Long,
        alarmStyle: Boolean = false,
    ) {
        cancelTimedSession(context, sessionId)
        val pi = checkNotNull(timedSessionPendingIntent(
            context = context,
            sessionId = sessionId,
            legacyIdentity = false,
            flags = PendingIntent.FLAG_UPDATE_CURRENT,
        ))
        val showPi = alarmClockShowIntent(
            context = context,
            requestCode = sessionId.toInt(),
            data = ("mtt://timed-session/$sessionId/show").toUri(),
        )
        scheduleExact(context, fireAtMs, pi, showPi, alarmStyle)
    }

    @Synchronized
    fun cancelTimedSession(context: Context, sessionId: Long) {
        for (legacyIdentity in listOf(false, true)) {
            timedSessionPendingIntent(context, sessionId, legacyIdentity, PendingIntent.FLAG_NO_CREATE)
                ?.let { cancelPendingIntent(context, it) }
        }
    }

    fun scheduleRandomAlert(
        context: Context,
        identity: String,
        fireAtMs: Long,
        ruleId: Long,
    ) {
        // A committed plan can become due during the save. The receiver verifies the
        // saved occurrence, so submitting its original timestamp also handles this case.
        val pi = checkNotNull(
            randomAlertPendingIntent(context, identity, fireAtMs, ruleId, PendingIntent.FLAG_UPDATE_CURRENT),
        )
        val showPi = alarmClockShowIntent(
            context = context,
            requestCode = (identity.hashCode() xor fireAtMs.hashCode()),
            data = ("mtt://random-alert/$identity/$fireAtMs/show").toUri(),
        )
        scheduleExact(context, fireAtMs, pi, showPi, alarmStyle = false)
    }

    fun cancelRandomAlert(context: Context, identity: String, fireAtMs: Long) {
        val operation = randomAlertPendingIntent(context, identity, fireAtMs, -1L, PendingIntent.FLAG_NO_CREATE)
        if (operation != null) cancelPendingIntent(context, operation)
    }

    internal fun reconcileCommittedRandomAlerts(context: Context, before: List<TimeFenceRule>, after: List<TimeFenceRule>) {
        val previous = randomAlarmPlan(before)
        val current = randomAlarmPlan(after)
        for (alarm in previous - current) {
            runCatching { cancelRandomAlert(context, alarm.identity, alarm.fireAtMs) }
                .onFailure { Log.w("MTT_TIMER", "Unable to cancel obsolete random alert", it) }
        }
        for (alarm in current - previous) {
            runCatching {
                scheduleRandomAlert(context, alarm.identity, alarm.fireAtMs, alarm.ruleId)
            }.onFailure { Log.w("MTT_TIMER", "Unable to schedule committed random alert", it) }
        }
    }

    private data class RandomAlarm(val ruleId: Long, val identity: String, val fireAtMs: Long)

    private fun randomAlarmPlan(rules: List<TimeFenceRule>): Set<RandomAlarm> = buildSet {
        for (rule in rules) {
            if (rule.isDeleted || !rule.isEnabled || !rule.randomAlertsEnabled) continue
            val identity = randomAlertIdentity(rule.id, rule.randomAlertIdentity)
            for (at in rule.randomAlertScheduledAtMs) {
                add(RandomAlarm(rule.id, identity, at))
            }
        }
    }

    fun cancelLegacyTimerAlert(
        context: Context,
        ruleId: Long,
        sessionId: Long,
        expectedSessionStartAtMs: Long,
    ) {
        cancelPendingIntent(
            context,
            legacyTimerAlertPendingIntent(
                context = context,
                ruleId = ruleId,
                sessionId = sessionId,
                expectedSessionStartAtMs = expectedSessionStartAtMs,
                legacyIdentity = false,
            )
        )
        cancelPendingIntent(
            context,
            legacyTimerAlertPendingIntent(
                context = context,
                ruleId = ruleId,
                sessionId = sessionId,
                expectedSessionStartAtMs = expectedSessionStartAtMs,
                legacyIdentity = true,
            )
        )
    }

    private fun immutableFlags(base: Int): Int =
        HubNotificationPlatform.pendingIntentFlags(base)

    private fun cancelPendingIntent(context: Context, pi: PendingIntent) {
        HubAlarmPlatform.cancel(context, pi)
    }

    private fun alarmClockShowIntent(
        context: Context,
        requestCode: Int,
        data: Uri,
    ): PendingIntent {
        val profileId = DatabaseProfiles.activeProfileId(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            this.data = data.buildUpon().appendQueryParameter("profile_id", profileId).build()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            requestCode xor profileId.hashCode(),
            intent,
            immutableFlags(PendingIntent.FLAG_UPDATE_CURRENT)
        )
    }

    private fun timedSessionPendingIntent(
        context: Context,
        sessionId: Long,
        legacyIdentity: Boolean,
        flags: Int,
    ): PendingIntent? {
        val profileId = DatabaseProfiles.activeProfileId(context)
        val intent = Intent(context, TimeFenceTimerReceiver::class.java).apply {
            action = TimeFenceTimerReceiver.ACTION_FIRE_TIMED_SESSION
            putExtra(TimeFenceTimerReceiver.EXTRA_SESSION_ID, sessionId)
            if (!legacyIdentity) {
                putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profileId)
                data = ("mtt://timed-session/$profileId/$sessionId").toUri()
            }
        }
        return PendingIntent.getBroadcast(
            context,
            if (legacyIdentity) sessionId.toInt() else sessionId.toInt() xor profileId.hashCode(),
            intent,
            immutableFlags(flags)
        )
    }

    private fun legacyTimerAlertPendingIntent(
        context: Context,
        ruleId: Long,
        sessionId: Long,
        expectedSessionStartAtMs: Long,
        legacyIdentity: Boolean,
    ): PendingIntent {
        val profileId = DatabaseProfiles.activeProfileId(context)
        val intent = Intent(context, TimeFenceTimerReceiver::class.java).apply {
            action = LEGACY_ACTION_FIRE_TIMER
            if (!legacyIdentity) {
                putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profileId)
                data = ("mtt://time-fence/$profileId/$ruleId/$sessionId/$expectedSessionStartAtMs").toUri()
            }
        }

        val legacyRequestCode = (ruleId xor sessionId xor expectedSessionStartAtMs).hashCode()
        val requestCode = if (legacyIdentity) legacyRequestCode else legacyRequestCode xor profileId.hashCode()
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            immutableFlags(PendingIntent.FLAG_UPDATE_CURRENT)
        )
    }

    private fun randomAlertPendingIntent(
        context: Context,
        identity: String,
        fireAtMs: Long,
        ruleId: Long,
        flags: Int,
    ): PendingIntent? {
        val profileId = DatabaseProfiles.activeProfileId(context)
        val intent = Intent(context, TimeFenceTimerReceiver::class.java).apply {
            action = TimeFenceTimerReceiver.ACTION_RANDOM_ALERT
            data = Uri.Builder().scheme("mtt").authority("random-alert")
                .appendPath(profileId).appendPath(identity).appendPath(fireAtMs.toString()).build()
            putExtra(TimeFenceTimerReceiver.EXTRA_PROFILE_ID, profileId)
            putExtra(TimeFenceTimerReceiver.EXTRA_ALERT_RULE_ID, ruleId)
            putExtra(TimeFenceTimerReceiver.EXTRA_NOTIFICATION_ID, (identity.hashCode() xor fireAtMs.hashCode()))
        }
        return PendingIntent.getBroadcast(
            context,
            identity.hashCode() xor fireAtMs.hashCode() xor profileId.hashCode(),
            intent,
            immutableFlags(flags)
        )
    }

    private fun scheduleExact(
        context: Context,
        fireAtMs: Long,
        pi: PendingIntent,
        showPi: PendingIntent,
        alarmStyle: Boolean = false,
    ) {
        val scheduled = HubAlarmPlatform.schedule(
            context = context,
            triggerAtMs = fireAtMs,
            operation = pi,
            precision = HubAlarmPrecision.EXACT,
            showIntent = showPi,
            alarmStyle = alarmStyle,
        )
        if (!scheduled) {
            Log.e("MTT_TIMER", "Unable to schedule timed session fireAtMs=$fireAtMs")
        }
    }

    private const val LEGACY_ACTION_FIRE_TIMER = "com.example.multitimetracker.ACTION_TIMEFENCE_TIMER"
}
