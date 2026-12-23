package com.gernalix.personalhub.soldi

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.alerts.HubAlarmPlatform
import com.gernalix.personalhub.core.alerts.HubAlertEngine
import com.gernalix.personalhub.core.alerts.HubAlertSlot
import com.gernalix.personalhub.core.alerts.UnifiedAlertRow
import com.gernalix.personalhub.core.alerts.HubAlarmPrecision
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.soldi.capsules.playsubscriptions.PlaySubscriptionsCapsule
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val ACTION_REMIND = "com.gernalix.personalhub.soldi.REMINDER"
private const val INPUT_REMINDER = "reminder"

internal data class FinanceReminderAlarm(val profile: String, val key: String, val atMs: Long) {
    // Android ignores extras when comparing PendingIntents. The full identity must be in data.
    fun uri(): Uri = HubDeepLinkContract.featureUri("soldi", "reminder", profile, key, atMs.toString())

    companion object {
        fun fromUri(uri: Uri?): FinanceReminderAlarm? {
            if (uri?.scheme != HubDeepLinkContract.SCHEME || uri.authority != "soldi") return null
            val parts = uri.pathSegments
            if (parts.size != 4 || parts.first() != "reminder") return null
            val at = parts[3].toLongOrNull() ?: return null
            return FinanceReminderAlarm(parts[1], parts[2], at)
        }
    }
}

internal object FinanceReminderScheduler {
    private const val CHANNEL_ID = "soldi_reminders"
    private const val PREFS = "soldi_alarm_keys"
    private const val LEGACY_KEYS = "keys"
    private const val ALARMS = "alarms"
    private val reconcileMutex = Mutex()

    suspend fun reschedule(context: Context) {
        if (!reconcile(context.applicationContext)) {
            Log.w("FinanceReminders", "Unable to schedule all reminders")
        }
    }

