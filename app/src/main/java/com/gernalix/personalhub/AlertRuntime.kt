package com.gernalix.personalhub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.multitimetracker.api.TimerProfileRuntime
import com.gernalix.personalhub.core.alerts.UnifiedAlertSources
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.shipments.api.ShipmentsRuntime
import com.gernalix.personalhub.soldi.api.SoldiAlerts
import com.gernalix.sostanze.hub.SubstancesAlerts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object AlertRuntime {
    enum class Reason { PROFILE, BOOT_OR_UPDATE, CLOCK_CHANGED }

    private val lifecycle = Mutex()

    fun installSources() {
        UnifiedAlertSources.install(listOf(
            TimerProfileRuntime.alerts(),
            SoldiAlerts.source(),
            ShipmentsRuntime.alerts(),
            SubstancesAlerts.source(),
        ))
    }

    suspend fun restore(context: Context, reason: Reason = Reason.PROFILE): Boolean = withContext(Dispatchers.IO) {
        lifecycle.withLock {
            if (!DatabaseStartupGate.status(context).ready) return@withLock false
            val timer = reason == Reason.CLOCK_CHANGED || step("Timer") {
                TimerProfileRuntime.restoreActiveProfile(context)
            }
            val soldi = step("Finance") { SoldiAlerts.restore(context) }
            val shipments = step("Shipments") { ShipmentsRuntime.restore(context) }
            val substances = step("Substances") {
                SubstancesAlerts.restore(context, replanExpired = reason != Reason.PROFILE)
            }
            timer && soldi && shipments && substances
        }
    }

    suspend fun retire(context: Context) = withContext(Dispatchers.IO) {
        lifecycle.withLock {
            TimerProfileRuntime.retireActiveProfile(context)
            SoldiAlerts.retire(context)
            ShipmentsRuntime.retire(context)
            SubstancesAlerts.retire(context)
        }
    }

    private suspend fun step(source: String, restore: suspend () -> Boolean): Boolean = try {
        restore()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Log.w("AlertRuntime", "Reminder recovery failed for $source")
        false
    }
}

private const val CLOCK_CHANGED = "clock-changed"

class AlertRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val clockChanged = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> false
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> true
            else -> return
        }
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "personalhub-restore-alerts",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<AlertRestoreWorker>()
                .setInputData(workDataOf(CLOCK_CHANGED to clockChanged))
                .build(),
        )
    }
}

class AlertRestoreWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val reason = if (inputData.getBoolean(CLOCK_CHANGED, false)) {
            AlertRuntime.Reason.CLOCK_CHANGED
        } else AlertRuntime.Reason.BOOT_OR_UPDATE
        return when {
            AlertRuntime.restore(applicationContext, reason) -> Result.success()
            runAttemptCount < 2 -> Result.retry()
            else -> Result.failure()
        }
    }
}
