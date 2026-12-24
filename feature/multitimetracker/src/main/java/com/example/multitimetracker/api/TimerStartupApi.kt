package com.example.multitimetracker.api

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.example.multitimetracker.perf.StartupPerfTrace
import com.example.multitimetracker.persistence.LegacyTagSessionRepair
import com.example.multitimetracker.widget.QuickEventWidgetProvider
import com.example.multitimetracker.widget.QuickSessionWidgetProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Public host entrypoint for Timer startup work. */
object TimerStartupApi {
    private val firstUsableScreen = CountDownLatch(1)

    fun isTimerActivity(activity: android.app.Activity): Boolean = activity is com.example.multitimetracker.MainActivity

    fun awaitFirstUsableScreen(): Boolean = firstUsableScreen.await(15, TimeUnit.SECONDS)

    fun signalFirstUsableScreen() = firstUsableScreen.countDown()

    fun restoreWidgets(context: Context) {
        QuickEventWidgetProvider().refreshBoundWidgets(context)
        QuickSessionWidgetProvider().refreshBoundWidgets(context)
    }

    fun migrateBackupSettings(context: Context) {
        com.example.multitimetracker.RandomTimerStore.migrateForBackup(context)
        com.example.multitimetracker.widget.QuickEventWidgetPrefs.migrateForBackup(context)
        com.example.multitimetracker.widget.QuickSessionWidgetPrefs.migrateForBackup(context)
    }

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        com.example.multitimetracker.RandomTimerStore.prepareSnapshot(context, snapshot)
        com.example.multitimetracker.widget.QuickEventWidgetPrefs.prepareSnapshot(context, snapshot)
        com.example.multitimetracker.widget.QuickSessionWidgetPrefs.prepareSnapshot(context, snapshot)
    }

    fun applicationOnCreate() = StartupPerfTrace.applicationOnCreate()

    /**
     * Heals tag/session edges omitted by older session-only bootstraps.
     *
     * The host runs this off the UI thread after interrupted DB-import recovery.
     * The repair is additive/idempotent and uses a database transaction, so it
     * does not need to delay the first Activity/frame. CriticalDataGuard remains
     * authoritative if a legacy row cannot be mapped.
     */
    fun repairLegacyTagSessionsAfterHostDatabaseRecovery(context: Context) {
        LegacyTagSessionRepair.repairIfNeeded(context.applicationContext)
    }
}
