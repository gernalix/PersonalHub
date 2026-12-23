package com.gernalix.luoghi.hub

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.data.PlaceImportRetirement
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.luoghi.data.PlaceMergeService
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.sync.withLock

object PlacesDataEdits {
    suspend fun <T> serializeMerge(block: suspend () -> T): T = DatabaseMutationCoordinator.mutex.withLock { block() }

    fun reviewImports(context: Context, db: SupportSQLiteDatabase) = PlaceImportRetirement.review(db)
        .put("catalog_retired", PlacesProfileRuntime.catalogRetired(context))

    /** The caller owns the Places lock, operation ID and profile. Recheck under the Room writer. */
    class RetireImports(archive: List<String>, revision: String) {
        private val retirement = PlaceImportRetirement(archive, revision)

        fun eligible(db: SupportSQLiteDatabase) = retirement.eligible(db)

        fun prepare(context: Context, preview: Boolean): String? {
            val image = if (preview) DatabaseVault.backupCurrent(context)
                else PlaceMergeService.preserveBeforeRetirement(context)
            return if (retirement.rehearse(context, image)) image.name else null
        }

        fun apply(db: SupportSQLiteDatabase) = retirement.apply(db)

        fun verify(effects: List<Triple<String, String, String>>) = retirement.verify(effects)
    }

    fun reconcileAfterRetirement(context: Context) = PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)

    fun preserveBeforeMerge(context: Context): String = PlaceMergeService.preserveBeforeMerge(context)

    suspend fun mergeWithoutScheduledEffects(context: Context, database: PersonalHubDatabase, target: String, source: String) =
        PlaceMergeService.applyWithoutScheduledEffects(context, database, target, source)
}
