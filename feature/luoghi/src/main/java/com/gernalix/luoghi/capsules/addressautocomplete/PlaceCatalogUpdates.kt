package com.gernalix.luoghi.capsules.addressautocomplete

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.personalhub.core.location.PlaceCatalogFile
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Device-wide public files contain no profile data. No work exists until the user opts in. */
internal object PlaceCatalogUpdates {
    private const val KEY = "offline_catalog_generation"
    internal const val FILE = "catalog"
    internal const val GENERATION = "generation"
    internal val workLock = Mutex()

    fun preferences(context: Context) = context.getSharedPreferences("places_geocoding", Context.MODE_PRIVATE)
    private fun token(context: Context) = preferences(context).getString(KEY, null)
    fun enabled(context: Context) = token(context) != null
    fun authorized(context: Context, generation: String) = generation.isNotBlank() && token(context) == generation
    fun workName(file: PlaceCatalogFile) = "places-offline-catalog-" + file.name.lowercase()
    fun days(file: PlaceCatalogFile) = if (file == PlaceCatalogFile.PLACES) 7L else 30L

    @Synchronized fun setEnabled(context: Context, value: Boolean) {
        val app = context.applicationContext
        val prefs = preferences(app)
        if (!value) {
            // Withdraw permission before cancelling in-flight work. The last good copy remains.
            check(prefs.edit().remove(KEY).commit())
            val manager = WorkManager.getInstance(app)
            for (file in PlaceCatalogFile.entries) manager.cancelUniqueWork(workName(file))
            return
        }
        val existing = token(app)
        val generation = existing ?: UUID.randomUUID().toString()
        val manager = WorkManager.getInstance(app)
        if (existing == null) check(prefs.edit().putString(KEY, generation).commit())
        try {
            for (file in PlaceCatalogFile.entries) {
                val period = TimeUnit.DAYS.toMillis(days(file))
                val remaining = (file.effectiveDate(app) + period - System.currentTimeMillis()).coerceIn(0L, period)
                val request = PeriodicWorkRequestBuilder<PlaceCatalogWorker>(days(file), TimeUnit.DAYS)
                    .setInitialDelay(remaining, TimeUnit.MILLISECONDS)
                    .setInputData(workDataOf(FILE to file.name, GENERATION to generation))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                        .setRequiresCharging(true).setRequiresStorageNotLow(true).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 3, TimeUnit.HOURS)
                    .build()
                // A new grant must supersede any lingering work for the retired token.
                val policy = if (existing == null) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
                    else ExistingPeriodicWorkPolicy.KEEP
                manager.enqueueUniquePeriodicWork(workName(file), policy, request)
                    .result.get(20, TimeUnit.SECONDS)
            }
        } catch (error: Exception) {
            if (existing == null) {
                prefs.edit().remove(KEY).commit()
                for (file in PlaceCatalogFile.entries) manager.cancelUniqueWork(workName(file))
            }
            throw error
        }
    }

    /** Repair a restored opt-in only if it is still present when the lock is acquired. */
    @Synchronized fun restoreIfEnabled(context: Context) {
        if (enabled(context)) setEnabled(context, true)
    }

    /** Validation runs before this method. Only the final rename shares a lock with opt-out. */
    internal fun install(
        context: Context, file: PlaceCatalogFile, edition: Long, generation: String,
        checkActive: () -> Unit, write: (Writer) -> Unit,
    ) {
        val destination = file.destination(context)
        val directory = requireNotNull(destination.parentFile)
        check(directory.isDirectory || directory.mkdirs())
        val tmp = File.createTempFile(file.name, ".part", directory)
        try {
            tmp.outputStream().use { disk ->
                val gzip = GZIPOutputStream(disk, 64 * 1024)
                gzip.bufferedWriter().use { writer ->
                    write(writer)
                    writer.flush()
                    gzip.finish()
                    disk.fd.sync()
                }
            }
            check(tmp.setLastModified(edition))
            synchronized(this) {
                checkActive()
                if (!authorized(context, generation) || edition <= file.effectiveDate(context)) return
                Files.move(tmp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            }
            if (file == PlaceCatalogFile.PLACES) PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
        } finally {
            tmp.delete()
        }
    }
}

class PlaceCatalogWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        val generation = inputData.getString(PlaceCatalogUpdates.GENERATION) ?: return@withContext Result.failure()
        val file = PlaceCatalogFile.entries.firstOrNull { it.name == inputData.getString(PlaceCatalogUpdates.FILE) }
            ?: return@withContext Result.failure()
        val job = currentCoroutineContext()
        val active = {
            job.ensureActive()
            if (isStopped || !PlaceCatalogUpdates.authorized(app, generation)) throw CancellationException("Catalog updates disabled")
        }
        try {
            PlaceCatalogUpdates.workLock.withLock {
                if (!PlaceCatalogUpdates.authorized(app, generation)) return@withContext Result.success()
                CopenhagenDownloads(app, active) { target, stamp, write ->
                    PlaceCatalogUpdates.install(app, target, stamp, generation, active, write)
                }.refresh(file)
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("Places", "Retaining last validated ${file.name} catalog (${error.javaClass.simpleName})")
            if (runAttemptCount < 2) Result.retry() else Result.success()
        }
    }
}
