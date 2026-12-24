package com.gernalix.personalhub

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Trace
import android.view.View
import android.view.autofill.AutofillManager
import android.util.Log
import android.view.Choreographer
import androidx.work.Configuration
import androidx.work.WorkManager
import com.example.multitimetracker.api.TimerStartupApi
import com.example.multitimetracker.hub.TimerSessionHubAdapter
import com.example.multitimetracker.hub.TimerQuickEventEntryHubAdapter
import com.gernalix.luoghi.hub.PlacesHubAdapter
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.capsules.history.RetiredGitDataWork
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.hubcontext.ResourceHubAdapter
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import com.gernalix.personalhub.hub.SinceWhenCounterHubAdapter
import com.gernalix.personalhub.soldi.hub.SoldiTransactionHubAdapter
import com.gernalix.personalhub.soldi.api.GmailParcelFeed
import com.gernalix.personalhub.soldi.api.GmailParcelBatch
import com.gernalix.personalhub.soldi.api.SoldiParcelLinks
import com.gernalix.personalhub.shipments.api.ShipmentsRuntime
import com.gernalix.personalhub.workflowydays.WorkflowyDaysSync
import com.gernalix.personalhub.capsules.settings.prepareProfileBackupSnapshot
import com.gernalix.sostanze.hub.SubstanceHubAdapter
import com.gernalix.sostanze.hub.SubstanceIntakeHubAdapter
import com.gernalix.sostanze.hub.PrescriptionHubAdapter
import com.supercontacts.app.hub.PeopleHubAdapter
import com.wordpulse.app.hub.WordSessionHubAdapter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

class PersonalHubApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        // Only the separate recovery-key dialog can opt in. Places address
        // suggestions are independent of Android password-manager autofill.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                activity.window.decorView.importantForAutofill =
                    View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = com.gernalix.luoghi.hub.PlacesProfileRuntime.onAppResumed(activity)
            override fun onActivityPrePaused(activity: Activity) {
                // Cancel a session owned by this Activity before Android can offer to save it.
                if (activity is DatabaseActivity && activity.recoveryKeyAutofillActive) return
                activity.getSystemService(AutofillManager::class.java)?.cancel()
            }
            override fun onActivityPaused(activity: Activity) = com.gernalix.luoghi.hub.PlacesProfileRuntime.onAppPaused(activity)
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        if (Application.getProcessName() != packageName) return
        traceStartup("PH.timerStartupHook") { TimerStartupApi.applicationOnCreate() }
        AlertRuntime.installSources()
        SoldiParcelLinks.install(ShipmentsRuntime::transactionLinks)
        GmailParcelFeed.install { context, profile, account ->
            val importer = ShipmentsRuntime.beginGmailImport(context, profile, account)
            object : GmailParcelBatch {
                override val sourceRevision = importer.sourceRevision
                override val senderDomains = importer.senderDomains
                override fun accept(id: String, from: String, subject: String, plain: String, authenticatedDomain: String?,
                                    received: java.time.Instant, parcel: org.json.JSONObject?) =
                    importer.accept(id, from, subject, plain, authenticatedDomain, received, parcel)
                override fun commit(unavailableIds: Set<String>) = importer.commit(unavailableIds)
                override fun afterCommit() = importer.afterCommit()
            }
        }
        DatabaseStartupGate.startApplicationStartup(this, ::prepareDatabase, ::installUiRuntime)
    }

    private fun prepareDatabase(): Boolean {
        // Retire persisted upload jobs even if database recovery blocks the UI or no Activity opens.
        traceStartup("PH.retireGitData") { RetiredGitDataWork.cancel(this) }
        com.gernalix.luoghi.hub.PlacesProfileRuntime.retireCatalog(this)
        // This is the only cleanup boundary: no live transfer in this process yet.
        val stagingClean = runCatching {
            com.gernalix.personalhub.core.database.capsules.backup.BackupPrivateStaging.cleanupOnMainProcessStart(this)
        }.getOrDefault(false)
        if (!stagingClean) Log.w("PersonalHubBackup", "Private backup staging cleanup incomplete")
        NotificationsArchiveBackup.install()
        val completeRestoreRecovered = runCatching {
            com.gernalix.personalhub.core.database.capsules.backup.BundleRestoreCoordinator.recover(this, NotificationsArchiveBackup)
        }.isSuccess
        if (!completeRestoreRecovered) return false
        // Existing installations may still have uploads scheduled by an older release.
        listOf("personalhub-datasette", "personalhub-datasette-recovery").forEach {
            WorkManager.getInstance(this).cancelUniqueWork(it)
        }
        traceStartup("PH.recoverInterruptedImport") {
            DatabaseVault.recoverInterruptedImport(this)
            DatabaseProfiles.recoverPendingDeletions(this)
        }
        val startupReady = traceStartup("PH.ensureStartupReady") {
            DatabaseVault.ensureStartupReady(this)
        }
        if (!startupReady) return false
        HubAutoExport.registerPreparation { context ->
            homeBackupPreferences(context)
            com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings.prepareBackup(context)
            WorkflowyDaysSync.prepareBackup(context)
            com.gernalix.sostanze.hub.SubstancesBackupSettings.migrate(context)
            TimerStartupApi.migrateBackupSettings(context)
            com.gernalix.personalhub.soldi.api.SoldiBackupSettings.migrate(context)
        }
        HubAutoExport.registerSnapshotPreparation(::prepareProfileBackupSnapshot)
        traceStartup("PH.workflowyShareState") { WorkflowyShareActivity.syncEnabled(this) }
        // Install the committed-write observer even for a process opened solely by a background receiver.
        // Optional external sync must never prevent access to the local database.
        runCatching { com.gernalix.personalhub.workflowysync.WorkflowyExportRuntime.start(this) }
            .onFailure { Log.w("PersonalHub", "Workflowy export startup deferred") }

        return true
    }

    private fun installUiRuntime() {
        traceStartup("PH.hubRuntimeInit") { initializeHubContextRuntime(this) }
        AppUpdateTracker.install(this)
        HubActivityFeedback.install(this)
        com.gernalix.sostanze.hub.SubstancesWidgetsRuntime.install(this)
        com.gernalix.sostanze.hub.SubstancesBackupSettings.installNotificationUpdates(this)
        com.gernalix.personalhub.core.ui.ModuleNavigationUi.destinations =
            com.gernalix.personalhub.capsules.shortcuts.HubModule.entries.map { module ->
                com.gernalix.personalhub.core.ui.HubModuleDestination(module.shortcutPath, module.titleRes) { context ->
                    com.gernalix.personalhub.capsules.shortcuts.LauncherShortcutsCapsule.moduleIntent(context, module)
                }
            }
        com.gernalix.personalhub.core.ui.ModuleHistoryUi.screen = { moduleId, onBack ->
            HubHistorySearchScreen(onBack = onBack, scopeModuleId = moduleId)
        }
        traceStartup("PH.postFirstFrameInstall") {
            PostFirstFrameStartup.install(this)
        }
    }
}

