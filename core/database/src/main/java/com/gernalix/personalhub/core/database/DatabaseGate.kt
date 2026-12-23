package com.gernalix.personalhub.core.database

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import androidx.sqlite.db.*
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.withLock

/** Serializes writers, including legacy timer writes, and quiesces them during file replacement. */
// Only the process Application context is retained; configureAutoExport strips Activity contexts.
@SuppressLint("StaticFieldLeak")
object DatabaseGate {
    private val lock = ReentrantLock(true)
    private val resumed = lock.newCondition()
    private val replacements = ReentrantLock(true)
    private val privileged = ThreadLocal.withInitial { false }
    private val transactionDepth = ThreadLocal.withInitial { 0 }
    private val outermostTransaction = ThreadLocal<OutermostTransaction>()
    @Volatile private var frozen = false
    private var resumeAfterReplacement = false
    @Volatile private var autoExportContext: Context? = null
    private val mutationObservers = CopyOnWriteArraySet<() -> Unit>()

    private class OutermostTransaction(val mutating: Boolean, val backupGeneration: Long?) {
        var writeAttempted = false
    }

    internal class Connection {
        private var retired = false

        fun checkOpen() {
            if (retired) throw CancellationException("Database connection was retired")
        }

        fun retire() = lock.withLock {
            retired = true
            resumed.signalAll()
        }
    }

    /** Commit boundary shared by Room DAOs and legacy direct-SQL writers. No polling required. */
    fun addMutationObserver(observer: () -> Unit) { mutationObservers += observer }
    fun removeMutationObserver(observer: () -> Unit) { mutationObservers -= observer }
    fun configureAutoExport(context: Context) {
        autoExportContext = context.applicationContext
    }
    fun <T> access(block: () -> T): T = access(null, block)

    /** A detached runtime operation must not wait behind a restart barrier. */
    fun <T> accessIfOpen(block: () -> T): T? {
        DatabaseStartupGate.awaitApplicationStartup()
        return lock.withLock { if (frozen) null else block() }
    }

    internal fun <T> access(connection: Connection?, block: () -> T): T {
        DatabaseStartupGate.awaitApplicationStartup()
        return lock.withLock {
            awaitAccess(connection)
            block()
        }
    }

    private fun awaitAccess(connection: Connection?) {
        connection?.checkOpen()
        while (frozen && privileged.get() != true) {
            resumed.await()
            connection?.checkOpen()
        }
    }
    fun afterMutation() = afterMutation(checkBackup = true)

    internal fun refreshRoomAfterWrite(refresh: () -> Unit) {
        if (privileged.get() != true) runCatching(refresh)
    }

    private fun afterMutation(checkBackup: Boolean) {
        if (privileged.get() != true) autoExportContext?.let {
            if (checkBackup) HubAutoExport.requestIfDirtyAfterSave(it)
            // Observers schedule their own reads; a UI consumer must never fail a domain write.
            mutationObservers.forEach { observer -> runCatching { observer() } }
        }
    }
    fun begin(
        mutating: Boolean = true,
        readGeneration: (() -> Long)? = null,
        block: () -> Unit,
    ) = begin(null, mutating, readGeneration, block)

    internal fun begin(
        connection: Connection?,
        mutating: Boolean = true,
        readGeneration: (() -> Long)? = null,
        block: () -> Unit,
    ) {
        DatabaseStartupGate.awaitApplicationStartup()
        lock.lock()
        try {
            awaitAccess(connection)
            val depth = transactionDepth.get() ?: 0
            val outer = if (depth == 0) {
                val generation = if (mutating && privileged.get() != true) readBackupGeneration {
                    if (autoExportContext?.let(DatabaseVault::folder) != null) readGeneration?.invoke() else null
                } else null
                OutermostTransaction(mutating, generation)
            } else null
            block()
            if (outer != null) outermostTransaction.set(outer)
            transactionDepth.set(depth + 1)
        } catch (error: Throwable) {
            lock.unlock()
            throw error
        }
    }
    fun end(
        beforeOutermostMutatingEnd: (() -> Unit)? = null,
        readGeneration: (() -> Long)? = null,
        block: () -> Unit,
    ) {
        val currentDepth = transactionDepth.get() ?: 0
        val outer = if (currentDepth == 1) outermostTransaction.get() else null
        var bookkeepingError: Throwable? = null
        if (outer?.mutating == true) {
            try {
                beforeOutermostMutatingEnd?.invoke()
            } catch (error: Throwable) {
                bookkeepingError = error
            }
        }
        var checkBackup = true
        try {
            block()
            // The generation changes in the same SQLite transaction as domain rows. Room's
            // invalidation bookkeeping and rolled-back writes leave the committed value intact.
            if (outer?.writeAttempted == true) outer.backupGeneration?.let { before ->
                checkBackup = before != readBackupGeneration { readGeneration?.invoke() }
            }
        } finally {
            val depth = currentDepth - 1
            transactionDepth.set(depth.coerceAtLeast(0))
            if (depth <= 0) outermostTransaction.remove()
            lock.unlock()
            // SQLite's writer transaction is also used by Room to check its TEMP flags.
            if (outer?.mutating == true && outer.writeAttempted) afterMutation(checkBackup)
        }
        bookkeepingError?.let { throw it }
    }

