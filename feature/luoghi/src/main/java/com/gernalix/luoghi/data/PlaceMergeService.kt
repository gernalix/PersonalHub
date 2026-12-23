package com.gernalix.luoghi.data

import android.content.Context
import androidx.room.withTransaction
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.database.capsules.identity.PlaceCanonicalMerge
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** All merges share the same mutation lock as import, history and geofencing. */
internal object PlaceMergeService {
    data class Result(val merged: Int, val blocked: Int, val conflict: String? = null,
                      val backup: String? = null, val geofencePending: Boolean = false)

    suspend fun preview(context: Context): List<PlaceIdentity.Pairing> = withContext(Dispatchers.IO) {
        val dao = PersonalHubDatabase.get(context).placeDao()
        DatabaseMutationCoordinator.mutex.withLock {
            PlaceIdentity.pairs(dao.listPlaces(), dao.listAliasesForBackup())
        }
    }

    suspend fun merge(context: Context, target: PlaceEntity, source: PlaceEntity): Result =
        execute(context, listOf(target to source), requireStrong = false)

    suspend fun mergeSafe(context: Context, reviewed: List<PlaceIdentity.Pairing>): Result =
        execute(context, reviewed.map { it.target to it.source }, requireStrong = true)

    private suspend fun execute(context: Context, requested: List<Pair<PlaceEntity, PlaceEntity>>, requireStrong: Boolean): Result = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val database = PersonalHubDatabase.get(app)
        val dao = database.placeDao()
        val engine = PlaceCanonicalMerge(app)
        var reconcile = false
        val result = DatabaseMutationCoordinator.mutex.withLock {
            val active = dao.listPlaces()
            val byId = active.associateBy { it.uuid }
            val safe = if (requireStrong) PlaceIdentity.safePairs(PlaceIdentity.pairs(active, dao.listAliasesForBackup()))
                .map { it.target.uuid to it.source.uuid }.toSet() else emptySet()
            val candidates = requested.filter { (target, source) ->
                fun unchanged(place: PlaceEntity): Boolean {
                    val current = byId[place.uuid] ?: return false
                    return current.copy(updatedAt = place.updatedAt, firstCheckInAtPlace = place.firstCheckInAtPlace) == place
                }
                unchanged(target) && unchanged(source) && (!requireStrong || (target.uuid to source.uuid) in safe)
            }.map { it.first.uuid to it.second.uuid }
            if (candidates.size != requested.size) return@withLock Result(0, requested.size, "changed")
            val sql = database.openHelper.readableDatabase
            var firstConflict: String? = null
            val eligible = candidates.filter { (target, source) ->
                val conflict = engine.conflict(sql, target, source)
                if (firstConflict == null) firstConflict = conflict
                conflict == null
            }
            if (eligible.isEmpty()) return@withLock Result(0, candidates.size, firstConflict)
            val backup = backup(app)
            database.withTransaction {
                val writable = database.openHelper.writableDatabase
                for ((target, source) in eligible) {
                    reconcile = reconcile || writable.query(
                        "SELECT 1 FROM place_geofence_configs WHERE place_uuid IN (?,?) LIMIT 1",
                        arrayOf(target, source),
                    ).use { it.moveToFirst() }
                    applyPair(writable, engine, target, source)
                }
                dao.recalculateStatsBaselines()
                CanonicalIdentityCapsule.validate(app, writable)
            }
            Result(eligible.size, candidates.size - eligible.size, firstConflict, backup.name)
        }
        if (reconcile && result.merged > 0) {
            val status = PlaceGeofenceRegistrar(app, dao).reconcile()
            result.copy(geofencePending = status != PlaceGeofenceResult.Success)
        } else result
    }

    private fun applyPair(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        engine: PlaceCanonicalMerge,
        target: String,
        source: String,
    ) = engine.apply(db, target, source, System.currentTimeMillis())

    suspend fun applyWithoutScheduledEffects(
        context: Context,
        database: PersonalHubDatabase,
        target: String,
        source: String,
    ): Boolean {
        val db = database.openHelper.writableDatabase
        check(db.inTransaction())
        val needsReconciliation = db.query(
            """SELECT 1 FROM place_geofence_configs WHERE place_uuid IN (?,?)
                UNION ALL SELECT 1 FROM alert_rules
                WHERE domain='PLACE' AND target_kind='ENTITY' AND entity_id IN (?,?) LIMIT 1""".trimIndent(),
            arrayOf(target, source, target, source),
        ).use { it.moveToFirst() }
        val engine = PlaceCanonicalMerge(context)
        if (needsReconciliation || engine.conflict(db, target, source) != null) return false
        applyPair(db, engine, target, source)
        database.placeDao().recalculateStatsBaselines()
        CanonicalIdentityCapsule.validate(context, db)
        return true
    }

    fun preserveBeforeMerge(context: Context) = backup(context).name

    fun preserveBeforeRetirement(context: Context): File = backup(context, "retirement")

    private fun backup(context: Context, purpose: String = "merge"): File {
        val original = DatabaseVault.backupCurrent(context)
        val saved = File(context.noBackupFilesDir, "places-pre-$purpose-${UUID.randomUUID()}.db")
        try {
            original.inputStream().use { input ->
                FileOutputStream(saved).use { output -> input.copyTo(output); output.fd.sync() }
            }
            fun digest(file: File): ByteArray {
                val hash = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        hash.update(buffer, 0, size)
                    }
                }
                return hash.digest()
            }
            check(saved.length() > 0 && saved.length() == original.length() && digest(saved).contentEquals(digest(original))) {
                "Places rollback copy failed"
            }
            return saved
        } catch (failure: Exception) {
            saved.delete()
            throw failure
        }
    }
}