internal fun initializeHubContextRuntime(context: android.content.Context) {
    HubContextRuntime.initialize(
        context.applicationContext,
        listOf(
            PeopleHubAdapter(context),
            TimerSessionHubAdapter(context),
            TimerQuickEventEntryHubAdapter(context),
            com.example.multitimetracker.hub.TimerAlertHubAdapter(context),
            PlacesHubAdapter(context),
            com.gernalix.luoghi.hub.PlaceAlertHubAdapter(context),
            SoldiTransactionHubAdapter(context),
            SubstanceHubAdapter(context),
            SubstanceIntakeHubAdapter(context),
            PrescriptionHubAdapter(context),
            WordSessionHubAdapter(context),
            ResourceHubAdapter(context),
            com.gernalix.personalhub.core.hubcontext.HubContextHubAdapter(context),
            SinceWhenCounterHubAdapter(context),
        ),
    )
    HubContextRuntime.installValueSources(
        com.supercontacts.app.hub.PeopleValueSource,
        com.gernalix.personalhub.sesso.api.EncounterValueSource,
        com.gernalix.personalhub.shipments.api.ShipmentValueSource,
        com.gernalix.personalhub.notifications.api.NotificationValueSource,
    )
}

private object PostFirstFrameStartup {
    private const val TAG = "PersonalHubStartup"
    private val started = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(
            {
                // These maintenance tasks are not latency-sensitive. Keep them below the UI
                // thread in scheduler priority so post-display repair/sync cannot win CPU time
                // from focus dispatch, drawing or the user's first interaction.
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            },
            "personalhub-post-frame-startup",
        ).apply { isDaemon = true }
    }

    fun install(app: Application) {
        if (started.get()) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (!started.compareAndSet(false, true)) return
                app.unregisterActivityLifecycleCallbacks(this)
                val timerOpening = TimerStartupApi.isTimerActivity(activity)
                // A Choreographer callback runs at the start of a frame. Waiting for a second
                // callback guarantees that the first resumed Activity has had one frame to draw
                // before maintenance work starts. The worker itself runs at Android background
                // priority; no arbitrary time delay is used to hide startup work.
                Choreographer.getInstance().postFrameCallback {
                    Choreographer.getInstance().postFrameCallback {
                        executor.execute {
                            // Compatibility failures are isolated from canonical Since When UI.
                            // Run before the Timer-only first-screen latch: this copy needs no Timer startup.
                            runStep("legacy Since When compatibility", "PH.bg.sinceWhenLegacy") {
                                runBlocking { com.example.multitimetracker.api.LegacySinceWhenMigrationApi.ensureMigrated(app) }
                            }
                            if (timerOpening && !TimerStartupApi.awaitFirstUsableScreen()) {
                                // A slow Timer first frame must never cancel backup and sync startup.
                                Log.w(TAG, "Timer first screen timed out; continuing required startup maintenance")
                            }
                            runStep("profile runtime restore", "PH.bg.profileRuntime") {
                                runBlocking { ProfileRuntimeCoordinator.restoreActiveProfile(app) }
                            }
                            runStep("legacy Timer tag/session repair", "PH.bg.timerRepair") {
                                TimerStartupApi.repairLegacyTagSessionsAfterHostDatabaseRecovery(app)
                            }
                            runStep("database backup cleanup", "PH.bg.backupCleanup") {
                                DatabaseVault.cleanupOrphanedPreImportBackups(app)
                            }
                            runStep("auto-export", "PH.bg.autoExport") {
                                HubAutoExport.start(app)
                            }
                            runStep("Workflowy days sync", "PH.bg.workflowySync") {
                                WorkflowyDaysSync.ensureScheduled(app)
                            }
                        }
                    }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun runStep(name: String, traceSection: String, block: () -> Unit) {
        runCatching {
            traceStartup(traceSection, block)
        }.onFailure { error ->
            Log.e(TAG, "$name failed", error)
        }
    }
}

private inline fun <T> traceStartup(section: String, block: () -> T): T {
    Trace.beginSection(section)
    return try {
        block()
    } finally {
        Trace.endSection()
    }
}