    private inline fun readBackupGeneration(read: () -> Long?): Long? = try {
        read()
    } catch (_: Exception) {
        // Without a reliable comparison, keep the complete dirty check and its error reporting.
        null
    }

    fun <T> mutate(block: () -> T): T = mutate(null, block)

    internal fun <T> mutate(connection: Connection?, block: () -> T): T {
        var admitted = false
        return try {
            access(connection) {
                admitted = true
                outermostTransaction.get()?.writeAttempted = true
                block()
            }
        } finally {
            if (admitted && (transactionDepth.get() ?: 0) == 0) afterMutation()
        }
    }
    fun <T> replace(block: () -> T): T {
        DatabaseStartupGate.awaitApplicationStartup()
        return replacements.withLock {
            // Drain active writers before freezing. Keep the write lock available while
            // Room closes so a retired connection can wake and leave its close barrier.
            lock.withLock { frozen = true }
            resumeAfterReplacement = false
            val outermost = privileged.get() != true
            privileged.set(true)
            try {
                block()
            } finally {
                if (outermost) {
                    privileged.remove()
                    if (resumeAfterReplacement) reopen()
                }
            }
        }
    }

    internal fun isReplacementFrozen(): Boolean = frozen

    fun resume() = replacements.withLock {
        if (privileged.get() == true) resumeAfterReplacement = true else reopen()
    }

    private fun reopen() = lock.withLock {
        frozen = false
        resumed.signalAll()
    }
}

class GatedOpenHelperFactory : SupportSQLiteOpenHelper.Factory {
    @Volatile internal var refreshRoom: (() -> Unit)? = null

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        return GatedOpenHelper(helper) { refreshRoom?.invoke() }
    }
}

internal class GatedOpenHelper(
    private val helper: SupportSQLiteOpenHelper,
    refreshRoom: () -> Unit,
) : SupportSQLiteOpenHelper by helper {
    private val connection = DatabaseGate.Connection()
    private val roomWrites = RoomWriteRefresh(refreshRoom)

    override val writableDatabase: SupportSQLiteDatabase get() = DatabaseGate.access(connection) {
        GatedDatabase(helper.writableDatabase, connection, roomWrites)
    }
    override val readableDatabase: SupportSQLiteDatabase get() = DatabaseGate.access(connection) {
        GatedDatabase(helper.readableDatabase, connection, roomWrites)
    }

    fun retire() = connection.retire()
}

private class RoomWriteRefresh(private val refresh: () -> Unit) {
    private val pending = ThreadLocal<Boolean>()

    fun writeFinished(db: SupportSQLiteDatabase): Boolean {
        if (!db.inTransaction()) return true
        pending.set(true)
        return false
    }

    fun transactionEnded(db: SupportSQLiteDatabase): Boolean {
        if (pending.get() != true || db.inTransaction()) return false
        pending.remove()
        // SQLite rolls back Room's invalidation flags along with the changed rows.
        return true
    }

    fun dispatch() = DatabaseGate.refreshRoomAfterWrite(refresh)
}

private enum class WriteKind { APPLICATION, PROVENANCE, ROOM_BOOKKEEPING }

