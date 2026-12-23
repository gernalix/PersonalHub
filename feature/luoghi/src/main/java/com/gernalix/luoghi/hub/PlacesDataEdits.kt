package com.gernalix.luoghi.hub

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.data.PlaceHistoryMigration
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.luoghi.data.PlaceMergeService
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.sync.withLock

object PlacesDataEdits {
    suspend fun <T> serializeMerge(block: suspend () -> T): T = DatabaseMutationCoordinator.mutex.withLock { block() }

    /** The caller owns the Places lock, operation ID and profile. Recheck under the Room writer. */
    class ImportHistory(keys: List<String>, batch: String, revert: Boolean) {
        private val migration = PlaceHistoryMigration(keys, batch, revert)

        fun eligible(db: SupportSQLiteDatabase) = migration.eligible(db)

        fun prepare(context: Context, preview: Boolean): String? {
            val image = if (preview) DatabaseVault.backupCurrent(context)
                else PlaceMergeService.preserveBeforeHistory(context)
            return if (migration.rehearse(context, image)) image.name else null
        }

        fun apply(db: SupportSQLiteDatabase) = migration.apply(db)
    }

    fun reconcileAfterHistory(context: Context) = PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)

    fun preserveBeforeMerge(context: Context): String = PlaceMergeService.preserveBeforeMerge(context)

    suspend fun mergeWithoutScheduledEffects(context: Context, database: PersonalHubDatabase, target: String, source: String) =
        PlaceMergeService.applyWithoutScheduledEffects(context, database, target, source)
}
