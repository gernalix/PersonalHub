package com.gernalix.sostanze.hub

import android.content.Context
import android.content.Intent
import com.gernalix.personalhub.core.alerts.UnifiedAlertRow
import com.gernalix.personalhub.core.alerts.UnifiedAlertSource
import com.gernalix.personalhub.core.alerts.UnifiedAlertsRoute
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.MainActivity
import com.gernalix.sostanze.R
import com.gernalix.sostanze.notifications.SostanzeNotificationPlans
import com.gernalix.sostanze.notifications.SostanzeNotificationScheduler
import com.gernalix.sostanze.notifications.SostanzeNotificationWork
import com.gernalix.sostanze.notifications.SostanzeRandomAlertStore
import java.time.ZoneId

object SubstancesAlerts {
    fun source() = UnifiedAlertSource(UnifiedAlertsRoute.Filter.SUBSTANCES, ::module, ::upcoming)

    suspend fun restore(context: Context, replanExpired: Boolean): Boolean {
        SostanzeNotificationScheduler.restoreRandomAlerts(context, replanExpired = replanExpired)
        return SostanzeNotificationWork.reconcile(context)
    }

    suspend fun retire(context: Context) {
        SostanzeNotificationScheduler.retireRandomAlerts(context)
        SostanzeNotificationWork.retire(context)
    }

    private fun module(context: Context) = Intent(context, MainActivity::class.java)

    private suspend fun upcoming(context: Context, profile: String, nowMs: Long): List<UnifiedAlertRow> {
        val db = PersonalHubDatabase.get(context)
        val names = db.dao().allSubstances().filterNot { it.archived }.associate { it.id to it.name }
        return buildList {
            for (plan in SostanzeNotificationPlans(db).upcoming(nowMs, ZoneId.systemDefault())) {
                val name = names[plan.entityId] ?: continue
                val title = SostanzeNotificationScheduler.plannedMessage(plan.kind)?.first ?: continue
                add(UnifiedAlertRow("$profile/${plan.kind}/${plan.entityId}/${plan.scheduledForMs}",
                    name, context.getString(title), plan.scheduledForMs, module(context), opensEditor = false))
            }
            for (config in SostanzeRandomAlertStore.all(context)) {
                if (!config.enabled || config.count <= 0) continue
                val name = names[config.substanceId] ?: continue
                val title = context.getString(R.string.random_alert_sostanze_title)
                for (at in config.scheduledAtMs.filter { it > nowMs }) {
                    add(UnifiedAlertRow("$profile/${config.identity}/$at", name, title, at,
                        module(context), opensEditor = false))
                }
            }
        }
    }
}