    internal suspend fun reconcile(
        context: Context,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val profile = DatabaseProfiles.activeProfileId(context)
            val desired = upcoming(context, profile, now, zone).map { slot(context, it) }
            HubAlertEngine.reconcileTracked(context, profile, now.toEpochMilli(), PREFS, ALARMS,
                desired, { decodeSlot(context, it) }) { retireLegacy(context) }
        }
    }

    suspend fun retire(context: Context) = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val profile = DatabaseProfiles.activeProfileId(context)
            check(HubAlertEngine.retireTracked(context, profile, PREFS, ALARMS) { decodeSlot(context, it) })
            retireLegacy(context)
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.activeNotifications?.filter { notification ->
                notification.tag?.let { FinanceReminderAlarm.fromUri(Uri.parse(it)) }?.profile == profile
            }?.forEach { HubNotificationPlatform.cancelTagged(context, it.tag, it.id) }
            Unit
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private fun retireLegacy(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val legacy = prefs.getStringSet(LEGACY_KEYS, null) ?: return
        legacy.forEach { key ->
            PendingIntent.getBroadcast(
                context, key.hashCode(), Intent(context, FinanceReminderReceiver::class.java).setAction(ACTION_REMIND),
                HubNotificationPlatform.pendingIntentFlags(PendingIntent.FLAG_NO_CREATE),
            )?.let { HubAlarmPlatform.cancel(context, it) }
        }
        prefs.edit().remove(LEGACY_KEYS).commit()
    }

    suspend fun alertRows(context: Context, profile: String, nowMs: Long): List<UnifiedAlertRow> {
        val zone = ZoneId.systemDefault()
        return upcoming(context, profile, Instant.ofEpochMilli(nowMs), zone).mapNotNull { alarm ->
            val title = reminderTitle(context, alarm, zone) ?: return@mapNotNull null
            val transaction = alarm.key.takeIf { it.startsWith("transaction:") }?.substringAfter(':')
            val details = when (alarm.key.substringBefore(':')) {
                "recurrence" -> "Recurring payment"
                "play" -> "Subscription renewal"
                else -> "Transaction reminder"
            }
            UnifiedAlertRow(alarm.uri().toString(), title, details, alarm.atMs,
                destination(context, transaction), opensEditor = transaction != null)
        }
    }

    private fun destination(context: Context, transaction: String?): Intent =
        Intent(context, SoldiActivity::class.java).apply {
            if (transaction != null) data = HubDeepLinkContract.moduleUri("soldi", "transactionUuid" to transaction)
        }

    private suspend fun upcoming(
        context: Context,
        profile: String,
        now: Instant,
        zone: ZoneId,
    ): List<FinanceReminderAlarm> = buildList {
        val dao = PersonalHubDatabase.get(context).financeDao()
        dao.transactionsWithFutureReminders(now.toEpochMilli()).forEach { row ->
            row.reminderAt?.let { add(FinanceReminderAlarm(profile, "transaction:${row.uuid}", it)) }
        }
        val today = now.atZone(zone).toLocalDate()
        dao.enabledRecurrences().forEach { rule ->
            val days = rule.reminderDaysBefore ?: return@forEach
            val skipped = dao.recurrenceOverrides(rule.id).filter { it.skipped }.mapTo(hashSetOf()) { it.occurrenceDate }
            val firstOccurrence = today.plusDays(days.toLong())
            FinanceCapsule.occurrenceDates(rule, firstOccurrence, firstOccurrence.plusYears(1)).forEach { occurrence ->
                val at = reminderTime(occurrence, days, zone)
                if (at.isAfter(now) && occurrence.toString() !in skipped) {
                    add(FinanceReminderAlarm(profile, "recurrence:${rule.id}:$occurrence", at.toEpochMilli()))
                }
            }
        }
        PlaySubscriptionsCapsule.reminders(context, now, zone).forEach { reminder ->
            add(FinanceReminderAlarm(profile, reminder.key, reminder.at.toEpochMilli()))
        }
    }

    internal suspend fun currentTitle(
        context: Context,
        alarm: FinanceReminderAlarm,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (alarm.atMs > now.toEpochMilli() || alarm.profile != DatabaseProfiles.activeProfileId(context)) return null
        return reminderTitle(context, alarm, zone)
    }

    private suspend fun reminderTitle(context: Context, alarm: FinanceReminderAlarm, zone: ZoneId): String? {
        val dao = PersonalHubDatabase.get(context).financeDao()
        val id = alarm.key.substringAfter(':', "")
        return when (alarm.key.substringBefore(':')) {
            "transaction" -> {
                val row = dao.transactionByUuid(id)?.takeIf { it.reminderAt == alarm.atMs } ?: return null
                row.titleId?.let { dao.titleName(it) } ?: "Finance"
            }
            "recurrence" -> {
                val ruleId = id.substringBeforeLast(':', "")
                val occurrence = try {
                    LocalDate.parse(id.substringAfterLast(':'))
                } catch (_: DateTimeParseException) {
                    return null
                }
                val rule = dao.recurrence(ruleId)?.takeIf { it.enabled } ?: return null
                val days = rule.reminderDaysBefore ?: return null
                rule.title.takeIf {
                    reminderTime(occurrence, days, zone).toEpochMilli() == alarm.atMs &&
                        FinanceCapsule.occurrenceDates(rule, occurrence, occurrence).isNotEmpty() &&
                        dao.recurrenceOverride(rule.id, occurrence.toString())?.skipped != true
                }
            }
            "play" -> PlaySubscriptionsCapsule.currentReminderTitle(context, id, alarm.atMs, zone)
            else -> null
        }
    }

    private fun reminderTime(occurrence: LocalDate, days: Int, zone: ZoneId): Instant =
        occurrence.minusDays(days.toLong()).atTime(9, 0).atZone(zone).toInstant()

    private fun decodeSlot(context: Context, identity: String) =
        FinanceReminderAlarm.fromUri(Uri.parse(identity))?.let { slot(context, it) }

    private fun slot(context: Context, alarm: FinanceReminderAlarm) = HubAlertSlot(
        alarm.profile, alarm.atMs,
        Intent(context, FinanceReminderReceiver::class.java).setAction(ACTION_REMIND).setData(alarm.uri()),
        HubAlarmPrecision.ALLOW_WHILE_IDLE, oneShot = true,
    )

    fun post(context: Context, title: String, alarm: FinanceReminderAlarm) {
        if (!HubNotificationPlatform.canPost(context) || alarm.profile != DatabaseProfiles.activeProfileId(context)) return
        HubNotificationPlatform.ensureChannel(
            context = context,
            id = CHANNEL_ID,
            name = "Finance reminders",
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            description = "Upcoming finance transactions and recurring payments",
        )
        val transaction = alarm.key.takeIf { it.startsWith("transaction:") }?.substringAfter(':')
        val content = PendingIntent.getActivity(context, 0, destination(context, transaction),
            HubNotificationPlatform.pendingIntentFlags())
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText("Finance reminders")
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(content)
            .build()
        HubNotificationPlatform.postTagged(context, alarm.uri().toString(), 0, notification,
            com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                module = "soldi", scheduledAt = alarm.atMs,
                entityKind = transaction?.let { "soldi/transaction" }, entityId = transaction))
    }
}

class FinanceReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_REMIND) return
        val alarm = FinanceReminderAlarm.fromUri(intent.data) ?: return
        val identity = alarm.uri().toString()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "soldi-reminder:$identity",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<FinanceReminderDeliveryWorker>()
                .setInputData(workDataOf(INPUT_REMINDER to identity))
                .apply {
                    // The alarm is already due. Use Android's expedited jobs where available.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build(),
        )
    }
}

class FinanceReminderDeliveryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val data = inputData.getString(INPUT_REMINDER) ?: return@withContext Result.failure()
        val alarm = FinanceReminderAlarm.fromUri(Uri.parse(data)) ?: return@withContext Result.failure()
        val context = applicationContext
        if (!DatabaseStartupGate.status(context).ready) return@withContext Result.failure()
        FinanceReminderScheduler.currentTitle(context, alarm)?.let { title ->
            FinanceReminderScheduler.post(context, title, alarm)
        }
        Result.success()
    }
}

/** Compatibility adapter for direct callers. The host receives system restore broadcasts. */
class FinanceBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "soldi-restore-reminders", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<FinanceReminderRestoreWorker>().build(),
        )
    }
}

// Keep the Worker class name for requests persisted by previous versions.
class FinanceReminderRestoreWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        if (!DatabaseStartupGate.status(context).ready) return@withContext Result.failure()
        try {
            val restored = FinanceReminderScheduler.reconcile(context)
            PlaySubscriptionsCapsule.restoreBackgroundWork(context)
            if (restored) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("FinanceReminders", "Reminder restoration failed", error)
            Result.failure()
        }
    }
}
