package com.gernalix.personalhub.soldi.api

import android.content.Context
import android.content.Intent
import com.gernalix.personalhub.core.alerts.UnifiedAlertSource
import com.gernalix.personalhub.core.alerts.UnifiedAlertsRoute
import com.gernalix.personalhub.soldi.FinanceReminderScheduler
import com.gernalix.personalhub.soldi.SoldiActivity
import com.gernalix.personalhub.soldi.capsules.playsubscriptions.PlaySubscriptionsCapsule

object SoldiAlerts {
    fun source() = UnifiedAlertSource(
        UnifiedAlertsRoute.Filter.SOLDI,
        { Intent(it, SoldiActivity::class.java) },
        FinanceReminderScheduler::alertRows,
    )

    suspend fun restore(context: Context): Boolean {
        val armed = FinanceReminderScheduler.reconcile(context)
        PlaySubscriptionsCapsule.restoreBackgroundWork(context)
        return armed
    }

    suspend fun retire(context: Context) = FinanceReminderScheduler.retire(context)
}
