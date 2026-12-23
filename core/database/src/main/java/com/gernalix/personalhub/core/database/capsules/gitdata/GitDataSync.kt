package com.gernalix.personalhub.core.database.capsules.gitdata

import android.content.Context
import androidx.annotation.Keep
import androidx.work.Worker
import androidx.work.WorkerParameters

/** Historical class names may still be persisted by WorkManager after an app update.
 * These compatibility workers terminate without I/O, retry or rescheduling. Startup
 * cancels both old unique jobs through RetiredGitDataWork; there is no sync service.
 */
@Keep // Persisted WorkManager class name must survive the final minified APK.
class GitDataSyncWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = Result.success()
}

@Keep
class GitDataRecoveryWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = Result.success()
}
