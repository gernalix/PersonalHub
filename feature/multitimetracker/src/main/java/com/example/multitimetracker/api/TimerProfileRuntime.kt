package com.example.multitimetracker.api

import android.content.Context
import android.content.Intent
import com.example.multitimetracker.MainActivity
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.capsules.alerts.core.buildTimedSessionRestorePlan
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.example.multitimetracker.R
import com.gernalix.personalhub.core.alerts.UnifiedAlertRow
import com.gernalix.personalhub.core.alerts.UnifiedAlertSource
import com.gernalix.personalhub.core.alerts.UnifiedAlertsRoute
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.example.multitimetracker.TimeFenceNotifier
import com.example.multitimetracker.TimeFenceRestoreReceiver
import com.example.multitimetracker.TimeFenceTimerScheduler
import com.example.multitimetracker.capsules.alerts.core.randomAlertIdentity
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.persistence.SnapshotStore

/** Host boundary for retiring and rebuilding profile-scoped Timer runtime state. */
object TimerProfileRuntime {
    fun alerts() = UnifiedAlertSource(
        UnifiedAlertsRoute.Filter.TIMER,
        { Intent(it, MainActivity::class.java) },
        ::upcoming,
    )

    private fun upcoming(context: Context, profile: String, nowMs: Long): List<UnifiedAlertRow> =
        DatabaseGate.access {
            if (profile != DatabaseProfiles.activeProfileId(context)) return@access emptyList()
            val tags = SnapshotStore.readHistoryTags(PersonalHubDatabase.get(context).openHelper.readableDatabase)
            val sessions = DefaultSessionCore(context).readRunningSessions()
            val byId = sessions.associateBy { it.id }
            val plan = buildTimedSessionRestorePlan(sessions, tags, nowMs, RandomTimerStore.randomSessionIds(context))
            plan.alarms.map { alarm ->
                val destination = Intent(context, MainActivity::class.java).setData(
                    HubDeepLinkContract.moduleUri("timer", "sessionId" to alarm.sessionId.toString()),
                )
                UnifiedAlertRow("session/${alarm.sessionId}", byId.getValue(alarm.sessionId).title,
                    context.getString(R.string.alerts_timed_session),
                    alarm.fireAtMs, destination, opensEditor = true)
            }
        }

    fun retireActiveProfile(context: Context) {
        val app = context.applicationContext
        runCatching { DefaultSessionCore(app).readRunningSessions() }.getOrDefault(emptyList())
            .forEach { TimeFenceTimerScheduler.cancelTimedSession(app, it.id) }
        SnapshotStore.load(app)?.timeFenceRules.orEmpty().forEach { rule ->
            val identity = randomAlertIdentity(rule.id, rule.randomAlertIdentity)
            rule.randomAlertScheduledAtMs.forEach { fireAt ->
                TimeFenceTimerScheduler.cancelRandomAlert(app, identity, fireAt)
            }
        }
    }

    fun restoreActiveProfile(context: Context): Boolean =
        TimeFenceRestoreReceiver.restoreActiveProfile(context.applicationContext)

    /** Notification cleanup after a committed switch can run while the database is frozen. */
    fun pruneInactiveNotifications(context: Context) {
        TimeFenceNotifier.pruneInactiveNotifications(context.applicationContext)
    }
}
