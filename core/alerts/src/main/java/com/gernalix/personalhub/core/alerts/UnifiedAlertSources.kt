package com.gernalix.personalhub.core.alerts

import android.content.Context
import android.content.Intent
import android.util.Log
import com.gernalix.personalhub.core.database.DatabaseProfiles
import kotlinx.coroutines.CancellationException

data class UnifiedAlertRow(
    val id: String,
    val title: String,
    val details: String,
    val atMs: Long,
    val destination: Intent,
    val opensEditor: Boolean,
)

data class UnifiedAlertSource(
    val filter: UnifiedAlertsRoute.Filter,
    val module: (Context) -> Intent,
    val upcoming: suspend (Context, String, Long) -> List<UnifiedAlertRow>,
)

data class UnifiedAlertsSnapshot(
    val rows: List<Pair<UnifiedAlertsRoute.Filter, UnifiedAlertRow>> = emptyList(),
    val unavailable: Set<UnifiedAlertsRoute.Filter> = emptySet(),
)

/** App supplies cross-feature projections. Rows and destinations are scoped to the same profile. */
object UnifiedAlertSources {
    @Volatile
    private var sources = emptyList<UnifiedAlertSource>()

    fun install(providers: List<UnifiedAlertSource>) {
        require(providers.map { it.filter }.distinct().size == providers.size)
        require(providers.none { it.filter == UnifiedAlertsRoute.Filter.ALL })
        sources = providers.toList()
    }

    fun openModule(context: Context, filter: UnifiedAlertsRoute.Filter) =
        sources.firstOrNull { it.filter == filter }?.module?.invoke(context)

    suspend fun upcoming(context: Context, nowMs: Long = System.currentTimeMillis()): UnifiedAlertsSnapshot {
        val app = context.applicationContext
        val profile = DatabaseProfiles.activeProfileId(app)
        val unavailable = mutableSetOf<UnifiedAlertsRoute.Filter>()
        val rows = sources.flatMap { source ->
            try {
                source.upcoming(app, profile, nowMs).map { source.filter to it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Log.w("UnifiedAlerts", "Unable to load ${source.filter} reminders")
                unavailable += source.filter
                emptyList()
            }
        }
        return if (profile == DatabaseProfiles.activeProfileId(app)) {
            UnifiedAlertsSnapshot(rows.sortedBy { it.second.atMs }, unavailable)
        } else UnifiedAlertsSnapshot()
    }
}
