package com.example.multitimetracker.persistence

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevision
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions

internal data class SnapshotWriteVersion(val database: PersonalHubDatabase, val revision: SnapshotFieldRevision)
internal data class LoadedSnapshotForUpdate(val snapshot: SnapshotStore.Snapshot?, val version: SnapshotWriteVersion)
internal data class CommittedSnapshotWrite<T>(val value: T, val version: SnapshotWriteVersion)
internal class StaleSnapshotWrite : IllegalStateException("Snapshot changed since loading; reload before saving")

/** Synchronous ownership scope around existing snapshot writes, not a separate writer/queue.
 * The SQL transaction checks the loaded token again; its receipt is captured before commit
 * and published only after commit succeeds. A profile clone with equal bytes is still a
 * different database instance and cannot approve an old ViewModel's write. */
internal object SnapshotWriteFence {
    private class Attempt(var expected: SnapshotWriteVersion, var committed: SnapshotWriteVersion? = null)
    private val active = ThreadLocal<Attempt?>()

    fun <T> save(context: Context, version: SnapshotWriteVersion, block: () -> T): CommittedSnapshotWrite<T> =
        DatabaseGate.access {
            check(active.get() == null) { "Nested conditional snapshot save" }
            val attempt = Attempt(version)
            active.set(attempt)
            try {
                checkCurrent(context)
                requireOwnCommitBoundary(context)
                val value = block()
                CommittedSnapshotWrite(value, checkNotNull(attempt.committed) { "Snapshot save did not commit a receipt" })
            } finally { active.remove() }
        }

    fun checkCurrent(context: Context) {
        val expected = active.get()?.expected ?: return
        val database = PersonalHubDatabase.get(context)
        if (database !== expected.database) throw StaleSnapshotWrite()
        if (SnapshotFieldRevisions.read(database.openHelper.writableDatabase, "*") != expected.revision) throw StaleSnapshotWrite()
    }

    fun requireOwnCommitBoundary(context: Context) {
        val expected = active.get()?.expected ?: return
        val database = PersonalHubDatabase.get(context)
        if (database !== expected.database) throw StaleSnapshotWrite()
        check(!database.openHelper.writableDatabase.inTransaction()) {
            "Conditional snapshot save must own its commit boundary"
        }
    }

    fun receipt(database: PersonalHubDatabase, db: SupportSQLiteDatabase) =
        SnapshotWriteVersion(database, checkNotNull(SnapshotFieldRevisions.read(db, "*")))

    fun committed(version: SnapshotWriteVersion) {
        active.get()?.let {
            // A legacy normalization inside this synchronous save may itself commit first.
            // Only a real successful write advances the current attempt's expected version.
            it.expected = version
            it.committed = version
        }
    }
}
