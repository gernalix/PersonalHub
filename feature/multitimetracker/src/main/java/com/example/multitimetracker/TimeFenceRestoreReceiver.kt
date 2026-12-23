package com.example.multitimetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.example.multitimetracker.capsules.alerts.core.buildLegacyTimerAlertCleanup
import com.example.multitimetracker.capsules.alerts.core.executeLegacyTimerAlertCleanup
import com.example.multitimetracker.capsules.alerts.core.randomAlertIdentity
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.persistence.SnapshotStore
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions

class TimeFenceRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Opening an externally migrated database can take longer than a broadcast's
                // deadline. Never wait for DatabaseGate on the main/broadcast thread.
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    "timer-restore-active-profile",
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<TimeFenceRestoreWorker>().build(),
                )
            }
            else -> return
        }
    }

    companion object {
        internal fun restoreActiveProfile(context: Context, afterSnapshot: () -> Unit = {}): Boolean {
            val app = context.applicationContext
            if (!DatabaseStartupGate.status(app).ready) return false
            val (profile, database) = DatabaseGate.accessIfOpen {
                DatabaseProfiles.activeProfileId(app) to PersonalHubDatabase.get(app)
            } ?: return false
            val (snapshot, revision) = DatabaseGate.accessIfOpen {
                if (DatabaseProfiles.activeProfileId(app) != profile || PersonalHubDatabase.get(app) !== database) {
                    return@accessIfOpen null
                }
                SnapshotStore.load(app) to SnapshotFieldRevisions.read(database.openHelper.readableDatabase, "*")
            } ?: return false
            afterSnapshot()
            val now = System.currentTimeMillis()
            val tags = DatabaseGate.accessIfOpen {
                if (DatabaseProfiles.activeProfileId(app) != profile || PersonalHubDatabase.get(app) !== database) {
                    return@accessIfOpen null
                }
                val currentRevision = SnapshotFieldRevisions.read(database.openHelper.readableDatabase, "*")
                val fresh = if (currentRevision == revision) snapshot else SnapshotStore.load(app)
                val rules = fresh?.timeFenceRules.orEmpty()
                val currentTags = fresh?.tags.orEmpty()
                TimeFenceNotifier.pruneInactiveNotifications(app)
                val running = DefaultSessionCore(app).readRunningSessions()
                executeLegacyTimerAlertCleanup(app, buildLegacyTimerAlertCleanup(rules, running))
                TimedSessionSupport.syncScheduledAlarms(app, running, currentTags, mutableSetOf(), now)
                rules.filter { it.isEnabled && !it.isDeleted && it.randomAlertsEnabled }.forEach { rule ->
                    val identity = randomAlertIdentity(rule.id, rule.randomAlertIdentity)
                    rule.randomAlertScheduledAtMs.filter { it > now }.forEach { fireAtMs ->
                        TimeFenceTimerScheduler.scheduleRandomAlert(app, identity, fireAtMs, rule.id)
                    }
                }
                currentTags
            } ?: return false
            TimedSessionSupport.reconcileExpiredSessions(app, tags, now, notify = true, profileId = profile, expectedDatabase = database)
            return DatabaseGate.accessIfOpen {
                DatabaseProfiles.activeProfileId(app) == profile && PersonalHubDatabase.get(app) === database
            } ?: false
        }
    }
}

class TimeFenceRestoreWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        return if (TimeFenceRestoreReceiver.restoreActiveProfile(applicationContext)) Result.success()
        else Result.failure() // Startup/recovery owns the next restore when the database is ready.
    }
}
