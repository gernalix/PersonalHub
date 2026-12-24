package com.gernalix.personalhub.workflowysync

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.core.hubcontext.WorkflowyHttpError
import com.gernalix.personalhub.core.hubcontext.WorkflowyNavigation
import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionTransport
import com.gernalix.personalhub.workflowydays.WorkflowyDaysStore
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Profile-scoped, explicit opt-in. WorkManager retries when offline or interrupted. */
internal object WorkflowyExportRuntime {
    private const val NAMESPACE = "workflowy_export"
    private const val WORK = "personalhub-workflowy-export"
    private const val RECOVERY = "personalhub-workflowy-export-recovery"
    private val pending = AtomicBoolean(false)
    private val version = AtomicLong(0)
    private val configurationEpoch = AtomicLong(0)
    private val statusLock = Any()
    private val installed = AtomicBoolean(false)
    @Volatile private var running: Pair<String, Long>? = null
    @Volatile private var progress = 0 to 0
    @Volatile private var enabled = false
    @Volatile private var app: Context? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private fun prefs(context: Context) = DatabasePreferences(context,NAMESPACE)
    private fun statusStore(context: Context) = WorkflowyExportStatusStore(context.getSharedPreferences("workflowy_export_status",Context.MODE_PRIVATE))
    private fun profile(context: Context) = DatabaseProfiles.activeProfileId(context)
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("enabled",false)
    fun startDate(context: Context): String = prefs(context).getString("since",null) ?: "2026-12-23"
    fun zone(context: Context): ZoneId = ZoneId.of(prefs(context).getString("zone",null) ?: ZoneId.systemDefault().id)
    fun status(context: Context): WorkflowyExportStatus {
        val profileId = profile(context)
        val syncing = enabled && running == (profileId to configurationEpoch.get())
        val count = if (syncing) progress else 0 to 0
        return statusStore(context).read(profileId).copy(syncing = syncing, completedEntries = count.first, totalEntries = count.second)
    }
    fun configure(context: Context, since: LocalDate, active: Boolean) {
        require(!active || !since.isAfter(LocalDate.now(zone(context)))) { "Start date cannot be in the future" }
        synchronized(statusLock) { configurationEpoch.incrementAndGet() }
        val preferences=prefs(context)
        // The cutoff and timezone stay fixed across app restarts, travel and midnight.
        val zone=preferences.getString("zone",null) ?: ZoneId.systemDefault().id
        val edit=preferences.edit().putString("since",since.toString()).putString("zone",zone).putBoolean("enabled",active)
        if (active) edit.remove("fingerprint") // Explicit restart reconciles remote state even when PH is unchanged.
        edit.apply()
        start(context)
    }
    /** A replaced/removed API key may point at a different Workflowy account. */
    fun credentialChanged(context: Context, resetStatus: Boolean) {
        val profileId = profile(context)
        synchronized(statusLock) {
            configurationEpoch.incrementAndGet()
            if (resetStatus) statusStore(context).clear(profileId)
        }
        prefs(context).edit().remove("fingerprint").apply()
        start(context)
    }
    fun start(context: Context) {
        app=context.applicationContext
        if (installed.compareAndSet(false,true)) {
            DatabaseGate.addMutationObserver { request() }
            WorkflowyIntegrationSettings.observeEnabled(context) { refresh(context.applicationContext) }
        }
        refresh(context.applicationContext)
    }
    private fun refresh(context: Context) {
        val config=WorkflowyIntegrationSettings.configuration(context)
        enabled=isEnabled(context) && config.enabled && config.hasApiKey
        if (!enabled) {
            cancel(context)
            return
        }
        val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(RECOVERY,ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WorkflowyExportRecoveryWorker>(15, TimeUnit.MINUTES).setConstraints(constraints).build())
        request()
    }
    fun retire(context: Context) {
        synchronized(statusLock) {
            configurationEpoch.incrementAndGet()
            enabled=false
        }
        cancel(context)
    }
    private fun cancel(context: Context) {
        val wm=WorkManager.getInstance(context)
        wm.cancelUniqueWork(WORK)
        wm.cancelUniqueWork(RECOVERY)
        pending.set(false)
    }
    /** Called after committed DB mutations; no query/network on the writer's thread. */
    fun request() {
        if (!enabled) return
        version.incrementAndGet()
        if (!pending.compareAndSet(false,true)) return
        handler.postDelayed({
            val context=app
            if (context == null || !enabled) { pending.set(false); return@postDelayed }
            enqueue(context)
        }, 500L)
    }
    private fun enqueue(context: Context) {
        val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request=OneTimeWorkRequestBuilder<WorkflowyExportWorker>()
            .setConstraints(constraints).setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
        // Each successor is appended rather than cancelling an in-flight HTTP write.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK,ExistingWorkPolicy.APPEND_OR_REPLACE,request)
    }
    fun recovery(context: Context) {
        // On cold Worker startup the in-memory observer may not yet be installed.
        start(context)
    }
    @Synchronized
    fun run(context: Context, stopped: () -> Boolean): Boolean {
        val startedAt=version.get()
        val epoch=configurationEpoch.get()
        val profileId=profile(context)
        val configuration=WorkflowyIntegrationSettings.configuration(context)
        val generation=WorkflowyIntegrationSettings.credentialGeneration(context)
        if (!configuration.enabled || !configuration.hasApiKey || !isEnabled(context)) { pending.set(false); return true }
        fun current() = !stopped() && epoch==configurationEpoch.get() && profile(context)==profileId &&
            WorkflowyIntegrationSettings.credentialGeneration(context) == generation && isEnabled(context) &&
            WorkflowyIntegrationSettings.isEnabled(context)
        fun failed(safeMessage: String, retryAt: Long? = null): Boolean {
            // No database or profile lock acquisition while holding the status lock.
            if (!stopped() && profile(context)==profileId) synchronized(statusLock) {
                if (enabled && epoch==configurationEpoch.get() && !stopped()) {
                    statusStore(context).failure(profileId,System.currentTimeMillis(),safeMessage,retryAt)
                }
            }
            return false
        }
        try {
            val status = statusStore(context).read(profileId)
            if ((status.retryAt ?: 0L) > System.currentTimeMillis()) return false
            val since=LocalDate.parse(startDate(context))
            val zone=zone(context)
            val entries=WorkflowyProjection.snapshot(context,since,zone) ?: return failed("Local database unavailable. Will retry")
            if (!current()) return false
            val fingerprint=syncHash(projectionFingerprint(entries,since,zone) + "|" +
                WorkflowyDaysStore.fingerprint(context) + "|" + generation)
            val saved = prefs(context).getString("fingerprint",null)
            val last = prefs(context).getLong("syncedAt", -1L)
            val restored = last > 0 && last != status.lastSuccessAt
            if (saved == fingerprint && !restored && status.latestOutcome == WorkflowySyncOutcome.SUCCESS) return true
            // Until the last acknowledgement, even reverting a PH edit must cause reconciliation.
            if (saved != null && saved != "pending") DatabaseGate.access {
                check(current())
                prefs(context).edit().putString("fingerprint", "pending").apply()
            }
            progress = 0 to entries.size
            running = profileId to epoch
            val api=WorkflowyProjectionTransport(context)
            val guarded=object : ProjectionTree {
                private fun <T> active(block: () -> T): T { check(current()) { "Profile changed or sync stopped" }; return block() }
                override val journal = ProfileJournal(context, profileId, ::current)
                override fun children(parent: String)=active { api.children(parent) }
                override fun create(parent: String,name: String,note: String)=active { api.create(parent,name,note) }
                override fun update(id: String,name: String,note: String)=active { api.update(id,name,note) }
                override fun mirror(origin: String,parent: String)=active { api.mirror(origin,parent) }
                override fun move(id: String,parent: String,position: Int)=active { api.move(id,parent,position) }
                override fun complete(id: String)=active { api.complete(id) }
                override fun dayId(day: String)=active { api.dayId(day) }
                override fun removeMirror(id: String)=active { api.removeMirror(id) }
            }
            val ids = WorkflowyTreeSync(guarded,profileId,zone) { day ->
                check(current()) { "Profile changed or sync stopped" }
                val indexed=WorkflowyDaysStore.findAll(context,LocalDate.parse(day))
                check(indexed.size <= 1) { "Ambiguous Workflowy calendar day" }
                indexed.singleOrNull()?.nodeId ?: day
            }.reconcile(entries, inspectDetails = restored || (saved == null && last > 0)) { done, total ->
                progress = done to total
            }
            if (!current()) return false
            val completed = DatabaseGate.accessIfOpen {
                if (!current()) false
                else {
                    WorkflowyNavigation.replace(context, profileId, generation, entries.associate { it.ref to ids.getValue(it.key) })
                    val at = System.currentTimeMillis()
                    val recorded = synchronized(statusLock) {
                        if (!enabled || epoch!=configurationEpoch.get() || stopped()) false
                        else {
                            // Do not suppress a retry until completion itself is durable.
                            check(statusStore(context).success(profileId,at,entries.size))
                            true
                        }
                    }
                    if (!recorded || !current()) false
                    else {
                        prefs(context).edit().putString("fingerprint",fingerprint).putLong("syncedAt", at).apply()
                        true
                    }
                }
            } ?: return failed("Local database unavailable. Will retry")
            return completed
        } catch (error: Exception) {
            // Only fixed, allowlisted diagnostics; never surface API response bodies or record data.
            val safe = when (error.message) {
                "Ambiguous Workflowy calendar day" -> "More than one calendar day matches. Check duplicate dates."
                "Duplicate managed Workflowy nodes; manual reconciliation required" -> "More than one entry matches. Check duplicate links."
                "Duplicate calendar mirrors; manual reconciliation required" -> "Duplicate mirrors found. Review the shared entries."
                INVALID_INDEX -> "Cannot verify the original entries. Check the account and restore the last backup if needed."
                MANUAL_CHANGE -> "A title or note was edited in Workflowy. Your changes have been preserved."
                else -> when ((error as? WorkflowyHttpError)?.code) {
                    401, 403 -> "Workflowy denied access. Check the API key."
                    429, 503 -> "Workflowy requested a pause. Sync will resume automatically."
                    404 -> "A linked entry could not be found. Check the Workflowy account."
                    else -> "Sync pending. Check the connection. PersonalHub will retry."
                }
            }
            return failed(safe, (error as? WorkflowyHttpError)?.retryAt)
        } finally {
            running = null
            pending.set(false)
            if (enabled && version.get()!=startedAt) request()
        }
    }
}

class WorkflowyExportWorker(context: Context, parameters: WorkerParameters) : Worker(context,parameters) {
    override fun doWork(): Result = if (WorkflowyExportRuntime.run(applicationContext) { isStopped }) Result.success() else Result.retry()
}

class WorkflowyExportRecoveryWorker(context: Context, parameters: WorkerParameters) : Worker(context,parameters) {
    override fun doWork(): Result { WorkflowyExportRuntime.recovery(applicationContext); return Result.success() }
}
