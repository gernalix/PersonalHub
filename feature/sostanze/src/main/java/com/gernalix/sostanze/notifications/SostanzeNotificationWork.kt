package com.gernalix.sostanze.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.alerts.HubAlarmPlatform
import com.gernalix.personalhub.core.alerts.HubAlarmPrecision
import com.gernalix.personalhub.core.alerts.HubAlertEngine
import com.gernalix.personalhub.core.alerts.HubAlertSlot
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.domain.NotificationPlan
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val ACTION_PLANNED_ALERT = "com.gernalix.sostanze.PLANNED_ALERT"
private const val INPUT_PLAN = "plan"
private const val RESTORE_RANDOM = "restore-random"

internal data class SostanzePlannedAlarm(val profile: String, val plan: NotificationPlan) {
    fun uri(): Uri = HubDeepLinkContract.featureUri(
        "sostanze", "planned-alert", profile, plan.kind, plan.entityId.toString(), plan.scheduledForMs.toString(),
    )

    companion object {
        fun fromUri(uri: Uri?): SostanzePlannedAlarm? {
            if (uri?.scheme != HubDeepLinkContract.SCHEME || uri.authority != "sostanze") return null
            val parts = uri.pathSegments
            if (parts.size != 5 || parts[0] != "planned-alert" || parts[2] !in SostanzeNotificationPlans.kinds) return null
            val id = parts[3].toLongOrNull() ?: return null
            val at = parts[4].toLongOrNull() ?: return null
            return SostanzePlannedAlarm(parts[1], NotificationPlan(parts[2], id, at))
        }
    }
}

