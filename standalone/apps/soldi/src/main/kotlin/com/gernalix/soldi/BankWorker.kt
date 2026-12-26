package com.gernalix.soldi

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.gernalix.common.settings.SettingsApplication
import java.util.concurrent.TimeUnit

internal class WorkSchedule(private val context: Context) : BankSchedule {
    override fun enable(enabled: Boolean) {
        val manager = WorkManager.getInstance(context)
        if (!enabled) {
            manager.cancelUniqueWork(BankWorker.UNIQUE)
            return
        }
        // Only a local eligibility check every 30 minutes. Actual GETs remain behind the persistent gate.
        val request = PeriodicWorkRequestBuilder<BankWorker>(30, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        manager.enqueueUniquePeriodicWork(BankWorker.UNIQUE, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}

class BankWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object { const val UNIQUE = "bank-read-only" }

    override fun doWork(): Result {
        try {
            val app = applicationContext as SettingsApplication
            SoldiSettings.coordinator(app).pull(automatic = true, active = { !isStopped })
        } catch (_: Exception) {
            // Periodic reconciliation will retry the gate. Never trigger an immediate WorkManager retry.
            return Result.failure()
        }
        return Result.success()
    }
}
