package com.gernalix.personalhub.core.database

import android.content.Context
import android.util.Log
import androidx.work.*
import java.io.File
import java.util.concurrent.TimeUnit
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.gernalix.personalhub.core.database.capsules.backup.BackupFailure
import com.gernalix.personalhub.core.database.capsules.backup.BackupMonitoring
import com.gernalix.personalhub.core.database.capsules.backup.CompleteBackupExport
import kotlinx.coroutines.CancellationException

/** A pre-existing auxiliary SQLite archive backed up beside personalhub.db. */
interface AuxiliaryDatabaseExport {
    val fileName: String
    fun revision(context: Context): Long
    /** Write a transactionally coherent, validated SQLite snapshot; return its revision. */
    fun snapshot(context: Context, target: File): Long
}

/** Domain owner seam for a coordinated restore, without core importing a feature. */
interface AuxiliaryDatabaseRestore : AuxiliaryDatabaseExport {
    /** Validate a private copy; do not modify the supplied snapshot or replace live data. */
    fun validateRestore(context: Context, snapshot: File)
    /** Replace via the owner's existing validation/recovery path. No export is scheduled here. */
    fun restoreSnapshot(context: Context, snapshot: File)
    /** Retain the owner writer exclusion across backup, replacement and possible rollback. */
    fun <T> withRestoreLock(context: Context, block: () -> T): T
}

/**
 * Durable SAF backup/export only.
 *
 * personalhub.db remains authoritative. This component never imports from the selected SAF folder;
 * inbound replacement is possible only through the explicit validated database-import flow.
 */
object HubAutoExport {
    private var started = false
    @Volatile private var prepareBackup: (Context) -> Unit = {}
    @Volatile private var prepareSnapshot: ((Context, ProfileBackupSnapshot) -> Unit)? = null

    fun registerPreparation(prepare: (Context) -> Unit) { prepareBackup = prepare }

    fun prepare(context: Context) = prepareBackup(context.applicationContext)

    fun registerSnapshotPreparation(prepare: (Context, ProfileBackupSnapshot) -> Unit) { prepareSnapshot = prepare }

    internal fun prepareSnapshot(context: Context, profileId: String, file: File) {
        val prepare = prepareSnapshot ?: return
        ProfileBackupSnapshot.prepare(profileId, file) { prepare(context.applicationContext, it) }
    }
    @Volatile private var auxiliary: AuxiliaryDatabaseExport? = null
    fun registerAuxiliary(source: AuxiliaryDatabaseExport?) {
        require(source == null || source.fileName.matches(Regex("[a-zA-Z0-9_-]+\\.sqlite")))
        auxiliary = source
    }
    internal fun auxiliary(): AuxiliaryDatabaseExport? = auxiliary
    internal const val AUTO_EXPORT_WORK = "personalhub-autoexport"
    internal const val RECOVERY_WORK = "personalhub-export-recovery"
    internal const val EXPORT_DELAY_MS = 1200L
    internal val AUTO_EXPORT_POLICY = ExistingWorkPolicy.KEEP

    interface Scheduler {
        fun cancelLegacyWork(context: Context)
        fun enqueuePeriodicRecovery(context: Context)
        fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy)
    }

    private object WorkManagerScheduler : Scheduler {
        override fun cancelLegacyWork(context: Context) {
            listOf("luoghi_mutation_export", "luoghi_periodic_export").forEach { WorkManager.getInstance(context).cancelUniqueWork(it) }
        }

        override fun enqueuePeriodicRecovery(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                RECOVERY_WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<HubExportWorker>(15, TimeUnit.MINUTES).build(),
            )
        }

        override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                AUTO_EXPORT_WORK, policy,
                OneTimeWorkRequestBuilder<HubExportWorker>().setInitialDelay(
                    maxOf(EXPORT_DELAY_MS, CompleteBackupExport.nextAutoDelay(context)), TimeUnit.MILLISECONDS)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS).build(),
            )
        }
    }

    @Volatile private var scheduler: Scheduler = WorkManagerScheduler

    fun setSchedulerForTests(testScheduler: Scheduler) {
        scheduler = testScheduler
        started = false
    }

    fun resetSchedulerForTests() {
        scheduler = WorkManagerScheduler
        auxiliary = null
        prepareBackup = {}
        prepareSnapshot = null
        started = false
    }

    @Synchronized fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        scheduler.cancelLegacyWork(app)
        scheduler.enqueuePeriodicRecovery(app)
        requestIfDirty(app)
        started = true
    }
    fun dirty(context: Context): Boolean = CompleteBackupExport.dirty(context)
    fun request(context: Context, policy: ExistingWorkPolicy = AUTO_EXPORT_POLICY) = reportBackupFailure(context) {
        if (DatabaseVault.folder(context) != null) {
            scheduler.enqueueAutoExport(context.applicationContext, policy)
        }
    }
    /** Coalesce frequent archive writes without postponing an already scheduled export. */
    fun requestCoalesced(context: Context) = request(context, ExistingWorkPolicy.KEEP)

    fun requestIfDirty(context: Context) {
        if (reportBackupFailure(context) { dirty(context) }) request(context)
    }

    /** Request a backup for an already saved change. Failure remains visible in backup status. */
    fun requestAfterSave(context: Context) = scheduleAfterSave { request(context) }

    internal fun requestIfDirtyAfterSave(context: Context) = scheduleAfterSave { requestIfDirty(context) }

    private inline fun scheduleAfterSave(schedule: () -> Unit) {
        try {
            schedule()
        } catch (error: Exception) {
            Log.w("HubAutoExport", "Backup scheduling after save failed: ${error.javaClass.simpleName}")
        }
    }

    private inline fun <T> reportBackupFailure(context: Context, block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        try {
            CompleteBackupExport.recordFailure(context, BackupFailure.SCHEDULING, error)
        } catch (reportError: Exception) {
            if (reportError !== error) error.addSuppressed(reportError)
        }
        throw error
    }

    internal fun exportUntilClean(context: Context, isStopped: () -> Boolean): Boolean =
        DatabaseVault.withOperations {
            if (isStopped()) return@withOperations false
            if (!CompleteBackupExport.automaticBackupNeeded(context)) return@withOperations true
            if (CompleteBackupExport.nextAutoDelay(context) > 0) return@withOperations false
            // One capture per attempt; live archive traffic cannot create a tight loop.
            CompleteBackupExport.export(context) && !isStopped() && !dirty(context)
        }
}

class HubExportWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        val context = applicationContext
        return try {
            if (DatabaseVault.hasReplacementBarrier(context)) {
                CompleteBackupExport.recordFailure(context, BackupFailure.RESTART_REQUIRED)
                return Result.retry()
            }
            if (!DatabaseStartupGate.status(context).ready) {
                CompleteBackupExport.recordFailure(context, BackupFailure.STARTUP)
                return Result.retry()
            }
            if (isStopped) return Result.retry()
            val clean = HubAutoExport.exportUntilClean(context) { isStopped }
            BackupMonitoring.deliver(context) { isStopped }
            if (clean || CompleteBackupExport.nextAutoDelay(context) > 0) Result.success() else Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            CompleteBackupExport.recordFailure(context, BackupFailure.PREPARATION, error)
            Result.retry()
        }
    }
}