private class GatedDatabase(
    private val delegate: SupportSQLiteDatabase,
    private val connection: DatabaseGate.Connection,
    private val roomWrites: RoomWriteRefresh,
) : SupportSQLiteDatabase by delegate {
    private fun backupGeneration() = DatabaseVault.readGeneration(delegate)

    private fun <T> write(kind: WriteKind, changed: (T) -> Boolean = { true }, block: () -> T): T {
        when (kind) {
            WriteKind.PROVENANCE -> return DatabaseGate.mutate(connection, block)
            WriteKind.ROOM_BOOKKEEPING -> return DatabaseGate.access(connection, block)
            WriteKind.APPLICATION -> Unit
        }
        var refresh = false
        try {
            return DatabaseGate.mutate(connection) {
                val created = GitDataTracking.ensureAutomaticEditContext(delegate)
                try {
                    block().also { if (changed(it)) refresh = roomWrites.writeFinished(delegate) }
                } finally {
                    if (created) GitDataTracking.clearEditContext(delegate)
                }
            }
        } finally {
            if (refresh) roomWrites.dispatch()
        }
    }

    private fun beginMutating(block: () -> Unit) {
        DatabaseGate.begin(connection, readGeneration = ::backupGeneration, block = block)
        try {
            GitDataTracking.ensureAutomaticEditContext(delegate)
        } catch (error: Throwable) {
            // DatabaseGate.begin has already registered and locked the transaction. End it without
            // setTransactionSuccessful so SQLite rolls it back, then propagate the provenance error.
            finishTransaction()
            throw error
        }
    }

    override fun beginTransaction() = beginMutating { delegate.beginTransaction() }
    override fun beginTransactionNonExclusive() = beginMutating { delegate.beginTransactionNonExclusive() }
    override fun beginTransactionWithListener(transactionListener: android.database.sqlite.SQLiteTransactionListener) =
        beginMutating { delegate.beginTransactionWithListener(transactionListener) }
    override fun beginTransactionWithListenerNonExclusive(transactionListener: android.database.sqlite.SQLiteTransactionListener) =
        beginMutating { delegate.beginTransactionWithListenerNonExclusive(transactionListener) }
    override fun beginTransactionReadOnly() = DatabaseGate.begin(connection, mutating = false) { delegate.beginTransactionReadOnly() }
    override fun beginTransactionWithListenerReadOnly(transactionListener: android.database.sqlite.SQLiteTransactionListener) =
        DatabaseGate.begin(connection, mutating = false) { delegate.beginTransactionWithListenerReadOnly(transactionListener) }
    override fun endTransaction() = finishTransaction { GitDataTracking.clearEditContextIfInstalled(delegate) }

    private fun finishTransaction(clearContext: (() -> Unit)? = null) {
        var refresh = false
        try {
            DatabaseGate.end(beforeOutermostMutatingEnd = clearContext, readGeneration = ::backupGeneration) {
                try {
                    delegate.endTransaction()
                } finally {
                    refresh = roomWrites.transactionEnded(delegate)
                }
            }
        } finally {
            if (refresh) roomWrites.dispatch()
        }
    }

    private fun sqlWriteKind(sql: String): WriteKind {
        val statement = sql.trimStart()
        fun startsWith(prefix: String) = statement.startsWith(prefix, ignoreCase = true)
        return when {
            startsWith("INSERT INTO ${GitDataTracking.CONTEXT_TABLE}") ||
                startsWith("INSERT OR REPLACE INTO ${GitDataTracking.CONTEXT_TABLE}") ||
                startsWith("DELETE FROM ${GitDataTracking.CONTEXT_TABLE}") -> WriteKind.PROVENANCE
            // Room manages these TEMP triggers and flags while subscribing or refreshing.
            // Scheduling another refresh from those writes feeds Room's own bookkeeping back to it.
            startsWith("UPDATE $ROOM_MODIFICATION_LOG SET ") ||
                startsWith("INSERT OR IGNORE INTO $ROOM_MODIFICATION_LOG ") ||
                startsWith("CREATE TEMP TABLE IF NOT EXISTS $ROOM_MODIFICATION_LOG (") ||
                statement.equals("DROP TABLE IF EXISTS $ROOM_MODIFICATION_LOG", ignoreCase = true) ||
                startsWith("CREATE TEMP TRIGGER IF NOT EXISTS `room_table_modification_trigger_") ||
                startsWith("DROP TRIGGER IF EXISTS `room_table_modification_trigger_") -> WriteKind.ROOM_BOOKKEEPING
            else -> WriteKind.APPLICATION
        }
    }

    private fun tableWriteKind(table: String) = when (table) {
        GitDataTracking.CONTEXT_TABLE -> WriteKind.PROVENANCE
        ROOM_MODIFICATION_LOG -> WriteKind.ROOM_BOOKKEEPING
        else -> WriteKind.APPLICATION
    }

    override fun execSQL(sql: String) = write(sqlWriteKind(sql)) { delegate.execSQL(sql) }
    override fun execSQL(sql: String, bindArgs: Array<out Any?>) =
        write(sqlWriteKind(sql)) { delegate.execSQL(sql, bindArgs) }
    override fun insert(table: String, conflictAlgorithm: Int, values: ContentValues) =
        write(tableWriteKind(table), changed = { it != -1L }) { delegate.insert(table, conflictAlgorithm, values) }
    override fun delete(table: String, whereClause: String?, whereArgs: Array<out Any?>?) =
        write(tableWriteKind(table), changed = { it > 0 }) { delegate.delete(table, whereClause, whereArgs) }
    override fun update(table: String, conflictAlgorithm: Int, values: ContentValues, whereClause: String?, whereArgs: Array<out Any?>?) =
        write(tableWriteKind(table), changed = { it > 0 }) { delegate.update(table, conflictAlgorithm, values, whereClause, whereArgs) }
    override fun compileStatement(sql: String): SupportSQLiteStatement {
        val statement = delegate.compileStatement(sql)
        val kind = sqlWriteKind(sql)
        return object : SupportSQLiteStatement by statement {
            override fun execute() = write(kind) { statement.execute() }
            override fun executeInsert() = write(kind, changed = { it != -1L }) { statement.executeInsert() }
            override fun executeUpdateDelete() = write(kind, changed = { it > 0 }) { statement.executeUpdateDelete() }
        }
    }

    private companion object {
        const val ROOM_MODIFICATION_LOG = "room_table_modification_log"
    }
}
