package com.gernalix.personalhub

import android.content.Context
import android.util.Log
import com.example.multitimetracker.api.TimerProfileRuntime
import com.gernalix.luoghi.hub.PlacesProfileRuntime
import com.gernalix.personalhub.capsules.settings.ProfileRestartReason
import com.gernalix.personalhub.capsules.settings.profileRestartReason
import com.gernalix.personalhub.capsules.settings.switchDatabaseProfileAndRestart
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseVault
import kotlinx.coroutines.sync.Mutex

object ProfileRuntimeCoordinator {
    private val profileSwitch = Mutex()

    suspend fun retireActiveProfile(context: Context) {
        com.gernalix.personalhub.workflowysync.WorkflowyExportRuntime.retire(context)
        AlertRuntime.retire(context)
        PlacesProfileRuntime.retireActiveProfile(context)
    }

    suspend fun restoreActiveProfile(context: Context) {
        val alertsRestored = AlertRuntime.restore(context)
        PlacesProfileRuntime.restoreActiveProfile(context)
        com.gernalix.sostanze.hub.SubstancesWidgetsRuntime.restoreActiveProfile(context)
        com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings.refreshEnabled(context)
        WorkflowyShareActivity.syncEnabled(context)
        com.gernalix.personalhub.workflowydays.WorkflowyDaysSync.ensureScheduled(context)
        com.gernalix.personalhub.workflowysync.WorkflowyExportRuntime.start(context)
        check(alertsRestored) { "Some reminders could not be restored" }
    }

    suspend fun switchActiveProfile(context: Context, profileId: String) {
        val app = context.applicationContext
        if (!profileSwitch.tryLock()) return
        try {
            switchDatabaseProfileAndRestart(
                switch = {
                    if (DatabaseProfiles.activeProfileId(app) == profileId) false
                    else {
                        DatabaseVault.requireReplacementAvailable(app)
                        retireSwitchRestore(
                            retire = { retireActiveProfile(app) },
                            switch = { DatabaseProfiles.switch(app, profileId) },
                            restore = { restoreActiveProfile(app) },
                            restoreOnSuccess = { changed -> !changed },
                            // The restart path owns the next read of the runtime graph.
                            restoreOnSwitchFailure = { profileRestartReason(it) == null },
                        )
                    }
                },
                restart = { reason ->
                    try {
                        if (reason == ProfileRestartReason.CHANGED) {
                            TimerProfileRuntime.pruneInactiveNotifications(app)
                        }
                    } catch (error: Exception) {
                        Log.w("ProfileRuntime", "Could not remove inactive Timer notifications before restart", error)
                    } finally {
                        restartDatabaseGraph(app, reason.messageRes)
                    }
                },
            )
        } finally {
            profileSwitch.unlock()
        }
    }

    internal suspend fun <T> retireSwitchRestore(
        retire: suspend () -> Unit,
        switch: suspend () -> T,
        restore: suspend () -> Unit,
        restoreOnSuccess: (T) -> Boolean = { true },
        restoreOnSwitchFailure: (Throwable) -> Boolean = { true },
    ): T {
        try {
            retire()
        } catch (retireFailure: Throwable) {
            try {
                restore()
            } catch (restoreFailure: Throwable) {
                retireFailure.addSuppressed(restoreFailure)
            }
            throw retireFailure
        }

        val value = try {
            switch()
        } catch (switchFailure: Throwable) {
            if (restoreOnSwitchFailure(switchFailure)) {
                try {
                    restore()
                } catch (restoreFailure: Throwable) {
                    switchFailure.addSuppressed(restoreFailure)
                }
            }
            throw switchFailure
        }

        if (restoreOnSuccess(value)) restore()
        return value
    }
}