internal object SostanzeNotificationWork {
    private val installed = AtomicBoolean()
    private val reconciliation = Mutex()

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            PersonalHubDatabase.get(app).invalidationTracker.createFlow(
                "substances", "intake_events", "prescriptions", "interaction_rules", "interaction_targets",
            ).drop(1).onEach { refresh(app) }.catch { error ->
                Log.w("SostanzeNotifications", "Unable to observe plan changes", error)
            }.collect { }
        }
    }

    fun refresh(context: Context, restoreRandom: Boolean = false): Operation {
        val work = OneTimeWorkRequestBuilder<SostanzeNotificationRefreshWorker>()
            .setInputData(workDataOf(RESTORE_RANDOM to restoreRandom))
            .build()
        // Keep the original name for system restores so an ordinary change can't replace one in flight.
        val name = if (restoreRandom) "sostanze-refresh-notifications" else "sostanze-reconcile-notifications"
        return WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            name,
            ExistingWorkPolicy.REPLACE,
            work,
        )
    }

    fun deliver(context: Context, uri: Uri) {
        val identity = uri.toString()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "sostanze-deliver:$identity",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SostanzeNotificationDeliveryWorker>()
                .setInputData(workDataOf(INPUT_PLAN to identity))
                .apply {
                    // The alarm is already due. Use Android's expedited jobs where available.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build(),
        )
    }

    suspend fun reconcile(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = reconciliation.withLock {
        val profile = DatabaseProfiles.activeProfileId(context)
        val db = PersonalHubDatabase.get(context)
        val dao = db.dao()
        val plans = SostanzeNotificationPlans(db)
        val upcoming = plans.upcoming(nowMs, zone)
        val tracked = dao.allNotificationState().filter { it.kind in SostanzeNotificationPlans.kinds }
        val existing = tracked.associateBy { NotificationPlan(it.kind, it.entityId, it.scheduledForMs) }
        // Keep durable receipts. In particular a clock rollback must not re-arm a delivered occurrence.
        val claimed = existing.filterValues { it.sentAtMs != null || it.sentAtUtc != null }.keys
        val pending = existing.keys - claimed
        val desired = upcoming - claimed
        // A due inexact alarm may be in Android/WorkManager's queue. Retain its authoritative
        // row only while still deliverable; do not turn reconciliation into retrospective delivery.
        val retainedDue = mutableSetOf<NotificationPlan>()
        for (plan in pending - desired) {
            if (SostanzeNotificationPlans.isDeliverableAt(plan, nowMs) &&
                plans.currentLabel(plan, nowMs, zone) != null) retainedDue += plan
        }
        if (profile != DatabaseProfiles.activeProfileId(context)) return@withLock true

        // Journal new plans before touching AlarmManager so a retry can recover a partial update.
        SostanzeRepository(db).saveNotifications((desired - existing.keys).toList())
        val obsolete = pending - desired - retainedDue
        // The shared engine intentionally keeps due inexact alarms. Substances must explicitly
        // cancel stale ones, including those already past their deadline.
        obsolete.forEach { HubAlertEngine.cancel(context, slot(context, profile, it)) }
        pending.forEach { cancelLegacy(context, it) }
        val scheduled = HubAlertEngine.reconcileSlots(
            context, profile, nowMs,
            previous = emptyList(),
            desired = desired.map { slot(context, profile, it) },
        )
        obsolete.mapNotNull { existing[it]?.id }.chunked(256).forEach { dao.deleteNotificationStates(it) }
        scheduled
    }

    /** Claim a planned occurrence durably before requesting Android delivery. */
    suspend fun deliverPlanned(
        context: Context,
        alarm: SostanzePlannedAlarm,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = reconciliation.withLock {
        if (alarm.profile != DatabaseProfiles.activeProfileId(context)) return@withLock false
        if (!SostanzeNotificationPlans.isDeliverableAt(alarm.plan, nowMs)) return@withLock false
        val db = PersonalHubDatabase.get(context)
        val dao = db.dao()
        val claimed = db.withTransaction {
            // An untracked, retired or already consumed URI is never a new occurrence.
            val tracked = dao.allNotificationState()
            val trigger = tracked.firstOrNull {
                it.kind == alarm.plan.kind && it.entityId == alarm.plan.entityId &&
                    it.scheduledForMs == alarm.plan.scheduledForMs
            } ?: return@withTransaction emptyList()
            if (trigger.sentAtMs != null || trigger.sentAtUtc != null) return@withTransaction emptyList()
            val plans = SostanzeNotificationPlans(db)
            val triggerLabel = plans.currentLabel(alarm.plan, nowMs, zone)
                ?: return@withTransaction emptyList()
            // Coalesce all currently valid, separately planned block ends with the exact same
            // deadline into one delivery. No new timer or retrospective occurrence is created.
            val cohort = if (alarm.plan.kind == SostanzeNotificationPlans.INTERACTION) {
                tracked.filter {
                    it.kind == alarm.plan.kind && it.scheduledForMs == alarm.plan.scheduledForMs &&
                        it.sentAtMs == null && it.sentAtUtc == null
                }.sortedBy { it.entityId }
            } else listOf(trigger)
            val eligible = cohort.mapNotNull { row ->
                val plan = NotificationPlan(row.kind, row.entityId, row.scheduledForMs)
                val label = if (row.id == trigger.id) triggerLabel else plans.currentLabel(plan, nowMs, zone)
                label?.let { Triple(row, plan, it) }
            }
            if (alarm.profile != DatabaseProfiles.activeProfileId(context)) return@withTransaction emptyList()
            // The receipt records the attempt, not visibility. Commit before the nontransactional
            // OS call to give at-most-once behavior even across process death or a replayed Worker.
            eligible.forEach { (row, _, _) ->
                dao.upsertNotificationState(row.copy(sentAtMs = nowMs, sentAtUtc = nowMs))
            }
            eligible.map { (_, plan, label) -> plan to label }
        }
        if (claimed.isEmpty()) return@withLock false
        claimed.forEach { (plan, _) -> HubAlertEngine.cancel(context, slot(context, alarm.profile, plan)) }
        if (alarm.profile != DatabaseProfiles.activeProfileId(context)) return@withLock false
        if (claimed.size == 1) {
            val (plan, label) = claimed.single()
            SostanzeNotificationScheduler.postPlanned(context, alarm.copy(plan = plan), label)
        } else {
            SostanzeNotificationScheduler.postInteractionCohort(context, alarm, claimed.map { it.second })
        }
        true
    }

    suspend fun retire(context: Context) = reconciliation.withLock {
        val profile = DatabaseProfiles.activeProfileId(context)
        PersonalHubDatabase.get(context).dao().allNotificationState()
            .filter { it.kind in SostanzeNotificationPlans.kinds && it.sentAtMs == null && it.sentAtUtc == null }
            .forEach {
                val plan = NotificationPlan(it.kind, it.entityId, it.scheduledForMs)
                HubAlertEngine.cancel(context, slot(context, profile, plan))
                cancelLegacy(context, plan)
            }
    }

    private fun slot(context: Context, profile: String, plan: NotificationPlan) = HubAlertSlot(
        profile, plan.scheduledForMs,
        Intent(context, SostanzeNotificationReceiver::class.java)
            .setAction(ACTION_PLANNED_ALERT).setData(SostanzePlannedAlarm(profile, plan).uri()),
        HubAlarmPrecision.ALLOW_WHILE_IDLE, oneShot = true,
    )

    private fun cancelLegacy(context: Context, plan: NotificationPlan) {
        val identity = "${plan.kind}:${plan.entityId}:${plan.scheduledForMs}"
        val intent = Intent(context, SostanzeNotificationReceiver::class.java)
            .setAction("com.gernalix.sostanze.NOTIFY.$identity")
            .setData(HubDeepLinkContract.featureUri("sostanze", "notification", identity))
        PendingIntent.getBroadcast(
            context, identity.hashCode(), intent,
            HubNotificationPlatform.pendingIntentFlags(PendingIntent.FLAG_NO_CREATE),
        )?.let { HubAlarmPlatform.cancel(context, it) }
    }
}

class SostanzeNotificationRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        if (!DatabaseStartupGate.status(app).ready) return@withContext Result.failure()
        val scheduled = SostanzeNotificationWork.reconcile(app)
        if (inputData.getBoolean(RESTORE_RANDOM, false)) {
            SostanzeNotificationScheduler.restoreRandomAlerts(app)
        }
        when {
            scheduled -> Result.success()
            runAttemptCount < 2 -> Result.retry()
            else -> Result.failure()
        }
    }
}

class SostanzeNotificationDeliveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        val uri = inputData.getString(INPUT_PLAN)?.let(Uri::parse) ?: return@withContext Result.failure()
        if (!DatabaseStartupGate.status(app).ready) return@withContext Result.success()
        val random = SostanzeRandomAlarm.fromUri(uri)
        if (random != null) {
            SostanzeNotificationScheduler.postRandomIfCurrent(app, random)
            return@withContext Result.success()
        }
        val alarm = SostanzePlannedAlarm.fromUri(uri) ?: return@withContext Result.failure()
        if (alarm.profile != DatabaseProfiles.activeProfileId(app)) {
            return@withContext Result.success()
        }
        SostanzeNotificationWork.deliverPlanned(app, alarm)
        SostanzeNotificationWork.refresh(app)
        Result.success()
    }
}
