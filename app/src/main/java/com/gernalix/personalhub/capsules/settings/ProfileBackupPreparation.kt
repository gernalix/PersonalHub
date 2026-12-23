package com.gernalix.personalhub.capsules.settings

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.gernalix.personalhub.prepareHomeBackupSnapshot
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.workflowydays.WorkflowyDaysSync
import com.gernalix.sostanze.hub.SubstancesBackupSettings
import com.example.multitimetracker.api.TimerStartupApi
import com.gernalix.personalhub.soldi.api.SoldiBackupSettings

/** Composition only; each module selects its own portable values. */
internal fun prepareProfileBackupSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
    prepareHomeBackupSnapshot(context, snapshot)
    WorkflowyIntegrationSettings.prepareSnapshot(context, snapshot)
    WorkflowyDaysSync.prepareSnapshot(context, snapshot)
    SubstancesBackupSettings.prepareSnapshot(context, snapshot)
    TimerStartupApi.prepareSnapshot(context, snapshot)
    SoldiBackupSettings.prepareSnapshot(context, snapshot)
}
